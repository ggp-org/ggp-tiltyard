package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Lightweight REST client for Secret Manager v1 using Application Default Credentials
 * and the JDK HTTP client, avoiding gRPC channel startup overhead and SDK JAR bloat.
 */
public final class SecretManagerRestClient {
    private static final String DEFAULT_BASE_URL = "https://secretmanager.googleapis.com/v1";
    private static final String CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SECRET_VERSION_PATTERN = Pattern.compile(
        "^projects/[A-Za-z0-9._-]+/secrets/[A-Za-z0-9._-]+/versions/(latest|[0-9]+)$"
    );
    private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    private final String baseUrl;
    private final HttpClient httpClient;
    private final Supplier<String> accessTokenSupplier;

    private static volatile SecretManagerRestClient defaultInstance;

    public SecretManagerRestClient() {
        this(DEFAULT_BASE_URL, defaultHttpClient(), SecretManagerRestClient::fetchAdcAccessToken);
    }

    SecretManagerRestClient(String baseUrl, HttpClient httpClient, Supplier<String> accessTokenSupplier) {
        this.baseUrl = stripTrailingSlash(baseUrl);
        this.httpClient = httpClient;
        this.accessTokenSupplier = accessTokenSupplier;
    }

    public static SecretManagerRestClient getDefault() {
        SecretManagerRestClient existing = defaultInstance;
        if (existing != null) {
            return existing;
        }
        synchronized (SecretManagerRestClient.class) {
            if (defaultInstance == null) {
                defaultInstance = new SecretManagerRestClient();
            }
            return defaultInstance;
        }
    }

    public Optional<String> accessSecretVersion(String secretVersionName) throws IOException, InterruptedException {
        if (secretVersionName == null || secretVersionName.isBlank()) {
            return Optional.empty();
        }
        String trimmed = secretVersionName.trim();
        if (!SECRET_VERSION_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid Secret Manager version resource name");
        }
        String token = accessTokenSupplier.get();
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/" + trimmed + ":access"))
            .timeout(REQUEST_TIMEOUT)
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/json")
            .GET()
            .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw new IOException("Secret Manager access failed with HTTP " + response.statusCode());
        }
        JsonNode root = MAPPER.readTree(response.body());
        String encoded = root.path("payload").path("data").asText("");
        if (encoded.isEmpty()) {
            return Optional.empty();
        }
        byte[] decoded = Base64.getDecoder().decode(encoded);
        return Optional.of(new String(decoded, StandardCharsets.UTF_8));
    }

    public String addSecretVersion(String projectId, String secretId, String payloadUtf8)
        throws IOException, InterruptedException {
        if (projectId == null || !ID_PATTERN.matcher(projectId.trim()).matches()) {
            throw new IllegalArgumentException("Invalid projectId");
        }
        if (secretId == null || !ID_PATTERN.matcher(secretId.trim()).matches()) {
            throw new IllegalArgumentException("Invalid secretId");
        }
        String encoded = Base64.getEncoder().encodeToString(payloadUtf8.getBytes(StandardCharsets.UTF_8));
        ObjectNode body = MAPPER.createObjectNode();
        body.putObject("payload").put("data", encoded);

        String url = baseUrl + "/projects/" + projectId.trim() + "/secrets/" + secretId.trim() + ":addVersion";
        String token = accessTokenSupplier.get();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(REQUEST_TIMEOUT)
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8))
            .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Secret Manager addVersion failed with HTTP " + response.statusCode());
        }
        JsonNode root = MAPPER.readTree(response.body());
        return root.path("name").asText("");
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    private static String fetchAdcAccessToken() {
        try {
            GoogleCredentials credentials = GoogleCredentials.getApplicationDefault()
                .createScoped(List.of(CLOUD_PLATFORM_SCOPE));
            credentials.refreshIfExpired();
            AccessToken token = credentials.getAccessToken();
            if (token == null || token.getTokenValue() == null || token.getTokenValue().isBlank()) {
                throw new IllegalStateException("ADC returned empty access token");
            }
            return token.getTokenValue();
        } catch (IOException e) {
            throw new IllegalStateException("Failed obtaining ADC access token", e);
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
