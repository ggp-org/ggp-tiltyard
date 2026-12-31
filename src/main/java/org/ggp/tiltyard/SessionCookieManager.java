package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.cloud.secretmanager.v1.AccessSecretVersionResponse;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages tamper-proof HMAC-SHA256 {@code __session} cookies on {@code tiltyard.ggp.org}
 * so logins persist across same-site GGP.org subdomains ({@code ggp.org}, {@code www.ggp.org},
 * {@code games.ggp.org}, and {@code tiltyard.ggp.org}) without exposing tokens to client scripts
 * or sibling legacy subdomains.
 *
 * <p>Firebase Hosting strips all incoming cookies on Cloud Run rewrites except {@code __session},
 * so the cookie must use that exact name. Keeping it host-only (no {@code Domain} attribute)
 * restricts delivery strictly to {@code tiltyard.ggp.org}.
 */
public final class SessionCookieManager {
    private static final Logger LOG = LoggerFactory.getLogger(SessionCookieManager.class);
    public static final String SESSION_COOKIE_NAME = "__session";
    public static final long SLIDING_TTL_SECONDS = 14L * 24L * 3600L; // 14 days
    public static final long MAX_LIFETIME_SECONDS = 90L * 24L * 3600L; // 90-day absolute cap
    public static final long RENEW_AFTER_SECONDS = 24L * 3600L; // slide when >24h old

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RNG = new SecureRandom();
    private static final byte[] DOMAIN_SEPARATION_LABEL =
        "ggp-web-sso-session-v1".getBytes(StandardCharsets.UTF_8);

    private final String sessionSecretName;
    private final byte[] explicitSecretBytes;
    private final byte[] fallbackRandomKey;
    private final ReentrantLock keyLoadLock = new ReentrantLock();
    private volatile byte[] cachedHmacKey;
    private volatile String cachedKeySource = "none";

    public record SessionClaims(
        String sessionId,
        String uid,
        String email,
        boolean emailVerified,
        String displayName,
        String photoUrl,
        String providerId,
        long authTimeEpochSeconds,
        long issuedAtEpochSeconds,
        long expiresAtEpochSeconds
    ) {}

    public SessionCookieManager(String sessionSecretName) {
        this(sessionSecretName, null);
    }

    public static SessionCookieManager forTests(byte[] secretBytes) {
        return new SessionCookieManager("", secretBytes == null ? null : secretBytes.clone());
    }

    private SessionCookieManager(String sessionSecretName, byte[] explicitSecretBytes) {
        this.sessionSecretName = sessionSecretName == null ? "" : sessionSecretName.trim();
        this.explicitSecretBytes = explicitSecretBytes;
        this.fallbackRandomKey = new byte[32];
        RNG.nextBytes(this.fallbackRandomKey);
    }

    public String getKeySource() {
        resolveHmacKey();
        return cachedKeySource;
    }

    public String issueCookieValue(
        String uid,
        String email,
        boolean emailVerified,
        String displayName,
        String photoUrl,
        String providerId,
        Instant now
    ) {
        if (uid == null || uid.isBlank()) {
            throw new IllegalArgumentException("uid must not be blank");
        }
        long nowSec = now.getEpochSecond();
        long exp = nowSec + SLIDING_TTL_SECONDS;
        byte[] sidBytes = new byte[16];
        RNG.nextBytes(sidBytes);
        String sid = Base64.getUrlEncoder().withoutPadding().encodeToString(sidBytes);
        return signClaims(
            sid,
            uid.trim(),
            email,
            emailVerified,
            displayName,
            photoUrl,
            providerId,
            nowSec,
            nowSec,
            exp
        );
    }

    public boolean shouldRenew(SessionClaims claims, Instant now) {
        if (claims == null || now == null) {
            return false;
        }
        long nowSec = now.getEpochSecond();
        if (nowSec - claims.issuedAtEpochSeconds() < RENEW_AFTER_SECONDS) {
            return false;
        }
        long absoluteCap = claims.authTimeEpochSeconds() + MAX_LIFETIME_SECONDS;
        if (nowSec >= absoluteCap) {
            return false;
        }
        long candidateExp = Math.min(nowSec + SLIDING_TTL_SECONDS, absoluteCap);
        return candidateExp > claims.expiresAtEpochSeconds();
    }

    public record RenewedCookie(String cookieValue, long maxAgeSeconds) {}

    public Optional<RenewedCookie> renewCookieValue(SessionClaims existing, Instant now) {
        if (!shouldRenew(existing, now)) {
            return Optional.empty();
        }
        long nowSec = now.getEpochSecond();
        long absoluteCap = existing.authTimeEpochSeconds() + MAX_LIFETIME_SECONDS;
        long newExp = Math.min(nowSec + SLIDING_TTL_SECONDS, absoluteCap);
        long maxAge = newExp - nowSec;
        if (maxAge <= 0L) {
            return Optional.empty();
        }
        String signed = signClaims(
            existing.sessionId(),
            existing.uid(),
            existing.email(),
            existing.emailVerified(),
            existing.displayName(),
            existing.photoUrl(),
            existing.providerId(),
            existing.authTimeEpochSeconds(),
            nowSec,
            newExp
        );
        return Optional.of(new RenewedCookie(signed, maxAge));
    }

    private String signClaims(
        String sid,
        String uid,
        String email,
        boolean emailVerified,
        String displayName,
        String photoUrl,
        String providerId,
        long authTimeSec,
        long iatSec,
        long expSec
    ) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("v", 1);
        node.put("sid", truncate(sanitizeText(sid), 64));
        node.put("uid", truncate(uid, 128));
        node.put("email", truncate(sanitizeText(email), 254));
        node.put("ev", emailVerified);
        node.put("name", truncate(sanitizeText(displayName), 80));
        node.put("pic", sanitizeHttpsUrl(photoUrl, 512));
        node.put("idp", truncate(sanitizeText(providerId), 40));
        node.put("auth", authTimeSec);
        node.put("iat", iatSec);
        node.put("exp", expSec);

        byte[] payloadBytes = node.toString().getBytes(StandardCharsets.UTF_8);
        String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
        byte[] sig = computeHmac(payloadB64.getBytes(StandardCharsets.US_ASCII));
        String sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
        return payloadB64 + "." + sigB64;
    }

    public Optional<SessionClaims> verifyCookieValue(String rawCookie, Instant now) {
        if (rawCookie == null || rawCookie.isBlank() || rawCookie.length() > 4096) {
            return Optional.empty();
        }
        int dot = rawCookie.indexOf('.');
        if (dot <= 0 || dot != rawCookie.lastIndexOf('.') || dot >= rawCookie.length() - 1) {
            return Optional.empty();
        }
        String payloadB64 = rawCookie.substring(0, dot);
        String sigB64 = rawCookie.substring(dot + 1);

        byte[] providedSig;
        byte[] payloadBytes;
        try {
            providedSig = Base64.getUrlDecoder().decode(sigB64);
            payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }

        byte[] expectedSig = computeHmac(payloadB64.getBytes(StandardCharsets.US_ASCII));
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            return Optional.empty();
        }

        try {
            JsonNode node = MAPPER.readTree(payloadBytes);
            if (node.path("v").asInt(0) != 1) {
                return Optional.empty();
            }
            String uid = node.path("uid").asText("").trim();
            String sid = node.path("sid").asText("").trim();
            long iat = node.path("iat").asLong(0L);
            long auth = node.path("auth").asLong(iat);
            long exp = node.path("exp").asLong(0L);
            long nowSec = now.getEpochSecond();
            if (uid.isEmpty()
                || sid.isEmpty()
                || iat <= 0L
                || auth <= 0L
                || auth > iat + 300L
                || exp <= nowSec
                || iat > nowSec + 300L
                || nowSec >= auth + MAX_LIFETIME_SECONDS) {
                return Optional.empty();
            }
            return Optional.of(new SessionClaims(
                sid,
                uid,
                node.path("email").asText(""),
                node.path("ev").asBoolean(false),
                node.path("name").asText(""),
                sanitizeHttpsUrl(node.path("pic").asText(""), 512),
                node.path("idp").asText(""),
                auth,
                iat,
                exp
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static String buildSetCookieHeader(String cookieValue, boolean secureCookie) {
        return buildSetCookieHeader(cookieValue, secureCookie, SLIDING_TTL_SECONDS);
    }

    public static String buildSetCookieHeader(String cookieValue, boolean secureCookie, long maxAgeSeconds) {
        long boundedMaxAge = Math.max(1L, Math.min(maxAgeSeconds, SLIDING_TTL_SECONDS));
        String secureAttr = secureCookie ? "; Secure" : "";
        return SESSION_COOKIE_NAME + "=" + cookieValue
            + "; Path=/; Max-Age=" + boundedMaxAge
            + "; HttpOnly" + secureAttr + "; SameSite=Lax";
    }

    public static String buildClearCookieHeader(boolean secureCookie) {
        String secureAttr = secureCookie ? "; Secure" : "";
        return SESSION_COOKIE_NAME + "=; Path=/; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; HttpOnly"
            + secureAttr + "; SameSite=Lax";
    }

    private byte[] resolveHmacKey() {
        byte[] existing = cachedHmacKey;
        if (existing != null) {
            return existing;
        }
        keyLoadLock.lock();
        try {
            if (cachedHmacKey != null) {
                return cachedHmacKey;
            }
            byte[] ikm = null;
            String source = "ephemeral-fallback";
            if (explicitSecretBytes != null && explicitSecretBytes.length > 0) {
                ikm = explicitSecretBytes;
                source = "test-secret";
            } else if (!sessionSecretName.isBlank()) {
                byte[] fromSecret = loadFromSecretManager();
                if (fromSecret != null && fromSecret.length > 0) {
                    ikm = fromSecret;
                    source = "secret-manager";
                }
            }
            if (ikm == null || ikm.length == 0) {
                ikm = fallbackRandomKey;
                source = "ephemeral-fallback";
                if (!sessionSecretName.isBlank()) {
                    LOG.warn("Session secret unavailable; using ephemeral random HMAC key (sessions will not persist across restarts).");
                }
            }
            cachedHmacKey = hmacSha256(ikm, DOMAIN_SEPARATION_LABEL);
            cachedKeySource = source;
            return cachedHmacKey;
        } finally {
            keyLoadLock.unlock();
        }
    }

    private byte[] loadFromSecretManager() {
        try (SecretManagerServiceClient client = SecretManagerServiceClient.create()) {
            AccessSecretVersionResponse response = client.accessSecretVersion(sessionSecretName);
            String raw = response.getPayload().getData().toStringUtf8().trim();
            if (raw.isEmpty()) {
                LOG.warn("Session secret {} is empty.", sessionSecretName);
                return null;
            }
            return raw.getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("Session secret lookup failed: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    byte[] deriveSubkey(String domainLabel) {
        return hmacSha256(resolveHmacKey(), domainLabel.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] computeHmac(byte[] message) {
        return hmacSha256(resolveHmacKey(), message);
    }

    private static byte[] hmacSha256(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String sanitizeText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static String sanitizeHttpsUrl(String raw, int maxLen) {
        String clean = sanitizeText(raw);
        if (clean.isEmpty() || clean.length() > maxLen) {
            return "";
        }
        if (!clean.regionMatches(true, 0, "https://", 0, 8)) {
            return "";
        }
        return clean;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
