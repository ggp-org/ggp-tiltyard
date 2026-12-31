package org.ggp.tiltyard;

import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.ggp.base.util.crypto.BaseCryptography.EncodedKeyPair;
import org.ggp.base.util.crypto.BaseHashing;
import org.ggp.cloud.datastore.DatastoreClients;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads Tiltyard's signing keypair from Secret Manager (primary) or legacy Datastore fallback.
 * Never logs or exposes private key material.
 */
public final class SigningKeyProvider {
    private static final Logger LOG = LoggerFactory.getLogger(SigningKeyProvider.class);
    public static final String DATASTORE_KIND = "StoredCryptoKeys";
    public static final String KEY_NAME = "Tiltyard";

    private volatile EncodedKeyPair cachedPair;
    private volatile String cachedSource = "none";
    private volatile String cachedHostId = "";

    private final String secretName;
    private final Datastore datastore;
    private final boolean allowFallback;
    private final ReentrantLock loadLock = new ReentrantLock();

    public SigningKeyProvider(String secretName, Datastore datastore, boolean allowFallback) {
        this.secretName = secretName;
        this.datastore = datastore;
        this.allowFallback = allowFallback;
    }

    public static SigningKeyProvider forTests(EncodedKeyPair pair) {
        SigningKeyProvider provider = new SigningKeyProvider("", null, false);
        if (pair != null) {
            provider.storeCached(pair, "test");
        }
        return provider;
    }

    public Optional<EncodedKeyPair> getKeyPair() {
        EncodedKeyPair existing = cachedPair;
        if (existing != null) {
            return Optional.of(existing);
        }
        loadLock.lock();
        try {
            if (cachedPair != null) {
                return Optional.of(cachedPair);
            }
            Optional<EncodedKeyPair> fromSecret = loadFromSecretManager();
            if (fromSecret.isPresent()) {
                storeCached(fromSecret.get(), "secret-manager");
                return fromSecret;
            }
            if (allowFallback && datastore != null) {
                Optional<EncodedKeyPair> fromDatastore = loadFromDatastore();
                if (fromDatastore.isPresent()) {
                    storeCached(fromDatastore.get(), "datastore-fallback");
                    LOG.warn("Using legacy Datastore signing key fallback; migrate to Secret Manager.");
                    return fromDatastore;
                }
            }
            return Optional.empty();
        } finally {
            loadLock.unlock();
        }
    }

    public String getSource() {
        if (cachedPair == null) {
            getKeyPair();
        }
        return cachedSource;
    }

    public String getHostId() {
        if (cachedPair == null) {
            getKeyPair();
        }
        return cachedHostId;
    }

    private Optional<EncodedKeyPair> loadFromSecretManager() {
        if (secretName == null || secretName.isBlank()) {
            return Optional.empty();
        }
        try {
            Optional<String> jsonOpt = SecretManagerRestClient.getDefault().accessSecretVersion(secretName);
            if (jsonOpt.isEmpty() || jsonOpt.get().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new EncodedKeyPair(jsonOpt.get()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Secret Manager key lookup interrupted");
            return Optional.empty();
        } catch (Exception e) {
            LOG.warn("Secret Manager key lookup failed: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<EncodedKeyPair> loadFromDatastore() {
        try {
            Key key = datastore.newKeyFactory().setKind(DATASTORE_KIND).newKey(KEY_NAME);
            Entity entity = datastore.get(key);
            Optional<String> raw = DatastoreClients.getString(entity, "theCryptoKeys");
            if (raw.isEmpty() || raw.get().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new EncodedKeyPair(raw.get()));
        } catch (Exception e) {
            LOG.warn("Datastore signing key lookup failed: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void storeCached(EncodedKeyPair pair, String source) {
        this.cachedPair = pair;
        this.cachedSource = source;
        this.cachedHostId = computeHostId(pair);
        LOG.info("Initialized Tiltyard signing key from {} (hostId={})", source, cachedHostId);
    }

    public static String computeHostId(EncodedKeyPair pair) {
        if (pair == null || pair.thePublicKey == null) {
            return "";
        }
        return BaseHashing.computeSHA1Hash(pair.thePublicKey);
    }
}
