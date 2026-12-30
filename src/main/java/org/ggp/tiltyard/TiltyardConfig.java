package org.ggp.tiltyard;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runtime configuration for the modernized ggp-tiltyard Cloud Run service.
 */
public record TiltyardConfig(
    int port,
    String projectId,
    String gameRepoUrl,
    String matchesBaseUrl,
    String databaseBaseUrl,
    String avatarsBucket,
    String signingSecretName,
    boolean allowDatastoreKeyFallback,
    String oidcAudience,
    Set<String> oidcAllowedEmails,
    boolean firebaseAuthEnabled,
    int maxPlayersPerUser,
    Set<String> allowedOrigins,
    int readRateLimitPerMinute,
    int writeRateLimitPerMinute,
    int trustedProxyHops,
    String staticDir,
    Set<String> adminEmails,
    String firebaseApiKey,
    String firebaseAuthDomain,
    String firebaseAppId,
    String sessionSecretName,
    String bugScreenshotsBucket,
    String githubBugPatSecretName
) {
    public static final String EXPECTED_TILTYARD_HOST_ID = "90bd08a7df7b8113a45f1e537c1853c3974006b2";

    public TiltyardConfig(
        int port,
        String projectId,
        String gameRepoUrl,
        String matchesBaseUrl,
        String databaseBaseUrl,
        String avatarsBucket,
        String signingSecretName,
        boolean allowDatastoreKeyFallback,
        String oidcAudience,
        Set<String> oidcAllowedEmails,
        boolean firebaseAuthEnabled,
        int maxPlayersPerUser,
        Set<String> allowedOrigins,
        int readRateLimitPerMinute,
        int writeRateLimitPerMinute,
        int trustedProxyHops,
        String staticDir,
        Set<String> adminEmails,
        String firebaseApiKey,
        String firebaseAuthDomain,
        String firebaseAppId
    ) {
        this(
            port, projectId, gameRepoUrl, matchesBaseUrl, databaseBaseUrl, avatarsBucket,
            signingSecretName, allowDatastoreKeyFallback, oidcAudience, oidcAllowedEmails,
            firebaseAuthEnabled, maxPlayersPerUser, allowedOrigins, readRateLimitPerMinute,
            writeRateLimitPerMinute, trustedProxyHops, staticDir, adminEmails,
            firebaseApiKey, firebaseAuthDomain, firebaseAppId, "", "", ""
        );
    }

    public TiltyardConfig(
        int port,
        String projectId,
        String gameRepoUrl,
        String matchesBaseUrl,
        String databaseBaseUrl,
        String avatarsBucket,
        String signingSecretName,
        boolean allowDatastoreKeyFallback,
        String oidcAudience,
        Set<String> oidcAllowedEmails,
        boolean firebaseAuthEnabled,
        int maxPlayersPerUser,
        Set<String> allowedOrigins,
        int readRateLimitPerMinute,
        int writeRateLimitPerMinute,
        int trustedProxyHops,
        String staticDir,
        Set<String> adminEmails,
        String firebaseApiKey,
        String firebaseAuthDomain,
        String firebaseAppId,
        String sessionSecretName
    ) {
        this(
            port, projectId, gameRepoUrl, matchesBaseUrl, databaseBaseUrl, avatarsBucket,
            signingSecretName, allowDatastoreKeyFallback, oidcAudience, oidcAllowedEmails,
            firebaseAuthEnabled, maxPlayersPerUser, allowedOrigins, readRateLimitPerMinute,
            writeRateLimitPerMinute, trustedProxyHops, staticDir, adminEmails,
            firebaseApiKey, firebaseAuthDomain, firebaseAppId, sessionSecretName, "", ""
        );
    }

    public static TiltyardConfig fromEnv() {
        String projectId = envOrDefault("GOOGLE_CLOUD_PROJECT", "ggp-apollo-hrd");
        String defaultSecret = "projects/" + projectId + "/secrets/tiltyard-signing-key/versions/latest";
        String defaultSessionSecret = "projects/" + projectId + "/secrets/tiltyard-session-secret/versions/latest";
        String defaultBugScreenshotsBucket = projectId + "-bug-screenshots";
        String defaultGithubBugAppSecret = "projects/" + projectId + "/secrets/ggp-github-bug-app/versions/latest";
        String githubBugSecret = envOrDefault(
            "GGP_GITHUB_BUG_APP_SECRET",
            envOrDefault("GGP_GITHUB_BUG_PAT_SECRET", defaultGithubBugAppSecret)
        );
        Set<String> defaultOrigins = new LinkedHashSet<>(Arrays.asList(
            "https://tiltyard.ggp.org",
            "https://www.ggp.org",
            "https://ggp.org",
            "https://games.ggp.org"
        ));
        String extraOrigins = envOrDefault("GGP_ALLOWED_ORIGINS", "");
        if (!extraOrigins.isBlank()) {
            Arrays.stream(extraOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .forEach(defaultOrigins::add);
        }

        String rawOidcEmails = envOrDefault("GGP_OIDC_ALLOWED_EMAILS", "");
        Set<String> oidcEmails = rawOidcEmails.isBlank()
            ? Set.of()
            : Arrays.stream(rawOidcEmails.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());

        String rawAdminEmails = envOrDefault("GGP_ADMIN_EMAILS", "");
        Set<String> adminEmails = rawAdminEmails.isBlank()
            ? Set.of()
            : Arrays.stream(rawAdminEmails.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());

        return new TiltyardConfig(
            parseInt(System.getenv("PORT"), 8080, 1, 65535),
            projectId,
            ensureTrailingSlash(envOrDefault("GGP_REPO_URL", "https://games.ggp.org/base/")),
            ensureTrailingSlash(envOrDefault("GGP_MATCHES_URL", "https://matches.ggp.org/")),
            stripTrailingSlash(envOrDefault("GGP_DATABASE_URL", "https://database.ggp.org")),
            envOrDefault("GGP_AVATARS_BUCKET", projectId + "-avatars"),
            envOrDefault("GGP_SIGNING_SECRET", defaultSecret),
            Boolean.parseBoolean(envOrDefault("GGP_ALLOW_DATASTORE_KEY_FALLBACK", "false")),
            envOrDefault("GGP_OIDC_AUDIENCE", ""),
            oidcEmails,
            Boolean.parseBoolean(envOrDefault("GGP_FIREBASE_AUTH_ENABLED", "true")),
            parseInt(System.getenv("GGP_MAX_PLAYERS_PER_USER"), 10, 1, 100),
            Set.copyOf(defaultOrigins),
            parseInt(System.getenv("GGP_READ_RATE_LIMIT_PER_MIN"), 180, 1, 100_000),
            parseInt(System.getenv("GGP_WRITE_RATE_LIMIT_PER_MIN"), 60, 1, 100_000),
            parseInt(System.getenv("GGP_TRUSTED_PROXY_HOPS"), 1, 1, 10),
            envOrDefault("GGP_STATIC_DIR", "/app/static"),
            adminEmails,
            envOrDefault("GGP_FIREBASE_API_KEY", ""),
            envOrDefault("GGP_FIREBASE_AUTH_DOMAIN", ""),
            envOrDefault("GGP_FIREBASE_APP_ID", ""),
            envOrDefault("GGP_SESSION_SECRET", defaultSessionSecret),
            envOrDefault("GGP_BUG_SCREENSHOTS_BUCKET", defaultBugScreenshotsBucket),
            githubBugSecret
        );
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String ensureTrailingSlash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static int parseInt(String raw, int fallback, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
