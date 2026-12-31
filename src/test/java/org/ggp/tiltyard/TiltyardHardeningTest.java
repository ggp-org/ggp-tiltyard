package org.ggp.tiltyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.ggp.base.util.game.Game;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.sse.SseBroadcaster;
import org.junit.jupiter.api.Test;

class TiltyardHardeningTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ONE_STEP_GAME = """
        (role hero)
        (init (step 0))
        (legal hero go)
        (<= (next (step 1)) (true (step 0)))
        (<= terminal (true (step 1)))
        (<= (goal hero 100) (true (step 1)))
        """;

    private static TiltyardConfig testConfig(String repoUrl) {
        return new TiltyardConfig(
            0, "test-project", repoUrl, "http://127.0.0.1:9/", "http://127.0.0.1:9",
            "test-avatars", "test-secret", false, "", Set.of(), false, 10,
            Set.of("https://tiltyard.ggp.org"), 180, 60, 1, "/nonexistent", Set.of(),
            "", "", ""
        );
    }

    private static PlayerRecord player(String name, String url, int strikes, int pingStrikes) {
        return new PlayerRecord(
            name, url, true, true, false, "GDLv1", "", "", "", "", "US",
            "available", "", "", strikes, pingStrikes, "https://example.com/large.png",
            "https://example.com/thumb.png", "avatar-key", Set.of("dev@example.com"),
            Set.of("uid-1"), 12345L
        );
    }

    private static final class BusyInMemoryStore implements TiltyardStore {
        final Map<String, PlayerRecord> players = new ConcurrentHashMap<>();
        final Map<String, String> busyMarkers = new ConcurrentHashMap<>();
        final Map<String, Long> busyExpires = new ConcurrentHashMap<>();
        SchedulerState scheduler = new SchedulerState(false, false);
        final AtomicBoolean leaseHeld = new AtomicBoolean(false);
        String leaseOwner = "";
        long leaseExpiresAtMs = 0L;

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
        public synchronized Set<String> listBusyPlayerNames(long nowMs) {
            busyExpires.entrySet().removeIf(e -> e.getValue() <= nowMs);
            busyMarkers.keySet().retainAll(busyExpires.keySet());
            return Set.copyOf(busyMarkers.keySet());
        }

        @Override
        public synchronized boolean tryMarkPlayerBusy(String playerName, String matchKey, long nowMs, long ttlMs) {
            Long exp = busyExpires.get(playerName);
            String owner = busyMarkers.get(playerName);
            if (exp != null && exp > nowMs && owner != null && !owner.equals(matchKey)) {
                return false;
            }
            busyMarkers.put(playerName, matchKey);
            busyExpires.put(playerName, nowMs + ttlMs);
            return true;
        }

        @Override
        public synchronized void clearPlayerBusy(String playerName, String matchKey) {
            if (matchKey.equals(busyMarkers.get(playerName))) {
                busyMarkers.remove(playerName);
                busyExpires.remove(playerName);
            }
        }

        @Override
        public List<TournamentRecord> listTournaments() {
            return List.of();
        }

        @Override
        public Optional<TournamentRecord> getTournament(String tournamentKey) {
            return Optional.empty();
        }

        @Override
        public void saveTournament(TournamentRecord record) {
        }

        @Override
        public SchedulerState getSchedulerState() {
            return scheduler;
        }

        @Override
        public void saveSchedulerState(SchedulerState state) {
            this.scheduler = state;
        }

        @Override
        public synchronized boolean tryAcquireSchedulingLease(String ownerId, long nowMs, long ttlMs) {
            if (!leaseOwner.isEmpty() && !leaseOwner.equals(ownerId) && leaseExpiresAtMs > nowMs) {
                return false;
            }
            leaseOwner = ownerId;
            leaseExpiresAtMs = nowMs + ttlMs;
            leaseHeld.set(true);
            return true;
        }

        @Override
        public synchronized boolean renewSchedulingLease(String ownerId, long nowMs, long ttlMs) {
            if (!ownerId.equals(leaseOwner)) {
                return false;
            }
            leaseExpiresAtMs = nowMs + ttlMs;
            return true;
        }

        @Override
        public synchronized void releaseSchedulingLease(String ownerId) {
            if (ownerId.equals(leaseOwner)) {
                leaseOwner = "";
                leaseExpiresAtMs = 0L;
                leaseHeld.set(false);
            }
        }
    }

    @Test
    void distributedBusyMarkersPreventConcurrentBookingAndClearOnFinishAndRollback() throws Exception {
        HttpServer bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
        CountDownLatch allowPlay = new CountDownLatch(1);
        CountDownLatch playArrived = new CountDownLatch(1);
        bot.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).toUpperCase();
            String reply;
            if (body.startsWith("(START ") || body.startsWith("( START ")) {
                reply = "ready";
            } else if (body.startsWith("(PLAY ") || body.startsWith("( PLAY ")) {
                playArrived.countDown();
                try {
                    allowPlay.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                reply = "go";
            } else {
                reply = "done";
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/acl");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        bot.start();
        try {
            BusyInMemoryStore sharedStore = new BusyInMemoryStore();
            PlayerRecord alpha = player("AlphaBot", botUrl, 0, 0);
            sharedStore.savePlayer(alpha);

            TiltyardConfig cfg = testConfig("http://127.0.0.1:9/base/");
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            DirectMatchHost hostA = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            DirectMatchHost hostB = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            hostA.setBusyStore(sharedStore);
            hostB.setBusyStore(sharedStore);

            Game game = Game.createEphemeralGame(Game.preprocessRulesheet(ONE_STEP_GAME));
            DirectMatchHost.StartMatchResult res = hostA.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest("http://127.0.0.1:9/base/games/oneStep/v0/", List.of("tiltyard://AlphaBot"), -1, 5, 5, "tiltyard_requested"),
                "http://127.0.0.1:9/base/games/oneStep/v0/",
                game,
                List.of(alpha)
            );
            assertTrue(playArrived.await(5, TimeUnit.SECONDS));
            assertTrue(sharedStore.listBusyPlayerNames(System.currentTimeMillis()).contains("AlphaBot"));

            // Second instance must reject concurrent tiltyard:// booking for the same bot
            assertThrows(DirectMatchHost.CapacityExceededException.class, () ->
                hostB.startMatchWithGame(
                    new DirectMatchHost.StartMatchRequest("http://127.0.0.1:9/base/games/oneStep/v0/", List.of("tiltyard://AlphaBot"), -1, 5, 5, "tiltyard_requested"),
                    "http://127.0.0.1:9/base/games/oneStep/v0/",
                    game,
                    List.of(alpha)
                )
            );

            // Finish match -> marker must be cleared
            allowPlay.countDown();
            Optional<DirectMatchHost.MatchOutcome> outcome = hostA.awaitMatchCompletion(res.matchKey(), Duration.ofSeconds(5));
            assertTrue(outcome.isPresent() && outcome.get().completed());
            assertFalse(sharedStore.listBusyPlayerNames(System.currentTimeMillis()).contains("AlphaBot"));

            // Failed start rollback: bad second bot URL must release marker claimed for AlphaBot
            PlayerRecord bad = player("BadBot", "ftp://invalid.example/", 0, 0);
            sharedStore.savePlayer(bad);
            assertThrows(Exception.class, () ->
                hostA.startMatchWithGame(
                    new DirectMatchHost.StartMatchRequest("http://127.0.0.1:9/base/games/oneStep/v0/", List.of("tiltyard://AlphaBot", "tiltyard://BadBot"), -1, 5, 5, "tiltyard_requested"),
                    "http://127.0.0.1:9/base/games/oneStep/v0/",
                    game,
                    List.of(alpha, bad)
                )
            );
            assertFalse(sharedStore.listBusyPlayerNames(System.currentTimeMillis()).contains("AlphaBot"));
        } finally {
            bot.stop(0);
        }
    }

    @Test
    void abortAfterStopIsNoOpAndTerminalBotMessageSentAtMostOnce() throws Exception {
        HttpServer bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
        List<String> terminalMsgs = new CopyOnWriteArrayList<>();
        bot.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).toUpperCase();
            String reply = "done";
            if (body.startsWith("(START ") || body.startsWith("( START ")) {
                reply = "ready";
            } else if (body.startsWith("(PLAY ") || body.startsWith("( PLAY ")) {
                reply = "go";
            } else if (body.startsWith("(STOP ") || body.startsWith("( STOP ")
                || body.startsWith("(ABORT ") || body.startsWith("( ABORT ")) {
                terminalMsgs.add(body);
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/acl");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        bot.start();
        try {
            PlayerRecord alpha = player("AlphaBot", botUrl, 0, 0);
            TiltyardConfig cfg = testConfig("http://127.0.0.1:9/base/");
            DirectMatchHost host = new DirectMatchHost(
                cfg, SigningKeyProvider.forTests(null), SsrfSafeHttpClient.forLoopbackTests(1024 * 1024),
                new SseBroadcaster(), Duration.ZERO
            );
            Game game = Game.createEphemeralGame(Game.preprocessRulesheet(ONE_STEP_GAME));
            DirectMatchHost.StartMatchResult res = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest("http://127.0.0.1:9/base/games/oneStep/v0/", List.of("tiltyard://AlphaBot"), -1, 5, 5, "tiltyard_requested"),
                "http://127.0.0.1:9/base/games/oneStep/v0/",
                game,
                List.of(alpha)
            );
            Optional<DirectMatchHost.MatchOutcome> outcome = host.awaitMatchCompletion(res.matchKey(), Duration.ofSeconds(5));
            assertTrue(outcome.isPresent() && outcome.get().completed());
            // Attempting abort after completion must not send ABORT
            host.abortMatch(res.matchKey(), null, true);
            assertEquals(1, terminalMsgs.size(), "Expected exactly one terminal message, got " + terminalMsgs);
            assertTrue(terminalMsgs.get(0).contains("STOP"));
        } finally {
            bot.stop(0);
        }
    }

    @Test
    void gamesLoadingGuardPreventsPoolDrainDuringLoad() throws Exception {
        DirectMatchHost host = new DirectMatchHost(
            testConfig("http://127.0.0.1:9/base/"),
            SigningKeyProvider.forTests(null),
            SsrfSafeHttpClient.forLoopbackTests(1024 * 1024),
            new SseBroadcaster(),
            Duration.ZERO
        );
        Field loadingField = DirectMatchHost.class.getDeclaredField("gamesLoading");
        loadingField.setAccessible(true);
        AtomicInteger gamesLoading = (AtomicInteger) loadingField.get(host);
        Field completedField = DirectMatchHost.class.getDeclaredField("completedSinceDrain");
        completedField.setAccessible(true);
        AtomicInteger completedSinceDrain = (AtomicInteger) completedField.get(host);
        Method maybeDrain = DirectMatchHost.class.getDeclaredMethod("maybeDrainGdlPool");
        maybeDrain.setAccessible(true);

        completedSinceDrain.set(10);
        gamesLoading.set(1);
        maybeDrain.invoke(host);
        assertEquals(10, completedSinceDrain.get(), "Pool drain must be skipped while gamesLoading > 0");
    }

    @Test
    void strikesOnlyChangeForContinuousTournamentAndUpdatePlayerPreservesMetadata() {
        BusyInMemoryStore store = new BusyInMemoryStore();
        PlayerRecord original = player("StrikeBot", "http://example.com:9147/", 1, 2);
        store.savePlayer(original);

        assertFalse(store.createPlayerIfAbsent(player("StrikeBot", "http://other.example/", 0, 0)));
        assertEquals("http://example.com:9147/", store.getPlayer("StrikeBot").orElseThrow().url());

        store.updatePlayer("StrikeBot", cur -> cur.withMatchStrikeResult(cur.strikes(), cur.pingStrikes(), cur.enabled(), 99999L));
        PlayerRecord afterUpdate = store.getPlayer("StrikeBot").orElseThrow();
        assertEquals(1, afterUpdate.strikes());
        assertEquals(2, afterUpdate.pingStrikes());
        assertEquals("avatar-key", afterUpdate.avatarObjectKey());
        assertEquals(99999L, afterUpdate.lastActiveAt());

        TiltyardScheduler scheduler = new TiltyardScheduler(
            testConfig("http://127.0.0.1:9/base/"),
            store,
            new DirectMatchHost(testConfig("http://127.0.0.1:9/base/"), SigningKeyProvider.forTests(null), new SsrfSafeHttpClient(), new SseBroadcaster(), Duration.ZERO),
            new SsrfSafeHttpClient(),
            Optional::empty
        );

        // Ad-hoc match with 0 legal moves must NOT increment strikes
        scheduler.handleMatchOutcome(new DirectMatchHost.MatchOutcome(
            "m1", "id1", "https://games.ggp.org/base/games/ticTacToe/v0/", "",
            true, false, List.of("StrikeBot"), List.of(true), List.of(0), 4, "tiltyard_requested"
        ));
        assertEquals(1, store.getPlayer("StrikeBot").orElseThrow().strikes());

        // Continuous match with 0 legal moves MUST increment strikes
        scheduler.handleMatchOutcome(new DirectMatchHost.MatchOutcome(
            "m2", "id2", "https://games.ggp.org/base/games/ticTacToe/v0/", "",
            true, false, List.of("StrikeBot"), List.of(true), List.of(0), 4, "tiltyard_continuous"
        ));
        assertEquals(2, store.getPlayer("StrikeBot").orElseThrow().strikes());
    }

    @Test
    void schedulerReleasesLeaseBeforeAwaitingMatchCompletionAndOnlySelectsCuratedGames() throws Exception {
        BusyInMemoryStore store = new BusyInMemoryStore();
        AtomicBoolean leaseHeldDuringPlay = new AtomicBoolean(true);
        CountDownLatch playStarted = new CountDownLatch(1);
        CountDownLatch allowPlay = new CountDownLatch(1);

        HttpServer bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
        bot.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).toUpperCase();
            String reply;
            if (body.startsWith("(INFO") || body.startsWith("( INFO")) {
                reply = "((name LeaseBot) (status available))";
            } else if (body.startsWith("(START ") || body.startsWith("( START ")) {
                reply = "ready";
            } else if (body.startsWith("(PLAY ") || body.startsWith("( PLAY ")) {
                playStarted.countDown();
                try {
                    allowPlay.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                leaseHeldDuringPlay.set(store.leaseHeld.get());
                reply = "go";
            } else {
                reply = "done";
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/acl");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        bot.start();

        try {
            PlayerRecord p = player("LeaseBot", botUrl, 0, 0);
            store.savePlayer(p);

            TiltyardConfig cfg = testConfig("https://games.ggp.org/base/");
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            host.setBusyStore(store);
            host.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(ONE_STEP_GAME)));

            ObjectNode uncuratedMeta = MAPPER.createObjectNode();
            uncuratedMeta.putObject("mysteryHeavyGame").put("numRoles", 2).put("version", 0);

            ObjectNode curatedMeta = MAPPER.createObjectNode();
            curatedMeta.putObject("ticTacToe").put("numRoles", 1).put("version", 0);

            TiltyardScheduler scheduler = new TiltyardScheduler(cfg, store, host, client, () -> Optional.of(curatedMeta));
            assertTrue(scheduler.selectGame(uncuratedMeta, 2).isEmpty(), "Must not pick games outside SAFE_GAME_CATEGORIES");

            Thread releaseThread = new Thread(() -> {
                try {
                    assertTrue(playStarted.await(5, TimeUnit.SECONDS));
                    // Wait briefly for start phase to finish and release lease before releasing the bot
                    for (int i = 0; i < 40 && store.leaseHeld.get(); i++) {
                        Thread.sleep(25);
                    }
                    leaseHeldDuringPlay.set(store.leaseHeld.get());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    allowPlay.countDown();
                }
            });
            releaseThread.start();

            TiltyardScheduler.RoundResult result = scheduler.runSchedulingRound(true, Duration.ofSeconds(10));
            releaseThread.join(5000);
            assertEquals("scheduled", result.status(), "Expected scheduled, got: " + result.message());
            assertFalse(leaseHeldDuringPlay.get(), "Scheduling lease must be released before awaiting match completion");
        } finally {
            bot.stop(0);
        }
    }
}
