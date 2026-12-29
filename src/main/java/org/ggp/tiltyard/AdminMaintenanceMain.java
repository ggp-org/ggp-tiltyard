package org.ggp.tiltyard;

import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import com.google.cloud.secretmanager.v1.SecretName;
import com.google.cloud.secretmanager.v1.SecretPayload;
import com.google.cloud.secretmanager.v1.SecretVersion;
import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.ggp.base.util.crypto.BaseCryptography.EncodedKeyPair;
import org.ggp.base.util.crypto.SignableJSON;
import org.ggp.cloud.datastore.DatastoreClients;
import org.ggp.cloud.security.MatchSignatures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-shot in-project maintenance CLI runnable via Cloud Run Jobs inside {@code ggp-apollo-hrd}
 * using metadata ADC so no credentials or private keys ever leave the project.
 *
 * <p>Subcommands:
 * <ul>
 *   <li>{@code pause-scheduler} — sets {@code SchedulerConfig.isDrained = true}</li>
 *   <li>{@code migrate-signing-key} — copies {@code StoredCryptoKeys/Tiltyard} to Secret Manager
 *       and prints ONLY the public key SHA-1 host ID</li>
 *   <li>{@code delete-datastore-signing-key} — verifies Secret Manager key round-trips A0 and A1
 *       signatures and matches the expected host ID before deleting {@code StoredCryptoKeys/Tiltyard}</li>
 * </ul>
 */
public final class AdminMaintenanceMain {
    private static final Logger LOG = LoggerFactory.getLogger(AdminMaintenanceMain.class);

    private AdminMaintenanceMain() {}

    public static void main(String[] args) {
        if (args.length == 0) {
            LOG.error("Usage: AdminMaintenanceMain <pause-scheduler|migrate-signing-key|delete-datastore-signing-key>");
            System.exit(2);
        }
        TiltyardConfig config = TiltyardConfig.fromEnv();
        Datastore datastore = DatastoreClients.createDefault();
        switch (args[0]) {
            case "pause-scheduler" -> pauseScheduler(datastore);
            case "migrate-signing-key" -> migrateSigningKey(datastore, config.projectId());
            case "delete-datastore-signing-key" -> deleteDatastoreSigningKey(datastore, config);
            default -> {
                LOG.error("Unknown subcommand: {}", args[0]);
                System.exit(2);
            }
        }
    }

    private static void pauseScheduler(Datastore datastore) {
        DatastoreTiltyardStore store = new DatastoreTiltyardStore(datastore);
        TiltyardStore.SchedulerState prev = store.getSchedulerState();
        store.saveSchedulerState(new TiltyardStore.SchedulerState(true, prev.isDrainedExceptTournament()));
        LOG.info("Updated SchedulerConfig: isDrained=true (was {})", prev.isDrained());
    }

    private static void migrateSigningKey(Datastore datastore, String projectId) {
        Key key = datastore.newKeyFactory()
            .setKind(SigningKeyProvider.DATASTORE_KIND)
            .newKey(SigningKeyProvider.KEY_NAME);
        Entity entity = datastore.get(key);
        Optional<String> rawOpt = DatastoreClients.getString(entity, "theCryptoKeys");
        if (rawOpt.isEmpty() || rawOpt.get().isBlank()) {
            LOG.error("StoredCryptoKeys/Tiltyard not found in Datastore.");
            System.exit(1);
        }
        String raw = rawOpt.get();
        String hostId;
        try {
            EncodedKeyPair pair = new EncodedKeyPair(raw);
            hostId = SigningKeyProvider.computeHostId(pair);
        } catch (Exception e) {
            LOG.error("StoredCryptoKeys/Tiltyard failed key parsing: {}", e.getClass().getSimpleName());
            System.exit(1);
            return;
        }
        if (!TiltyardConfig.EXPECTED_TILTYARD_HOST_ID.equals(hostId)) {
            LOG.error("Unexpected hostId {}; aborting Secret Manager migration.", hostId);
            System.exit(1);
        }

        SecretName secretName = SecretName.of(projectId, "tiltyard-signing-key");
        try (SecretManagerServiceClient client = SecretManagerServiceClient.create()) {
            SecretPayload payload = SecretPayload.newBuilder()
                .setData(ByteString.copyFrom(raw.getBytes(StandardCharsets.UTF_8)))
                .build();
            SecretVersion version = client.addSecretVersion(secretName, payload);
            LOG.info("Migrated signing key to {} (verified public hostId={})", version.getName(), hostId);
        } catch (Exception e) {
            LOG.error("Failed writing secret version: {}", e.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void deleteDatastoreSigningKey(Datastore datastore, TiltyardConfig config) {
        SigningKeyProvider secretOnly = new SigningKeyProvider(config.signingSecretName(), null, false);
        Optional<EncodedKeyPair> pairOpt = secretOnly.getKeyPair();
        if (pairOpt.isEmpty() || !"secret-manager".equals(secretOnly.getSource())) {
            LOG.error("Secret Manager signing key unavailable (source={}); aborting Datastore delete.",
                secretOnly.getSource());
            System.exit(1);
        }
        EncodedKeyPair pair = pairOpt.get();
        String hostId = secretOnly.getHostId();
        if (!TiltyardConfig.EXPECTED_TILTYARD_HOST_ID.equals(hostId)) {
            LOG.error("Secret Manager hostId {} != expected {}; aborting Datastore delete.",
                hostId, TiltyardConfig.EXPECTED_TILTYARD_HOST_ID);
            System.exit(1);
        }
        try {
            external.JSON.JSONObject a1 = new external.JSON.JSONObject().put("matchId", "preflight.a1");
            MatchSignatures.signJson(a1, pair.thePublicKey, pair.thePrivateKey);
            if (!MatchSignatures.verifySignedJson(a1)) {
                throw new IllegalStateException("A1 round-trip verification returned false");
            }
            external.JSON.JSONObject a0 = new external.JSON.JSONObject().put("matchId", "preflight.a0");
            SignableJSON.signJSON(a0, pair.thePublicKey, pair.thePrivateKey);
            if (!MatchSignatures.verifySignedJson(a0)) {
                throw new IllegalStateException("A0 round-trip verification returned false");
            }
        } catch (Exception e) {
            LOG.error("Secret Manager signing key round-trip failed ({}); aborting Datastore delete.",
                e.getClass().getSimpleName());
            System.exit(1);
        }
        LOG.info("Verified Secret Manager signing key round-trip (A0 & A1) for hostId={}", hostId);

        Key key = datastore.newKeyFactory()
            .setKind(SigningKeyProvider.DATASTORE_KIND)
            .newKey(SigningKeyProvider.KEY_NAME);
        Entity entity = datastore.get(key);
        if (entity == null) {
            LOG.info("StoredCryptoKeys/Tiltyard is already absent in Datastore.");
            return;
        }
        Optional<String> rawOpt = DatastoreClients.getString(entity, "theCryptoKeys");
        if (rawOpt.isPresent() && !rawOpt.get().isBlank()) {
            try {
                EncodedKeyPair dsPair = new EncodedKeyPair(rawOpt.get());
                String dsHostId = SigningKeyProvider.computeHostId(dsPair);
                if (!TiltyardConfig.EXPECTED_TILTYARD_HOST_ID.equals(dsHostId)) {
                    LOG.error("Datastore StoredCryptoKeys/Tiltyard hostId {} != expected {}; aborting delete.",
                        dsHostId, TiltyardConfig.EXPECTED_TILTYARD_HOST_ID);
                    System.exit(1);
                }
            } catch (Exception e) {
                LOG.error("Datastore StoredCryptoKeys/Tiltyard failed parsing ({}); aborting delete.",
                    e.getClass().getSimpleName());
                System.exit(1);
            }
        }
        datastore.delete(key);
        LOG.info("Deleted legacy StoredCryptoKeys/Tiltyard from Datastore after verifying Secret Manager copy (hostId={}).",
            hostId);
    }
}
