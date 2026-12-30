package org.ggp.tiltyard;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.sse.SseBroadcaster;
import org.junit.jupiter.api.Test;

class BugReportServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] VALID_PNG = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-29T23:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    private static final class InMemoryAvatarStorage implements AvatarStorage {
        final Map<String, StoredAvatar> blobs = new ConcurrentHashMap<>();

        @Override
        public void put(String objectKey, String contentType, byte[] bytes) {
            blobs.put(objectKey, new StoredAvatar(contentType, bytes.clone()));
        }

        @Override
        public Optional<StoredAvatar> get(String objectKey) {
            return Optional.ofNullable(blobs.get(objectKey));
        }

        @Override
        public void delete(String objectKey) {
            blobs.remove(objectKey);
        }
    }

    private static final class StubStore implements TiltyardStore {
        final List<BugReportContact> contacts = new ArrayList<>();

        @Override public List<PlayerRecord> listPlayers() { return List.of(); }
        @Override public Optional<PlayerRecord> getPlayer(String name) { return Optional.empty(); }
        @Override public void savePlayer(PlayerRecord record) {}
        @Override public List<TournamentRecord> listTournaments() { return List.of(); }
        @Override public Optional<TournamentRecord> getTournament(String tournamentKey) { return Optional.empty(); }
        @Override public void saveTournament(TournamentRecord record) {}
        @Override public SchedulerState getSchedulerState() { return SchedulerState.pausedDefault(); }
        @Override public void saveSchedulerState(SchedulerState state) {}

        @Override
        public void saveBugReportContact(BugReportContact record) {
            contacts.add(record);
        }
    }

    private static final class RecordedIssue {
        final String repo;
        final String title;
        final String body;
        final List<String> labels;

        RecordedIssue(String repo, String title, String body, List<String> labels) {
            this.repo = repo;
            this.title = title;
            this.body = body;
            this.labels = labels;
        }
    }

    private static byte[] buildMultipart(String boundary, String payloadJson, List<byte[]> pngFiles) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String crlf = "\r\n";
        out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"payload\"" + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: application/json" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(payloadJson.getBytes(StandardCharsets.UTF_8));
        out.write(crlf.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < pngFiles.size(); i++) {
            out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"screenshots\"; filename=\"shot" + i + ".png\"" + crlf).getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Type: image/png" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
            out.write(pngFiles.get(i));
            out.write(crlf.getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "--" + crlf).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    @Test
    void serviceValidatesChallengesHoneypotRepoPatFallbackAndCleanup() {
        MutableClock clock = new MutableClock();
        InMemoryAvatarStorage storage = new InMemoryAvatarStorage();
        StubStore store = new StubStore();
        AtomicReference<Optional<String>> pat = new AtomicReference<>(Optional.empty());
        AtomicInteger failGithub = new AtomicInteger(0);
        AtomicReference<RecordedIssue> lastIssue = new AtomicReference<>();

        byte[] key = "test-challenge-key".getBytes(StandardCharsets.UTF_8);
        BugReportService service = new BugReportService(
            storage,
            store,
            () -> key,
            pat::get,
            (token, repo, title, body, labels) -> {
                if (failGithub.get() > 0) {
                    throw new IOException("simulated github outage");
                }
                lastIssue.set(new RecordedIssue(repo, title, body, labels));
                return new BugReportService.CreatedIssue(42, "https://github.com/" + repo + "/issues/42");
            },
            clock,
            Duration.ofSeconds(2),
            Duration.ofHours(2),
            "https://tiltyard.ggp.org"
        );

        // Missing PAT -> 503 github_not_configured with NO orphaned uploads
        String token1 = service.issueChallengeToken();
        clock.advance(Duration.ofSeconds(3));
        BugReportService.SubmissionOutcome unconfigured = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-website", "", "Board failed to render on reload.", "", "",
            "https://www.ggp.org/view/tiltyard/matches/", "Chrome 131 on macOS", "private@example.com",
            Map.of("section", "Matches / Match Detail"), token1, "",
            List.of(new BugReportService.UploadedScreenshot("shot.png", VALID_PNG))
        ));
        assertEquals(503, unconfigured.httpStatus());
        assertEquals("github_not_configured", unconfigured.errorCode());
        assertTrue(storage.blobs.isEmpty());

        // Honeypot rejected
        BugReportService.SubmissionOutcome honeypot = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-website", "", "Spam report", "", "", "", "", "", Map.of(),
            service.issueChallengeToken(), "https://spam.example", List.of()
        ));
        assertEquals(400, honeypot.httpStatus());

        // Too fast rejected
        String fastToken = service.issueChallengeToken();
        BugReportService.SubmissionOutcome tooFast = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-website", "", "Too fast submission", "", "", "", "", "", Map.of(),
            fastToken, "", List.of()
        ));
        assertEquals(400, tooFast.httpStatus());
        assertEquals("too_fast", tooFast.errorCode());

        // Expired token rejected
        String oldToken = service.issueChallengeToken();
        clock.advance(Duration.ofHours(3));
        BugReportService.SubmissionOutcome expired = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-website", "", "Expired token report", "", "", "", "", "", Map.of(),
            oldToken, "", List.of()
        ));
        assertEquals(400, expired.httpStatus());
        assertEquals("challenge_expired", expired.errorCode());

        // Disallowed repo rejected
        String badRepoToken = service.issueChallengeToken();
        clock.advance(Duration.ofSeconds(3));
        BugReportService.SubmissionOutcome badRepo = service.submit(new BugReportService.SubmissionRequest(
            "evil/other-repo", "", "Bad repo report", "", "", "", "", "", Map.of(),
            badRepoToken, "", List.of()
        ));
        assertEquals(400, badRepo.httpStatus());
        assertEquals("invalid_repo", badRepo.errorCode());

        // Invalid magic bytes rejected
        String badImgToken = service.issueChallengeToken();
        clock.advance(Duration.ofSeconds(3));
        BugReportService.SubmissionOutcome badImg = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-website", "", "Invalid image upload", "", "", "", "", "", Map.of(),
            badImgToken, "", List.of(new BugReportService.UploadedScreenshot("fake.png", "not-a-real-png-bytes".getBytes(StandardCharsets.UTF_8)))
        ));
        assertEquals(400, badImg.httpStatus());
        assertEquals("invalid_screenshot", badImg.errorCode());

        // Replay rejected (wait past PAT_MISSING_CACHE_TTL first, configure PAT)
        clock.advance(Duration.ofSeconds(35));
        pat.set(Optional.of("ghp_testtoken"));
        failGithub.set(1);
        String failToken = service.issueChallengeToken();
        clock.advance(Duration.ofSeconds(3));
        BugReportService.SubmissionOutcome ghFail = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-repository", "", "GitHub failure cleanup test", "", "", "", "", "", Map.of(),
            failToken, "", List.of(new BugReportService.UploadedScreenshot("shot.png", VALID_PNG))
        ));
        assertEquals(502, ghFail.httpStatus());
        assertEquals("github_error", ghFail.errorCode());
        assertTrue(storage.blobs.isEmpty(), "uploaded screenshots must be cleaned up if GitHub API fails");

        // Reusing failToken is rejected as replay
        BugReportService.SubmissionOutcome replay = service.submit(new BugReportService.SubmissionRequest(
            "ggp-org/ggp-repository", "", "Replay attempt", "", "", "", "", "", Map.of(),
            failToken, "", List.of()
        ));
        assertEquals(400, replay.httpStatus());
        assertEquals("invalid_challenge", replay.errorCode());
    }

    @Test
    void serverEndpointsHandleCorsMultipartScreenshotProxyPrivateEmailAndRateLimit() throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryAvatarStorage screenshotStorage = new InMemoryAvatarStorage();
        StubStore store = new StubStore();
        AtomicReference<RecordedIssue> lastIssue = new AtomicReference<>();

        byte[] key = "integration-challenge-key".getBytes(StandardCharsets.UTF_8);
        BugReportService service = new BugReportService(
            screenshotStorage,
            store,
            () -> key,
            () -> Optional.of("ghp_integration_pat"),
            (token, repo, title, body, labels) -> {
                lastIssue.set(new RecordedIssue(repo, title, body, labels));
                return new BugReportService.CreatedIssue(99, "https://github.com/" + repo + "/issues/99");
            },
            clock,
            Duration.ofSeconds(2),
            Duration.ofHours(2),
            "https://tiltyard.ggp.org"
        );

        TiltyardConfig config = new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), true, 10,
            Set.of("https://tiltyard.ggp.org", "https://www.ggp.org", "https://ggp.org", "https://games.ggp.org"),
            1000, 1000, 1, "/nonexistent-static",
            Set.of("admin@example.com"), "", "", "", "",
            "ggp-apollo-hrd-bug-screenshots", ""
        );
        SigningKeyProvider keyProvider = SigningKeyProvider.forTests(null);
        SsrfSafeHttpClient httpClient = new SsrfSafeHttpClient();
        SseBroadcaster sse = new SseBroadcaster();
        DirectMatchHost host = new DirectMatchHost(config, keyProvider, httpClient, sse);

        Javalin app = new TiltyardServer(
            config, store, keyProvider, null, screenshotStorage, service,
            httpClient, httpClient, sse, host, header -> Optional.empty(), null
        ).createApp().start(0);

        try {
            String baseUrl = "http://127.0.0.1:" + app.port();
            HttpClient client = HttpClient.newHttpClient();

            // Disallowed origin rejected
            HttpResponse<String> badOrigin = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-reports/challenge"))
                    .header("Origin", "https://evil.example")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, badOrigin.statusCode());

            // Allowed origin succeeds
            HttpResponse<String> chResp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-reports/challenge"))
                    .header("Origin", "https://www.ggp.org")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, chResp.statusCode());
            assertEquals("https://www.ggp.org", chResp.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            JsonNode chJson = MAPPER.readTree(chResp.body());
            assertTrue(chJson.path("configured").asBoolean());
            String token = chJson.path("token").asText();

            clock.advance(Duration.ofSeconds(3));

            String boundary = "----GgpBugTestBoundary";
            String payload = """
                {
                  "repo": "ggp-org/ggp-repository",
                  "title": "Hex board misaligned",
                  "whatHappened": "The hex board renders off center on narrow screens.",
                  "expectedBehavior": "Board stays centered.",
                  "steps": "1. Open Hex",
                  "pageUrl": "https://games.ggp.org/?repo=base&game=hex",
                  "environment": "Chrome 131 on macOS · 1440×900",
                  "contactEmail": "reporter@example.org",
                  "fields": { "game": "base / hex", "issue_type": "Board Visualization / Stylesheet" },
                  "challengeToken": "%s",
                  "website": ""
                }
                """.formatted(token);
            byte[] multipart = buildMultipart(boundary, payload, List.of(VALID_PNG));

            HttpResponse<String> submitResp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-reports"))
                    .header("Origin", "https://games.ggp.org")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipart))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(201, submitResp.statusCode());
            assertEquals("https://games.ggp.org", submitResp.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            JsonNode submitJson = MAPPER.readTree(submitResp.body());
            assertEquals(99, submitJson.path("issueNumber").asInt());
            assertEquals(1, submitJson.path("screenshotCount").asInt());

            // Verify GitHub issue body & privacy
            RecordedIssue created = lastIssue.get();
            assertEquals("ggp-org/ggp-repository", created.repo);
            assertEquals(List.of("bug", "via-web-form"), created.labels);
            assertFalse(created.body.contains("reporter@example.org"), "contact email must NEVER be posted publicly");
            assertTrue(created.body.contains("Reporter provided a private contact email"));
            assertTrue(created.body.contains("https://tiltyard.ggp.org/api/bug-reports/screenshots/"));
            assertEquals(1, store.contacts.size());
            assertEquals("reporter@example.org", store.contacts.get(0).contactEmail());
            assertEquals("ggp-repository#99", store.contacts.get(0).id());

            // Verify screenshot proxy headers & bytes
            String keyStored = screenshotStorage.blobs.keySet().iterator().next();
            String id = keyStored.substring("screenshots/".length());
            HttpResponse<byte[]> shotResp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-reports/screenshots/" + id))
                    .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(200, shotResp.statusCode());
            assertEquals("image/png", shotResp.headers().firstValue("Content-Type").orElse(""));
            assertEquals("nosniff", shotResp.headers().firstValue("X-Content-Type-Options").orElse(""));
            assertEquals("default-src 'none'; sandbox", shotResp.headers().firstValue("Content-Security-Policy").orElse(""));
            assertEquals("cross-origin", shotResp.headers().firstValue("Cross-Origin-Resource-Policy").orElse(""));
            assertArrayEquals(VALID_PNG, shotResp.body());

            // Rate limit triggers 429 after 5 POSTs in window (1 already sent above)
            for (int i = 0; i < 4; i++) {
                String t = service.issueChallengeToken();
                clock.advance(Duration.ofSeconds(3));
                HttpResponse<String> r = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-reports"))
                        .header("Origin", "https://www.ggp.org")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"repo\":\"ggp-org/ggp-website\",\"whatHappened\":\"Another report " + i + "\",\"challengeToken\":\"" + t + "\"}"))
                        .build(),
                    HttpResponse.BodyHandlers.ofString()
                );
                assertEquals(201, r.statusCode());
            }
            HttpResponse<String> limited = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-reports"))
                    .header("Origin", "https://www.ggp.org")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"repo\":\"ggp-org/ggp-website\",\"whatHappened\":\"Sixth report\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(429, limited.statusCode());
        } finally {
            app.stop();
        }
    }

    private static int[] readDerLength(byte[] der, int pos) {
        int b = der[pos] & 0xFF;
        if (b < 0x80) {
            return new int[] { b, pos + 1 };
        }
        int numBytes = b & 0x7F;
        int len = 0;
        for (int i = 0; i < numBytes; i++) {
            len = (len << 8) | (der[pos + 1 + i] & 0xFF);
        }
        return new int[] { len, pos + 1 + numBytes };
    }

    private static byte[] extractPkcs1FromPkcs8(byte[] pkcs8) {
        assertEquals(0x30, pkcs8[0] & 0xFF);
        int pos = readDerLength(pkcs8, 1)[1];
        // Skip INTEGER version (02 01 00)
        assertEquals(0x02, pkcs8[pos] & 0xFF);
        int[] verLen = readDerLength(pkcs8, pos + 1);
        pos = verLen[1] + verLen[0];
        // Skip AlgorithmIdentifier SEQUENCE
        assertEquals(0x30, pkcs8[pos] & 0xFF);
        int[] algLen = readDerLength(pkcs8, pos + 1);
        pos = algLen[1] + algLen[0];
        // Read OCTET STRING containing PKCS#1 RSAPrivateKey
        assertEquals(0x04, pkcs8[pos] & 0xFF);
        int[] octLen = readDerLength(pkcs8, pos + 1);
        byte[] pkcs1 = new byte[octLen[0]];
        System.arraycopy(pkcs8, octLen[1], pkcs1, 0, octLen[0]);
        return pkcs1;
    }

    private static JsonNode verifyAndDecodeJwt(String jwt, PublicKey publicKey, String expectedAppId) throws Exception {
        String[] parts = jwt.split("\\.");
        assertEquals(3, parts.length);
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(publicKey);
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])), "JWT RS256 signature must verify");
        JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertEquals("RS256", header.path("alg").asText());
        JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals(expectedAppId, payload.path("iss").asText());
        assertTrue(payload.path("exp").asLong() > payload.path("iat").asLong());
        return payload;
    }

    @Test
    void gitHubAppTokenProviderParsesPkcs1AndPkcs8AutoDiscoversCachesAndRefreshes() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        byte[] pkcs8Der = kp.getPrivate().getEncoded();
        byte[] pkcs1Der = extractPkcs1FromPkcs8(pkcs8Der);

        String dashes = "-----";
        String pkcs8Pem = dashes + "BEGIN PRIVATE KEY" + dashes + "\n"
            + Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(pkcs8Der)
            + "\n" + dashes + "END PRIVATE KEY" + dashes;
        // Intentionally single-line with escaped literal newlines to test robust PEM normalization
        String pkcs1PemMangled = dashes + "BEGIN RSA PRIVATE KEY" + dashes + "\\n"
            + Base64.getEncoder().encodeToString(pkcs1Der)
            + "\\n" + dashes + "END RSA PRIVATE KEY" + dashes;

        MutableClock clock = new MutableClock();
        PrivateKey parsedPkcs8 = GitHubAppTokenProvider.parseRsaPrivateKey(pkcs8Pem);
        PrivateKey parsedPkcs1 = GitHubAppTokenProvider.parseRsaPrivateKey(pkcs1PemMangled);
        verifyAndDecodeJwt(GitHubAppTokenProvider.createAppJwt("12345", parsedPkcs8, clock.instant()), kp.getPublic(), "12345");
        verifyAndDecodeJwt(GitHubAppTokenProvider.createAppJwt("12345", parsedPkcs1, clock.instant()), kp.getPublic(), "12345");

        AtomicInteger installLookups = new AtomicInteger(0);
        AtomicInteger tokenExchanges = new AtomicInteger(0);
        AtomicReference<String> lastTokenBody = new AtomicReference<>("");

        HttpServer mockGitHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockGitHub.createContext("/orgs/ggp-org/installation", exchange -> {
            installLookups.incrementAndGet();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            try {
                assertTrue(auth != null && auth.startsWith("Bearer "));
                verifyAndDecodeJwt(auth.substring("Bearer ".length()), kp.getPublic(), "98765");
                byte[] resp = "{\"id\":777888}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, 0);
            } finally {
                exchange.close();
            }
        });
        mockGitHub.createContext("/app/installations/777888/access_tokens", exchange -> {
            int n = tokenExchanges.incrementAndGet();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            try {
                assertTrue(auth != null && auth.startsWith("Bearer "));
                verifyAndDecodeJwt(auth.substring("Bearer ".length()), kp.getPublic(), "98765");
                lastTokenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String expiresAt = clock.instant().plus(Duration.ofHours(1)).toString();
                byte[] resp = ("{\"token\":\"ghs_minted_" + n + "\",\"expires_at\":\"" + expiresAt + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(201, resp.length);
                exchange.getResponseBody().write(resp);
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, 0);
            } finally {
                exchange.close();
            }
        });
        mockGitHub.start();

        try {
            String mockUrl = "http://127.0.0.1:" + mockGitHub.getAddress().getPort();
            String secretJson = MAPPER.createObjectNode()
                .put("appId", "98765")
                .put("org", "ggp-org")
                .put("privateKeyPem", pkcs1PemMangled)
                .toString();

            GitHubAppTokenProvider provider = new GitHubAppTokenProvider(
                () -> Optional.of(secretJson),
                mockUrl,
                clock
            );

            // isConfigured() must NOT call GitHub API
            assertTrue(provider.isConfigured());
            assertEquals(0, installLookups.get());
            assertEquals(0, tokenExchanges.get());

            // First token call discovers installation 777888 and mints ghs_minted_1
            assertEquals(Optional.of("ghs_minted_1"), provider.resolveBearerToken());
            assertEquals(1, installLookups.get());
            assertEquals(1, tokenExchanges.get());
            JsonNode reqJson = MAPPER.readTree(lastTokenBody.get());
            assertEquals("write", reqJson.path("permissions").path("issues").asText());
            assertEquals(3, reqJson.path("repositories").size());

            // Repeated call within cache window reuses ghs_minted_1 without hitting GitHub
            clock.advance(Duration.ofMinutes(30));
            assertEquals(Optional.of("ghs_minted_1"), provider.resolveBearerToken());
            assertEquals(1, installLookups.get());
            assertEquals(1, tokenExchanges.get());

            // Advancing past expires_at - 5m refreshes token automatically without rediscovering installation
            clock.advance(Duration.ofMinutes(26));
            assertEquals(Optional.of("ghs_minted_2"), provider.resolveBearerToken());
            assertEquals(1, installLookups.get());
            assertEquals(2, tokenExchanges.get());
        } finally {
            mockGitHub.stop(0);
        }
    }
}
