package org.ggp.tiltyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.factory.GdlFactory;
import org.ggp.base.util.gdl.grammar.Gdl;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;
import org.ggp.base.util.symbol.factory.SymbolFactory;
import org.ggp.base.util.symbol.grammar.SymbolList;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.security.OidcTokenVerifier;
import org.ggp.cloud.sse.SseBroadcaster;
import org.junit.jupiter.api.Test;

class TiltyardWorkerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String GAME_URL = "https://games.ggp.org/base/games/sixStep/v0/";
    private static final String SIX_STEP_GAME = """
        (role hero)
        (init (step 0))
        (<= (legal hero go) (true (step 0)))
        (<= (legal hero go) (true (step 1)))
        (<= (legal hero go) (true (step 2)))
        (<= (legal hero go) (true (step 3)))
        (<= (legal hero go) (true (step 4)))
        (<= (legal hero go) (true (step 5)))
        (<= (next (step 1)) (true (step 0)))
        (<= (next (step 2)) (true (step 1)))
        (<= (next (step 3)) (true (step 2)))
        (<= (next (step 4)) (true (step 3)))
        (<= (next (step 5)) (true (step 4)))
        (<= (next (step 6)) (true (step 5)))
        (<= terminal (true (step 6)))
        (<= (goal hero 100) (true (step 6)))
        """;

    private static TiltyardConfig workerConfig(String matchesUrl, int maxActive, long midMatchPublishIntervalMs) {
        return new TiltyardConfig(
            0, "test-project", "https://games.ggp.org/base/", matchesUrl, "http://127.0.0.1:9",
            "test-avatars", "test-secret", false, "https://worker.example.com", Set.of("worker@test.iam.gserviceaccount.com"),
            false, 10, Set.of("https://tiltyard.ggp.org"), 180, 60, 1, "/nonexistent", Set.of(),
            "", "", "", "", "", "",
            "worker", "us-central1", "tiltyard-matches", "https://worker.example.com", "worker@test.iam.gserviceaccount.com",
            480, 15, 4, maxActive, midMatchPublishIntervalMs
        );
    }

    private static PlayerRecord player(String name, String url, boolean enabled) {
        return new PlayerRecord(
            name, url, enabled, true, false, "GDLv1", "", "", "", "", "US",
            "available", "", "", 0, 0, "", "", "", Set.of("dev@example.com"),
            Set.of("uid-1"), System.currentTimeMillis()
        );
    }

    private static final class WorkerMemoryStore implements TiltyardStore {
        final Map<String, PlayerRecord> players = new ConcurrentHashMap<>();
        final Map<String, String> busyMarkers = new ConcurrentHashMap<>();
        final Map<String, Long> busyExpires = new ConcurrentHashMap<>();
        final Map<String, MatchCheckpoint> checkpoints = new ConcurrentHashMap<>();
        final AtomicInteger listPlayersCalls = new AtomicInteger();
        final AtomicInteger listEnabledPlayersCalls = new AtomicInteger();
        final boolean forbidListPlayers;
        SchedulerState scheduler = new SchedulerState(false, false);
        String leaseOwner = "";
        long leaseExpiresAtMs = 0L;

        WorkerMemoryStore(boolean forbidListPlayers) {
            this.forbidListPlayers = forbidListPlayers;
        }

        @Override
        public List<PlayerRecord> listPlayers() {
            listPlayersCalls.incrementAndGet();
            if (forbidListPlayers) {
                throw new AssertionError("Scheduler must call listEnabledPlayers(), not listPlayers()");
            }
            return List.copyOf(players.values());
        }

        @Override
        public List<PlayerRecord> listEnabledPlayers() {
            listEnabledPlayersCalls.incrementAndGet();
            return players.values().stream().filter(PlayerRecord::enabled).toList();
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
        public void saveMatchCheckpoint(MatchCheckpoint checkpoint) {
            checkpoints.put(checkpoint.matchKey(), checkpoint);
        }

        @Override
        public Optional<MatchCheckpoint> getMatchCheckpoint(String matchKey) {
            return Optional.ofNullable(checkpoints.get(matchKey));
        }

        @Override
        public void deleteMatchCheckpoint(String matchKey) {
            checkpoints.remove(matchKey);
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
            return true;
        }

        @Override
        public synchronized boolean renewSchedulingLease(String ownerId, long nowMs, long ttlMs) {
            if (!ownerId.equals(leaseOwner)) return false;
            leaseExpiresAtMs = nowMs + ttlMs;
            return true;
        }

        @Override
        public synchronized void releaseSchedulingLease(String ownerId) {
            if (ownerId.equals(leaseOwner)) {
                leaseOwner = "";
                leaseExpiresAtMs = 0L;
            }
        }
    }

    private static final class RecordingDispatcher implements MatchTaskDispatcher {
        final List<MatchRunTask> runTasks = new CopyOnWriteArrayList<>();
        final List<int[]> continuations = new CopyOnWriteArrayList<>();
        final List<String> continuationKeys = new CopyOnWriteArrayList<>();
        final List<Duration> scheduledDelays = new CopyOnWriteArrayList<>();
        final AtomicBoolean failEnqueue = new AtomicBoolean(false);

        @Override
        public void enqueueMatchRun(MatchRunTask task) {
            if (failEnqueue.get()) {
                throw new IllegalStateException("simulated queue failure");
            }
            runTasks.add(task);
        }

        @Override
        public void enqueueMatchContinuation(String matchKey, int continuationSeq) {
            continuationKeys.add(matchKey);
            continuations.add(new int[] { continuationSeq });
        }

        @Override
        public void scheduleNextRound(Duration delay) {
            scheduledDelays.add(delay);
        }
    }

    /**
     * Spawns a loopback GGP bot that understands scrambled rules received in START
     * and replies with the real scrambled legal move on every PLAY (slowed slightly
     * so chunk deadlines reliably fire between turns).
     */
    private static HttpServer startScrambledBot(long playSleepMs, List<String> terminalMessages, AtomicInteger playCount) throws Exception {
        HttpServer bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Map<String, StateMachine> machines = new ConcurrentHashMap<>();
        Map<String, MachineState> states = new ConcurrentHashMap<>();
        Map<String, Role> roles = new ConcurrentHashMap<>();
        bot.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
            String upper = body.toUpperCase();
            String reply = "done";
            try {
                if (upper.startsWith("(INFO") || upper.startsWith("( INFO")) {
                    reply = "((name ScrambledBot) (status available))";
                } else if (upper.startsWith("(START") || upper.startsWith("( START")) {
                    SymbolList list = (SymbolList) SymbolFactory.create(body);
                    String matchId = list.get(1).toString();
                    String roleSym = list.get(2).toString();
                    SymbolList rulesList = (SymbolList) list.get(3);
                    List<Gdl> rules = new ArrayList<>();
                    for (int i = 0; i < rulesList.size(); i++) {
                        rules.add(GdlFactory.create(rulesList.get(i).toString()));
                    }
                    StateMachine sm = new ProverStateMachine();
                    sm.initialize(rules);
                    machines.put(matchId, sm);
                    states.put(matchId, sm.getInitialState());
                    Role myRole = sm.getRoles().stream()
                        .filter(r -> r.toString().equals(roleSym))
                        .findFirst().orElse(sm.getRoles().get(0));
                    roles.put(matchId, myRole);
                    reply = "ready";
                } else if (upper.startsWith("(PLAY") || upper.startsWith("( PLAY")) {
                    if (playSleepMs > 0) {
                        Thread.sleep(playSleepMs);
                    }
                    playCount.incrementAndGet();
                    SymbolList list = (SymbolList) SymbolFactory.create(body);
                    String matchId = list.get(1).toString();
                    StateMachine sm = machines.get(matchId);
                    Role myRole = roles.get(matchId);
                    MachineState state = states.get(matchId);
                    if (!list.get(2).toString().equalsIgnoreCase("nil")) {
                        SymbolList moveList = (SymbolList) list.get(2);
                        List<Move> moves = new ArrayList<>();
                        for (int i = 0; i < moveList.size(); i++) {
                            moves.add(sm.getMoveFromTerm(GdlFactory.createTerm(moveList.get(i))));
                        }
                        state = sm.getNextState(state, moves);
                        states.put(matchId, state);
                    }
                    List<Move> legal = sm.getLegalMoves(state, myRole);
                    reply = legal.get(0).toString();
                } else if (upper.startsWith("(STOP") || upper.startsWith("( STOP")
                    || upper.startsWith("(ABORT") || upper.startsWith("( ABORT")) {
                    terminalMessages.add(body);
                    reply = "done";
                }
            } catch (Exception e) {
                reply = "error: " + e.getMessage();
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/acl");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        bot.start();
        return bot;
    }

    private static HttpServer startMockMatchesServer(List<Map<String, String>> receivedPublishes) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = new HashMap<>();
            for (String pair : form.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    params.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
                    );
                }
            }
            receivedPublishes.add(params);
            byte[] resp = "mock-match-key-123\n".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        srv.start();
        return srv;
    }

    @Test
    void schedulerUsesEnabledOnlyFilterDispatchesSimultaneouslyAndPreventsRandomOverlap() throws Exception {
        List<String> terminalMsgs = new CopyOnWriteArrayList<>();
        AtomicInteger playCount = new AtomicInteger();
        HttpServer bot = startScrambledBot(0, terminalMsgs, playCount);
        try {
            String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
            WorkerMemoryStore store = new WorkerMemoryStore(true);
            store.savePlayer(player("P1", botUrl, true));
            store.savePlayer(player("P2", botUrl, true));
            store.savePlayer(player("P3", botUrl, true));
            store.savePlayer(player("P4", botUrl, true));
            store.savePlayer(player("DisabledBot", botUrl, false));

            TiltyardConfig cfg = workerConfig("http://127.0.0.1:9/", 5, 0L);
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            host.setBusyStore(store);

            JsonNode metadata = MAPPER.readTree("{\"ticTacToe\":{\"numRoles\":2,\"version\":0}}");
            TiltyardScheduler scheduler = new TiltyardScheduler(cfg, store, host, client, () -> Optional.of(metadata));
            RecordingDispatcher dispatcher = new RecordingDispatcher();
            scheduler.setTaskDispatcher(dispatcher);

            TiltyardScheduler.RoundResult res = scheduler.runSchedulingRound(true, Duration.ofSeconds(10));
            assertEquals("dispatched", res.status());
            assertEquals(2, dispatcher.runTasks.size());
            assertEquals(0, store.listPlayersCalls.get());
            assertEquals(1, store.listEnabledPlayersCalls.get());
            assertEquals(4, store.listBusyPlayerNames(System.currentTimeMillis()).size());

            // Now mark 2 players busy, leave 1 enabled player free -> must return idle instead of Webplayer vs Random
            store.players.remove("P4");
            store.busyMarkers.clear();
            store.busyExpires.clear();
            store.tryMarkPlayerBusy("P1", "active-m1", System.currentTimeMillis(), 60_000L);
            store.tryMarkPlayerBusy("P2", "active-m1", System.currentTimeMillis(), 60_000L);
            dispatcher.runTasks.clear();
            TiltyardScheduler.RoundResult busyRes = scheduler.runSchedulingRound(true, Duration.ofSeconds(10));
            assertEquals("idle", busyRes.status());
            assertEquals(0, dispatcher.runTasks.size());

            // Enqueue failure must roll back busy markers cleanly
            store.busyMarkers.clear();
            store.busyExpires.clear();
            dispatcher.failEnqueue.set(true);
            TiltyardScheduler.RoundResult failRes = scheduler.runSchedulingRound(true, Duration.ofSeconds(10));
            assertEquals("idle", failRes.status());
            assertTrue(store.listBusyPlayerNames(System.currentTimeMillis()).isEmpty());
        } finally {
            bot.stop(0);
        }
    }

    @Test
    void warmContinuationCompletesScrambledMultiStepMatchAndSchedulesNextRound() throws Exception {
        List<String> terminalMsgs = new CopyOnWriteArrayList<>();
        AtomicInteger playCount = new AtomicInteger();
        List<Map<String, String>> publishes = new CopyOnWriteArrayList<>();
        HttpServer bot = startScrambledBot(25, terminalMsgs, playCount);
        HttpServer matches = startMockMatchesServer(publishes);
        try {
            String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
            String matchesUrl = "http://127.0.0.1:" + matches.getAddress().getPort() + "/";
            WorkerMemoryStore store = new WorkerMemoryStore(false);
            PlayerRecord p1 = player("HeroBot", botUrl, true);
            store.savePlayer(p1);
            store.tryMarkPlayerBusy("HeroBot", "warm-key-1", System.currentTimeMillis(), 60_000L);

            TiltyardConfig cfg = workerConfig(matchesUrl, 5, 0L);
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            host.setBusyStore(store);
            RecordingDispatcher dispatcher = new RecordingDispatcher();
            host.setTaskDispatcher(dispatcher);
            host.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

            MatchTaskDispatcher.MatchRunTask task = new MatchTaskDispatcher.MatchRunTask(
                "warm-key-1", GAME_URL, List.of("tiltyard://HeroBot"), -1, 5, 5, "tiltyard_continuous"
            );
            DirectMatchHost.ChunkRunResult result = host.runScheduledMatchChunk(task, List.of(p1), Duration.ofMillis(1));
            int hops = 0;
            while ("handed_off".equals(result.status()) && hops < 12) {
                hops++;
                assertFalse(host.isMatchActive("warm-key-1"));
                assertTrue(store.getMatchCheckpoint("warm-key-1").isPresent());
                int seq = dispatcher.continuations.get(dispatcher.continuations.size() - 1)[0];
                result = host.continueScheduledMatchChunk("warm-key-1", seq, Duration.ofMillis(1));
            }
            assertTrue(hops >= 1, "Expected at least one warm continuation handoff");
            assertEquals("completed", result.status());
            assertEquals(6, result.step());
            assertEquals(1, terminalMsgs.size());
            assertTrue(terminalMsgs.get(0).toUpperCase().replaceAll("\\s+", " ").startsWith("( STOP")
                || terminalMsgs.get(0).toUpperCase().startsWith("(STOP"));
            assertTrue(store.getMatchCheckpoint("warm-key-1").isEmpty());
            assertTrue(store.listBusyPlayerNames(System.currentTimeMillis()).isEmpty());
            assertEquals(List.of(Duration.ofSeconds(15)), dispatcher.scheduledDelays);
            // Duplicate run task after completion must be idempotent
            assertEquals("already_handled", host.runScheduledMatchChunk(task, List.of(p1), Duration.ofSeconds(5)).status());
        } finally {
            bot.stop(0);
            matches.stop(0);
        }
    }

    @Test
    void coldCrossInstanceFailoverPreservesScramblerAndSpectatorAuthToken() throws Exception {
        List<String> terminalMsgs = new CopyOnWriteArrayList<>();
        AtomicInteger playCount = new AtomicInteger();
        List<Map<String, String>> publishes = new CopyOnWriteArrayList<>();
        HttpServer bot = startScrambledBot(25, terminalMsgs, playCount);
        HttpServer matches = startMockMatchesServer(publishes);
        try {
            String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
            String matchesUrl = "http://127.0.0.1:" + matches.getAddress().getPort() + "/";
            WorkerMemoryStore sharedStore = new WorkerMemoryStore(false);
            PlayerRecord p1 = player("HeroBot", botUrl, true);
            sharedStore.savePlayer(p1);
            sharedStore.tryMarkPlayerBusy("HeroBot", "cold-key-1", System.currentTimeMillis(), 60_000L);

            TiltyardConfig cfg = workerConfig(matchesUrl, 5, 0L);
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);

            DirectMatchHost host1 = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            host1.setBusyStore(sharedStore);
            RecordingDispatcher d1 = new RecordingDispatcher();
            host1.setTaskDispatcher(d1);
            host1.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

            MatchTaskDispatcher.MatchRunTask task = new MatchTaskDispatcher.MatchRunTask(
                "cold-key-1", GAME_URL, List.of("tiltyard://HeroBot"), -1, 5, 5, "tiltyard_continuous"
            );
            DirectMatchHost.ChunkRunResult r1 = host1.runScheduledMatchChunk(task, List.of(p1), Duration.ofMillis(1));
            assertEquals("handed_off", r1.status());
            MatchCheckpoint cp = sharedStore.getMatchCheckpoint("cold-key-1").orElseThrow();
            String originalToken = cp.spectatorAuthToken();
            assertNotEquals("", originalToken);

            // Simulate host1 crashing/restarting: create a brand-new host2 sharing only Datastore
            DirectMatchHost host2 = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            host2.setBusyStore(sharedStore);
            RecordingDispatcher d2 = new RecordingDispatcher();
            host2.setTaskDispatcher(d2);
            host2.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

            // Stale seq must be rejected cleanly as "stale"
            assertEquals("stale", host2.continueScheduledMatchChunk("cold-key-1", cp.continuationSeq() + 99, Duration.ofSeconds(5)).status());

            // Valid seq reconstructs Match + deterministic MappingGdlScrambler and finishes cleanly
            DirectMatchHost.ChunkRunResult r2 = host2.continueScheduledMatchChunk("cold-key-1", cp.continuationSeq(), Duration.ofSeconds(10));
            assertEquals("completed", r2.status());
            assertEquals(6, r2.step());
            assertEquals(1, terminalMsgs.size());
            assertTrue(terminalMsgs.get(0).toUpperCase().replaceAll("\\s+", " ").startsWith("( STOP")
                || terminalMsgs.get(0).toUpperCase().startsWith("(STOP"));
            assertTrue(sharedStore.getMatchCheckpoint("cold-key-1").isEmpty());
            assertTrue(sharedStore.listBusyPlayerNames(System.currentTimeMillis()).isEmpty());
            assertEquals(List.of(Duration.ofSeconds(15)), d2.scheduledDelays);

            // Wait briefly for async START publish to settle and assert all publishes shared the exact same AUTH token
            Thread.sleep(150);
            assertTrue(publishes.size() >= 2);
            for (Map<String, String> p : publishes) {
                assertEquals(originalToken, p.get("AUTH"));
            }
            // Final publish must contain zero illegal moves and all 6 steps
            JsonNode finalJson = MAPPER.readTree(publishes.get(publishes.size() - 1).get("DATA"));
            assertTrue(finalJson.path("isCompleted").asBoolean());
            assertEquals(6, finalJson.path("moves").size());
            String errorsText = finalJson.path("errors").toString();
            assertFalse(errorsText.contains("IL"), "Unexpected illegal move after cold failover: " + errorsText);
        } finally {
            bot.stop(0);
            matches.stop(0);
        }
    }

    @Test
    void midMatchPublishThrottlingPublishesStartAndFinalOnly() throws Exception {
        List<String> terminalMsgs = new CopyOnWriteArrayList<>();
        AtomicInteger playCount = new AtomicInteger();
        List<Map<String, String>> publishes = new CopyOnWriteArrayList<>();
        HttpServer bot = startScrambledBot(0, terminalMsgs, playCount);
        HttpServer matches = startMockMatchesServer(publishes);
        try {
            String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
            String matchesUrl = "http://127.0.0.1:" + matches.getAddress().getPort() + "/";
            WorkerMemoryStore store = new WorkerMemoryStore(false);
            PlayerRecord p1 = player("HeroBot", botUrl, true);
            store.savePlayer(p1);

            TiltyardConfig cfg = workerConfig(matchesUrl, 5, 60_000L);
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
            DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
            host.setBusyStore(store);
            host.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

            MatchTaskDispatcher.MatchRunTask task = new MatchTaskDispatcher.MatchRunTask(
                "throttle-key-1", GAME_URL, List.of("tiltyard://HeroBot"), -1, 5, 5, "tiltyard_continuous"
            );
            DirectMatchHost.ChunkRunResult res = host.runScheduledMatchChunk(task, List.of(p1), Duration.ofSeconds(10));
            assertEquals("completed", res.status());
            Thread.sleep(200);
            assertEquals(2, publishes.size(), "Expected only START publish and terminal STOP publish");
            JsonNode finalJson = MAPPER.readTree(publishes.get(publishes.size() - 1).get("DATA"));
            assertTrue(finalJson.path("isCompleted").asBoolean());
            assertEquals(6, finalJson.path("moves").size());
        } finally {
            bot.stop(0);
            matches.stop(0);
        }
    }

    @Test
    void capacityLimitThrowsAndWorkerModeRestrictsRoutesAndEnforcesOidc() throws Exception {
        WorkerMemoryStore store = new WorkerMemoryStore(false);
        TiltyardConfig cfg = workerConfig("http://127.0.0.1:9/", 1, 0L);
        SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
        DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
        host.setBusyStore(store);
        host.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

        // Occupy the single active slot with a human match
        host.startMatchWithGame(
            new DirectMatchHost.StartMatchRequest(GAME_URL, List.of("human"), -1, 5, 5, "tiltyard_requested"),
            GAME_URL,
            Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)),
            List.of()
        );
        assertThrows(DirectMatchHost.CapacityExceededException.class, () ->
            host.runScheduledMatchChunk(
                new MatchTaskDispatcher.MatchRunTask("over-cap", GAME_URL, List.of("human"), -1, 5, 5, "tiltyard_continuous"),
                List.of(),
                Duration.ofSeconds(5)
            )
        );

        // Worker HTTP surface checks (oidcVerifier = null -> 403)
        TiltyardServer server = new TiltyardServer(
            cfg, store, SigningKeyProvider.forTests(null), null, null, null,
            client, client, new SseBroadcaster(), host, null, null, new RecordingDispatcher()
        );
        var app = server.createApp();
        app.start(0);
        try {
            String base = "http://127.0.0.1:" + app.port();
            HttpClient http = HttpClient.newHttpClient();

            HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, health.statusCode());
            JsonNode healthJson = MAPPER.readTree(health.body());
            assertEquals("worker", healthJson.path("serviceMode").asText());
            assertEquals("disabled", healthJson.path("sessionKeySource").asText());

            HttpResponse<String> warmup = http.send(
                HttpRequest.newBuilder(URI.create(base + "/_ah/warmup")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, warmup.statusCode());

            HttpResponse<String> run = http.send(
                HttpRequest.newBuilder(URI.create(base + "/internal/matches/run"))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, run.statusCode());

            HttpResponse<String> cont = http.send(
                HttpRequest.newBuilder(URI.create(base + "/internal/matches/continue"))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, cont.statusCode());

            HttpResponse<String> ui = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/matches")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, ui.statusCode());
        } finally {
            app.stop();
        }
    }

    @Test
    void workerRejectsInvalidBearerTokenWith401() throws Exception {
        WorkerMemoryStore store = new WorkerMemoryStore(false);
        TiltyardConfig cfg = workerConfig("http://127.0.0.1:9/", 5, 0L);
        SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);
        DirectMatchHost host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, new SseBroadcaster(), Duration.ZERO);
        OidcTokenVerifier verifier = new OidcTokenVerifier("https://worker.example.com", Set.of("worker@test.iam.gserviceaccount.com"));
        TiltyardServer server = new TiltyardServer(
            cfg, store, SigningKeyProvider.forTests(null), null, null, null,
            client, client, new SseBroadcaster(), host, null, verifier, new RecordingDispatcher()
        );
        var app = server.createApp();
        app.start(0);
        try {
            String base = "http://127.0.0.1:" + app.port();
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> run = http.send(
                HttpRequest.newBuilder(URI.create(base + "/internal/matches/run"))
                    .header("Authorization", "Bearer not-a-real-jwt")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, run.statusCode());
        } finally {
            app.stop();
        }
    }

    @Test
    void workerShutdownCheckpointsAndContinuesInsteadOfAborting() throws Exception {
        List<String> terminalMsgs = new CopyOnWriteArrayList<>();
        AtomicInteger playCount = new AtomicInteger();
        List<Map<String, String>> publishes = new CopyOnWriteArrayList<>();
        HttpServer bot = startScrambledBot(120, terminalMsgs, playCount);
        HttpServer matches = startMockMatchesServer(publishes);
        try {
            String botUrl = "http://127.0.0.1:" + bot.getAddress().getPort() + "/";
            String matchesUrl = "http://127.0.0.1:" + matches.getAddress().getPort() + "/";
            WorkerMemoryStore sharedStore = new WorkerMemoryStore(false);
            PlayerRecord p1 = player("HeroBot", botUrl, true);
            sharedStore.savePlayer(p1);
            sharedStore.tryMarkPlayerBusy("HeroBot", "shutdown-key-1", System.currentTimeMillis(), 60_000L);

            TiltyardConfig cfg = workerConfig(matchesUrl, 3, 0L);
            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(1024 * 1024);

            SseBroadcaster sse1 = new SseBroadcaster();
            DirectMatchHost host1 = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, sse1, Duration.ZERO);
            host1.setBusyStore(sharedStore);
            RecordingDispatcher d1 = new RecordingDispatcher();
            host1.setTaskDispatcher(d1);
            host1.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

            MatchTaskDispatcher.MatchRunTask task = new MatchTaskDispatcher.MatchRunTask(
                "shutdown-key-1", GAME_URL, List.of("tiltyard://HeroBot"), -1, 5, 5, "tiltyard_continuous"
            );
            java.util.concurrent.atomic.AtomicReference<Throwable> chunkError = new java.util.concurrent.atomic.AtomicReference<>();
            Thread chunkThread = new Thread(() -> {
                try {
                    host1.runScheduledMatchChunk(task, List.of(p1), Duration.ofSeconds(30));
                } catch (Throwable t) {
                    chunkError.set(t);
                }
            });
            chunkThread.start();

            // Wait until START succeeded and at least one PLAY request is in flight
            long deadline = System.currentTimeMillis() + 5_000L;
            while (playCount.get() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(playCount.get() >= 1, "Expected match to have started and sent PLAY");

            // Trigger worker graceful shutdown -> must checkpoint & enqueue continuation, NOT abort or clear busy marker
            host1.shutdownGracefully(Duration.ofSeconds(2));
            chunkThread.join(5_000L);
            assertEquals(null, chunkError.get(), "chunkThread must exit cleanly on shutdown");
            assertEquals(0, sse1.topicCount(), "Worker mode must not retain SSE topics when unsubscribed");

            assertFalse(d1.continuations.isEmpty(), "Shutdown must enqueue a continuation task");
            MatchCheckpoint cp = sharedStore.getMatchCheckpoint("shutdown-key-1").orElseThrow();
            assertTrue(sharedStore.listBusyPlayerNames(System.currentTimeMillis()).contains("HeroBot"), "Busy marker must stay held for resumed worker");
            assertTrue(terminalMsgs.stream().noneMatch(m -> m.toLowerCase().contains("abort")), "Must not send ABORT to bot on checkpointed shutdown");

            // Resume on a brand-new worker instance sharing only Datastore
            SseBroadcaster sse2 = new SseBroadcaster();
            DirectMatchHost host2 = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), client, sse2, Duration.ZERO);
            host2.setBusyStore(sharedStore);
            RecordingDispatcher d2 = new RecordingDispatcher();
            host2.setTaskDispatcher(d2);
            host2.setGameLoaderForTest(url -> Game.createEphemeralGame(Game.preprocessRulesheet(SIX_STEP_GAME)));

            DirectMatchHost.ChunkRunResult resumed = host2.continueScheduledMatchChunk("shutdown-key-1", cp.continuationSeq(), Duration.ofSeconds(15));
            assertEquals("completed", resumed.status());
            assertEquals(0, sse2.topicCount(), "Resumed worker must not retain SSE topics when unsubscribed");
            assertTrue(terminalMsgs.stream().anyMatch(m -> m.toLowerCase().contains("stop")), "Resumed match must send STOP on completion");
            assertFalse(publishes.isEmpty(), "Expected final match publish");
            external.JSON.JSONObject publishedJson = new external.JSON.JSONObject(publishes.get(publishes.size() - 1).get("DATA"));
            assertEquals(7, publishedJson.getJSONArray("states").length(), "Compacted worker history must preserve initial state + all 6 steps");
            assertEquals(7, publishedJson.getJSONArray("stateTimes").length(), "Compacted worker history must preserve all stateTimes");
            assertEquals(6, publishedJson.getJSONArray("moves").length(), "Must preserve all 6 moves");
        } finally {
            bot.stop(0);
            matches.stop(0);
        }
    }
}
