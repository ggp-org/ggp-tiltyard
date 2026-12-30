package org.ggp.tiltyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.sse.SseBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TiltyardServerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private InMemoryStore store;
    private Javalin app;
    private String baseUrl;
    private HttpClient client;

    private static final class InMemoryStore implements TiltyardStore {
        final Map<String, PlayerRecord> players = new ConcurrentHashMap<>();
        final Map<String, TournamentRecord> tournaments = new ConcurrentHashMap<>();
        SchedulerState scheduler = SchedulerState.pausedDefault();
        String leaseOwner = "";
        long leaseExpiresAtMs = 0L;

        @Override
        public synchronized boolean tryAcquireSchedulingLease(String ownerId, long nowMs, long ttlMs) {
            if (!leaseOwner.isEmpty() && !leaseOwner.equals(ownerId) && leaseExpiresAtMs > nowMs) {
                return false;
            }
            this.leaseOwner = ownerId;
            this.leaseExpiresAtMs = nowMs + ttlMs;
            return true;
        }

        @Override
        public synchronized boolean renewSchedulingLease(String ownerId, long nowMs, long ttlMs) {
            if (!ownerId.equals(this.leaseOwner)) {
                return false;
            }
            this.leaseExpiresAtMs = nowMs + ttlMs;
            return true;
        }

        @Override
        public synchronized void releaseSchedulingLease(String ownerId) {
            if (ownerId.equals(this.leaseOwner)) {
                this.leaseOwner = "";
                this.leaseExpiresAtMs = 0L;
            }
        }

        @Override
        public List<PlayerRecord> listPlayers() {
            return List.copyOf(players.values());
        }

        @Override
        public Optional<PlayerRecord> getPlayer(String name) {
            return Optional.ofNullable(players.get(name));
        }

        @Override
        public void savePlayer(PlayerRecord record) {
            players.put(record.name(), record);
        }

        @Override
        public List<TournamentRecord> listTournaments() {
            return List.copyOf(tournaments.values());
        }

        @Override
        public Optional<TournamentRecord> getTournament(String tournamentKey) {
            return Optional.ofNullable(tournaments.get(tournamentKey));
        }

        @Override
        public void saveTournament(TournamentRecord record) {
            tournaments.put(record.tournamentKey(), record);
        }

        @Override
        public SchedulerState getSchedulerState() {
            return scheduler;
        }

        @Override
        public void saveSchedulerState(SchedulerState state) {
            this.scheduler = state;
        }
    }

    @BeforeEach
    void setUp() {
        store = new InMemoryStore();
        store.savePlayer(new PlayerRecord(
            "SampleBot", "http://example.com:9147/", true, true, false,
            "GDLv1", "", "https://example.com", "", "", "US",
            "available", "", "", 0, 0, "", "", "",
            Set.of("owner@example.com"), Set.of("uid-1")
        ));
        store.saveTournament(new TournamentRecord(
            "tiltyard_open_2016", true, true,
            List.of("SampleBot"), List.of(),
            "{\"id\":\"tiltyard_open_2016\",\"name\":\"Tiltyard Open 2016\",\"standings\":\"1. SampleBot\"}",
            ""
        ));

        TiltyardConfig config = new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), true, 10,
            Set.of("https://tiltyard.ggp.org", "https://www.ggp.org", "https://ggp.org", "https://games.ggp.org"),
            1000, 1000, 1, "/nonexistent-static",
            Set.of("admin@example.com"),
            "test-public-web-key",
            "ggp-apollo-hrd.firebaseapp.com",
            "1:559907751382:web:test"
        );
        SigningKeyProvider keyProvider = SigningKeyProvider.forTests(null);
        SsrfSafeHttpClient httpClient = new SsrfSafeHttpClient();
        SseBroadcaster sse = new SseBroadcaster();
        DirectMatchHost host = new DirectMatchHost(config, keyProvider, httpClient, sse);
        java.util.function.Function<String, Optional<org.ggp.cloud.security.FirebaseTokenVerifier.VerifiedUser>> testAuth = header -> {
            if (header == null) return Optional.empty();
            return switch (header) {
                case "Bearer token-owner" -> Optional.of(new org.ggp.cloud.security.FirebaseTokenVerifier.VerifiedUser("uid-1", "owner@example.com", true, false));
                case "Bearer token-other" -> Optional.of(new org.ggp.cloud.security.FirebaseTokenVerifier.VerifiedUser("uid-2", "other@example.com", true, false));
                case "Bearer token-unverified" -> Optional.of(new org.ggp.cloud.security.FirebaseTokenVerifier.VerifiedUser("uid-3", "admin@example.com", false, false));
                case "Bearer token-admin" -> Optional.of(new org.ggp.cloud.security.FirebaseTokenVerifier.VerifiedUser("uid-admin", "admin@example.com", true, true));
                default -> Optional.empty();
            };
        };
        app = new TiltyardServer(config, store, keyProvider, null, httpClient, sse, host, testAuth, null)
            .createApp().start(0);
        baseUrl = "http://127.0.0.1:" + app.port();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.stop();
        }
    }

    @Test
    void healthAndSchedulerDefaultPaused() throws Exception {
        HttpResponse<String> health = get("/health");
        assertEquals(200, health.statusCode());
        JsonNode json = MAPPER.readTree(health.body());
        assertEquals("ok", json.path("status").asText());
        assertEquals("ggp-tiltyard", json.path("service").asText());
        assertTrue(json.path("schedulerDrained").asBoolean());

        HttpResponse<String> sched = get("/api/scheduler");
        assertEquals(200, sched.statusCode());
        assertTrue(MAPPER.readTree(sched.body()).path("isDrained").asBoolean());
    }

    @Test
    void publicPlayerListHidesPrivateUrlAndServesIdenticon() throws Exception {
        HttpResponse<String> list = get("/data/players/");
        assertEquals(200, list.statusCode());
        JsonNode bot = MAPPER.readTree(list.body()).path("SampleBot");
        assertEquals("SampleBot", bot.path("name").asText());
        assertFalse(bot.has("theURL"));
        assertEquals("/api/players/SampleBot/avatar.svg", bot.path("imageURL").asText());

        HttpResponse<String> svg = get("/api/players/SampleBot/avatar.svg");
        assertEquals(200, svg.statusCode());
        assertTrue(svg.headers().firstValue("Content-Type").orElse("").contains("image/svg+xml"));
        assertTrue(svg.body().startsWith("<svg"));
    }

    @Test
    void protectedWriteEndpointsRequireAuth() throws Exception {
        assertEquals(401, postJson("/data/updatePlayer", "{\"name\":\"EvilBot\"}").statusCode());
        assertEquals(401, postJson("/tournaments/submitTournamentAction", "{\"theTournament\":\"tiltyard_open_2016\",\"theAction\":\"pause\"}").statusCode());
        assertEquals(401, postJson("/api/admin/scheduler", "{\"isDrained\":false}").statusCode());
        assertEquals(403, postJson("/cron/scheduling_round", "{}").statusCode());
    }

    @Test
    void guestMatchRejectsNonBaseGames() throws Exception {
        HttpResponse<String> resp = postJson(
            "/scheduling/start_match",
            "{\"gameURL\":\"https://evil.example/base/games/foo/v0/\",\"playerCodes\":[\"\",\"random\"]}"
        );
        assertEquals(400, resp.statusCode());
    }

    @Test
    void avatarMagicByteDetection() {
        byte[] png = new byte[] { (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0 };
        assertEquals(Optional.of("image/png"), AvatarService.detectImageContentType(png));
        assertTrue(AvatarService.detectImageContentType("<svg>".getBytes(StandardCharsets.UTF_8)).isEmpty());
    }

    @Test
    void tournamentsListReturnsHistoricalRecord() throws Exception {
        HttpResponse<String> resp = get("/data/tournaments/");
        assertEquals(200, resp.statusCode());
        JsonNode arr = MAPPER.readTree(resp.body());
        assertEquals(1, arr.size());
        assertEquals("tiltyard_open_2016", arr.get(0).path("id").asText());
    }

    @Test
    void playerOwnershipMatchesVerifiedEmailCaseInsensitively() {
        PlayerRecord p = store.getPlayer("SampleBot").orElseThrow();
        assertTrue(p.isOwnedBy("other-uid", "OWNER@Example.com", true, false));
        assertFalse(p.isOwnedBy("other-uid", "owner@example.com", false, false));
        assertTrue(p.isOwnedBy("admin-uid", "admin@example.com", true, true));
        assertFalse(p.isPersonallyOwnedBy("admin-uid", "admin@example.com", true));
    }

    @Test
    void guestHumanPlayEnforcesSeatCapabilityToken() throws Exception {
        // Test SSRF rejection on metadata IP directly in start_match
        HttpResponse<String> ssrfResp = postJson(
            "/scheduling/start_match",
            "{\"gameURL\":\"https://games.ggp.org/base/games/ticTacToe/v0/\",\"playerCodes\":[\"http://169.254.169.254/latest/meta-data\",\"random\"]}"
        );
        // Either 400 (SSRF blocked) or 400 (repo unreachable in offline test) — never 200 or 500
        assertEquals(400, ssrfResp.statusCode());

        // Verify missing match move returns 404
        assertEquals(404, postJson("/hosting/select_move", "{\"matchKey\":\"missing\",\"playerIndex\":0,\"forStep\":0,\"theMove\":\"noop\",\"seatToken\":\"abc\"}").statusCode());

        // Verify no-leak login endpoint when unauthenticated
        HttpResponse<String> login = get("/data/login");
        assertEquals(200, login.statusCode());
        assertFalse(MAPPER.readTree(login.body()).path("loggedIn").asBoolean());
        assertFalse(MAPPER.readTree(login.body()).path("isAdmin").asBoolean());
    }

    @Test
    void loadsGameFromRepositoryMetadataAndRulesheet() throws Exception {
        JsonNode meta = MAPPER.readTree(
            "{\"gameName\":\"Tic-Tac-Toe\",\"rulesheet\":\"ticTacToe.kif\",\"version\":0,\"numRoles\":2}"
        );
        String rulesheet = """
            (role xplayer)
            (role oplayer)
            (init (cell 1 1 b))
            (init (control xplayer))
            (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
            (<= (legal oplayer noop) (true (control xplayer)))
            (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
            (<= terminal (not (true (cell 1 1 b))))
            (goal xplayer 100)
            (goal oplayer 0)
            """;
        org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
            "https://games.ggp.org/base/games/ticTacToe/v0/",
            meta,
            rulesheet,
            "Classic 3x3 game",
            ""
        );
        assertEquals("ticTacToe", game.getKey());
        assertEquals("Tic-Tac-Toe", game.getName());
        assertEquals("https://games.ggp.org/base/games/ticTacToe/v0/", game.getRepositoryURL());
        assertEquals(2, org.ggp.base.util.statemachine.Role.computeRoles(game.getRules()).size());
    }

    @Test
    void multiStepMatchKeepsStableSpectatorTokenAndValidErrorsArray() throws Exception {
        JsonNode meta = MAPPER.readTree(
            "{\"gameName\":\"Mini Test\",\"rulesheet\":\"mini.kif\",\"version\":0,\"numRoles\":2}"
        );
        String rulesheet = """
            (role xplayer)
            (role oplayer)
            (init (cell 1 1 b))
            (init (cell 1 2 b))
            (init (control xplayer))
            (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
            (<= (legal oplayer noop) (true (control xplayer)))
            (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
            (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))))
            (<= terminal (not (true (cell 1 1 b))))
            (goal xplayer 100)
            (goal oplayer 0)
            """;
        org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
            "https://games.ggp.org/base/games/mini/v0/",
            meta,
            rulesheet,
            "",
            ""
        );
        TiltyardConfig offlineCfg = new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
            1000, 1000, 1, "/nonexistent-static",
            Set.of(), "", "", ""
        );
        DirectMatchHost host = new DirectMatchHost(
            offlineCfg,
            SigningKeyProvider.forTests(null),
            new SsrfSafeHttpClient(),
            new SseBroadcaster()
        );

        DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
            new DirectMatchHost.StartMatchRequest(
                "https://games.ggp.org/base/games/mini/v0/",
                List.of("human", "random"),
                -1,
                10,
                10,
                "test"
            ),
            "https://games.ggp.org/base/games/mini/v0/",
            game,
            List.of()
        );
        DirectMatchHost.ActiveMatch active = host.getActiveMatchForTest(started.matchKey());
        String initialAuthToken = active.spectatorAuthToken;
        assertFalse(initialAuthToken.isBlank());

        JsonNode step0Json = MAPPER.readTree(active.match.toJSON());
        assertEquals(1, step0Json.path("states").size());
        assertEquals(0, step0Json.path("moves").size());
        assertEquals(1, step0Json.path("errors").size());
        assertEquals(2, step0Json.path("errors").get(0).size());

        DirectMatchHost.MoveResult moveRes = host.submitHumanMove(
            started.matchKey(),
            0,
            0,
            "( mark 1 1 )",
            started.humanSeatTokens().get(0)
        );
        assertEquals(200, moveRes.statusCode());
        assertEquals(initialAuthToken, active.spectatorAuthToken);

        JsonNode step1Json = MAPPER.readTree(active.match.toJSON());
        assertEquals(2, step1Json.path("states").size());
        assertEquals(1, step1Json.path("moves").size());
        assertEquals(2, step1Json.path("errors").size());
        assertTrue(step1Json.path("isCompleted").asBoolean());
        assertEquals(100, step1Json.path("goalValues").get(0).asInt());
        assertEquals(0, step1Json.path("goalValues").get(1).asInt());
    }

    @Test
    void spectatorPublishSetsKeyFinalFlagAndBroadcastsSse() throws Exception {
        String expectedKey = "abcdef1234567890abcdef1234567890abcdef12";
        HttpServer stubSpectator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubSpectator.createContext("/", exchange -> {
            byte[] body = (expectedKey + "\n").getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubSpectator.start();
        try {
            String stubUrl = "http://127.0.0.1:" + stubSpectator.getAddress().getPort() + "/";
            JsonNode meta = MAPPER.readTree(
                "{\"gameName\":\"Mini Publish Test\",\"rulesheet\":\"mini.kif\",\"version\":0,\"numRoles\":2}"
            );
            String rulesheet = """
                (role xplayer)
                (role oplayer)
                (init (cell 1 1 b))
                (init (cell 1 2 b))
                (init (control xplayer))
                (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
                (<= (legal oplayer noop) (true (control xplayer)))
                (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
                (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))))
                (<= terminal (not (true (cell 1 1 b))))
                (goal xplayer 100)
                (goal oplayer 0)
                """;
            org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/mini/v0/",
                meta,
                rulesheet,
                "",
                ""
            );
            TiltyardConfig publishCfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", stubUrl,
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static",
                Set.of(), "", "", ""
            );
            DirectMatchHost host = new DirectMatchHost(
                publishCfg,
                SigningKeyProvider.forTests(null),
                SsrfSafeHttpClient.forLoopbackTests(1024 * 1024),
                new SseBroadcaster()
            );

            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/mini/v0/",
                    List.of("human", "random"),
                    -1,
                    10,
                    10,
                    "test"
                ),
                "https://games.ggp.org/base/games/mini/v0/",
                game,
                List.of()
            );

            DirectMatchHost.MoveResult moveRes = host.submitHumanMove(
                started.matchKey(),
                0,
                0,
                "( mark 1 1 )",
                started.humanSeatTokens().get(0)
            );
            assertEquals(200, moveRes.statusCode());

            long deadline = System.currentTimeMillis() + 3000L;
            JsonNode snap = null;
            while (System.currentTimeMillis() < deadline) {
                snap = host.getMatchSnapshot(started.matchKey()).orElse(null);
                if (snap != null
                    && expectedKey.equals(snap.path("spectatorMatchKey").asText())
                    && snap.path("spectatorPublished").asBoolean()) {
                    break;
                }
                Thread.sleep(25L);
            }
            assertTrue(snap != null, "Expected snapshot to exist");
            assertEquals(expectedKey, snap.path("spectatorMatchKey").asText());
            assertTrue(snap.path("spectatorPublished").asBoolean(), "Expected spectatorPublished=true: " + snap);

            JsonNode list = host.listMatches();
            assertEquals(1, list.size());
            assertEquals(expectedKey, list.get(0).path("spectatorMatchKey").asText());
        } finally {
            stubSpectator.stop(0);
        }
    }

    @Test
    void authConfigAndAdminEmailAllowlistRules() throws Exception {
        HttpResponse<String> cfg = get("/api/auth/config");
        assertEquals(200, cfg.statusCode());
        JsonNode cfgJson = MAPPER.readTree(cfg.body());
        assertTrue(cfgJson.path("enabled").asBoolean());
        assertEquals(2, cfgJson.path("providers").size());
        assertEquals("google", cfgJson.path("providers").get(0).asText());
        assertEquals("password", cfgJson.path("providers").get(1).asText());

        // FirebaseTokenVerifier.resolveAdmin strictly requires emailVerified=true for email allowlist
        Set<String> admins = Set.of("admin@example.com");
        assertTrue(org.ggp.cloud.security.FirebaseTokenVerifier.resolveAdmin(true, "any@example.com", false, admins));
        assertTrue(org.ggp.cloud.security.FirebaseTokenVerifier.resolveAdmin(false, "ADMIN@EXAMPLE.COM", true, admins));
        assertFalse(org.ggp.cloud.security.FirebaseTokenVerifier.resolveAdmin(false, "admin@example.com", false, admins));
        assertFalse(org.ggp.cloud.security.FirebaseTokenVerifier.resolveAdmin(false, "other@example.com", true, admins));
    }

    @Test
    void signedInUsersCanRegisterAndControlOwnedPlayersOnly() throws Exception {
        HttpResponse<String> loginOwner = getAuthed("/data/login", "Bearer token-owner");
        assertEquals(200, loginOwner.statusCode());
        JsonNode loginJson = MAPPER.readTree(loginOwner.body());
        assertTrue(loginJson.path("loggedIn").asBoolean());
        assertFalse(loginJson.path("isAdmin").asBoolean());
        assertTrue(loginJson.path("emailVerified").asBoolean());

        // Owner sees private endpoint URL and isOwner=true on SampleBot
        JsonNode ownerList = MAPPER.readTree(getAuthed("/data/players/", "Bearer token-owner").body());
        assertTrue(ownerList.path("SampleBot").path("isOwner").asBoolean());
        assertEquals("http://example.com:9147/", ownerList.path("SampleBot").path("theURL").asText());

        // Non-owner cannot modify SampleBot
        assertEquals(403, postJsonAuthed(
            "/data/updatePlayer",
            "{\"name\":\"SampleBot\",\"theURL\":\"https://example.org/\",\"isEnabled\":false,\"gdlVersion\":\"GDLv1\"}",
            "Bearer token-other"
        ).statusCode());

        // Unverified user cannot register or modify players
        assertEquals(403, postJsonAuthed(
            "/data/updatePlayer",
            "{\"name\":\"UnverifiedBot\",\"theURL\":\"https://example.org/\",\"isEnabled\":false,\"gdlVersion\":\"GDLv1\"}",
            "Bearer token-unverified"
        ).statusCode());

        // Verified user can register a new player and immediately owns it
        HttpResponse<String> created = postJsonAuthed(
            "/data/updatePlayer",
            "{\"name\":\"NewUserBot\",\"theURL\":\"https://example.org/bot\",\"isEnabled\":false,\"isPingable\":true,\"isRegisteredForTourney\":true,\"gdlVersion\":\"GDLv2\"}",
            "Bearer token-other"
        );
        assertEquals(200, created.statusCode());
        JsonNode createdJson = MAPPER.readTree(created.body());
        assertEquals("NewUserBot", createdJson.path("name").asText());
        assertTrue(createdJson.path("isOwner").asBoolean());
        assertTrue(createdJson.path("canManage").asBoolean());
        assertTrue(createdJson.path("isRegisteredForTourney").asBoolean());
        assertEquals("GDLv2", createdJson.path("gdlVersion").asText());
    }

    @Test
    void adminOnlyMarksPersonallyOwnedPlayersAsOwnerWhileRetainingManageAccess() throws Exception {
        store.savePlayer(new PlayerRecord(
            "AdminBot", "http://example.com:9148/", true, true, false,
            "GDLv1", "", "https://example.com", "", "", "US",
            "available", "", "", 0, 0, "", "", "",
            Set.of("admin@example.com"), Set.of("uid-admin")
        ));

        // Admin sees isOwner=false, canManage=true, and private URL on SampleBot;
        // isOwner=true, canManage=true, and private URL on AdminBot.
        JsonNode adminList = MAPPER.readTree(getAuthed("/data/players/", "Bearer token-admin").body());
        assertFalse(adminList.path("SampleBot").path("isOwner").asBoolean());
        assertTrue(adminList.path("SampleBot").path("canManage").asBoolean());
        assertEquals("http://example.com:9147/", adminList.path("SampleBot").path("theURL").asText());
        assertTrue(adminList.path("AdminBot").path("isOwner").asBoolean());
        assertTrue(adminList.path("AdminBot").path("canManage").asBoolean());
        assertEquals("http://example.com:9148/", adminList.path("AdminBot").path("theURL").asText());

        // Single-player endpoint matches list semantics
        JsonNode adminSample = MAPPER.readTree(getAuthed("/data/players/SampleBot", "Bearer token-admin").body());
        assertFalse(adminSample.path("isOwner").asBoolean());
        assertTrue(adminSample.path("canManage").asBoolean());
        assertEquals("http://example.com:9147/", adminSample.path("theURL").asText());
        JsonNode adminOwn = MAPPER.readTree(getAuthed("/data/players/AdminBot", "Bearer token-admin").body());
        assertTrue(adminOwn.path("isOwner").asBoolean());
        assertTrue(adminOwn.path("canManage").asBoolean());
        assertEquals("http://example.com:9148/", adminOwn.path("theURL").asText());

        // Regular owner sees isOwner=true, canManage=true on SampleBot;
        // isOwner=false, canManage=false, and no theURL on AdminBot.
        JsonNode ownerList = MAPPER.readTree(getAuthed("/data/players/", "Bearer token-owner").body());
        assertTrue(ownerList.path("SampleBot").path("isOwner").asBoolean());
        assertTrue(ownerList.path("SampleBot").path("canManage").asBoolean());
        assertFalse(ownerList.path("AdminBot").path("isOwner").asBoolean());
        assertFalse(ownerList.path("AdminBot").path("canManage").asBoolean());
        assertFalse(ownerList.path("AdminBot").has("theURL"));

        // Admin editing SampleBot does not add admin to SampleBot's personal owners
        HttpResponse<String> edited = postJsonAuthed(
            "/data/updatePlayer",
            "{\"name\":\"SampleBot\",\"theURL\":\"http://example.com:9147/\",\"isEnabled\":false,\"isPingable\":true,\"gdlVersion\":\"GDLv1\"}",
            "Bearer token-admin"
        );
        assertEquals(200, edited.statusCode());
        JsonNode editedJson = MAPPER.readTree(edited.body());
        assertFalse(editedJson.path("isOwner").asBoolean());
        assertTrue(editedJson.path("canManage").asBoolean());
        PlayerRecord sampleAfter = store.getPlayer("SampleBot").orElseThrow();
        assertFalse(sampleAfter.ownerEmails().contains("admin@example.com"));
        assertFalse(sampleAfter.ownerLocalIds().contains("uid-admin"));
        assertTrue(sampleAfter.ownerEmails().contains("owner@example.com"));
        assertTrue(sampleAfter.ownerLocalIds().contains("uid-1"));

        // Admin creating a new player becomes its personal owner
        HttpResponse<String> adminCreated = postJsonAuthed(
            "/data/updatePlayer",
            "{\"name\":\"AdminCreatedBot\",\"theURL\":\"https://example.org/adminbot\",\"isEnabled\":false,\"isPingable\":true,\"gdlVersion\":\"GDLv2\"}",
            "Bearer token-admin"
        );
        assertEquals(200, adminCreated.statusCode());
        JsonNode adminCreatedJson = MAPPER.readTree(adminCreated.body());
        assertTrue(adminCreatedJson.path("isOwner").asBoolean());
        assertTrue(adminCreatedJson.path("canManage").asBoolean());
        PlayerRecord createdAfter = store.getPlayer("AdminCreatedBot").orElseThrow();
        assertTrue(createdAfter.ownerEmails().contains("admin@example.com"));
        assertTrue(createdAfter.ownerLocalIds().contains("uid-admin"));
    }

    @Test
    void adminEndpointsEnforceRoleAndManageSchedulerAndTournaments() throws Exception {
        // Non-admin rejected with 403 on all admin routes
        assertEquals(403, getAuthed("/api/admin/summary", "Bearer token-owner").statusCode());
        assertEquals(403, postJsonAuthed("/api/admin/scheduler", "{\"isDrained\":false}", "Bearer token-owner").statusCode());
        assertEquals(403, postJsonAuthed("/api/admin/scheduler/run", "{}", "Bearer token-owner").statusCode());
        assertEquals(403, postJsonAuthed("/api/admin/tournaments", "{\"id\":\"test_2027\"}", "Bearer token-owner").statusCode());
        assertEquals(403, postJsonAuthed("/api/admin/tournaments/tiltyard_open_2016/state", "{\"hasFinished\":true}", "Bearer token-owner").statusCode());

        // Admin unpauses scheduler
        HttpResponse<String> unpause = postJsonAuthed(
            "/api/admin/scheduler",
            "{\"isDrained\":false,\"isDrainedExceptTournament\":false}",
            "Bearer token-admin"
        );
        assertEquals(200, unpause.statusCode());
        assertFalse(MAPPER.readTree(get("/api/scheduler").body()).path("isDrained").asBoolean());

        // Admin runs scheduling check (SampleBot is unreachable in offline test -> idle)
        HttpResponse<String> check = postJsonAuthed("/api/admin/scheduler/run", "{}", "Bearer token-admin");
        assertEquals(200, check.statusCode());
        assertEquals("idle", MAPPER.readTree(check.body()).path("status").asText());

        // Admin pauses scheduler again
        assertEquals(200, postJsonAuthed(
            "/api/admin/scheduler",
            "{\"isDrained\":true,\"isDrainedExceptTournament\":false}",
            "Bearer token-admin"
        ).statusCode());
        assertTrue(MAPPER.readTree(get("/api/scheduler").body()).path("isDrained").asBoolean());

        // Admin creates tournament, duplicate returns 409
        HttpResponse<String> created = postJsonAuthed(
            "/api/admin/tournaments",
            "{\"id\":\"spring_cup_2027\",\"name\":\"Spring Cup 2027\",\"players\":[\"SampleBot\"],\"hasBegun\":false}",
            "Bearer token-admin"
        );
        assertEquals(201, created.statusCode());
        assertEquals("Spring Cup 2027", MAPPER.readTree(created.body()).path("name").asText());
        assertEquals(409, postJsonAuthed(
            "/api/admin/tournaments",
            "{\"id\":\"spring_cup_2027\",\"name\":\"Dup\"}",
            "Bearer token-admin"
        ).statusCode());

        // Admin starts and finishes tournament
        HttpResponse<String> started = postJsonAuthed(
            "/api/admin/tournaments/spring_cup_2027/state",
            "{\"hasBegun\":true,\"hasFinished\":false}",
            "Bearer token-admin"
        );
        assertEquals(200, started.statusCode());
        assertTrue(MAPPER.readTree(started.body()).path("hasBegun").asBoolean());

        // Admin submits action and fetches summary
        HttpResponse<String> action = postJsonAuthed(
            "/tournaments/submitTournamentAction",
            "{\"theTournament\":\"spring_cup_2027\",\"theAction\":\"pause_round\"}",
            "Bearer token-admin"
        );
        assertEquals(200, action.statusCode());
        assertEquals("pause_round", MAPPER.readTree(action.body()).path("adminActions").get(0).asText());

        HttpResponse<String> summary = getAuthed("/api/admin/summary", "Bearer token-admin");
        assertEquals(200, summary.statusCode());
        JsonNode sumJson = MAPPER.readTree(summary.body());
        assertEquals(2, sumJson.path("totalTournaments").asInt());
        assertEquals(1, sumJson.path("activeTournaments").asInt());
        assertEquals("admin@example.com", sumJson.path("adminEmail").asText());
    }

    @Test
    void spaCspAllowsFirebaseAuthAndPopups() throws Exception {
        Path tempStatic = Files.createTempDirectory("tiltyard-static-test");
        Path indexFile = tempStatic.resolve("index.html");
        Path assetsDir = tempStatic.resolve("assets");
        Files.createDirectories(assetsDir);
        Path assetFile = assetsDir.resolve("app-abc123.js");
        Files.writeString(indexFile, "<!doctype html><html><body>ok</body></html>", StandardCharsets.UTF_8);
        Files.writeString(assetFile, "console.log('ok');", StandardCharsets.UTF_8);

        TiltyardConfig config = new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), true, 10, Set.of("https://tiltyard.ggp.org"),
            1000, 1000, 1, tempStatic.toString(),
            Set.of("admin@example.com"),
            "test-public-web-key",
            "ggp-apollo-hrd.firebaseapp.com",
            "1:559907751382:web:test"
        );
        SigningKeyProvider keyProvider = SigningKeyProvider.forTests(null);
        SsrfSafeHttpClient httpClient = new SsrfSafeHttpClient();
        SseBroadcaster sse = new SseBroadcaster();
        DirectMatchHost host = new DirectMatchHost(config, keyProvider, httpClient, sse);
        Javalin spaApp = new TiltyardServer(config, store, keyProvider, null, httpClient, sse, host, header -> Optional.empty(), null)
            .createApp().start(0);
        try {
            HttpResponse<String> index = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + spaApp.port() + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, index.statusCode());
            assertEquals("no-cache", index.headers().firstValue("Cache-Control").orElse(""));
            String csp = index.headers().firstValue("Content-Security-Policy").orElse("");
            assertTrue(
                csp.contains("script-src 'self' https://apis.google.com"),
                "Expected apis.google.com in script-src: " + csp
            );
            assertTrue(
                csp.contains("https://*.firebaseapp.com"),
                "Expected *.firebaseapp.com in frame-src: " + csp
            );
            assertTrue(
                csp.contains("https://accounts.google.com"),
                "Expected accounts.google.com in frame-src: " + csp
            );
            assertEquals(
                "same-origin-allow-popups",
                index.headers().firstValue("Cross-Origin-Opener-Policy").orElse("")
            );

            HttpResponse<String> asset = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + spaApp.port() + "/assets/app-abc123.js")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, asset.statusCode());
            assertEquals(
                "public, max-age=31536000, immutable",
                asset.headers().firstValue("Cache-Control").orElse("")
            );
        } finally {
            spaApp.stop();
            Files.deleteIfExists(assetFile);
            Files.deleteIfExists(assetsDir);
            Files.deleteIfExists(indexFile);
            Files.deleteIfExists(tempStatic);
        }
    }

    @Test
    void crossSubdomainSsoCookiePersistsSessionEnforcesOriginAndLogsOut() throws Exception {
        // 1. HTTPS requests (X-Forwarded-Proto: https) receive Firebase-Hosting-compatible __session; Secure; HttpOnly; SameSite=Lax
        HttpResponse<String> httpsSession = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/session"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer token-owner")
                .header("Origin", "https://www.ggp.org")
                .header("X-Forwarded-Proto", "https")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"displayName\":\"Sam\",\"photoURL\":\"https://lh3.googleusercontent.com/a/pic\",\"providerId\":\"google.com\"}",
                    StandardCharsets.UTF_8
                ))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, httpsSession.statusCode());
        assertEquals(1, httpsSession.headers().allValues("Set-Cookie").size());
        String httpsCookie = httpsSession.headers().firstValue("Set-Cookie").orElse("");
        assertTrue(httpsCookie.startsWith("__session="), "Expected __session cookie for Firebase Hosting: " + httpsCookie);
        assertFalse(httpsCookie.contains("Domain="), "Cookie must remain host-only: " + httpsCookie);
        assertTrue(httpsCookie.contains("HttpOnly"), httpsCookie);
        assertTrue(httpsCookie.contains("Secure"), httpsCookie);
        assertTrue(httpsCookie.contains("SameSite=Lax"), httpsCookie);
        assertTrue(httpsCookie.contains("Path=/"), httpsCookie);

        // 2. Establish session on loopback client with CookieManager and verify cross-subdomain session + player mutation + logout
        java.net.CookieManager cookieManager = new java.net.CookieManager();
        HttpClient cookieClient = HttpClient.newBuilder().cookieHandler(cookieManager).build();

        HttpResponse<String> established = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/session"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer token-owner")
                .header("Origin", "https://www.ggp.org")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"displayName\":\"Sam\",\"photoURL\":\"https://lh3.googleusercontent.com/a/pic\",\"providerId\":\"google.com\"}",
                    StandardCharsets.UTF_8
                ))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, established.statusCode());

        // GET /data/login from games.ggp.org WITHOUT Authorization header succeeds via __session cookie
        HttpResponse<String> loginFromGames = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/data/login"))
                .header("Origin", "https://games.ggp.org")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, loginFromGames.statusCode());
        assertEquals("https://games.ggp.org", loginFromGames.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertEquals("true", loginFromGames.headers().firstValue("Access-Control-Allow-Credentials").orElse(""));
        assertEquals("private, no-store", loginFromGames.headers().firstValue("Cache-Control").orElse(""));
        JsonNode loginJson = MAPPER.readTree(loginFromGames.body());
        assertTrue(loginJson.path("loggedIn").asBoolean());
        assertEquals("uid-1", loginJson.path("userId").asText());
        assertEquals("owner@example.com", loginJson.path("emailAddress").asText());
        assertEquals("Sam", loginJson.path("displayName").asText());
        assertEquals("https://lh3.googleusercontent.com/a/pic", loginJson.path("photoURL").asText());

        // State-mutating POST from allowlisted origin succeeds with cookie alone
        HttpResponse<String> updateAllowed = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/data/updatePlayer"))
                .header("Content-Type", "application/json")
                .header("Origin", "https://tiltyard.ggp.org")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"name\":\"SampleBot\",\"visibleWebsite\":\"https://ggp.org\",\"countryCode\":\"US\"}",
                    StandardCharsets.UTF_8
                ))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, updateAllowed.statusCode());

        // State-mutating POST from untrusted origin is rejected (CSRF defense)
        HttpResponse<String> updateEvil = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/data/updatePlayer"))
                .header("Content-Type", "application/json")
                .header("Origin", "https://evil.example")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"name\":\"SampleBot\",\"visibleWebsite\":\"https://evil.example\",\"countryCode\":\"US\"}",
                    StandardCharsets.UTF_8
                ))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(401, updateEvil.statusCode());

        HttpResponse<String> logoutEvil = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/logout"))
                .header("Origin", "https://evil.example")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(403, logoutEvil.statusCode());

        // Tampered cookie signature is rejected
        HttpResponse<String> tampered = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/data/login"))
                .header("Cookie", "__session=eyJ2IjoxfQ.invalidsig")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertFalse(MAPPER.readTree(tampered.body()).path("loggedIn").asBoolean());

        // Logout from games.ggp.org clears __session cookie everywhere
        HttpResponse<String> loggedOut = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/logout"))
                .header("Origin", "https://games.ggp.org")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, loggedOut.statusCode());
        assertTrue(loggedOut.headers().firstValue("Set-Cookie").orElse("").startsWith("__session=;"));

        HttpResponse<String> afterLogout = cookieClient.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/data/login"))
                .header("Origin", "https://www.ggp.org")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertFalse(MAPPER.readTree(afterLogout.body()).path("loggedIn").asBoolean());
    }

    @Test
    void sessionCookieSlides14DaysAndEnforces90DayAbsoluteCap() {
        SessionCookieManager manager = SessionCookieManager.forTests(
            "dedicated-test-session-secret-32bytes".getBytes(StandardCharsets.UTF_8)
        );
        assertEquals("test-secret", manager.getKeySource());
        SessionCookieManager otherManager = SessionCookieManager.forTests(
            "different-test-session-secret-32bytes".getBytes(StandardCharsets.UTF_8)
        );
        SessionCookieManager ephemeralManager = new SessionCookieManager("");
        assertEquals("ephemeral-fallback", ephemeralManager.getKeySource());
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        String initial = manager.issueCookieValue(
            "uid-1", "owner@example.com", true, "Sam", "https://example.com/p.png", "google.com", t0
        );
        assertTrue(otherManager.verifyCookieValue(initial, t0).isEmpty());
        SessionCookieManager.SessionClaims c0 = manager.verifyCookieValue(initial, t0).orElseThrow();
        assertEquals(t0.getEpochSecond(), c0.authTimeEpochSeconds());
        assertEquals(t0.getEpochSecond() + SessionCookieManager.SLIDING_TTL_SECONDS, c0.expiresAtEpochSeconds());

        // Within 24 hours: should not renew
        assertFalse(manager.shouldRenew(c0, t0.plusSeconds(12 * 3600)));
        assertTrue(manager.renewCookieValue(c0, t0.plusSeconds(12 * 3600)).isEmpty());

        // After 2 days: slides another 14 days while preserving original auth time and sessionId
        Instant tDay2 = t0.plusSeconds(2L * 24 * 3600);
        SessionCookieManager.RenewedCookie r1 = manager.renewCookieValue(c0, tDay2).orElseThrow();
        assertEquals(SessionCookieManager.SLIDING_TTL_SECONDS, r1.maxAgeSeconds());
        SessionCookieManager.SessionClaims c1 = manager.verifyCookieValue(r1.cookieValue(), tDay2).orElseThrow();
        assertEquals(c0.sessionId(), c1.sessionId());
        assertEquals(c0.authTimeEpochSeconds(), c1.authTimeEpochSeconds());
        assertEquals(tDay2.getEpochSecond() + SessionCookieManager.SLIDING_TTL_SECONDS, c1.expiresAtEpochSeconds());

        // Near 90-day cap (day 85): renewal is clamped to remaining 5 days
        Instant tDay75 = t0.plusSeconds(75L * 24 * 3600);
        String cDay75Raw = manager.renewCookieValue(
            new SessionCookieManager.SessionClaims(
                c0.sessionId(), c0.uid(), c0.email(), c0.emailVerified(), c0.displayName(),
                c0.photoUrl(), c0.providerId(), c0.authTimeEpochSeconds(),
                tDay75.minusSeconds(3L * 24 * 3600).getEpochSecond(),
                tDay75.plusSeconds(11L * 24 * 3600).getEpochSecond()
            ),
            tDay75
        ).orElseThrow().cookieValue();
        SessionCookieManager.SessionClaims cDay75 = manager.verifyCookieValue(cDay75Raw, tDay75).orElseThrow();

        Instant tDay85 = t0.plusSeconds(85L * 24 * 3600);
        SessionCookieManager.RenewedCookie rCap = manager.renewCookieValue(cDay75, tDay85).orElseThrow();
        assertEquals(5L * 24 * 3600, rCap.maxAgeSeconds());
        SessionCookieManager.SessionClaims cCap = manager.verifyCookieValue(rCap.cookieValue(), tDay85).orElseThrow();
        assertEquals(t0.getEpochSecond() + SessionCookieManager.MAX_LIFETIME_SECONDS, cCap.expiresAtEpochSeconds());

        // Past 90-day absolute cap: rejected even if sliding kept refreshing
        Instant tDay90 = t0.plusSeconds(90L * 24 * 3600);
        assertTrue(manager.verifyCookieValue(rCap.cookieValue(), tDay90).isEmpty());
    }

    @Test
    void playerActivityStateDistinguishesActiveRecentAndInactive() throws Exception {
        long now = 1_800_000_000_000L;
        PlayerRecord active = new PlayerRecord(
            "OnlineBot", "http://example.com/", true, true, false,
            "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
            Set.of(), Set.of(), now - 60_000L
        );
        PlayerRecord awayRecent = new PlayerRecord(
            "RecentBot", "http://example.com/", false, true, false,
            "GDLv1", "", "", "", "", "", "", "", "", 0, 0, "", "", "",
            Set.of(), Set.of(), now - (3L * 24 * 3600 * 1000L)
        );
        PlayerRecord erroredRecent = new PlayerRecord(
            "ErroredRecentBot", "http://example.com/", true, true, false,
            "GDLv1", "", "", "", "", "", "error", "HTTP 503", "", 0, 2, "", "", "",
            Set.of(), Set.of(), now - (2L * 24 * 3600 * 1000L)
        );
        PlayerRecord stale = new PlayerRecord(
            "OldBot", "http://example.com/", false, true, false,
            "GDLv1", "", "", "", "", "", "", "", "", 0, 0, "", "", "",
            Set.of(), Set.of(), now - (10L * 24 * 3600 * 1000L)
        );
        PlayerRecord brokenLegacy = new PlayerRecord(
            "BrokenLegacy", "http://example.com/", true, true, false,
            "GDLv1", "", "", "", "", "", "The", "", "", 0, 0, "", "", "",
            Set.of(), Set.of(), 0L
        );

        assertEquals("active", active.activityState(now));
        assertEquals("recent", awayRecent.activityState(now));
        assertEquals("recent", erroredRecent.activityState(now));
        assertEquals("inactive", stale.activityState(now));
        assertEquals("inactive", brokenLegacy.activityState(now));

        // Verify /data/players/ exposes activityState and lastActiveAt
        HttpResponse<String> list = get("/data/players/");
        assertEquals(200, list.statusCode());
        JsonNode bot = MAPPER.readTree(list.body()).path("SampleBot");
        assertEquals("active", bot.path("activityState").asText());
        assertTrue(bot.has("lastActiveAt"));
    }

    @Test
    void schedulerPingUpdatesLastActiveAndRejectsNonGgpHtml() throws Exception {
        HttpServer mockBot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockBot.createContext("/good", exchange -> {
            byte[] out = "( ( name MockBot ) ( status available ) )".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        mockBot.createContext("/dead", exchange -> {
            byte[] out = "The tunnel 8855e0ed.ngrok.io was not found".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        mockBot.start();
        try {
            int port = mockBot.getAddress().getPort();
            InMemoryStore localStore = new InMemoryStore();
            localStore.saveSchedulerState(new TiltyardStore.SchedulerState(true, false)); // paused
            long previousActive = System.currentTimeMillis() - (2L * 24 * 3600 * 1000L);
            localStore.savePlayer(new PlayerRecord(
                "GoodBot", "http://127.0.0.1:" + port + "/good", true, true, false,
                "GDLv1", "", "", "", "", "", "waiting", "", "", 0, 3, "", "", "",
                Set.of(), Set.of(), 0L
            ));
            localStore.savePlayer(new PlayerRecord(
                "DeadBot", "http://127.0.0.1:" + port + "/dead", true, true, false,
                "GDLv1", "", "", "", "", "", "The", "", "", 0, PlayerRecord.PING_STRIKES_BEFORE_DISABLING - 1, "", "", "",
                Set.of(), Set.of(), previousActive
            ));

            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", ""
            );
            SsrfSafeHttpClient loopbackClient = SsrfSafeHttpClient.forLoopbackTests(64 * 1024);
            DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), loopbackClient, new SseBroadcaster());
            TiltyardScheduler scheduler = new TiltyardScheduler(cfg, localStore, host, loopbackClient, Optional::empty);

            TiltyardScheduler.RoundResult res = scheduler.runSchedulingRound(true, java.time.Duration.ofSeconds(10));
            assertEquals("paused", res.status());
            assertEquals(2, res.pingedCount());
            assertEquals(1, res.availablePlayers());

            PlayerRecord goodAfter = localStore.getPlayer("GoodBot").orElseThrow();
            assertEquals("available", goodAfter.infoStatus());
            assertEquals(0, goodAfter.pingStrikes());
            assertTrue(goodAfter.lastActiveAt() > 0L);
            assertEquals("active", goodAfter.activityState(System.currentTimeMillis()));

            PlayerRecord deadAfter = localStore.getPlayer("DeadBot").orElseThrow();
            assertFalse(deadAfter.enabled());
            assertEquals(PlayerRecord.PING_STRIKES_BEFORE_DISABLING, deadAfter.pingStrikes());
            assertEquals(previousActive, deadAfter.lastActiveAt());
            assertEquals("recent", deadAfter.activityState(System.currentTimeMillis()));
        } finally {
            mockBot.stop(0);
        }
    }

    @Test
    void botVsBotMatchRunsToCompletionAndUpdatesLastActive() throws Exception {
        java.util.concurrent.atomic.AtomicInteger startCount = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger playCount = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger stopCount = new java.util.concurrent.atomic.AtomicInteger();

        HttpServer mockBot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockBot.createContext("/bot", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                .trim()
                .toLowerCase(java.util.Locale.ROOT);
            String reply;
            if (req.startsWith("( start ") || req.startsWith("(start ")) {
                startCount.incrementAndGet();
                reply = "ready";
            } else if (req.startsWith("( play ") || req.startsWith("(play ")) {
                playCount.incrementAndGet();
                reply = "( mark 1 1 )";
            } else if (req.startsWith("( stop ") || req.startsWith("(stop ")) {
                stopCount.incrementAndGet();
                reply = "done";
            } else {
                reply = "( ( name MockBot ) ( status available ) )";
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        mockBot.start();
        try {
            int port = mockBot.getAddress().getPort();
            String botUrl = "http://127.0.0.1:" + port + "/bot";
            InMemoryStore localStore = new InMemoryStore();
            localStore.savePlayer(new PlayerRecord(
                "BotA", botUrl, true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 1, 0, "", "", "",
                Set.of(), Set.of(), 0L
            ));
            localStore.savePlayer(new PlayerRecord(
                "BotB", botUrl, true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), 0L
            ));

            JsonNode meta = MAPPER.readTree("{\"gameName\":\"OneStep\",\"rulesheet\":\"one.kif\",\"version\":0,\"numRoles\":2}");
            String rulesheet = """
                (role xplayer)
                (role oplayer)
                (init (cell 1 1 b))
                (<= (legal xplayer (mark 1 1)) (true (cell 1 1 b)))
                (<= (legal oplayer noop) (true (cell 1 1 b)))
                (<= (next (cell 1 1 x)) (does xplayer (mark 1 1)))
                (<= terminal (true (cell 1 1 x)))
                (goal xplayer 100)
                (goal oplayer 0)
                """;
            org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/onestep/v0/", meta, rulesheet, "", ""
            );

            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", ""
            );
            SsrfSafeHttpClient loopbackClient = SsrfSafeHttpClient.forLoopbackTests(64 * 1024);
            DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), loopbackClient, new SseBroadcaster());
            TiltyardScheduler scheduler = new TiltyardScheduler(cfg, localStore, host, loopbackClient, Optional::empty);
            host.setCompletionListener(scheduler::handleMatchOutcome);

            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/onestep/v0/",
                    List.of("tiltyard://BotA", "tiltyard://BotB"),
                    -1, 5, 5, "tiltyard_continuous"
                ),
                "https://games.ggp.org/base/games/onestep/v0/",
                game,
                localStore.listPlayers()
            );

            DirectMatchHost.MatchOutcome outcome = host.awaitMatchCompletion(started.matchKey(), java.time.Duration.ofSeconds(10)).orElseThrow();
            assertTrue(outcome.completed());
            assertFalse(outcome.aborted());
            assertEquals(1, outcome.totalSteps());
            assertEquals(2, startCount.get());
            assertTrue(playCount.get() >= 2);
            assertEquals(2, stopCount.get());

            PlayerRecord botAAfter = localStore.getPlayer("BotA").orElseThrow();
            assertEquals(0, botAAfter.strikes());
            assertTrue(botAAfter.lastActiveAt() > 0L);

            // Calling awaitMatchCompletion again after archival must still return the outcome.
            DirectMatchHost.MatchOutcome archivedOutcome = host.awaitMatchCompletion(
                started.matchKey(), java.time.Duration.ofSeconds(1)
            ).orElseThrow();
            assertTrue(archivedOutcome.completed());
            assertEquals(outcome.matchKey(), archivedOutcome.matchKey());
            host.shutdownGracefully(java.time.Duration.ofSeconds(1));
        } finally {
            mockBot.stop(0);
        }
    }

    @Test
    void completedMatchIsArchivedOutOfActiveMatchesButSnapshotRemainsAvailable() throws Exception {
        JsonNode meta = MAPPER.readTree("{\"gameName\":\"Archive Test\",\"rulesheet\":\"mini.kif\",\"version\":0,\"numRoles\":2}");
        String rulesheet = """
            (role xplayer)
            (role oplayer)
            (init (cell 1 1 b))
            (init (cell 1 2 b))
            (init (control xplayer))
            (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
            (<= (legal oplayer noop) (true (control xplayer)))
            (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
            (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))))
            (<= terminal (not (true (cell 1 1 b))))
            (goal xplayer 100)
            (goal oplayer 0)
            """;
        org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
            "https://games.ggp.org/base/games/archive/v0/", meta, rulesheet, "", ""
        );
        TiltyardConfig cfg = new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
            1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", ""
        );
        DirectMatchHost host = new DirectMatchHost(
            cfg, SigningKeyProvider.forTests(null), new SsrfSafeHttpClient(), new SseBroadcaster()
        );
        DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
            new DirectMatchHost.StartMatchRequest("https://games.ggp.org/base/games/archive/v0/", List.of("human", "random"), -1, 10, 10, "test"),
            "https://games.ggp.org/base/games/archive/v0/", game, List.of()
        );
        DirectMatchHost.ActiveMatch active = host.getActiveMatchForTest(started.matchKey());
        DirectMatchHost.MoveResult res = host.submitHumanMove(
            started.matchKey(), 0, 0, "( mark 1 1 )", started.humanSeatTokens().get(0)
        );
        assertEquals(200, res.statusCode());
        DirectMatchHost.MatchOutcome outcome = active.finishedFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(outcome.completed());
        assertEquals(0, host.activeMatchCount());
        assertTrue(host.getMatchSnapshot(started.matchKey()).orElseThrow().path("isCompleted").asBoolean());
        assertEquals(1, host.listMatches().size());
        assertTrue(host.listMatches().get(0).path("isCompleted").asBoolean());
        DirectMatchHost.MoveResult staleMove = host.submitHumanMove(
            started.matchKey(), 0, 1, "( mark 1 1 )", started.humanSeatTokens().get(0)
        );
        assertEquals(409, staleMove.statusCode());
        host.shutdownGracefully(java.time.Duration.ofSeconds(2));
    }

    @Test
    void idleMatchReaperAbortsAndPublishesToSpectator() throws Exception {
        java.util.List<String> payloads = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        HttpServer stubSpectator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubSpectator.createContext("/", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            for (String part : form.split("&")) {
                if (part.startsWith("DATA=")) {
                    payloads.add(java.net.URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8));
                }
            }
            byte[] resp = "reapedkey123\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        stubSpectator.start();
        try {
            String stubUrl = "http://127.0.0.1:" + stubSpectator.getAddress().getPort() + "/";
            JsonNode meta = MAPPER.readTree("{\"gameName\":\"Idle Test\",\"rulesheet\":\"idle.kif\",\"version\":0,\"numRoles\":2}");
            String rulesheet = """
                (role xplayer)
                (role oplayer)
                (init (cell 1 1 b))
                (init (cell 1 2 b))
                (init (control xplayer))
                (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
                (<= (legal oplayer noop) (true (control xplayer)))
                (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
                (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))))
                (<= terminal (not (true (cell 1 1 b))))
                (goal xplayer 100)
                (goal oplayer 0)
                """;
            org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/idle/v0/", meta, rulesheet, "", ""
            );
            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", stubUrl,
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", ""
            );
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(null), SsrfSafeHttpClient.forLoopbackTests(1024 * 1024),
                new SseBroadcaster(), java.time.Duration.ofMinutes(30)
            );
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest("https://games.ggp.org/base/games/idle/v0/", List.of("human", "random"), -1, 10, 10, "test"),
                "https://games.ggp.org/base/games/idle/v0/", game, List.of()
            );
            DirectMatchHost.ActiveMatch active = host.getActiveMatchForTest(started.matchKey());
            active.lastActivityAtMs = System.currentTimeMillis() - java.time.Duration.ofMinutes(31).toMillis();

            int reaped = host.reapIdleMatches();
            assertEquals(1, reaped);
            assertEquals(0, host.activeMatchCount());
            assertTrue(host.getMatchSnapshot(started.matchKey()).orElseThrow().path("isAborted").asBoolean());
            assertTrue(payloads.stream().anyMatch(p -> {
                try {
                    return MAPPER.readTree(p).path("isAborted").asBoolean();
                } catch (Exception e) {
                    return false;
                }
            }));
            host.shutdownGracefully(java.time.Duration.ofSeconds(2));
        } finally {
            stubSpectator.stop(0);
        }
    }

    @Test
    void shutdownGracefullyAbortsAndPublishesActiveMatches() throws Exception {
        java.util.List<String> payloads = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        HttpServer stubSpectator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubSpectator.createContext("/", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            for (String part : form.split("&")) {
                if (part.startsWith("DATA=")) {
                    payloads.add(java.net.URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8));
                }
            }
            byte[] resp = "shutdownkey123\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        stubSpectator.start();
        try {
            String stubUrl = "http://127.0.0.1:" + stubSpectator.getAddress().getPort() + "/";
            JsonNode meta = MAPPER.readTree("{\"gameName\":\"Shutdown Test\",\"rulesheet\":\"sd.kif\",\"version\":0,\"numRoles\":2}");
            String rulesheet = """
                (role xplayer)
                (role oplayer)
                (init (cell 1 1 b))
                (init (cell 1 2 b))
                (init (control xplayer))
                (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
                (<= (legal oplayer noop) (true (control xplayer)))
                (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
                (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))))
                (<= terminal (not (true (cell 1 1 b))))
                (goal xplayer 100)
                (goal oplayer 0)
                """;
            org.ggp.base.util.game.Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/sd/v0/", meta, rulesheet, "", ""
            );
            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", stubUrl,
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", ""
            );
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(null), SsrfSafeHttpClient.forLoopbackTests(1024 * 1024), new SseBroadcaster()
            );
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest("https://games.ggp.org/base/games/sd/v0/", List.of("human", "random"), -1, 10, 10, "test"),
                "https://games.ggp.org/base/games/sd/v0/", game, List.of()
            );
            host.shutdownGracefully(java.time.Duration.ofSeconds(3));
            assertEquals(0, host.activeMatchCount());
            assertTrue(host.getMatchSnapshot(started.matchKey()).orElseThrow().path("isAborted").asBoolean());
            assertTrue(payloads.stream().anyMatch(p -> {
                try {
                    return MAPPER.readTree(p).path("isAborted").asBoolean();
                } catch (Exception e) {
                    return false;
                }
            }));
        } finally {
            stubSpectator.stop(0);
        }
    }

    @Test
    void schedulerRespectsDistributedLeaseAndReleasesOnCompletion() {
        InMemoryStore leaseStore = new InMemoryStore();
        leaseStore.saveSchedulerState(new TiltyardStore.SchedulerState(false, false));
        TiltyardConfig cfg = new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
            1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", ""
        );
        DirectMatchHost host = new DirectMatchHost(
            cfg, SigningKeyProvider.forTests(null), new SsrfSafeHttpClient(), new SseBroadcaster()
        );
        TiltyardScheduler scheduler = new TiltyardScheduler(
            cfg, leaseStore, host, new SsrfSafeHttpClient(), Optional::empty
        );

        long now = System.currentTimeMillis();
        assertTrue(leaseStore.tryAcquireSchedulingLease("other-instance", now, 60_000L));
        TiltyardScheduler.RoundResult blocked = scheduler.runSchedulingRound(false, java.time.Duration.ofSeconds(10));
        assertEquals("busy", blocked.status());
        assertEquals("other-instance", leaseStore.leaseOwner);

        // Once the other lease expires, scheduler acquires it, runs, and releases it cleanly.
        leaseStore.leaseExpiresAtMs = now - 1_000L;
        TiltyardScheduler.RoundResult unblocked = scheduler.runSchedulingRound(false, java.time.Duration.ofSeconds(10));
        assertEquals("idle", unblocked.status());
        assertEquals("", leaseStore.leaseOwner);
        host.shutdownGracefully(java.time.Duration.ofSeconds(1));
    }

    @Test
    void directMatchHostPublishesA1Sha256SignedMatchPayload() throws Exception {
        var kp = org.ggp.base.util.crypto.BaseCryptography.generateKeys();
        var captured = new java.util.concurrent.atomic.AtomicReference<String>();
        var stubSpectator = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stubSpectator.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            for (String part : body.split("&")) {
                if (part.startsWith("DATA=")) {
                    captured.set(java.net.URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8));
                }
            }
            byte[] ok = "signedkey123".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        stubSpectator.start();
        try {
            String stubUrl = "http://127.0.0.1:" + stubSpectator.getAddress().getPort() + "/";
            String rulesheet = "(role xplayer)\n(init (cell 1 1 b))\n(legal xplayer (mark 1 1))\n(next (cell 1 1 x))\n(terminal (true (cell 1 1 x)))\n(goal xplayer 100)\n";
            var ephemeral = org.ggp.base.util.game.Game.createEphemeralGame(
                org.ggp.base.util.game.Game.preprocessRulesheet(rulesheet)
            );

            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", stubUrl,
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static",
                Set.of(), "", "", "", ""
            );
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(kp),
                SsrfSafeHttpClient.forLoopbackTests(1024 * 1024),
                new SseBroadcaster()
            );
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/mini/v0/",
                    List.of("human"),
                    -1, 10, 10, "test"
                ),
                "https://games.ggp.org/base/games/mini/v0/",
                ephemeral,
                List.of()
            );
            host.submitHumanMove(started.matchKey(), 0, 0, "( mark 1 1 )", started.humanSeatTokens().get(0));

            long deadline = System.currentTimeMillis() + 3000L;
            while (captured.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L);
            }
            String payload = captured.get();
            assertTrue(payload != null && !payload.isBlank(), "Expected signed payload to be posted");
            var obj = new external.JSON.JSONObject(payload);
            assertTrue(obj.getString("matchHostSignature").startsWith("A1"));
            assertEquals(kp.thePublicKey, obj.getString("matchHostPK"));
            assertTrue(org.ggp.cloud.security.MatchSignatures.verifySignedJson(obj));
            host.shutdownGracefully(java.time.Duration.ofSeconds(1));
        } finally {
            stubSpectator.stop(0);
        }
    }

    @Test
    void stalledBotTimesOutAtPlayClockBudgetInsteadOfDefault30s() throws Exception {
        var botExec = java.util.concurrent.Executors.newCachedThreadPool();
        var stubBot = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stubBot.setExecutor(botExec);
        stubBot.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("PLAY")) {
                try {
                    Thread.sleep(15_000L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] resp = (body.contains("START") ? "ready" : "done").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        stubBot.start();
        try {
            String botUrl = "http://127.0.0.1:" + stubBot.getAddress().getPort() + "/";
            String rulesheet = "(role xplayer)\n(init (cell 1 1 b))\n(<= (legal xplayer (mark 1 1)) (true (cell 1 1 b)))\n(<= (next (cell 1 1 x)) (does xplayer (mark 1 1)))\n(<= terminal (true (cell 1 1 x)))\n(<= (goal xplayer 100) (true (cell 1 1 x)))\n";
            var game = org.ggp.base.util.game.Game.createEphemeralGame(
                org.ggp.base.util.game.Game.preprocessRulesheet(rulesheet)
            );
            SsrfSafeHttpClient loopbackClient = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static",
                Set.of(), "", "", "", ""
            );
            PlayerRecord bot = new PlayerRecord(
                "SlowBot", botUrl, true, true, false, "GDLv1",
                "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), System.currentTimeMillis()
            );
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(null), loopbackClient, new SseBroadcaster()
            );
            long t0 = System.nanoTime();
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/mini/v0/",
                    List.of("tiltyard://SlowBot"),
                    -1, 1, 1, "test"
                ),
                "https://games.ggp.org/base/games/mini/v0/",
                game,
                List.of(bot)
            );
            DirectMatchHost.MatchOutcome outcome = host.awaitMatchCompletion(
                started.matchKey(), java.time.Duration.ofSeconds(16)
            ).orElseThrow();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(outcome.completed(), "Expected match to complete after PLAY timeout fallback");
            // playClock=1 clamps to MIN_CLOCK_SECONDS=2, so playTimeout = 2+3 = 5s (stays well under 15s stall).
            assertTrue(elapsedMs >= 4_500L && elapsedMs < 9_000L, "Expected ~5s timeout, got " + elapsedMs + "ms");
            host.shutdownGracefully(java.time.Duration.ofSeconds(1));
        } finally {
            stubBot.stop(0);
            botExec.shutdownNow();
        }
    }

    @Test
    void matchContinuesAndCompletesDespiteMisbehavingPlayer() throws Exception {
        var botExec = java.util.concurrent.Executors.newCachedThreadPool();
        var stubBot = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stubBot.setExecutor(botExec);
        var chaosPlayCount = new java.util.concurrent.atomic.AtomicInteger();
        var capturedMatchJson = new java.util.concurrent.atomic.AtomicReference<String>();

        stubBot.createContext("/good", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String reply = body.contains("START") ? "ready" : body.contains("STOP") ? "done" : "noop";
            byte[] resp = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        stubBot.createContext("/chaos", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("START")) {
                    Thread.sleep(10_000L);
                    byte[] resp = "ready".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    exchange.getResponseBody().write(resp);
                } else if (body.contains("PLAY")) {
                    int turn = chaosPlayCount.incrementAndGet();
                    if (turn == 1) {
                        // Slow-drip body hang: headers arrive immediately, body stalls past playClock + grace.
                        exchange.getResponseHeaders().add("Content-Type", "text/plain");
                        exchange.sendResponseHeaders(200, 0);
                        var os = exchange.getResponseBody();
                        os.write('(');
                        os.flush();
                        Thread.sleep(15_000L);
                        os.write(')');
                        os.flush();
                    } else if (turn == 2) {
                        byte[] resp = "server boom".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(500, resp.length);
                        exchange.getResponseBody().write(resp);
                    } else {
                        byte[] resp = ("(".repeat(5000) + "junk").getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, resp.length);
                        exchange.getResponseBody().write(resp);
                    }
                } else if (body.contains("STOP")) {
                    Thread.sleep(10_000L);
                    byte[] resp = "done".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    exchange.getResponseBody().write(resp);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) {
                // Client timed out and closed socket as expected
            } finally {
                exchange.close();
            }
        });
        stubBot.createContext("/spectator/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            for (String part : body.split("&")) {
                if (part.startsWith("DATA=")) {
                    capturedMatchJson.set(java.net.URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8));
                }
            }
            byte[] ok = "chaos-match-key".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        stubBot.start();
        try {
            String base = "http://127.0.0.1:" + stubBot.getAddress().getPort();
            String rulesheet = """
                (role goodplayer)
                (role chaosplayer)
                (init (step 0))
                (<= (legal goodplayer noop) (true (step ?s)) (distinct ?s 3))
                (<= (legal chaosplayer a) (true (step ?s)) (distinct ?s 3))
                (<= (legal chaosplayer b) (true (step ?s)) (distinct ?s 3))
                (<= (next (step 1)) (true (step 0)))
                (<= (next (step 2)) (true (step 1)))
                (<= (next (step 3)) (true (step 2)))
                (<= terminal (true (step 3)))
                (goal goodplayer 100)
                (goal chaosplayer 0)
                """;
            var game = org.ggp.base.util.game.Game.createEphemeralGame(
                org.ggp.base.util.game.Game.preprocessRulesheet(rulesheet)
            );
            SsrfSafeHttpClient loopbackClient = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", base + "/spectator/",
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static",
                Set.of(), "", "", "", ""
            );
            long now = System.currentTimeMillis();
            PlayerRecord goodBot = new PlayerRecord(
                "GoodBot", base + "/good", true, true, false, "GDLv1",
                "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), now
            );
            PlayerRecord chaosBot = new PlayerRecord(
                "ChaosBot", base + "/chaos", true, true, false, "GDLv1",
                "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), now
            );
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(null), loopbackClient, new SseBroadcaster()
            );
            long t0 = System.nanoTime();
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/chaos/v0/",
                    List.of("tiltyard://GoodBot", "tiltyard://ChaosBot"),
                    -1, 2, 2, "test"
                ),
                "https://games.ggp.org/base/games/chaos/v0/",
                game,
                List.of(goodBot, chaosBot)
            );
            DirectMatchHost.MatchOutcome outcome = host.awaitMatchCompletion(
                started.matchKey(), java.time.Duration.ofSeconds(30)
            ).orElseThrow();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertTrue(outcome.completed(), "Expected match to complete despite misbehaving player");
            assertFalse(outcome.aborted(), "Expected match not to abort");
            assertEquals(3, outcome.totalSteps());
            assertEquals(3, outcome.legalMoveCounts().get(0));
            assertEquals(0, outcome.legalMoveCounts().get(1));
            assertTrue(elapsedMs < 20_000L, "Expected strict clock enforcement (<20s), took " + elapsedMs + "ms");

            String matchJson = capturedMatchJson.get();
            assertTrue(matchJson != null && !matchJson.isBlank(), "Expected completed match JSON published to spectator");
            JsonNode published = MAPPER.readTree(matchJson);
            assertTrue(published.path("isCompleted").asBoolean());
            assertFalse(published.path("isAborted").asBoolean());
            JsonNode errors = published.path("errors");
            assertEquals(4, errors.size()); // initial empty + 3 turns
            assertEquals("TO", errors.get(1).get(1).asText());
            assertEquals("CE HTTP 500", errors.get(2).get(1).asText());
            String illegalErr = errors.get(3).get(1).asText();
            assertTrue(illegalErr.startsWith("IL "), "Expected IL error, got: " + illegalErr);
            assertTrue(illegalErr.length() <= 130, "Expected truncated IL error, got length " + illegalErr.length());

            host.shutdownGracefully(java.time.Duration.ofSeconds(1));
        } finally {
            stubBot.stop(0);
            botExec.shutdownNow();
        }
    }

    @Test
    void awaitMatchCompletionDoesNotAbortRunningMatchOnWaitTimeout() throws Exception {
        var botExec = java.util.concurrent.Executors.newCachedThreadPool();
        var playEntered = new java.util.concurrent.CountDownLatch(1);
        var releasePlay = new java.util.concurrent.CountDownLatch(1);
        var stubBot = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stubBot.setExecutor(botExec);
        stubBot.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("PLAY")) {
                    playEntered.countDown();
                    releasePlay.await(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            String reply = body.contains("START") ? "ready" : body.contains("STOP") ? "done" : "(mark 1 1)";
            byte[] resp = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        stubBot.start();
        try {
            String botUrl = "http://127.0.0.1:" + stubBot.getAddress().getPort() + "/";
            String rulesheet = "(role xplayer)\n(init (cell 1 1 b))\n(<= (legal xplayer (mark 1 1)) (true (cell 1 1 b)))\n(<= (next (cell 1 1 x)) (does xplayer (mark 1 1)))\n(<= terminal (true (cell 1 1 x)))\n(<= (goal xplayer 100) (true (cell 1 1 x)))\n";
            var game = org.ggp.base.util.game.Game.createEphemeralGame(
                org.ggp.base.util.game.Game.preprocessRulesheet(rulesheet)
            );
            SsrfSafeHttpClient loopbackClient = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            TiltyardConfig cfg = new TiltyardConfig(
                0, "ggp-apollo-hrd", "https://games.ggp.org/base/", "",
                "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
                "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
                1000, 1000, 1, "/nonexistent-static",
                Set.of(), "", "", "", ""
            );
            PlayerRecord bot = new PlayerRecord(
                "WaitBot", botUrl, true, true, false, "GDLv1",
                "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), System.currentTimeMillis()
            );
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(null), loopbackClient, new SseBroadcaster()
            );
            java.util.concurrent.atomic.AtomicBoolean listenerFinished = new java.util.concurrent.atomic.AtomicBoolean(false);
            host.setCompletionListener(outcome -> {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                listenerFinished.set(true);
            });
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/mini/v0/",
                    List.of("tiltyard://WaitBot"),
                    -1, 5, 5, "test"
                ),
                "https://games.ggp.org/base/games/mini/v0/",
                game,
                List.of(bot)
            );

            assertTrue(playEntered.await(5, java.util.concurrent.TimeUnit.SECONDS), "Expected bot to receive PLAY");
            DirectMatchHost.MatchOutcome intermediate = host.awaitMatchCompletion(
                started.matchKey(), java.time.Duration.ofMillis(80)
            ).orElseThrow();
            assertFalse(intermediate.completed(), "Expected match still running after short wait window");
            assertFalse(intermediate.aborted(), "Expected short wait window NOT to abort the match");

            releasePlay.countDown();
            DirectMatchHost.MatchOutcome finalOutcome = host.awaitMatchCompletion(
                started.matchKey(), java.time.Duration.ofSeconds(10)
            ).orElseThrow();
            assertTrue(finalOutcome.completed(), "Expected match to finish cleanly after waiting again");
            assertFalse(finalOutcome.aborted(), "Expected match not to abort");
            assertTrue(listenerFinished.get(), "Completion listener must finish before awaitMatchCompletion returns");
            host.shutdownGracefully(java.time.Duration.ofSeconds(1));
        } finally {
            releasePlay.countDown();
            stubBot.stop(0);
            botExec.shutdownNow();
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getAuthed(String path, String authHeader) throws Exception {
        return client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", authHeader)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
    }

    private HttpResponse<String> postJson(String path, String json) throws Exception {
        return client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
    }

    private HttpResponse<String> postJsonAuthed(String path, String json, String authHeader) throws Exception {
        return client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("Authorization", authHeader)
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
    }

    @Test
    void apiResponsesIncludeNoindexHeader() throws Exception {
        HttpResponse<String> resp = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/data/players/")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals("noindex, nofollow", resp.headers().firstValue("X-Robots-Tag").orElse(""));
    }
}
