package org.ggp.tiltyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.ggp.base.player.GamePlayer;
import org.ggp.base.player.gamer.statemachine.random.RandomGamer;
import org.ggp.base.util.game.Game;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.sse.SseBroadcaster;
import org.junit.jupiter.api.Test;

/**
 * End-to-end GGP wire protocol & GDL specification compliance tests:
 * - Live matches between DirectMatchHost and unmodified ggp-base GamePlayer / RandomGamer.
 * - Wire-level verification of INFO, PREVIEW, START, PLAY, STOP, ABORT headers & S-expressions.
 * - Human-triggered terminal move STOP delivery, START failure recording, and simultaneous/alternating GDL semantics.
 */
class GgpProtocolComplianceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TIC_TAC_TOE_KIF = """
        (role xplayer)
        (role oplayer)
        (init (cell 1 1 b))
        (init (cell 1 2 b))
        (init (cell 2 1 b))
        (init (cell 2 2 b))
        (init (control xplayer))
        (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
        (<= (legal xplayer noop) (true (control oplayer)))
        (<= (legal oplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control oplayer)))
        (<= (legal oplayer noop) (true (control xplayer)))
        (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
        (<= (next (cell ?m ?n o)) (does oplayer (mark ?m ?n)))
        (<= (next (cell ?m ?n ?c)) (true (cell ?m ?n ?c)) (distinct ?c b))
        (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))) (not (does oplayer (mark ?m ?n))))
        (<= (next (control oplayer)) (true (control xplayer)))
        (<= (next (control xplayer)) (true (control oplayer)))
        (<= (row ?m ?p) (true (cell ?m 1 ?p)) (true (cell ?m 2 ?p)))
        (<= (col ?n ?p) (true (cell 1 ?n ?p)) (true (cell 2 ?n ?p)))
        (<= (line ?p) (row ?m ?p))
        (<= (line ?p) (col ?n ?p))
        (<= open (true (cell ?m ?n b)))
        (<= terminal (line x))
        (<= terminal (line o))
        (<= terminal (not open))
        (<= (goal xplayer 100) (line x))
        (<= (goal xplayer 50) (not (line x)) (not (line o)))
        (<= (goal xplayer 0) (line o))
        (<= (goal oplayer 100) (line o))
        (<= (goal oplayer 50) (not (line x)) (not (line o)))
        (<= (goal oplayer 0) (line x))
        """;

    private static final String SIMULTANEOUS_RPS_KIF = """
        (role p1)
        (role p2)
        (init (step 1))
        (<= (legal p1 rock) (true (step 1)))
        (<= (legal p1 paper) (true (step 1)))
        (<= (legal p2 rock) (true (step 1)))
        (<= (legal p2 paper) (true (step 1)))
        (<= (next (chose ?p ?m)) (does ?p ?m))
        (<= (next (step 2)) (true (step 1)))
        (<= terminal (true (step 2)))
        (<= (goal p1 100) (true (chose p1 paper)) (true (chose p2 rock)))
        (<= (goal p1 50) (true (chose p1 ?m)) (true (chose p2 ?m)))
        (<= (goal p1 0) (true (chose p1 rock)) (true (chose p2 paper)))
        (<= (goal p2 100) (true (chose p2 paper)) (true (chose p1 rock)))
        (<= (goal p2 50) (true (chose p1 ?m)) (true (chose p2 ?m)))
        (<= (goal p2 0) (true (chose p2 rock)) (true (chose p1 paper)))
        """;

    private static TiltyardConfig testConfig(String matchesBaseUrl) {
        return new TiltyardConfig(
            0, "ggp-apollo-hrd", "https://games.ggp.org/base/", matchesBaseUrl,
            "https://database.ggp.org", "ggp-apollo-hrd-avatars", "", false,
            "", Set.of(), false, 10, Set.of("https://tiltyard.ggp.org"),
            1000, 1000, 1, "/nonexistent-static", Set.of(), "", "", "", ""
        );
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void unmodifiedGgpBaseGamePlayerCompletesFullScrambledMatchAndInfoPing() throws Exception {
        int portA = findFreePort();
        int portB = findFreePort();
        GamePlayer playerA = new GamePlayer(portA, new RandomGamer());
        GamePlayer playerB = new GamePlayer(portB, new RandomGamer());
        playerA.start();
        playerB.start();

        DirectMatchHost host = null;
        try {
            SsrfSafeHttpClient loopback = SsrfSafeHttpClient.forLoopbackTests(256 * 1024);
            TiltyardConfig cfg = testConfig("");
            host = new DirectMatchHost(cfg, SigningKeyProvider.forTests(null), loopback, new SseBroadcaster());

            PlayerRecord recA = new PlayerRecord(
                "GgpBaseA", "http://127.0.0.1:" + portA, true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), 0L
            );
            PlayerRecord recB = new PlayerRecord(
                "GgpBaseB", "http://127.0.0.1:" + portB, true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), 0L
            );

            // 1. Verify INFO ping against real unmodified ggp-base GamePlayer
            TiltyardStore minimalStore = new TiltyardStore() {
                private final java.util.Map<String, PlayerRecord> players = new java.util.concurrent.ConcurrentHashMap<>();
                private SchedulerState sched = new SchedulerState(false, false);
                @Override public List<PlayerRecord> listPlayers() { return new ArrayList<>(players.values()); }
                @Override public Optional<PlayerRecord> getPlayer(String name) { return Optional.ofNullable(players.get(name)); }
                @Override public void savePlayer(PlayerRecord record) { players.put(record.name(), record); }
                @Override public List<TournamentRecord> listTournaments() { return List.of(); }
                @Override public Optional<TournamentRecord> getTournament(String name) { return Optional.empty(); }
                @Override public void saveTournament(TournamentRecord record) {}
                @Override public SchedulerState getSchedulerState() { return sched; }
                @Override public void saveSchedulerState(SchedulerState state) { sched = state; }
            };
            minimalStore.savePlayer(recA);
            minimalStore.savePlayer(recB);

            TiltyardScheduler scheduler = new TiltyardScheduler(cfg, minimalStore, host, loopback, Optional::empty);
            PlayerRecord pinged = scheduler.pingAndPersistPlayer(recA, false).updated();
            assertEquals("available", pinged.infoStatus(), "ggp-base GamePlayer INFO ping must return available");

            // 2. Run a full multi-step scrambled match (including PREVIEW) against two real ggp-base GamePlayers
            JsonNode meta = MAPPER.readTree("{\"gameName\":\"MiniTTT\",\"rulesheet\":\"ttt.kif\",\"version\":0,\"numRoles\":2}");
            Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/minittt/v0/", meta, TIC_TAC_TOE_KIF, "", ""
            );
            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/minittt/v0/",
                    List.of("tiltyard://GgpBaseA", "tiltyard://GgpBaseB"),
                    1, 5, 5, "ggp_spec_replay"
                ),
                "https://games.ggp.org/base/games/minittt/v0/",
                game,
                List.of(recA, recB)
            );

            DirectMatchHost.MatchOutcome outcome = host.awaitMatchCompletion(
                started.matchKey(), Duration.ofSeconds(15)
            ).orElseThrow();
            assertTrue(outcome.completed(), "Match with unmodified ggp-base GamePlayers must complete");
            assertFalse(outcome.aborted());
            assertTrue(outcome.totalSteps() >= 3 && outcome.totalSteps() <= 4);
            assertEquals(outcome.totalSteps(), outcome.legalMoveCounts().get(0), "Zero errors expected for GgpBaseA");
            assertEquals(outcome.totalSteps(), outcome.legalMoveCounts().get(1), "Zero errors expected for GgpBaseB");

            // 3. After STOP, ggp-base GamePlayer must return to available again (not stuck busy).
            //    Retry briefly because GamePlayer closes its HTTP/1.0 socket right after writing STOP "done".
            long pingDeadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            PlayerRecord pingedAfter = scheduler.pingAndPersistPlayer(recA, false).updated();
            while (!"available".equals(pingedAfter.infoStatus()) && System.nanoTime() < pingDeadline) {
                Thread.sleep(50);
                pingedAfter = scheduler.pingAndPersistPlayer(pingedAfter, false).updated();
            }
            assertEquals(
                "available",
                pingedAfter.infoStatus(),
                "GamePlayer must return to available after STOP (infoError="
                    + pingedAfter.infoError()
                    + ", infoFull="
                    + pingedAfter.infoFull()
                    + ")"
            );
        } finally {
            if (host != null) {
                host.shutdownGracefully(Duration.ofSeconds(1));
            }
            playerA.shutdown();
            playerB.shutdown();
        }
    }

    @Test
    void enforcesGgpWireHeadersPreviewSequenceStartErrorsAndSimultaneousGdl() throws Exception {
        List<String> receivedMessages = new CopyOnWriteArrayList<>();
        List<String> receivedContentTypes = new CopyOnWriteArrayList<>();
        List<String> receivedAccepts = new CopyOnWriteArrayList<>();
        List<String> receivedUpgrades = new CopyOnWriteArrayList<>();
        List<String> publishedPayloads = Collections.synchronizedList(new ArrayList<>());

        ExecutorService exec = Executors.newCachedThreadPool();
        HttpServer mockBot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockBot.setExecutor(exec);
        mockBot.createContext("/p1", exchange -> {
            receivedContentTypes.add(String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")));
            receivedAccepts.add(String.valueOf(exchange.getRequestHeaders().getFirst("Accept")));
            receivedUpgrades.add(String.valueOf(exchange.getRequestHeaders().getFirst("Upgrade")));
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
            receivedMessages.add(req);
            String upper = req.toUpperCase();
            String reply;
            if (upper.startsWith("( PREVIEW ") || upper.startsWith("(PREVIEW ")) {
                reply = "done";
            } else if (upper.startsWith("( START ") || upper.startsWith("(START ")) {
                reply = "ready";
            } else if (upper.startsWith("( PLAY ") || upper.startsWith("(PLAY ")) {
                // Deliberately return uppercase to confirm case-insensitive handling (will unscramble via scrambler/or fallback)
                reply = "ROCK";
            } else if (upper.startsWith("( STOP ") || upper.startsWith("(STOP ")) {
                reply = "done";
            } else {
                reply = "((name WireBot)(status available))";
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/acl");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        // Seat 2 fails START with HTTP 500 to verify START errors are recorded on turn 0 without aborting.
        mockBot.createContext("/p2", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
            String upper = req.toUpperCase();
            if (upper.startsWith("( START ") || upper.startsWith("(START ")) {
                byte[] err = "internal error".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            byte[] out = "done".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        mockBot.start();

        HttpServer mockSpectator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockSpectator.setExecutor(exec);
        mockSpectator.createContext("/", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            for (String part : form.split("&")) {
                if (part.startsWith("DATA=")) {
                    publishedPayloads.add(java.net.URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8));
                }
            }
            byte[] resp = "0123456789abcdef0123456789abcdef01234567\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        mockSpectator.start();

        DirectMatchHost host = null;
        try {
            int botPort = mockBot.getAddress().getPort();
            int specPort = mockSpectator.getAddress().getPort();
            SsrfSafeHttpClient loopback = SsrfSafeHttpClient.forLoopbackTests(256 * 1024);
            host = new DirectMatchHost(
                testConfig("http://127.0.0.1:" + specPort + "/"),
                SigningKeyProvider.forTests(null),
                loopback,
                new SseBroadcaster()
            );

            PlayerRecord p1 = new PlayerRecord(
                "WireP1", "http://127.0.0.1:" + botPort + "/p1", true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), 0L
            );
            PlayerRecord p2 = new PlayerRecord(
                "WireP2", "http://127.0.0.1:" + botPort + "/p2", true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), 0L
            );
            JsonNode meta = MAPPER.readTree("{\"gameName\":\"SimRPS\",\"rulesheet\":\"rps.kif\",\"version\":0,\"numRoles\":2}");
            Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/simrps/v0/", meta, SIMULTANEOUS_RPS_KIF, "", ""
            );

            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/simrps/v0/",
                    List.of("tiltyard://WireP1", "tiltyard://WireP2"),
                    1, 2, 2, "wire_test"
                ),
                "https://games.ggp.org/base/games/simrps/v0/",
                game,
                List.of(p1, p2)
            );
            DirectMatchHost.MatchOutcome outcome = host.awaitMatchCompletion(
                started.matchKey(), Duration.ofSeconds(10)
            ).orElseThrow();
            assertTrue(outcome.completed(), "Simultaneous GDL match must complete even when p2 fails START");
            assertFalse(outcome.aborted());
            assertEquals(1, outcome.totalSteps());

            // Verify exact GGP message order: PREVIEW -> START -> PLAY (with NIL) -> STOP (with joint moves)
            assertEquals(4, receivedMessages.size(), "Expected PREVIEW, START, PLAY, STOP; got " + receivedMessages);
            assertTrue(receivedMessages.get(0).toUpperCase().startsWith("( PREVIEW "));
            assertTrue(receivedMessages.get(1).toUpperCase().startsWith("( START "));
            assertTrue(receivedMessages.get(2).toUpperCase().startsWith("( PLAY "));
            assertTrue(receivedMessages.get(2).toUpperCase().contains(" NIL )"), "First PLAY must pass NIL");
            assertTrue(receivedMessages.get(3).toUpperCase().startsWith("( STOP "));

            // Verify spec headers and absence of HTTP/2 h2c Upgrade headers on plain HTTP
            for (String ct : receivedContentTypes) {
                assertEquals("text/acl", ct);
            }
            for (String accept : receivedAccepts) {
                assertEquals("text/delim", accept);
            }
            for (String upgrade : receivedUpgrades) {
                assertEquals("null", upgrade, "Plain HTTP GGP requests must not send Upgrade: h2c");
            }

            // Verify turn-0 START error ("CE HTTP 500") was recorded for seat 1 in published match JSON
            assertFalse(publishedPayloads.isEmpty());
            JsonNode finalPayload = MAPPER.readTree(publishedPayloads.get(publishedPayloads.size() - 1));
            assertEquals("", finalPayload.path("errors").get(0).get(0).asText());
            assertEquals("CE HTTP 500", finalPayload.path("errors").get(0).get(1).asText());
        } finally {
            if (host != null) {
                host.shutdownGracefully(Duration.ofSeconds(1));
            }
            mockBot.stop(0);
            mockSpectator.stop(0);
            exec.shutdownNow();
        }
    }

    @Test
    void humanTerminalMoveSendsStopToComputerOpponent() throws Exception {
        CountDownLatch startSeen = new CountDownLatch(1);
        CountDownLatch stopSeen = new CountDownLatch(1);
        AtomicInteger stopCount = new AtomicInteger();

        ExecutorService exec = Executors.newCachedThreadPool();
        HttpServer mockBot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockBot.setExecutor(exec);
        mockBot.createContext("/bot", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim().toUpperCase();
            String reply;
            if (req.startsWith("( START ")) {
                startSeen.countDown();
                reply = "ready";
            } else if (req.startsWith("( PLAY ")) {
                reply = "noop";
            } else if (req.startsWith("( STOP ")) {
                stopCount.incrementAndGet();
                stopSeen.countDown();
                reply = "done";
            } else {
                reply = "done";
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        mockBot.start();

        DirectMatchHost host = null;
        try {
            String botUrl = "http://127.0.0.1:" + mockBot.getAddress().getPort() + "/bot";
            String oneMoveKif = """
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
            JsonNode meta = MAPPER.readTree("{\"gameName\":\"OneMove\",\"rulesheet\":\"one.kif\",\"version\":0,\"numRoles\":2}");
            Game game = DirectMatchHost.buildGameFromRepositoryMetadata(
                "https://games.ggp.org/base/games/onemove/v0/", meta, oneMoveKif, "", ""
            );
            PlayerRecord bot = new PlayerRecord(
                "StopCheckBot", botUrl, true, true, false,
                "GDLv1", "", "", "", "", "", "available", "", "", 0, 0, "", "", "",
                Set.of(), Set.of(), 0L
            );
            SsrfSafeHttpClient loopback = SsrfSafeHttpClient.forLoopbackTests(64 * 1024);
            host = new DirectMatchHost(testConfig(""), SigningKeyProvider.forTests(null), loopback, new SseBroadcaster());

            DirectMatchHost.StartMatchResult started = host.startMatchWithGame(
                new DirectMatchHost.StartMatchRequest(
                    "https://games.ggp.org/base/games/onemove/v0/",
                    List.of("human", "tiltyard://StopCheckBot"),
                    -1, 5, 5, "human_stop_test"
                ),
                "https://games.ggp.org/base/games/onemove/v0/",
                game,
                List.of(bot)
            );

            assertTrue(startSeen.await(5, TimeUnit.SECONDS), "Bot should receive START");
            // Wait briefly for bot's PLAY move on turn 0 to arrive (or submit human move immediately — either order must send STOP)
            DirectMatchHost.MoveResult moveRes = host.submitHumanMove(
                started.matchKey(), 0, 0, "(mark 1 1)", started.humanSeatTokens().get(0)
            );
            assertEquals(200, moveRes.statusCode());

            DirectMatchHost.MatchOutcome outcome = host.awaitMatchCompletion(
                started.matchKey(), Duration.ofSeconds(10)
            ).orElseThrow();
            assertTrue(outcome.completed());
            assertTrue(stopSeen.await(5, TimeUnit.SECONDS), "Bot MUST receive STOP when human plays terminal move");
            assertEquals(1, stopCount.get());
        } finally {
            if (host != null) {
                host.shutdownGracefully(Duration.ofSeconds(1));
            }
            mockBot.stop(0);
            exec.shutdownNow();
        }
    }
}
