package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.ggp.base.server.request.RequestBuilder;
import org.ggp.base.util.presence.InfoResponse;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.security.CryptoTokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Automated Tiltyard player health-checking (pinging) and continuous match scheduler.
 * <p>
 * Designed to run cleanly inside Cloud Run request-scoped execution triggered by Cloud Scheduler
 * ({@code POST /cron/scheduling_round}) or admin runs ({@code POST /api/admin/scheduler/run}).
 */
public final class TiltyardScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(TiltyardScheduler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REGULAR_TOURNAMENT_NAME = "tiltyard_continuous";
    private static final int MAX_MATCHES_PER_ROUND = 2;
    private static final int DEFAULT_START_CLOCK_SECONDS = 10;
    private static final int DEFAULT_PLAY_CLOCK_SECONDS = 5;
    private static final long LEASE_TTL_MS = 90_000L;
    private static final long LEASE_RENEW_SECONDS = 30L;
    static final Duration DEFAULT_AWAIT_MATCH_DURATION = Duration.ofSeconds(1680);

    /**
     * Curated game categories from the classic Tiltyard scheduler that complete reliably
     * within Cloud Run's serverless request budget while showcasing diverse GGP rulesets.
     */
    static final List<List<String>> SAFE_GAME_CATEGORIES = List.of(
        List.of("ticTacToe", "ticTacToeLarge", "cittaceot", "nineBoardTicTacToe"),
        List.of("connectFour", "connectFour_9x6", "connectFourSuicide", "3pConnectFour"),
        List.of("breakthroughSmall", "breakthrough", "knightThrough", "breakthroughWalls", "escortLatch"),
        List.of("checkersTiny", "checkersSmall"),
        List.of("dotsAndBoxes", "pentago", "quarto", "reversi", "hex", "hexPie"),
        List.of("2pffa", "3pffa", "4pffa", "chineseCheckers2", "chineseCheckers3", "chineseCheckers4"),
        List.of("sheepAndWolf", "blocker", "qyshinsu", "cephalopodMicro", "tron_10x10", "madBishops")
    );

    private final TiltyardConfig config;
    private final TiltyardStore store;
    private final DirectMatchHost matchHost;
    private final SsrfSafeHttpClient pingClient;
    private final Supplier<Optional<JsonNode>> gamesMetadataSupplier;
    private final Random random;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService leaseRenewer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tiltyard-lease-renewer");
        t.setDaemon(true);
        return t;
    });
    private final ReentrantLock roundLock = new ReentrantLock();

    public record PingOutcome(
        PlayerRecord updated,
        boolean reachable,
        boolean available
    ) {}

    public record ScheduledMatchSummary(
        String matchKey,
        String matchId,
        String gameKey,
        String gameUrl,
        List<String> players,
        boolean completed,
        boolean aborted,
        String spectatorMatchKey
    ) {}

    public record RoundResult(
        String status,
        String message,
        boolean isDrained,
        boolean isDrainedExceptTournament,
        int pingedCount,
        int activePlayers,
        int availablePlayers,
        int activeMatches,
        List<ScheduledMatchSummary> startedMatches
    ) {
        public ObjectNode toJson() {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("status", status);
            out.put("message", message);
            out.put("isDrained", isDrained);
            out.put("isDrainedExceptTournament", isDrainedExceptTournament);
            out.put("pingedCount", pingedCount);
            out.put("activePlayers", activePlayers);
            out.put("availablePlayers", availablePlayers);
            out.put("activeMatches", activeMatches);
            ArrayNode matchesArr = out.putArray("startedMatches");
            for (ScheduledMatchSummary m : startedMatches) {
                ObjectNode mNode = matchesArr.addObject();
                mNode.put("matchKey", m.matchKey());
                mNode.put("matchId", m.matchId());
                mNode.put("gameKey", m.gameKey());
                mNode.put("gameUrl", m.gameUrl());
                mNode.put("completed", m.completed());
                mNode.put("aborted", m.aborted());
                mNode.put("spectatorMatchKey", m.spectatorMatchKey());
                ArrayNode pArr = mNode.putArray("players");
                m.players().forEach(pArr::add);
            }
            return out;
        }
    }

    public TiltyardScheduler(
        TiltyardConfig config,
        TiltyardStore store,
        DirectMatchHost matchHost,
        SsrfSafeHttpClient pingClient,
        Supplier<Optional<JsonNode>> gamesMetadataSupplier
    ) {
        this(config, store, matchHost, pingClient, gamesMetadataSupplier, new Random());
    }

    TiltyardScheduler(
        TiltyardConfig config,
        TiltyardStore store,
        DirectMatchHost matchHost,
        SsrfSafeHttpClient pingClient,
        Supplier<Optional<JsonNode>> gamesMetadataSupplier,
        Random random
    ) {
        this.config = config;
        this.store = store;
        this.matchHost = matchHost;
        this.pingClient = pingClient;
        this.gamesMetadataSupplier = gamesMetadataSupplier;
        this.random = random;
    }

    /**
     * Pings a single player endpoint with {@code ( info )}, validates HTTP 200 and GGP status
     * ({@code available} or {@code busy}), updates {@code lastActiveAt} and ping strikes, and persists.
     */
    public PingOutcome pingAndPersistPlayer(PlayerRecord player, boolean applyAutoDisable) {
        long now = System.currentTimeMillis();
        String rawUrl = player.url() == null ? "" : player.url().trim();
        if (rawUrl.isEmpty()) {
            return new PingOutcome(player, false, false);
        }
        String candidateUrl = (rawUrl.startsWith("http://") || rawUrl.startsWith("https://"))
            ? rawUrl
            : "http://" + rawUrl;

        String infoStatus = "error";
        String infoError = "";
        String infoFull = "";
        boolean validPing = false;

        try {
            URI target = URI.create(candidateUrl);
            pingClient.validateTargetUri(target);
            SsrfSafeHttpClient.HttpResult resp = pingClient.post(
                target,
                DirectMatchHost.GGP_CONTENT_TYPE,
                RequestBuilder.getInfoRequest().getBytes(StandardCharsets.UTF_8),
                DirectMatchHost.GGP_HEADERS
            );
            infoFull = resp.bodyUtf8();
            if (resp.statusCode() != 200) {
                infoError = "HTTP " + resp.statusCode();
            } else {
                InfoResponse info = InfoResponse.create(infoFull);
                String parsedStatus = info.getStatus() == null ? "" : info.getStatus().trim().toLowerCase(Locale.ROOT);
                if ("available".equals(parsedStatus) || "busy".equals(parsedStatus)) {
                    infoStatus = parsedStatus;
                    validPing = true;
                } else {
                    infoError = "Invalid info response";
                }
            }
        } catch (SsrfSafeHttpClient.SsrfBlockedException e) {
            infoError = "Blocked URL";
        } catch (Exception e) {
            infoError = e.getClass().getSimpleName();
        }

        int nextPingStrikes;
        boolean nextEnabled = player.enabled();
        long nextLastActiveAt = player.lastActiveAt();
        if (validPing) {
            nextPingStrikes = 0;
            nextLastActiveAt = now;
        } else {
            nextPingStrikes = player.pingStrikes() + 1;
            if (applyAutoDisable && player.enabled() && nextPingStrikes >= PlayerRecord.PING_STRIKES_BEFORE_DISABLING) {
                nextEnabled = false;
                infoStatus = "";
                LOG.info("Auto-disabling player {} after {} consecutive failed pings ({})",
                    player.name(), nextPingStrikes, infoError);
            }
        }

        PlayerRecord updated = player.withPingResult(
            infoStatus,
            infoError,
            infoFull,
            nextPingStrikes,
            nextEnabled,
            nextLastActiveAt
        );
        store.savePlayer(updated);
        return new PingOutcome(updated, validPing, validPing && "available".equals(infoStatus));
    }

    /**
     * Records match completion outcomes on participating registered players (updating {@code lastActiveAt}
     * and strike counts, mirroring legacy {@code Scheduling.handleStrikesForPlayers}).
     */
    public void handleMatchOutcome(DirectMatchHost.MatchOutcome outcome) {
        if (outcome == null || outcome.totalSteps() <= 0) {
            return;
        }
        boolean isScheduledContinuous = REGULAR_TOURNAMENT_NAME.equals(outcome.tournamentName());
        long now = System.currentTimeMillis();
        for (int i = 0; i < outcome.playerNames().size(); i++) {
            if (!outcome.isComputerSeat().get(i)) {
                continue;
            }
            String name = outcome.playerNames().get(i);
            Optional<PlayerRecord> playerOpt = store.getPlayer(name);
            if (playerOpt.isEmpty()) {
                continue;
            }
            PlayerRecord p = playerOpt.get();
            int legalMoves = outcome.legalMoveCounts().get(i);
            boolean healthyParticipation = legalMoves >= (outcome.totalSteps() + 1) / 2;
            if (healthyParticipation) {
                PlayerRecord updated = isScheduledContinuous
                    ? p.withMatchStrikeResult(0, 0, p.enabled(), now)
                    : p.withMatchStrikeResult(p.strikes(), p.pingStrikes(), p.enabled(), now);
                store.savePlayer(updated);
            } else if (outcome.completed() && isScheduledContinuous) {
                int nextStrikes = p.strikes() + 1;
                boolean nextEnabled = p.enabled() && nextStrikes < PlayerRecord.STRIKES_BEFORE_DISABLING;
                if (!nextEnabled && p.enabled()) {
                    LOG.info("Auto-disabling player {} after {} match strikes", p.name(), nextStrikes);
                }
                PlayerRecord updated = p.withMatchStrikeResult(nextStrikes, p.pingStrikes(), nextEnabled, p.lastActiveAt());
                store.savePlayer(updated);
            }
        }
    }

    /**
     * Executes one full scheduling round:
     * <ol>
     *   <li>Pings enabled, pingable players in parallel to refresh {@code infoStatus} and {@code lastActiveAt}.</li>
     *   <li>Checks drained/paused scheduler state.</li>
     *   <li>Schedules up to {@value #MAX_MATCHES_PER_ROUND} matches among available players.</li>
     *   <li>Optionally awaits full completion and spectator publishing before returning (for Cloud Run cron).</li>
     * </ol>
     */
    public RoundResult runSchedulingRound(boolean awaitCompletion, Duration maxMatchDuration) {
        if (!roundLock.tryLock()) {
            TiltyardStore.SchedulerState state = store.getSchedulerState();
            return new RoundResult(
                "busy",
                "Another scheduling round is already running on this instance.",
                state.isDrained(),
                state.isDrainedExceptTournament(),
                0,
                0,
                0,
                matchHost.activeMatchCount(),
                List.of()
            );
        }
        try {
            String leaseOwner = CryptoTokens.generateToken(16);
            if (!store.tryAcquireSchedulingLease(leaseOwner, System.currentTimeMillis(), LEASE_TTL_MS)) {
                TiltyardStore.SchedulerState state = store.getSchedulerState();
                return new RoundResult(
                    "busy",
                    "Another scheduling round is already running on another instance.",
                    state.isDrained(),
                    state.isDrainedExceptTournament(),
                    0,
                    0,
                    0,
                    matchHost.activeMatchCount(),
                    List.of()
                );
            }
            ScheduledFuture<?> renewal = leaseRenewer.scheduleAtFixedRate(() -> {
                try {
                    store.renewSchedulingLease(leaseOwner, System.currentTimeMillis(), LEASE_TTL_MS);
                } catch (Throwable t) {
                    LOG.warn("Failed renewing scheduling lease: {}", t.getMessage());
                }
            }, LEASE_RENEW_SECONDS, LEASE_RENEW_SECONDS, TimeUnit.SECONDS);
            try {
                return runSchedulingRoundLocked(awaitCompletion, maxMatchDuration);
            } finally {
                renewal.cancel(false);
                store.releaseSchedulingLease(leaseOwner);
            }
        } finally {
            roundLock.unlock();
        }
    }

    private RoundResult runSchedulingRoundLocked(boolean awaitCompletion, Duration maxMatchDuration) {
        List<PlayerRecord> allPlayers = store.listPlayers();
        Set<String> busyPlayers = matchHost.busyPlayerNames();
        long now = System.currentTimeMillis();

        // 1. Refresh online status for all enabled, pingable players not currently in a hosted match
        List<CompletableFuture<PlayerRecord>> pingFutures = new ArrayList<>();
        Map<String, PlayerRecord> refreshed = new LinkedHashMap<>();
        for (PlayerRecord p : allPlayers) {
            refreshed.put(p.name(), p);
            if (!p.enabled() || p.url() == null || p.url().isBlank()) {
                continue;
            }
            if (busyPlayers.contains(p.name())) {
                if (p.lastActiveAt() < now - 60_000L) {
                    PlayerRecord touched = p.withMatchStrikeResult(p.strikes(), 0, p.enabled(), now);
                    store.savePlayer(touched);
                    refreshed.put(p.name(), touched);
                }
                continue;
            }
            if (p.pingable()) {
                pingFutures.add(
                    CompletableFuture.supplyAsync(() -> pingAndPersistPlayer(p, true).updated(), executor)
                        .completeOnTimeout(p, 8, TimeUnit.SECONDS)
                );
            }
        }
        int pingedCount = pingFutures.size();
        for (CompletableFuture<PlayerRecord> f : pingFutures) {
            PlayerRecord updated = f.join();
            refreshed.put(updated.name(), updated);
        }

        List<PlayerRecord> updatedPlayers = List.copyOf(refreshed.values());
        int activeCount = (int) updatedPlayers.stream().filter(PlayerRecord::isCurrentlyActive).count();
        List<PlayerRecord> available = new ArrayList<>();
        for (PlayerRecord p : updatedPlayers) {
            if (p.isAvailableForMatch() && !busyPlayers.contains(p.name())) {
                available.add(p);
            }
        }

        TiltyardStore.SchedulerState state = store.getSchedulerState();
        if (state.isDrained() && !state.isDrainedExceptTournament()) {
            return new RoundResult(
                "paused",
                "Scheduler is paused (drained); pinged " + pingedCount + " players, no matches started.",
                true,
                false,
                pingedCount,
                activeCount,
                available.size(),
                matchHost.activeMatchCount(),
                List.of()
            );
        }
        if (state.isDrainedExceptTournament()) {
            return new RoundResult(
                "tournaments_only",
                "Scheduler is in tournaments-only mode; pinged " + pingedCount + " players (" + available.size() + " available).",
                state.isDrained(),
                true,
                pingedCount,
                activeCount,
                available.size(),
                matchHost.activeMatchCount(),
                List.of()
            );
        }
        if (available.isEmpty()) {
            return new RoundResult(
                "idle",
                "No available players to schedule (pinged " + pingedCount + " players, " + matchHost.activeMatchCount() + " active matches).",
                false,
                false,
                pingedCount,
                activeCount,
                0,
                matchHost.activeMatchCount(),
                List.of()
            );
        }

        Optional<JsonNode> metadataOpt = gamesMetadataSupplier.get();
        if (metadataOpt.isEmpty() || !metadataOpt.get().isObject()) {
            return new RoundResult(
                "error",
                "Game repository metadata is temporarily unavailable; could not select a game.",
                false,
                false,
                pingedCount,
                activeCount,
                available.size(),
                matchHost.activeMatchCount(),
                List.of()
            );
        }
        JsonNode metadata = metadataOpt.get();

        // 2. Schedule up to MAX_MATCHES_PER_ROUND concurrent matches with distinct available players
        Collections.shuffle(available, random);
        List<PlayerRecord> remaining = new ArrayList<>(available);
        List<StartedMatchHandle> started = new ArrayList<>();

        for (int roundIdx = 0; roundIdx < MAX_MATCHES_PER_ROUND && !remaining.isEmpty(); roundIdx++) {
            // If only 1 player remains and we already scheduled at least one match this round, stop
            // so we don't needlessly burn a slot on a 1-bot-vs-Random filler when another match is already running.
            if (roundIdx > 0 && remaining.size() < 2) {
                break;
            }
            Optional<SelectedGame> selectedOpt = selectGame(metadata, remaining.size());
            if (selectedOpt.isEmpty()) {
                break;
            }
            SelectedGame game = selectedOpt.get();
            List<String> playerCodes = new ArrayList<>(game.numRoles());
            List<String> playerNames = new ArrayList<>(game.numRoles());
            int seatsToFill = Math.min(game.numRoles(), remaining.size());
            for (int i = 0; i < seatsToFill; i++) {
                PlayerRecord chosen = remaining.remove(0);
                playerCodes.add("tiltyard://" + chosen.name());
                playerNames.add(chosen.name());
            }
            while (playerCodes.size() < game.numRoles()) {
                playerCodes.add("random");
                playerNames.add("Random");
            }
            // Shuffle seat order so Random doesn't always take the last role
            List<Integer> order = new ArrayList<>(playerCodes.size());
            for (int i = 0; i < playerCodes.size(); i++) order.add(i);
            Collections.shuffle(order, random);
            List<String> shuffledCodes = new ArrayList<>(playerCodes.size());
            List<String> shuffledNames = new ArrayList<>(playerNames.size());
            for (int idx : order) {
                shuffledCodes.add(playerCodes.get(idx));
                shuffledNames.add(playerNames.get(idx));
            }

            try {
                DirectMatchHost.StartMatchResult res = matchHost.startMatch(
                    new DirectMatchHost.StartMatchRequest(
                        game.gameUrl(),
                        shuffledCodes,
                        -1,
                        DEFAULT_START_CLOCK_SECONDS,
                        DEFAULT_PLAY_CLOCK_SECONDS,
                        REGULAR_TOURNAMENT_NAME
                    ),
                    updatedPlayers
                );
                started.add(new StartedMatchHandle(res.matchKey(), res.matchId(), game.gameKey(), game.gameUrl(), shuffledNames));
                LOG.info("Scheduled match {} ({}) with players {}", res.matchId(), game.gameKey(), shuffledNames);
            } catch (Exception e) {
                LOG.warn("Failed starting scheduled match on {}: {}", game.gameKey(), e.getMessage());
            }
        }

        if (started.isEmpty()) {
            return new RoundResult(
                "idle",
                "Could not start a scheduled match this round.",
                false,
                false,
                pingedCount,
                activeCount,
                available.size(),
                matchHost.activeMatchCount(),
                List.of()
            );
        }

        // 3. Optionally wait for started matches to finish & publish (keeps Cloud Run CPU active!)
        List<ScheduledMatchSummary> summaries;
        if (awaitCompletion) {
            Duration timeout = maxMatchDuration == null ? DEFAULT_AWAIT_MATCH_DURATION : maxMatchDuration;
            List<CompletableFuture<ScheduledMatchSummary>> waitFutures = started.stream()
                .map(h -> CompletableFuture.supplyAsync(() -> {
                    Optional<DirectMatchHost.MatchOutcome> outcomeOpt = matchHost.awaitMatchCompletion(h.matchKey(), timeout);
                    boolean completed = outcomeOpt.map(DirectMatchHost.MatchOutcome::completed).orElse(false);
                    boolean aborted = outcomeOpt.map(DirectMatchHost.MatchOutcome::aborted).orElse(false);
                    String spectatorKey = outcomeOpt.map(DirectMatchHost.MatchOutcome::spectatorMatchKey).orElse("");
                    return new ScheduledMatchSummary(
                        h.matchKey(), h.matchId(), h.gameKey(), h.gameUrl(), h.players(),
                        completed, aborted, spectatorKey
                    );
                }, executor))
                .toList();
            summaries = waitFutures.stream().map(CompletableFuture::join).toList();
        } else {
            summaries = started.stream()
                .map(h -> new ScheduledMatchSummary(
                    h.matchKey(), h.matchId(), h.gameKey(), h.gameUrl(), h.players(),
                    false, false, ""
                ))
                .toList();
        }

        long completedCount = summaries.stream().filter(ScheduledMatchSummary::completed).count();
        String msg = awaitCompletion
            ? "Scheduled " + summaries.size() + " match(es) (" + completedCount + " completed); pinged " + pingedCount + " players."
            : "Started " + summaries.size() + " scheduled match(es); pinged " + pingedCount + " players.";

        return new RoundResult(
            "scheduled",
            msg,
            false,
            false,
            pingedCount,
            activeCount,
            available.size(),
            matchHost.activeMatchCount(),
            summaries
        );
    }

    private record SelectedGame(String gameKey, String gameUrl, int numRoles) {}

    private record StartedMatchHandle(
        String matchKey,
        String matchId,
        String gameKey,
        String gameUrl,
        List<String> players
    ) {}

    Optional<SelectedGame> selectGame(JsonNode metadata, int availablePlayerCount) {
        List<List<String>> categories = new ArrayList<>(SAFE_GAME_CATEGORIES);
        Collections.shuffle(categories, random);

        // First pass: pick from a random category matching available player count (preferring >= 2 roles when 2+ players available)
        for (List<String> category : categories) {
            List<SelectedGame> candidates = new ArrayList<>();
            for (String key : category) {
                JsonNode meta = metadata.get(key);
                if (meta == null || !meta.isObject()) {
                    continue;
                }
                int numRoles = meta.path("numRoles").asInt(0);
                int version = meta.path("version").asInt(0);
                if (numRoles < 1 || numRoles > 4) {
                    continue;
                }
                if (availablePlayerCount >= 2 && (numRoles < 2 || numRoles > availablePlayerCount)) {
                    continue;
                }
                String url = config.gameRepoUrl() + "games/" + key + "/v" + version + "/";
                candidates.add(new SelectedGame(key, url, numRoles));
            }
            if (!candidates.isEmpty()) {
                return Optional.of(candidates.get(random.nextInt(candidates.size())));
            }
        }

        // Second pass: any game in metadata with 1..4 roles
        List<SelectedGame> fallback = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = metadata.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode meta = entry.getValue();
            if (meta == null || !meta.isObject()) continue;
            int numRoles = meta.path("numRoles").asInt(0);
            int version = meta.path("version").asInt(0);
            if (numRoles >= 1 && numRoles <= Math.max(2, availablePlayerCount)) {
                String url = config.gameRepoUrl() + "games/" + entry.getKey() + "/v" + version + "/";
                fallback.add(new SelectedGame(entry.getKey(), url, numRoles));
            }
        }
        if (fallback.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(fallback.get(random.nextInt(fallback.size())));
    }
}
