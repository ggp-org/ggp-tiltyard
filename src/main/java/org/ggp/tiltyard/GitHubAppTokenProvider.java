package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.cloud.secretmanager.v1.AccessSecretVersionResponse;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Provides GitHub Bearer tokens for {@link BugReportService}, supporting either:
 * <ul>
 *   <li>A GitHub App credential JSON (preferred — mints short-lived 1h installation tokens automatically
 *       using an RS256-signed JWT with zero manual token rotation), or</li>
 *   <li>A plain non-JSON bearer token string for backward compatibility.</li>
 * </ul>
 */
public final class GitHubAppTokenProvider implements BugReportService.GitHubTokenProvider {
    private static final Logger LOG = LoggerFactory.getLogger(GitHubAppTokenProvider.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();

    public static final String DEFAULT_API_BASE_URL = "https://api.github.com";
    public static final String DEFAULT_ORG = "ggp-org";
    private static final List<String> SCOPED_REPOS = List.of("ggp-website", "ggp-repository", "ggp-tiltyard");

    private static final Duration SECRET_PRESENT_TTL = Duration.ofMinutes(5);
    private static final Duration SECRET_MISSING_TTL = Duration.ofSeconds(30);
    private static final Duration TOKEN_REFRESH_MARGIN = Duration.ofMinutes(5);
    private static final Duration TOKEN_FALLBACK_TTL = Duration.ofMinutes(50);

    private static final byte[] PKCS8_RSA_ALGO_ID = new byte[] {
        0x30, 0x0d,
        0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,
        0x05, 0x00
    };

    private sealed interface ParsedCredential permits AppCredential, StaticTokenCredential {}

    private record AppCredential(
        String appId,
        String explicitInstallationId,
        String org,
        PrivateKey privateKey
    ) implements ParsedCredential {}

    private record StaticTokenCredential(String token) implements ParsedCredential {}

    private final Supplier<Optional<String>> secretSupplier;
    private final String apiBaseUrl;
    private final Clock clock;
    private final HttpClient httpClient;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile String cachedRawSecret = null;
    private volatile ParsedCredential cachedCredential = null;
    private volatile Instant secretCacheExpiry = Instant.EPOCH;

    private volatile String discoveredInstallationId = null;
    private volatile String cachedInstallationToken = null;
    private volatile Instant installationTokenExpiry = Instant.EPOCH;

    public GitHubAppTokenProvider(String secretName) {
        this(() -> loadSecretFromSecretManager(secretName), DEFAULT_API_BASE_URL, Clock.systemUTC());
    }

    public GitHubAppTokenProvider(
        Supplier<Optional<String>> secretSupplier,
        String apiBaseUrl,
        Clock clock
    ) {
        this.secretSupplier = secretSupplier;
        this.apiBaseUrl = stripTrailingSlash(
            (apiBaseUrl == null || apiBaseUrl.isBlank()) ? DEFAULT_API_BASE_URL : apiBaseUrl.trim()
        );
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    @Override
    public boolean isConfigured() {
        return resolveCredential().isPresent();
    }

    @Override
    public Optional<String> resolveBearerToken() throws IOException, InterruptedException {
        Optional<ParsedCredential> credOpt = resolveCredential();
        if (credOpt.isEmpty()) {
            return Optional.empty();
        }
        ParsedCredential cred = credOpt.get();
        if (cred instanceof StaticTokenCredential staticCred) {
            return Optional.of(staticCred.token());
        }
        AppCredential appCred = (AppCredential) cred;
        return Optional.of(getOrMintInstallationToken(appCred));
    }

    private Optional<ParsedCredential> resolveCredential() {
        Instant now = clock.instant();
        if (now.isBefore(secretCacheExpiry)) {
            return Optional.ofNullable(cachedCredential);
        }
        lock.lock();
        try {
            now = clock.instant();
            if (now.isBefore(secretCacheExpiry)) {
                return Optional.ofNullable(cachedCredential);
            }
            Optional<String> rawOpt;
            try {
                rawOpt = secretSupplier.get();
            } catch (Exception e) {
                LOG.warn("GitHub bug-report credential lookup failed: {}", e.getClass().getSimpleName());
                rawOpt = Optional.empty();
            }
            String raw = rawOpt.map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
            if (raw == null) {
                if (cachedRawSecret != null) {
                    clearTokenCache();
                }
                cachedRawSecret = null;
                cachedCredential = null;
                secretCacheExpiry = now.plus(SECRET_MISSING_TTL);
                return Optional.empty();
            }
            if (raw.equals(cachedRawSecret) && cachedCredential != null) {
                secretCacheExpiry = now.plus(SECRET_PRESENT_TTL);
                return Optional.of(cachedCredential);
            }
            ParsedCredential parsed;
            try {
                parsed = parseCredential(raw);
            } catch (Exception e) {
                LOG.warn("GitHub bug-report credential could not be parsed: {}", e.getClass().getSimpleName());
                clearTokenCache();
                cachedRawSecret = null;
                cachedCredential = null;
                secretCacheExpiry = now.plus(SECRET_MISSING_TTL);
                return Optional.empty();
            }
            clearTokenCache();
            cachedRawSecret = raw;
            cachedCredential = parsed;
            secretCacheExpiry = now.plus(SECRET_PRESENT_TTL);
            return Optional.of(parsed);
        } finally {
            lock.unlock();
        }
    }

    private void clearTokenCache() {
        discoveredInstallationId = null;
        cachedInstallationToken = null;
        installationTokenExpiry = Instant.EPOCH;
    }

    private String getOrMintInstallationToken(AppCredential cred) throws IOException, InterruptedException {
        Instant now = clock.instant();
        String existing = cachedInstallationToken;
        if (existing != null && now.isBefore(installationTokenExpiry)) {
            return existing;
        }
        lock.lock();
        try {
            now = clock.instant();
            if (cachedInstallationToken != null && now.isBefore(installationTokenExpiry)) {
                return cachedInstallationToken;
            }
            String appJwt = createAppJwt(cred.appId(), cred.privateKey(), now);
            String installationId = resolveInstallationId(cred, appJwt);

            ObjectNode body = MAPPER.createObjectNode();
            ArrayNode repos = body.putArray("repositories");
            for (String repoName : SCOPED_REPOS) {
                repos.add(repoName);
            }
            ObjectNode perms = body.putObject("permissions");
            perms.put("issues", "write");

            HttpRequest req = HttpRequest.newBuilder(
                URI.create(apiBaseUrl + "/app/installations/" + installationId + "/access_tokens")
            )
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + appJwt)
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "ggp-org-bug-reporter/1.0")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("GitHub installation token request returned HTTP " + resp.statusCode());
            }
            JsonNode json = MAPPER.readTree(resp.body());
            String token = json.path("token").asText("");
            if (token.isBlank()) {
                throw new IOException("GitHub installation token response missing token");
            }
            Instant expiry = now.plus(TOKEN_FALLBACK_TTL);
            String rawExpiresAt = json.path("expires_at").asText("");
            if (!rawExpiresAt.isBlank()) {
                try {
                    Instant parsedExpiry = Instant.parse(rawExpiresAt).minus(TOKEN_REFRESH_MARGIN);
                    if (parsedExpiry.isAfter(now.plusSeconds(30))) {
                        expiry = parsedExpiry;
                    }
                } catch (Exception ignored) {
                    // Use fallback TTL
                }
            }
            cachedInstallationToken = token;
            installationTokenExpiry = expiry;
            return token;
        } finally {
            lock.unlock();
        }
    }

    private String resolveInstallationId(AppCredential cred, String appJwt) throws IOException, InterruptedException {
        if (cred.explicitInstallationId() != null && !cred.explicitInstallationId().isBlank()) {
            return cred.explicitInstallationId();
        }
        String cached = discoveredInstallationId;
        if (cached != null && !cached.isBlank()) {
            return cached;
        }
        HttpRequest req = HttpRequest.newBuilder(
            URI.create(apiBaseUrl + "/orgs/" + cred.org() + "/installation")
        )
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer " + appJwt)
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "ggp-org-bug-reporter/1.0")
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GitHub org installation lookup returned HTTP " + resp.statusCode());
        }
        JsonNode json = MAPPER.readTree(resp.body());
        long id = json.path("id").asLong(0L);
        if (id <= 0L) {
            throw new IOException("GitHub org installation response missing id");
        }
        String idStr = String.valueOf(id);
        discoveredInstallationId = idStr;
        return idStr;
    }

    private static ParsedCredential parseCredential(String raw) throws Exception {
        if (!raw.startsWith("{")) {
            return new StaticTokenCredential(raw);
        }
        JsonNode node = MAPPER.readTree(raw);
        String appId = node.path("appId").asText("").trim();
        String installationId = node.path("installationId").asText("").trim();
        String org = node.path("org").asText(DEFAULT_ORG).trim();
        if (org.isEmpty()) {
            org = DEFAULT_ORG;
        }
        String privateKeyPem = node.path("privateKeyPem").asText("");
        if (appId.isEmpty() || privateKeyPem.isBlank()) {
            throw new IllegalArgumentException("GitHub App credential JSON must contain appId and privateKeyPem");
        }
        PrivateKey privateKey = parseRsaPrivateKey(privateKeyPem);
        return new AppCredential(appId, installationId, org, privateKey);
    }

    public static PrivateKey parseRsaPrivateKey(String rawPem) throws Exception {
        if (rawPem == null || rawPem.isBlank()) {
            throw new IllegalArgumentException("RSA private key PEM is blank");
        }
        String normalized = rawPem.replace("\\n", "\n").trim();
        boolean isPkcs1 = normalized.contains("BEGIN RSA PRIVATE KEY");
        String stripped = normalized
            .replaceAll("-----BEGIN [A-Z0-9 ]+-----", "")
            .replaceAll("-----END [A-Z0-9 ]+-----", "")
            .replaceAll("\\s+", "");
        byte[] der = Base64.getDecoder().decode(stripped);
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (isPkcs1) {
            return kf.generatePrivate(new PKCS8EncodedKeySpec(wrapPkcs1InPkcs8(der)));
        }
        try {
            return kf.generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (InvalidKeySpecException e) {
            return kf.generatePrivate(new PKCS8EncodedKeySpec(wrapPkcs1InPkcs8(der)));
        }
    }

    static byte[] wrapPkcs1InPkcs8(byte[] pkcs1Der) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream(pkcs1Der.length + 32);
        // version INTEGER 0
        inner.write(0x02);
        inner.write(0x01);
        inner.write(0x00);
        // AlgorithmIdentifier SEQUENCE { OID rsaEncryption, NULL }
        inner.writeBytes(PKCS8_RSA_ALGO_ID);
        // privateKey OCTET STRING
        inner.write(0x04);
        writeDerLength(inner, pkcs1Der.length);
        inner.writeBytes(pkcs1Der);

        byte[] innerBytes = inner.toByteArray();
        ByteArrayOutputStream outer = new ByteArrayOutputStream(innerBytes.length + 8);
        outer.write(0x30);
        writeDerLength(outer, innerBytes.length);
        outer.writeBytes(innerBytes);
        return outer.toByteArray();
    }

    private static void writeDerLength(ByteArrayOutputStream out, int length) {
        if (length < 0x80) {
            out.write(length);
        } else if (length <= 0xFF) {
            out.write(0x81);
            out.write(length);
        } else if (length <= 0xFFFF) {
            out.write(0x82);
            out.write((length >> 8) & 0xFF);
            out.write(length & 0xFF);
        } else {
            out.write(0x83);
            out.write((length >> 16) & 0xFF);
            out.write((length >> 8) & 0xFF);
            out.write(length & 0xFF);
        }
    }

    public static String createAppJwt(String appId, PrivateKey privateKey, Instant now) {
        try {
            ObjectNode header = MAPPER.createObjectNode();
            header.put("alg", "RS256");
            header.put("typ", "JWT");

            long iat = now.getEpochSecond() - 60L;
            long exp = now.getEpochSecond() + 540L;
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("iat", iat);
            payload.put("exp", exp);
            payload.put("iss", appId);

            String signingInput = B64_URL_ENC.encodeToString(header.toString().getBytes(StandardCharsets.UTF_8))
                + "."
                + B64_URL_ENC.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8));
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            String signature = B64_URL_ENC.encodeToString(signer.sign());
            return signingInput + "." + signature;
        } catch (Exception e) {
            throw new IllegalStateException("Failed signing GitHub App JWT", e);
        }
    }

    private static Optional<String> loadSecretFromSecretManager(String secretName) {
        if (secretName == null || secretName.isBlank()) {
            return Optional.empty();
        }
        try (SecretManagerServiceClient client = SecretManagerServiceClient.create()) {
            AccessSecretVersionResponse response = client.accessSecretVersion(secretName.trim());
            String raw = response.getPayload().getData().toStringUtf8().trim();
            return raw.isEmpty() ? Optional.empty() : Optional.of(raw);
        } catch (Exception e) {
            LOG.info("GitHub bug-report credential secret unavailable ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
