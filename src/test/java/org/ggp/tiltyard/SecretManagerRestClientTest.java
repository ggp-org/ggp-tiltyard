package org.ggp.tiltyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SecretManagerRestClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void accessesAndAddsSecretVersionsOverRest() throws Exception {
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastPath = new AtomicReference<>();
        AtomicReference<String> lastBody = new AtomicReference<>();
        String secretValue = "{\"hello\":\"world\"}";
        String encodedValue = Base64.getEncoder().encodeToString(secretValue.getBytes(StandardCharsets.UTF_8));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastPath.set(exchange.getRequestURI().getPath());
            String path = exchange.getRequestURI().getPath();
            byte[] resp;
            int status;
            if (path.endsWith(":access")) {
                status = 200;
                resp = ("{\"payload\":{\"data\":\"" + encodedValue + "\"}}").getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/missing/versions/latest:access")) {
                status = 404;
                resp = "{}".getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith(":addVersion")) {
                lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                status = 200;
                resp = "{\"name\":\"projects/demo/secrets/s/versions/2\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 404;
                resp = "{}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            SecretManagerRestClient client = new SecretManagerRestClient(baseUrl, HttpClient.newHttpClient(), () -> "tok-123");

            Optional<String> loaded = client.accessSecretVersion("projects/demo/secrets/s/versions/latest");
            assertEquals(Optional.of(secretValue), loaded);
            assertEquals("Bearer tok-123", lastAuth.get());
            assertEquals("/v1/projects/demo/secrets/s/versions/latest:access", lastPath.get());

            String versionName = client.addSecretVersion("demo", "s", "payload-value");
            assertEquals("projects/demo/secrets/s/versions/2", versionName);
            JsonNode sent = MAPPER.readTree(lastBody.get());
            String decodedSent = new String(
                Base64.getDecoder().decode(sent.path("payload").path("data").asText()),
                StandardCharsets.UTF_8
            );
            assertEquals("payload-value", decodedSent);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsEmptyOn404AndRejectsInvalidResourceNames() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] resp = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            SecretManagerRestClient client = new SecretManagerRestClient(baseUrl, HttpClient.newHttpClient(), () -> "tok");
            assertTrue(client.accessSecretVersion("projects/demo/secrets/missing/versions/latest").isEmpty());
            assertThrows(IllegalArgumentException.class, () -> client.accessSecretVersion("../bad/name"));
            assertThrows(IllegalArgumentException.class, () -> client.addSecretVersion("bad/proj", "s", "v"));
        } finally {
            server.stop(0);
        }
    }
}
