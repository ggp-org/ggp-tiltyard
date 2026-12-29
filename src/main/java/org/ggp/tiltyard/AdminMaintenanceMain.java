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
import org.ggp.cloud.datastore.DatastoreClients;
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
 * </ul>
 */
public final class AdminMaintenanceMain {
    private static final Logger LOG = LoggerFactory.getLogger(AdminMaintenanceMain.class);

    private AdminMaintenanceMain() {}

    public static void main(String[] args) {
        if (args.length == 0) {
            LOG.error("Usage: AdminMaintenanceMain <pause-scheduler|migrate-signing-key>");
            System.exit(2);
        }
        TiltyardConfig config = TiltyardConfig.fromEnv();
        Datastore datastore = DatastoreClients.createDefault();
        switch (args[0]) {
            case "pause-scheduler" -> pauseScheduler(datastore);
            case "migrate-signing-key" -> migrateSigningKey(datastore, config.projectId());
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
}
