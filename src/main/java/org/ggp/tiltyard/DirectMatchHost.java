package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.ggp.base.server.request.RequestBuilder;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.factory.GdlFactory;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.gdl.grammar.GdlSentence;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.match.Match;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.security.CryptoTokens;
import org.ggp.cloud.security.MatchSignatures;
import org.ggp.cloud.sse.SseBroadcaster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Direct Cloud Run match runner replacing the legacy port-9125 GCE request farm.
 * <ul>
 *   <li>Uses {@link SsrfSafeHttpClient} for all outbound GGP bot and game repo requests.</li>
 *   <li>Issues 256-bit {@link CryptoTokens} per-seat capability tokens for zero-login guest human play.</li>
 *   <li>Streams state transitions in real time via {@link SseBroadcaster}.</li>
 *   <li>Archives completed/aborted matches as lightweight snapshots and drains {@link GdlPool} when idle.</li>
 *   <li>Auto-aborts idle unfinished matches and supports graceful {@code SIGTERM} shutdown.</li>
 * </ul>
 */
public final class DirectMatchHost {
    private static final Logger LOG = LoggerFactory.getLogger(DirectMatchHost.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_FINISHED_SNAPSHOTS = 100;
    private static final int WORKER_MAX_FINISHED_SNAPSHOTS = 5;
    private static final Duration FINISHED_SNAPSHOT_TTL = Duration.ofHours(1);
    private static final Duration WORKER_FINISHED_SNAPSHOT_TTL = Duration.ofMinutes(5);
    private static final Duration DEFAULT_IDLE_MATCH_TIMEOUT = Duration.ofMinutes(30);
    private static final long HANDED_OFF_TTL_MS = 30_000L;
    private static final int MATCHES_BETWEEN_POOL_DRAINS = 2;
    private static final int WORKER_MATCHES_BETWEEN_POOL_DRAINS = 1;
    private static final double GDL_POOL_DRAIN_OLD_GEN_RATIO = 0.65;
    private static final int MAX_MATCH_STEPS = 400;
    private static final int MIN_CLOCK_SECONDS = 2;
    private static final int MAX_START_CLOCK_SECONDS = 120;
    private static final int MAX_PLAY_CLOCK_SECONDS = 60;
    private static final int START_CLOCK_GRACE_SECONDS = 3;
    private static final int PLAY_CLOCK_GRACE_SECONDS = 3;
    private static final Duration TERMINAL_BOT_TIMEOUT = Duration.ofSeconds(4);
    private static final int BOT_MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_ERROR_SNIPPET_CHARS = 120;
    public static final String GGP_CONTENT_TYPE = "text/acl";
    public static final Map<String, String> GGP_HEADERS = Map.of("Accept", "text/delim");
    private static final String REGULAR_TOURNAMENT_NAME = "tiltyard_continuous";

    private record FinishedMatchRecord(
        ObjectNode snapshot,
        ObjectNode summary,
        MatchOutcome outcome,
        Instant finishedAt
    ) {}

    private record HandedOffMatch(ActiveMatch active, long handedOffAtMs) {}

    public enum ChunkStatus {
        COMPLETED,
        ABORTED,
        HANDED_OFF,
        IDLE_WAITING,
        ALREADY_HANDLED,
        DUPLICATE,
        ALREADY_FINISHED,
        STALE,
        NOT_FOUND
    }

    public record ChunkRunResult(
        String status,
        String matchKey,
        String matchId,
        int continuationSeq,
        int step,
        String spectatorMatchKey
    ) {
        public ObjectNode toJson() {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("status", status);
            out.put("matchKey", matchKey == null ? "" : matchKey);
            out.put("matchId", matchId == null ? "" : matchId);
            out.put("continuationSeq", continuationSeq);
            out.put("step", step);
            out.put("spectatorMatchKey", spectatorMatchKey == null ? "" : spectatorMatchKey);
            return out;
        }
    }

    private final TiltyardConfig config;
    private final SigningKeyProvider keyProvider;
    private final SsrfSafeHttpClient httpClient;
    private final SseBroadcaster sseBroadcaster;
    private final Duration idleMatchTimeout;
    private final int maxActiveMatches;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tiltyard-match-reaper");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, ActiveMatch> activeMatches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, HandedOffMatch> handedOffMatches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, FinishedMatchRecord> finishedSnapshots = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock gdlPoolLock = new ReentrantReadWriteLock();
    private final AtomicInteger completedSinceDrain = new AtomicInteger();
    private volatile Consumer<MatchOutcome> completionListener;
    private volatile MatchTaskDispatcher taskDispatcher;
    private volatile boolean shuttingDown;

    public record StartMatchRequest(
        String gameUrl,
        List<String> playerCodes,
        int previewClock,
        int startClock,
        int playClock,
        String tournamentName
    ) {}

    public record StartMatchResult(
        String matchKey,
        String matchId,
        Map<Integer, String> humanSeatTokens,
        ObjectNode snapshot
    ) {}

    public record MoveResult(int statusCode, String message, ObjectNode snapshot) {}

    public static final class CapacityExceededException extends IllegalStateException {
        public CapacityExceededException(String message) {
            super(message);
        }
    }

    public record MatchOutcome(
        String matchKey,
        String matchId,
        String gameMetaUrl,
        String spectatorMatchKey,
        boolean completed,
        boolean aborted,
        List<String> playerNames,
        List<Boolean> isComputerSeat,
        List<Integer> legalMoveCounts,
        int totalSteps,
        String tournamentName
    ) {
        public MatchOutcome(
            String matchKey,
            String matchId,
            String gameMetaUrl,
            String spectatorMatchKey,
            boolean completed,
            boolean aborted,
            List<String> playerNames,
            List<Boolean> isComputerSeat,
            List<Integer> legalMoveCounts,
            int totalSteps
        ) {
            this(matchKey, matchId, gameMetaUrl, spectatorMatchKey, completed, aborted,
                playerNames, isComputerSeat, legalMoveCounts, totalSteps, "");
        }
    }

    static final class ActiveMatch {
        final String matchKey;
        final String matchId;
        final String gameMetaUrl;
        final Game game;
        final StateMachine machine;
        final Match match;
        final List<String> roleNames;
        final List<String> playerNames;
        final List<String> playerUrls; // null for human or random
        final List<Boolean> isHuman;
        final List<Boolean> isRandom;
        final Map<Integer, String> seatTokens; // secret 256-bit capability tokens
        final Set<String> registeredBusyPlayers;
        final String spectatorAuthToken; // stable per-match token required by matches.ggp.org updates
        final ReentrantLock publishLock = new ReentrantLock();
        final String[] pendingMoves;
        final String[] pendingErrors;
        final int[] legalMoveCounts;
        final Instant createdAt;
        final CompletableFuture<MatchOutcome> finishedFuture = new CompletableFuture<>();
        final java.util.concurrent.atomic.AtomicBoolean terminalMessageSent = new java.util.concurrent.atomic.AtomicBoolean(false);
        boolean started;
        boolean aborted;
        boolean advancing;
        boolean handedOff;
        boolean outcomeNotified;
        int continuationSeq;
        volatile long lastActivityAtMs;
        volatile long lastMidMatchPublishAtMs;
        final boolean compactStateHistory;
        final List<byte[]> archivedStatesGz;
        final List<Long> stateTimesMs;
        MachineState latestState;
        volatile String spectatorMatchKey = "";
        volatile boolean finalPublished = false;
        volatile String lastPublishedError = "";

        ActiveMatch(
            String matchKey,
            String matchId,
            String gameMetaUrl,
            Game game,
            StateMachine machine,
            Match match,
            List<String> roleNames,
            List<String> playerNames,
            List<String> playerUrls,
            List<Boolean> isHuman,
            List<Boolean> isRandom,
            Map<Integer, String> seatTokens,
            Set<String> registeredBusyPlayers
        ) {
            this(
                matchKey, matchId, gameMetaUrl, game, machine, match, roleNames,
                playerNames, playerUrls, isHuman, isRandom, seatTokens,
                registeredBusyPlayers, null, 0, false, Instant.now(),
                false, null, null, null
            );
        }

        ActiveMatch(
            String matchKey,
            String matchId,
            String gameMetaUrl,
            Game game,
            StateMachine machine,
            Match match,
            List<String> roleNames,
            List<String> playerNames,
            List<String> playerUrls,
            List<Boolean> isHuman,
            List<Boolean> isRandom,
            Map<Integer, String> seatTokens,
            Set<String> registeredBusyPlayers,
            String presetSpectatorAuthToken,
            int initialContinuationSeq,
            boolean initialStarted,
            Instant createdAt,
            boolean compactStateHistory,
            List<byte[]> archivedStatesGz,
            List<Long> stateTimesMs,
            MachineState initialLatestState
        ) {
            this.matchKey = matchKey;
            this.matchId = matchId;
            this.gameMetaUrl = gameMetaUrl;
            this.game = game;
            this.machine = machine;
            this.match = match;
            this.roleNames = roleNames;
            this.playerNames = playerNames;
            this.playerUrls = playerUrls;
            this.isHuman = isHuman;
            this.isRandom = isRandom;
            this.seatTokens = seatTokens;
            this.registeredBusyPlayers = registeredBusyPlayers == null ? Set.of() : Set.copyOf(registeredBusyPlayers);
            this.spectatorAuthToken = (presetSpectatorAuthToken != null && !presetSpectatorAuthToken.isBlank())
                ? presetSpectatorAuthToken
                : CryptoTokens.generateToken(16);
            this.pendingMoves = new String[roleNames.size()];
            this.pendingErrors = new String[roleNames.size()];
            this.legalMoveCounts = new int[roleNames.size()];
            this.continuationSeq = initialContinuationSeq;
            this.started = initialStarted;
            this.createdAt = createdAt == null ? Instant.now() : createdAt;
            this.lastActivityAtMs = System.currentTimeMillis();
            this.compactStateHistory = compactStateHistory;
            this.archivedStatesGz = archivedStatesGz != null ? archivedStatesGz : (compactStateHistory ? new ArrayList<>() : null);
            this.stateTimesMs = stateTimesMs != null ? stateTimesMs : (compactStateHistory ? new ArrayList<>() : null);
            this.latestState = initialLatestState;
        }

        boolean hasComputerPlayers() {
            for (String url : playerUrls) {
                if (url != null && !url.isBlank()) {
                    return true;
                }
            }
            return false;
        }

        boolean allMovesReady() {
            for (String m : pendingMoves) {
                if (m == null) {
                    return false;
                }
            }
            return true;
        }

        void recordState(MachineState state) {
            if (!compactStateHistory) {
                match.appendState(state.getContents());
                this.latestState = state;
                return;
            }
            if (this.latestState != null) {
                archivedStatesGz.add(gzipUtf8(renderStateAsSymbolList(this.latestState.getContents())));
            }
            this.latestState = state;
            stateTimesMs.add(System.currentTimeMillis());
        }

        MachineState currentState() {
            if (latestState != null) {
                return latestState;
            }
            return machine.getMachineStateFromSentenceList(match.getMostRecentState());
        }

        long lastMoveTimestampMs() {
            if (compactStateHistory && !stateTimesMs.isEmpty()) {
                return stateTimesMs.get(stateTimesMs.size() - 1);
            }
            var stateTimes = match.getStateTimeHistory();
            if (stateTimes != null && !stateTimes.isEmpty() && stateTimes.get(stateTimes.size() - 1) != null) {
                return stateTimes.get(stateTimes.size() - 1).getTime();
            }
            return createdAt.toEpochMilli();
        }

        String toMatchJson() {
            if (!compactStateHistory) {
                return match.toJSON();
            }
            try {
                external.JSON.JSONObject obj = new external.JSON.JSONObject(match.toJSON());
                external.JSON.JSONArray states = new external.JSON.JSONArray();
                for (byte[] gz : archivedStatesGz) {
                    states.put(gunzipUtf8(gz));
                }
                if (latestState != null) {
                    states.put(renderStateAsSymbolList(latestState.getContents()));
                }
                obj.put("states", states);
                external.JSON.JSONArray times = new external.JSON.JSONArray();
                for (Long ms : stateTimesMs) {
                    times.put(ms.longValue());
                }
                obj.put("stateTimes", times);
                return obj.toString();
            } catch (external.JSON.JSONException e) {
                throw new IllegalStateException("Failed serializing compact match JSON", e);
            }
        }
    }

    private static String renderStateAsSymbolList(Set<GdlSentence> state) {
        StringBuilder sb = new StringBuilder("( ");
        for (GdlSentence sentence : state) {
            String raw = sentence.toString();
            if (raw.startsWith("( true ") && raw.endsWith(" )")) {
                sb.append(raw.substring(6, raw.length() - 2).trim()).append(' ');
            } else {
                sb.append(raw.trim()).append(' ');
            }
        }
        sb.append(')');
        return sb.toString();
    }

    private static byte[] gzipUtf8(String value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(256, value.length()));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Failed compressing match state", e);
        }
        return out.toByteArray();
    }

    private static String gunzipUtf8(byte[] compressed) {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return new String(gz.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed decompressing match state", e);
        }
    }

    private boolean shouldPublishSse(String matchKey) {
        return !config.isWorkerMode() || sseBroadcaster.subscriberCount("match:" + matchKey) > 0;
    }

    public DirectMatchHost(
        TiltyardConfig config,
        SigningKeyProvider keyProvider,
        SsrfSafeHttpClient httpClient,
        SseBroadcaster sseBroadcaster
    ) {
        this(config, keyProvider, httpClient, sseBroadcaster, DEFAULT_IDLE_MATCH_TIMEOUT);
    }

    DirectMatchHost(
        TiltyardConfig config,
        SigningKeyProvider keyProvider,
        SsrfSafeHttpClient httpClient,
        SseBroadcaster sseBroadcaster,
        Duration idleMatchTimeout
    ) {
        this.config = config;
        this.keyProvider = keyProvider;
        this.httpClient = httpClient;
        this.sseBroadcaster = sseBroadcaster;
        this.idleMatchTimeout = idleMatchTimeout == null ? DEFAULT_IDLE_MATCH_TIMEOUT : idleMatchTimeout;
        this.maxActiveMatches = Math.max(1, config.maxActiveMatches());
        if (!this.idleMatchTimeout.isZero() && !this.idleMatchTimeout.isNegative()) {
            this.reaper.scheduleAtFixedRate(this::reapIdleAndExpiredMatches, 5, 5, TimeUnit.MINUTES);
        }
    }

    static final long BUSY_MARKER_TTL_MS = 30L * 60L * 1000L;
    private volatile TiltyardStore busyStore;

    public void setCompletionListener(Consumer<MatchOutcome> completionListener) {
        this.completionListener = completionListener;
    }

    public void setBusyStore(TiltyardStore busyStore) {
        this.busyStore = busyStore;
    }

    public void setTaskDispatcher(MatchTaskDispatcher taskDispatcher) {
        this.taskDispatcher = taskDispatcher;
    }

    public boolean isMatchActive(String matchKey) {
        return matchKey != null && activeMatches.containsKey(matchKey);
    }

    public boolean isMatchFinished(String matchKey) {
        return matchKey != null && finishedSnapshots.containsKey(matchKey);
    }

    private final java.util.concurrent.atomic.AtomicInteger gamesLoading = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile java.util.function.Function<String, Game> gameLoaderOverride;

    void setGameLoaderForTest(java.util.function.Function<String, Game> loader) {
        this.gameLoaderOverride = loader;
    }

    public StartMatchResult startMatch(StartMatchRequest req, List<PlayerRecord> registeredPlayers) throws Exception {
        reapIdleAndExpiredMatches();
        if (activeMatches.size() >= maxActiveMatches) {
            throw new CapacityExceededException("Server match capacity reached; please try again shortly.");
        }

        String normalizedGameUrl = validateAndNormalizeGameUrl(req.gameUrl());
        gamesLoading.incrementAndGet();
        try {
            java.util.function.Function<String, Game> loader = this.gameLoaderOverride;
            Game game = loader != null ? loader.apply(normalizedGameUrl) : loadGameFromUrl(normalizedGameUrl);
            return startMatchWithGame(req, normalizedGameUrl, game, registeredPlayers);
        } finally {
            gamesLoading.decrementAndGet();
        }
    }

    public ChunkRunResult runScheduledMatchChunk(
        MatchTaskDispatcher.MatchRunTask task,
        List<PlayerRecord> participatingPlayers,
        Duration chunkBudget
    ) throws Exception {
        if (task == null || task.matchKey() == null || task.matchKey().isBlank()) {
            throw new IllegalArgumentException("matchKey is required.");
        }
        reapIdleAndExpiredMatches();
        String matchKey = task.matchKey();
        if (isMatchActive(matchKey) || isMatchFinished(matchKey) || handedOffMatches.containsKey(matchKey)) {
            return new ChunkRunResult("already_handled", matchKey, "", 0, 0, "");
        }
        TiltyardStore distStore = this.busyStore;
        if (distStore != null && distStore.getMatchCheckpoint(matchKey).isPresent()) {
            return new ChunkRunResult("already_handled", matchKey, "", 0, 0, "");
        }
        if (activeMatches.size() >= maxActiveMatches) {
            throw new CapacityExceededException("Worker match capacity reached; retry shortly.");
        }

        String normalizedGameUrl = validateAndNormalizeGameUrl(task.gameUrl());
        gamesLoading.incrementAndGet();
        ActiveMatch active = null;
        try {
            java.util.function.Function<String, Game> loader = this.gameLoaderOverride;
            Game game = loader != null ? loader.apply(normalizedGameUrl) : loadGameFromUrl(normalizedGameUrl);
            StartMatchRequest req = new StartMatchRequest(
                normalizedGameUrl,
                task.playerCodes(),
                task.previewClock(),
                task.startClock(),
                task.playClock(),
                task.tournamentName() == null || task.tournamentName().isBlank()
                    ? REGULAR_TOURNAMENT_NAME
                    : task.tournamentName()
            );
            active = registerMatchWithGame(req, normalizedGameUrl, game, participatingPlayers, matchKey);
        } catch (Exception e) {
            if (active == null && distStore != null) {
                for (String code : task.playerCodes()) {
                    if (code != null && code.startsWith("tiltyard://")) {
                        distStore.clearPlayerBusy(code.substring("tiltyard://".length()), matchKey);
                    }
                }
            }
            throw e;
        } finally {
            gamesLoading.decrementAndGet();
        }

        ObjectNode snapshot;
        boolean alreadyTerminal;
        synchronized (active) {
            while (!active.aborted && !active.match.isCompleted() && active.allMovesReady()) {
                advanceLocked(active);
            }
            snapshot = shouldPublishSse(matchKey) ? buildPublicSnapshotLocked(active) : null;
            alreadyTerminal = active.match.isCompleted() || active.aborted;
        }
        if (snapshot != null) {
            sseBroadcaster.publish("match:" + matchKey, "update", snapshot.toString());
        }

        long deadlineMs = chunkBudget == null || chunkBudget.isZero() || chunkBudget.isNegative()
            ? Long.MAX_VALUE
            : System.currentTimeMillis() + chunkBudget.toMillis();

        ChunkStatus status;
        if (active.hasComputerPlayers() && !alreadyTerminal) {
            status = runStartAndBotLoop(active, deadlineMs);
        } else {
            active.started = true;
            if (alreadyTerminal) {
                publishNow(active);
                notifyFinishedIfTerminal(active);
                status = active.aborted ? ChunkStatus.ABORTED : ChunkStatus.COMPLETED;
            } else {
                publishMidMatchIfDue(active, true);
                status = ChunkStatus.IDLE_WAITING;
            }
        }
        return toChunkRunResult(status, active);
    }

    public ChunkRunResult continueScheduledMatchChunk(String matchKey, int seq, Duration chunkBudget) throws Exception {
        if (matchKey == null || matchKey.isBlank()) {
            throw new IllegalArgumentException("matchKey is required.");
        }
        reapIdleAndExpiredMatches();
        ActiveMatch alreadyActive = activeMatches.get(matchKey);
        if (alreadyActive != null) {
            return toChunkRunResult(ChunkStatus.DUPLICATE, alreadyActive);
        }
        FinishedMatchRecord finished = finishedSnapshots.get(matchKey);
        if (finished != null) {
            return new ChunkRunResult(
                "already_finished",
                matchKey,
                finished.outcome().matchId(),
                seq,
                finished.outcome().totalSteps(),
                finished.outcome().spectatorMatchKey()
            );
        }

        ActiveMatch active = null;
        HandedOffMatch handedOff = handedOffMatches.remove(matchKey);
        if (handedOff != null && handedOff.active().continuationSeq == seq) {
            if (activeMatches.size() >= maxActiveMatches) {
                handedOffMatches.putIfAbsent(matchKey, handedOff);
                throw new CapacityExceededException("Worker match capacity reached; retry shortly.");
            }
            active = handedOff.active();
            synchronized (active) {
                active.handedOff = false;
                active.lastActivityAtMs = System.currentTimeMillis();
            }
            if (activeMatches.putIfAbsent(matchKey, active) != null) {
                return toChunkRunResult(ChunkStatus.DUPLICATE, activeMatches.get(matchKey));
            }
            renewBusyMarkers(active);
        } else {
            // Cold failover path: reconstruct match state and deterministic scrambler from Datastore checkpoint.
            TiltyardStore distStore = this.busyStore;
            Optional<MatchCheckpoint> cpOpt = distStore == null ? Optional.empty() : distStore.getMatchCheckpoint(matchKey);
            if (cpOpt.isEmpty()) {
                return new ChunkRunResult("not_found", matchKey, "", seq, 0, "");
            }
            MatchCheckpoint cp = cpOpt.get();
            if (cp.continuationSeq() != seq) {
                return new ChunkRunResult("stale", matchKey, cp.matchId(), cp.continuationSeq(), 0, cp.spectatorMatchKey());
            }
            if (activeMatches.size() >= maxActiveMatches) {
                throw new CapacityExceededException("Worker match capacity reached; retry shortly.");
            }
            gamesLoading.incrementAndGet();
            try {
                java.util.function.Function<String, Game> loader = this.gameLoaderOverride;
                Game game = loader != null ? loader.apply(cp.gameMetaUrl()) : loadGameFromUrl(cp.gameMetaUrl());
                gdlPoolLock.readLock().lock();
                try {
                    boolean compact = config.isWorkerMode();
                    List<byte[]> archivedStatesGz = null;
                    List<Long> stateTimesMs = null;
                    String matchJsonForRestore = cp.matchJson();
                    if (compact) {
                        archivedStatesGz = new ArrayList<>();
                        stateTimesMs = new ArrayList<>();
                        external.JSON.JSONObject cpObj = new external.JSON.JSONObject(cp.matchJson());
                        external.JSON.JSONArray statesArr = cpObj.optJSONArray("states");
                        external.JSON.JSONArray timesArr = cpObj.optJSONArray("stateTimes");
                        if (timesArr != null) {
                            for (int i = 0; i < timesArr.length(); i++) {
                                stateTimesMs.add(timesArr.getLong(i));
                            }
                        }
                        if (statesArr != null && statesArr.length() > 1) {
                            for (int i = 0; i < statesArr.length() - 1; i++) {
                                archivedStatesGz.add(gzipUtf8(statesArr.getString(i)));
                            }
                            external.JSON.JSONArray tailState = new external.JSON.JSONArray();
                            tailState.put(statesArr.getString(statesArr.length() - 1));
                            cpObj.put("states", tailState);
                            if (timesArr != null && timesArr.length() > 0) {
                                external.JSON.JSONArray tailTime = new external.JSON.JSONArray();
                                tailTime.put(timesArr.getLong(timesArr.length() - 1));
                                cpObj.put("stateTimes", tailTime);
                            }
                            matchJsonForRestore = cpObj.toString();
                        }
                    }
                    Match restored = new Match(matchJsonForRestore, game, cp.spectatorAuthToken());
                    restored.enableScrambling();
                    StateMachine machine = new ProverStateMachine();
                    machine.initialize(game.getRules());
                    MachineState restoredLatest = machine.getMachineStateFromSentenceList(restored.getMostRecentState());
                    active = new ActiveMatch(
                        cp.matchKey(),
                        cp.matchId(),
                        cp.gameMetaUrl(),
                        game,
                        machine,
                        restored,
                        List.copyOf(cp.roleNames()),
                        List.copyOf(cp.playerNames()),
                        new ArrayList<>(cp.playerUrls()),
                        List.copyOf(cp.isHuman()),
                        List.copyOf(cp.isRandom()),
                        Map.of(),
                        cp.registeredBusyPlayers() == null ? Set.of() : Set.copyOf(cp.registeredBusyPlayers()),
                        cp.spectatorAuthToken(),
                        cp.continuationSeq(),
                        true,
                        Instant.ofEpochMilli(cp.createdAtMs()),
                        compact,
                        archivedStatesGz,
                        stateTimesMs,
                        restoredLatest
                    );
                    active.spectatorMatchKey = cp.spectatorMatchKey() == null ? "" : cp.spectatorMatchKey();
                    if (cp.legalMoveCounts() != null) {
                        for (int i = 0; i < Math.min(active.legalMoveCounts.length, cp.legalMoveCounts().size()); i++) {
                            active.legalMoveCounts[i] = cp.legalMoveCounts().get(i);
                        }
                    }
                    synchronized (active) {
                        if (!active.match.isCompleted() && !active.aborted) {
                            fillAutomaticMovesLocked(active);
                        }
                    }
                    if (activeMatches.putIfAbsent(matchKey, active) != null) {
                        return toChunkRunResult(ChunkStatus.DUPLICATE, activeMatches.get(matchKey));
                    }
                } finally {
                    gdlPoolLock.readLock().unlock();
                }
            } finally {
                gamesLoading.decrementAndGet();
            }
            renewBusyMarkers(active);
        }

        long deadlineMs = chunkBudget == null || chunkBudget.isZero() || chunkBudget.isNegative()
            ? Long.MAX_VALUE
            : System.currentTimeMillis() + chunkBudget.toMillis();

        ChunkStatus status;
        synchronized (active) {
            if (active.match.isCompleted() || active.aborted) {
                status = active.aborted ? ChunkStatus.ABORTED : ChunkStatus.COMPLETED;
            } else {
                status = null;
            }
        }
        if (status != null) {
            publishNow(active);
            notifyFinishedIfTerminal(active);
        } else {
            status = requestBotMovesIfNeeded(active, deadlineMs);
        }
        return toChunkRunResult(status, active);
    }

    private ChunkRunResult toChunkRunResult(ChunkStatus status, ActiveMatch active) {
        if (active == null) {
            return new ChunkRunResult(status.name().toLowerCase(java.util.Locale.ROOT), "", "", 0, 0, "");
        }
        synchronized (active) {
            return new ChunkRunResult(
                status.name().toLowerCase(java.util.Locale.ROOT),
                active.matchKey,
                active.matchId,
                active.continuationSeq,
                active.match.getMoveHistory().size(),
                active.spectatorMatchKey
            );
        }
    }

    ActiveMatch getActiveMatchForTest(String matchKey) {
        return activeMatches.get(matchKey);
    }

    StartMatchResult startMatchWithGame(
        StartMatchRequest req,
        String normalizedGameUrl,
        Game game,
        List<PlayerRecord> registeredPlayers
    ) throws Exception {
        ActiveMatch active = registerMatchWithGame(req, normalizedGameUrl, game, registeredPlayers, null);
        String matchKey = active.matchKey;
        String matchId = active.matchId;
        Map<Integer, String> seatTokens = new HashMap<>(active.seatTokens);

        ObjectNode snapshot;
        boolean alreadyTerminal;
        synchronized (active) {
            // Advance immediately if no human or robot moves are needed on turn 0
            while (!active.aborted && !active.match.isCompleted() && active.allMovesReady()) {
                advanceLocked(active);
            }
            snapshot = buildPublicSnapshotLocked(active);
            alreadyTerminal = active.match.isCompleted() || active.aborted;
        }
        sseBroadcaster.publish("match:" + matchKey, "update", snapshot.toString());

        if (active.hasComputerPlayers() && !alreadyTerminal) {
            executor.submit(() -> runStartAndBotLoop(active, Long.MAX_VALUE));
        } else {
            active.started = true;
            publishAsync(active, alreadyTerminal);
        }

        return new StartMatchResult(matchKey, matchId, Collections.unmodifiableMap(seatTokens), snapshot);
    }

    private ActiveMatch registerMatchWithGame(
        StartMatchRequest req,
        String normalizedGameUrl,
        Game game,
        List<PlayerRecord> registeredPlayers,
        String presetMatchKey
    ) throws Exception {
        ActiveMatch active;
        Map<Integer, String> seatTokens = new HashMap<>();
        Set<String> busyNow = new HashSet<>(busyPlayerNames());
        TiltyardStore distStore = this.busyStore;
        long claimNowMs = System.currentTimeMillis();
        if (distStore != null) {
            busyNow.addAll(distStore.listBusyPlayerNames(claimNowMs));
        }
        List<String> claimedBusyPlayers = new ArrayList<>();
        String claimedMatchKey = (presetMatchKey != null && !presetMatchKey.isBlank())
            ? presetMatchKey
            : CryptoTokens.generateToken(16);
        boolean matchRegistered = false;
        gdlPoolLock.readLock().lock();
        try {
            List<Role> roles = Role.computeRoles(game.getRules());
            if (roles.size() != req.playerCodes().size()) {
                throw new IllegalArgumentException(
                    "Game has " + roles.size() + " roles, but " + req.playerCodes().size() + " player entries were provided."
                );
            }

            Map<String, PlayerRecord> playersByName = new HashMap<>();
            for (PlayerRecord p : registeredPlayers) {
                playersByName.put(p.name(), p);
            }

            List<String> roleNames = new ArrayList<>(roles.size());
            List<String> playerNames = new ArrayList<>(roles.size());
            List<String> playerUrls = new ArrayList<>(roles.size());
            List<Boolean> isHuman = new ArrayList<>(roles.size());
            List<Boolean> isRandom = new ArrayList<>(roles.size());

            for (int i = 0; i < roles.size(); i++) {
                roleNames.add(roles.get(i).getName().getValue());
                String code = req.playerCodes().get(i) == null ? "" : req.playerCodes().get(i).trim();
                if (code.isEmpty() || code.equalsIgnoreCase("human")) {
                    playerNames.add("Human");
                    playerUrls.add(null);
                    isHuman.add(true);
                    isRandom.add(false);
                    seatTokens.put(i, CryptoTokens.generateToken());
                } else if (code.equalsIgnoreCase("random")) {
                    playerNames.add("Random");
                    playerUrls.add(null);
                    isHuman.add(false);
                    isRandom.add(true);
                } else if (code.startsWith("tiltyard://")) {
                    String name = code.substring("tiltyard://".length());
                    PlayerRecord p = playersByName.get(name);
                    if (p == null || p.url().isBlank()) {
                        throw new IllegalArgumentException("Unknown or unconfigured Tiltyard player: " + name);
                    }
                    boolean hasPresetKey = presetMatchKey != null && !presetMatchKey.isBlank();
                    if (!hasPresetKey && !REGULAR_TOURNAMENT_NAME.equals(req.tournamentName()) && busyNow.contains(p.name())) {
                        throw new CapacityExceededException("Player is currently busy in another match: " + p.name());
                    }
                    if (distStore != null && !claimedBusyPlayers.contains(p.name())) {
                        if (!distStore.tryMarkPlayerBusy(p.name(), claimedMatchKey, claimNowMs, BUSY_MARKER_TTL_MS)) {
                            throw new CapacityExceededException("Player is currently busy in another match: " + p.name());
                        }
                        claimedBusyPlayers.add(p.name());
                    }
                    String normalizedUrl = validateAndNormalizeBotUrl(p.url());
                    playerNames.add(p.name());
                    playerUrls.add(normalizedUrl);
                    isHuman.add(false);
                    isRandom.add(false);
                } else {
                    String normalizedUrl = validateAndNormalizeBotUrl(code);
                    playerNames.add("RemoteBot");
                    playerUrls.add(normalizedUrl);
                    isHuman.add(false);
                    isRandom.add(false);
                }
            }

            int startClock = clamp(req.startClock(), MIN_CLOCK_SECONDS, MAX_START_CLOCK_SECONDS);
            int playClock = clamp(req.playClock(), MIN_CLOCK_SECONDS, MAX_PLAY_CLOCK_SECONDS);
            String gameSlug = extractGameSlug(normalizedGameUrl);
            String matchId = "tiltyard." + gameSlug + "." + System.currentTimeMillis() + "." + CryptoTokens.generateToken(16).substring(0, 8);
            String matchKey = claimedMatchKey;

            Match match = new Match(
                matchId,
                Math.max(-1, req.previewClock()),
                startClock,
                playClock,
                game,
                req.tournamentName() == null ? "tiltyard_requested" : req.tournamentName()
            );
            match.setPlayerNamesFromHost(playerNames);
            match.setWhichPlayersAreHuman(isHuman);
            match.enableScrambling();

            StateMachine machine = new ProverStateMachine();
            machine.initialize(game.getRules());
            MachineState initialState = machine.getInitialState();
            boolean compact = config.isWorkerMode();
            match.appendErrors(new ArrayList<>(Collections.nCopies(roles.size(), "")));
            if (machine.isTerminal(initialState)) {
                match.markCompleted(machine.getGoals(initialState));
            }

            active = new ActiveMatch(
                matchKey,
                matchId,
                normalizedGameUrl,
                game,
                machine,
                match,
                roleNames,
                playerNames,
                playerUrls,
                isHuman,
                isRandom,
                seatTokens,
                new HashSet<>(claimedBusyPlayers),
                null,
                0,
                false,
                Instant.now(),
                compact,
                null,
                null,
                null
            );
            active.recordState(initialState);
            fillAutomaticMovesLocked(active);
            activeMatches.put(matchKey, active);
            matchRegistered = true;
            return active;
        } finally {
            gdlPoolLock.readLock().unlock();
            if (!matchRegistered && distStore != null) {
                for (String claimed : claimedBusyPlayers) {
                    distStore.clearPlayerBusy(claimed, claimedMatchKey);
                }
            }
        }
    }

    public MoveResult submitHumanMove(String matchKey, int playerIndex, int forStep, String moveTerm, String seatToken) {
        ActiveMatch active = activeMatches.get(matchKey);
        if (active == null) {
            FinishedMatchRecord finished = finishedSnapshots.get(matchKey);
            if (finished != null) {
                return new MoveResult(409, "Match is already finished.", finished.snapshot().deepCopy());
            }
            return new MoveResult(404, "Match not found.", null);
        }
        ObjectNode snapshot;
        boolean terminal;
        synchronized (active) {
            if (active.aborted || active.match.isCompleted()) {
                return new MoveResult(409, "Match is already finished.", buildPublicSnapshotLocked(active));
            }
            if (playerIndex < 0 || playerIndex >= active.roleNames.size() || !active.isHuman.get(playerIndex)) {
                return new MoveResult(400, "Seat is not a human seat.", null);
            }
            String expectedToken = active.seatTokens.get(playerIndex);
            if (!CryptoTokens.matches(expectedToken, seatToken)) {
                return new MoveResult(403, "Invalid or missing seat capability token.", null);
            }
            if (forStep != active.match.getMoveHistory().size()) {
                return new MoveResult(409, "Stale step number.", buildPublicSnapshotLocked(active));
            }
            try {
                Role role = active.machine.getRoles().get(playerIndex);
                MachineState state = active.currentState();
                Move parsed = active.machine.getMoveFromTerm(GdlFactory.createTerm(moveTerm));
                List<Move> legal = active.machine.getLegalMoves(state, role);
                if (!legal.contains(parsed)) {
                    return new MoveResult(400, "Illegal move for current state.", buildPublicSnapshotLocked(active));
                }
                active.pendingMoves[playerIndex] = parsed.toString();
                active.pendingErrors[playerIndex] = "";
                active.lastActivityAtMs = System.currentTimeMillis();
            } catch (Exception e) {
                return new MoveResult(400, "Could not parse move.", buildPublicSnapshotLocked(active));
            }

            while (!active.aborted && !active.match.isCompleted() && active.allMovesReady()) {
                advanceLocked(active);
            }
            snapshot = buildPublicSnapshotLocked(active);
            terminal = active.match.isCompleted() || active.aborted;
        }
        sseBroadcaster.publish("match:" + matchKey, "update", snapshot.toString());
        if (terminal && active.hasComputerPlayers()) {
            executor.submit(() -> {
                publishNow(active);
                List<Move> finalMoves;
                boolean abortedNow;
                synchronized (active) {
                    abortedNow = active.aborted;
                    int lastIdx = active.match.getMoveHistory().size() - 1;
                    finalMoves = lastIdx >= 0 ? toMoveList(active, active.match.getMoveHistory().get(lastIdx)) : null;
                }
                if (abortedNow) {
                    sendTerminalBotMessage(active, RequestBuilder.getAbortRequest(active.matchId));
                } else {
                    sendTerminalBotMessage(
                        active,
                        RequestBuilder.getStopRequest(active.matchId, finalMoves, active.match.getGdlScrambler())
                    );
                }
                notifyFinishedIfTerminal(active);
            });
        } else {
            publishAsync(active, terminal);
            if (active.hasComputerPlayers() && !terminal) {
                executor.submit(() -> requestBotMovesIfNeeded(active, Long.MAX_VALUE));
            }
        }
        return new MoveResult(200, "accepted", snapshot);
    }

    public MoveResult abortMatch(String matchKey, String seatToken, boolean isAdmin) {
        ActiveMatch active = activeMatches.get(matchKey);
        if (active == null) {
            return new MoveResult(404, "Match not found.", null);
        }
        boolean authorized = isAdmin || active.seatTokens.values().stream()
            .anyMatch(expected -> CryptoTokens.matches(expected, seatToken));
        if (!authorized) {
            return new MoveResult(403, "Valid seat token or admin claim required to abort match.", null);
        }
        ObjectNode snapshot;
        boolean transitionedAborted = false;
        synchronized (active) {
            if (!active.match.isCompleted() && !active.aborted) {
                active.aborted = true;
                active.match.markAborted();
                transitionedAborted = true;
            }
            snapshot = buildPublicSnapshotLocked(active);
        }
        if (transitionedAborted) {
            sseBroadcaster.publish("match:" + matchKey, "update", snapshot.toString());
            publishAsync(active, true);
            if (active.hasComputerPlayers()) {
                executor.submit(() -> sendTerminalBotMessage(active, RequestBuilder.getAbortRequest(active.matchId)));
            }
        }
        return new MoveResult(200, transitionedAborted ? "aborted" : "already_ended", snapshot);
    }

    public Optional<ObjectNode> getMatchSnapshot(String matchKey) {
        ActiveMatch active = activeMatches.get(matchKey);
        if (active != null) {
            synchronized (active) {
                return Optional.of(buildPublicSnapshotLocked(active));
            }
        }
        FinishedMatchRecord finished = finishedSnapshots.get(matchKey);
        if (finished != null) {
            return Optional.of(finished.snapshot().deepCopy());
        }
        return Optional.empty();
    }

    public ArrayNode listMatches() {
        ArrayNode arr = MAPPER.createArrayNode();
        Set<String> seen = new HashSet<>();
        for (ActiveMatch active : activeMatches.values()) {
            synchronized (active) {
                seen.add(active.matchKey);
                arr.add(buildMatchSummaryLocked(active));
            }
        }
        for (Map.Entry<String, FinishedMatchRecord> entry : finishedSnapshots.entrySet()) {
            if (seen.add(entry.getKey())) {
                arr.add(entry.getValue().summary().deepCopy());
            }
        }
        return arr;
    }

    private ObjectNode buildMatchSummaryLocked(ActiveMatch active) {
        ObjectNode summary = MAPPER.createObjectNode();
        summary.put("matchKey", active.matchKey);
        summary.put("matchId", active.matchId);
        summary.put("gameMetaURL", active.gameMetaUrl);
        summary.put("gameName", active.game.getName() != null ? active.game.getName() : extractGameSlug(active.gameMetaUrl));
        summary.put("step", active.match.getMoveHistory().size());
        summary.put("isCompleted", active.match.isCompleted());
        summary.put("isAborted", active.aborted);
        summary.put("createdAt", active.createdAt.toString());
        summary.put("lastMoveAt", active.lastMoveTimestampMs());
        summary.put("spectatorMatchKey", active.spectatorMatchKey);
        ArrayNode players = summary.putArray("playerNames");
        active.playerNames.forEach(players::add);
        return summary;
    }

    public int activeMatchCount() {
        return activeMatches.size();
    }

    public Set<String> busyPlayerNames() {
        Set<String> busy = new HashSet<>();
        for (ActiveMatch active : activeMatches.values()) {
            synchronized (active) {
                if (active.match.isCompleted() || active.aborted) {
                    continue;
                }
                for (int i = 0; i < active.playerNames.size(); i++) {
                    if (active.playerUrls.get(i) != null) {
                        busy.add(active.playerNames.get(i));
                    }
                }
            }
        }
        return Set.copyOf(busy);
    }

    /**
     * Waits up to {@code timeout} for a match (and its final spectator publish) to finish.
     * If the wait window elapses while the match is still running, leaves the match running
     * instead of aborting it and returns a current outcome snapshot.
     */
    public Optional<MatchOutcome> awaitMatchCompletion(String matchKey, Duration timeout) {
        ActiveMatch active = activeMatches.get(matchKey);
        if (active == null) {
            FinishedMatchRecord finished = finishedSnapshots.get(matchKey);
            return finished != null ? Optional.of(finished.outcome()) : Optional.empty();
        }
        try {
            MatchOutcome outcome = active.finishedFuture.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            return Optional.of(outcome);
        } catch (TimeoutException e) {
            int currentStep;
            synchronized (active) {
                currentStep = active.match.getMoveHistory().size();
            }
            LOG.warn(
                "Wait window ({}s) elapsed for match {} at step {}; leaving match running rather than aborting.",
                timeout.toSeconds(),
                active.matchId,
                currentStep
            );
            return Optional.of(buildOutcome(active));
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return Optional.of(buildOutcome(active));
        }
    }

    private ChunkStatus runStartAndBotLoop(ActiveMatch active, long chunkDeadlineMs) {
        List<Role> roles = active.machine.getRoles();
        int previewClock = active.match.getPreviewClock();
        if (previewClock > 0) {
            List<CompletableFuture<Void>> previewFutures = new ArrayList<>();
            Duration previewTimeout = Duration.ofSeconds(previewClock + START_CLOCK_GRACE_SECONDS);
            String previewReq = RequestBuilder.getPreviewRequest(
                active.game.getRules(),
                previewClock,
                active.match.getGdlScrambler()
            );
            for (int i = 0; i < roles.size(); i++) {
                final int seat = i;
                String url = active.playerUrls.get(seat);
                if (url == null || url.isBlank()) {
                    continue;
                }
                CompletableFuture<Void> previewFuture = CompletableFuture.runAsync(() -> {
                    try {
                        httpClient.post(
                            URI.create(url),
                            GGP_CONTENT_TYPE,
                            previewReq.getBytes(StandardCharsets.UTF_8),
                            GGP_HEADERS,
                            previewTimeout,
                            BOT_MAX_RESPONSE_BYTES
                        );
                    } catch (Exception e) {
                        LOG.warn("PREVIEW request failed for match {} seat {}: {}", active.matchKey, seat, e.getMessage());
                    }
                }, executor)
                    .orTimeout(previewTimeout.toMillis() + 500L, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        LOG.warn("PREVIEW request timed out for match {} seat {}: {}", active.matchKey, seat, ex.getMessage());
                        return null;
                    });
                previewFutures.add(previewFuture);
            }
            CompletableFuture.allOf(previewFutures.toArray(new CompletableFuture[0])).join();
        }

        List<CompletableFuture<String[]>> startFutures = new ArrayList<>();
        Duration startTimeout = Duration.ofSeconds(active.match.getStartClock() + START_CLOCK_GRACE_SECONDS);
        for (int i = 0; i < roles.size(); i++) {
            final int seat = i;
            String url = active.playerUrls.get(seat);
            if (url == null || url.isBlank()) {
                continue;
            }
            String req = RequestBuilder.getStartRequest(
                active.matchId,
                roles.get(seat),
                active.game.getRules(),
                active.match.getStartClock(),
                active.match.getPlayClock(),
                active.match.getGdlScrambler()
            );
            CompletableFuture<String[]> startFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    SsrfSafeHttpClient.HttpResult resp = httpClient.post(
                        URI.create(url),
                        GGP_CONTENT_TYPE,
                        req.getBytes(StandardCharsets.UTF_8),
                        GGP_HEADERS,
                        startTimeout,
                        BOT_MAX_RESPONSE_BYTES
                    );
                    if (resp.statusCode() != 200) {
                        LOG.warn("START returned HTTP {} for match {} seat {}", resp.statusCode(), active.matchKey, seat);
                        return new String[] { String.valueOf(seat), "CE HTTP " + resp.statusCode() };
                    }
                    return new String[] { String.valueOf(seat), "" };
                } catch (java.net.http.HttpTimeoutException e) {
                    LOG.warn("START request timed out for match {} seat {}: {}", active.matchKey, seat, e.getMessage());
                    return new String[] { String.valueOf(seat), "TO" };
                } catch (Exception e) {
                    LOG.warn("START request failed for match {} seat {}: {}", active.matchKey, seat, e.getMessage());
                    return new String[] { String.valueOf(seat), "CE" };
                }
            }, executor)
                .completeOnTimeout(
                    new String[] { String.valueOf(seat), "TO" },
                    startTimeout.toMillis() + 500L,
                    TimeUnit.MILLISECONDS
                );
            startFutures.add(startFuture);
        }
        List<String[]> startResults = startFutures.stream().map(CompletableFuture::join).toList();
        synchronized (active) {
            List<List<String>> errorHistory = active.match.getErrorHistory();
            if (errorHistory != null && !errorHistory.isEmpty()) {
                List<String> turnZero = errorHistory.get(0);
                for (String[] res : startResults) {
                    int seat = Integer.parseInt(res[0]);
                    String err = res[1];
                    if (err != null && !err.isEmpty() && seat >= 0 && seat < turnZero.size()) {
                        turnZero.set(seat, err);
                    }
                }
            }
            active.started = true;
            active.lastActivityAtMs = System.currentTimeMillis();
        }
        publishMidMatchIfDue(active, true);
        return requestBotMovesIfNeeded(active, chunkDeadlineMs);
    }

    private record BotMoveFetch(int seat, String chosenMove, String error) {}

    private ChunkStatus requestBotMovesIfNeeded(ActiveMatch active, long chunkDeadlineMs) {
        synchronized (active) {
            if (active.advancing || active.handedOff || active.aborted || active.match.isCompleted() || !active.started) {
                if (active.match.isCompleted()) return ChunkStatus.COMPLETED;
                if (active.aborted) return ChunkStatus.ABORTED;
                if (active.handedOff) return ChunkStatus.HANDED_OFF;
                return ChunkStatus.IDLE_WAITING;
            }
            active.advancing = true;
        }
        ChunkStatus finalStatus = ChunkStatus.IDLE_WAITING;
        try {
            while (true) {
                int step;
                List<Move> lastMoves;
                List<Integer> waitingBots = new ArrayList<>();
                boolean shouldHandOff = false;
                synchronized (active) {
                    if (active.handedOff) {
                        active.advancing = false;
                        finalStatus = ChunkStatus.HANDED_OFF;
                        break;
                    }
                    if (active.aborted || active.match.isCompleted()) {
                        active.advancing = false;
                        finalStatus = active.aborted ? ChunkStatus.ABORTED : ChunkStatus.COMPLETED;
                        break;
                    }
                    step = active.match.getMoveHistory().size();
                    for (int i = 0; i < active.playerUrls.size(); i++) {
                        if (active.playerUrls.get(i) != null && active.pendingMoves[i] == null) {
                            waitingBots.add(i);
                        }
                    }
                    if (waitingBots.isEmpty()) {
                        active.advancing = false;
                        finalStatus = ChunkStatus.IDLE_WAITING;
                        break;
                    }
                    if ((shuttingDown || (chunkDeadlineMs != Long.MAX_VALUE && System.currentTimeMillis() >= chunkDeadlineMs))
                        && busyStore != null
                        && taskDispatcher != null) {
                        shouldHandOff = true;
                    }
                    lastMoves = step == 0 ? null : toMoveList(active, active.match.getMoveHistory().get(step - 1));
                }

                if (shouldHandOff) {
                    finalStatus = handoffMatchChunk(active);
                    break;
                }

                String playReq = RequestBuilder.getPlayRequest(active.matchId, lastMoves, active.match.getGdlScrambler());
                Duration playTimeout = Duration.ofSeconds(active.match.getPlayClock() + PLAY_CLOCK_GRACE_SECONDS);
                List<CompletableFuture<BotMoveFetch>> futures = new ArrayList<>(waitingBots.size());
                for (int seat : waitingBots) {
                    String botUrl = active.playerUrls.get(seat);
                    futures.add(
                        CompletableFuture.supplyAsync(
                            () -> fetchBotMove(active, seat, botUrl, playReq, playTimeout),
                            executor
                        ).completeOnTimeout(
                            new BotMoveFetch(seat, null, "TO"),
                            playTimeout.toMillis() + 500L,
                            TimeUnit.MILLISECONDS
                        )
                    );
                }
                List<BotMoveFetch> responses = futures.stream().map(CompletableFuture::join).toList();

                for (BotMoveFetch resp : responses) {
                    int seat = resp.seat();
                    String chosenMove = resp.chosenMove();
                    String error = resp.error();
                    synchronized (active) {
                        if (active.handedOff || active.aborted || active.match.isCompleted() || step != active.match.getMoveHistory().size()) {
                            break;
                        }
                        if (chosenMove == null) {
                            try {
                                List<Move> legal = active.machine.getLegalMoves(active.currentState(), active.machine.getRoles().get(seat));
                                chosenMove = legal.get(ThreadLocalRandom.current().nextInt(legal.size())).toString();
                            } catch (Exception fallbackErr) {
                                LOG.error("Failed computing fallback move for match {} seat {}: {}", active.matchKey, seat, fallbackErr.getMessage());
                                active.aborted = true;
                                active.match.markAborted();
                                break;
                            }
                        } else if (error.isEmpty()) {
                            active.legalMoveCounts[seat]++;
                        }
                        active.pendingMoves[seat] = chosenMove;
                        active.pendingErrors[seat] = error;
                    }
                }

                ObjectNode snapshot = null;
                boolean stateUpdated = false;
                boolean completed = false;
                boolean abortedNow = false;
                synchronized (active) {
                    if (active.handedOff) {
                        active.advancing = false;
                        finalStatus = ChunkStatus.HANDED_OFF;
                        break;
                    }
                    if (!active.aborted && !active.match.isCompleted() && active.allMovesReady()) {
                        while (!active.handedOff && !active.aborted && !active.match.isCompleted() && active.allMovesReady()) {
                            advanceLocked(active);
                        }
                        stateUpdated = true;
                        snapshot = shouldPublishSse(active.matchKey) ? buildPublicSnapshotLocked(active) : null;
                        completed = active.match.isCompleted();
                        abortedNow = active.aborted;
                        if (completed || abortedNow) {
                            active.advancing = false;
                        }
                    } else if (active.aborted) {
                        stateUpdated = true;
                        snapshot = shouldPublishSse(active.matchKey) ? buildPublicSnapshotLocked(active) : null;
                        abortedNow = true;
                        active.advancing = false;
                    } else {
                        active.advancing = false;
                        finalStatus = ChunkStatus.IDLE_WAITING;
                        break;
                    }
                }
                if (stateUpdated) {
                    if (snapshot != null) {
                        sseBroadcaster.publish("match:" + active.matchKey, "update", snapshot.toString());
                    }
                    if (completed || abortedNow) {
                        publishNow(active);
                        if (completed) {
                            List<Move> finalMoves;
                            synchronized (active) {
                                int lastIdx = active.match.getMoveHistory().size() - 1;
                                finalMoves = lastIdx >= 0 ? toMoveList(active, active.match.getMoveHistory().get(lastIdx)) : null;
                            }
                            sendTerminalBotMessage(active, RequestBuilder.getStopRequest(active.matchId, finalMoves, active.match.getGdlScrambler()));
                            finalStatus = ChunkStatus.COMPLETED;
                        } else {
                            sendTerminalBotMessage(active, RequestBuilder.getAbortRequest(active.matchId));
                            finalStatus = ChunkStatus.ABORTED;
                        }
                        notifyFinishedIfTerminal(active);
                        break;
                    } else {
                        publishMidMatchIfDue(active, false);
                    }
                }
            }
        } finally {
            synchronized (active) {
                active.advancing = false;
            }
            if (!active.handedOff && (active.match.isCompleted() || active.aborted)) {
                notifyFinishedIfTerminal(active);
            }
        }
        return finalStatus;
    }

    private ChunkStatus handoffMatchChunk(ActiveMatch active) {
        TiltyardStore distStore = this.busyStore;
        MatchTaskDispatcher dispatcher = this.taskDispatcher;
        long now = System.currentTimeMillis();
        int nextSeq;
        MatchCheckpoint checkpoint;
        synchronized (active) {
            if (active.handedOff) {
                active.advancing = false;
                return ChunkStatus.HANDED_OFF;
            }
            if (active.aborted || active.match.isCompleted()) {
                active.advancing = false;
                return active.aborted ? ChunkStatus.ABORTED : ChunkStatus.COMPLETED;
            }
            nextSeq = ++active.continuationSeq;
            active.handedOff = true;
            active.advancing = false;
            List<Integer> legals = new ArrayList<>(active.legalMoveCounts.length);
            for (int c : active.legalMoveCounts) {
                legals.add(c);
            }
            checkpoint = new MatchCheckpoint(
                active.matchKey,
                nextSeq,
                active.matchId,
                active.gameMetaUrl,
                active.toMatchJson(),
                List.copyOf(active.roleNames),
                List.copyOf(active.playerNames),
                new ArrayList<>(active.playerUrls),
                List.copyOf(active.isHuman),
                List.copyOf(active.isRandom),
                Set.copyOf(active.registeredBusyPlayers),
                active.spectatorAuthToken,
                active.spectatorMatchKey == null ? "" : active.spectatorMatchKey,
                legals,
                active.match.getTournamentNameFromHost() == null ? "" : active.match.getTournamentNameFromHost(),
                active.createdAt.toEpochMilli(),
                now
            );
        }

        boolean movedToHandedOff = false;
        try {
            renewBusyMarkers(active);
            distStore.saveMatchCheckpoint(checkpoint);
            handedOffMatches.put(active.matchKey, new HandedOffMatch(active, now));
            activeMatches.remove(active.matchKey, active);
            movedToHandedOff = true;
            dispatcher.enqueueMatchContinuation(active.matchKey, nextSeq);
            LOG.info("Handed off match {} (matchJsonChars={}, continuationSeq={})", active.matchId, checkpoint.matchJson().length(), nextSeq);
            maybeDrainGdlPool();
            return ChunkStatus.HANDED_OFF;
        } catch (Exception e) {
            LOG.error("Failed handing off match {} (seq={}); aborting cleanly: {}", active.matchId, nextSeq, e.getMessage(), e);
            if (movedToHandedOff) {
                handedOffMatches.remove(active.matchKey);
                activeMatches.put(active.matchKey, active);
            }
            ObjectNode snapshot;
            synchronized (active) {
                active.handedOff = false;
                if (!active.match.isCompleted() && !active.aborted) {
                    active.aborted = true;
                    active.match.markAborted();
                }
                snapshot = shouldPublishSse(active.matchKey) ? buildPublicSnapshotLocked(active) : null;
            }
            if (snapshot != null) {
                sseBroadcaster.publish("match:" + active.matchKey, "update", snapshot.toString());
            }
            publishNow(active);
            if (active.hasComputerPlayers()) {
                sendTerminalBotMessage(active, RequestBuilder.getAbortRequest(active.matchId));
            }
            notifyFinishedIfTerminal(active);
            return ChunkStatus.ABORTED;
        }
    }

    private void renewBusyMarkers(ActiveMatch active) {
        TiltyardStore distStore = this.busyStore;
        if (distStore == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (String name : active.registeredBusyPlayers) {
            distStore.tryMarkPlayerBusy(name, active.matchKey, now, BUSY_MARKER_TTL_MS);
        }
    }

    private BotMoveFetch fetchBotMove(ActiveMatch active, int seat, String botUrl, String playReq, Duration playTimeout) {
        String chosenMove = null;
        String error = "";
        try {
            SsrfSafeHttpClient.HttpResult resp = httpClient.post(
                URI.create(botUrl),
                GGP_CONTENT_TYPE,
                playReq.getBytes(StandardCharsets.UTF_8),
                GGP_HEADERS,
                playTimeout,
                BOT_MAX_RESPONSE_BYTES
            );
            if (resp.statusCode() == 200) {
                String raw = resp.bodyUtf8().trim();
                try {
                    String unscrambled = active.match.getGdlScrambler().unscramble(raw).toString();
                    synchronized (active) {
                        Move m = active.machine.getMoveFromTerm(GdlFactory.createTerm(unscrambled));
                        if (active.machine.getLegalMoves(active.currentState(), active.machine.getRoles().get(seat)).contains(m)) {
                            chosenMove = m.toString();
                        } else {
                            error = "IL " + sanitizeErrorSnippet(raw);
                        }
                    }
                } catch (Exception | StackOverflowError parseErr) {
                    error = "IL " + sanitizeErrorSnippet(raw);
                }
            } else {
                error = "CE HTTP " + resp.statusCode();
            }
        } catch (java.net.http.HttpTimeoutException e) {
            error = "TO";
            LOG.warn("PLAY request timed out for match {} seat {}: {}", active.matchKey, seat, e.getMessage());
        } catch (Exception e) {
            error = "CE";
            LOG.warn("PLAY request failed for match {} seat {}: {}", active.matchKey, seat, e.getMessage());
        }
        return new BotMoveFetch(seat, chosenMove, error);
    }

    private static String sanitizeErrorSnippet(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_ERROR_SNIPPET_CHARS + 3));
        boolean prevSpace = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
            if (sb.length() >= MAX_ERROR_SNIPPET_CHARS) {
                if (i + 1 < raw.length()) {
                    sb.append("...");
                }
                break;
            }
        }
        return sb.toString().trim();
    }

    private void sendTerminalBotMessage(ActiveMatch active, String body) {
        if (!active.terminalMessageSent.compareAndSet(false, true)) {
            return;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (String url : active.playerUrls) {
            if (url == null || url.isBlank()) {
                continue;
            }
            CompletableFuture<Void> terminalFuture = CompletableFuture.runAsync(() -> {
                try {
                    httpClient.post(
                        URI.create(url),
                        GGP_CONTENT_TYPE,
                        body.getBytes(StandardCharsets.UTF_8),
                        GGP_HEADERS,
                        TERMINAL_BOT_TIMEOUT,
                        BOT_MAX_RESPONSE_BYTES
                    );
                } catch (Exception e) {
                    LOG.debug("Terminal bot message failed for {}: {}", active.matchKey, e.getMessage());
                }
            }, executor)
                .orTimeout(TERMINAL_BOT_TIMEOUT.toMillis() + 500L, TimeUnit.MILLISECONDS)
                .exceptionally(ex -> null);
            futures.add(terminalFuture);
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    }

    private void advanceLocked(ActiveMatch active) {
        try {
            List<Move> moves = new ArrayList<>(active.pendingMoves.length);
            List<String> errors = new ArrayList<>(active.pendingErrors.length);
            for (int i = 0; i < active.pendingMoves.length; i++) {
                moves.add(active.machine.getMoveFromTerm(GdlFactory.createTerm(active.pendingMoves[i])));
                errors.add(active.pendingErrors[i] == null ? "" : active.pendingErrors[i]);
                active.pendingMoves[i] = null;
                active.pendingErrors[i] = null;
            }
            MachineState nextState = active.machine.getNextState(active.currentState(), moves);
            active.recordState(nextState);
            active.match.appendMoves2(moves);
            active.match.appendErrors(errors);
            active.lastActivityAtMs = System.currentTimeMillis();
            if (active.machine.isTerminal(nextState)) {
                active.match.markCompleted(active.machine.getGoals(nextState));
            } else if (active.match.getMoveHistory().size() >= MAX_MATCH_STEPS) {
                LOG.warn("Match {} hit safety step cap ({}); aborting.", active.matchId, MAX_MATCH_STEPS);
                active.aborted = true;
                active.match.markAborted();
            } else {
                fillAutomaticMovesLocked(active);
            }
        } catch (Exception e) {
            LOG.error("Failed advancing match {}: {}", active.matchKey, e.getMessage(), e);
            active.aborted = true;
            active.match.markAborted();
        }
    }

    private void fillAutomaticMovesLocked(ActiveMatch active) {
        try {
            MachineState state = active.currentState();
            List<Role> roles = active.machine.getRoles();
            for (int i = 0; i < roles.size(); i++) {
                if (active.playerUrls.get(i) != null) {
                    continue;
                }
                List<Move> legal = active.machine.getLegalMoves(state, roles.get(i));
                if (legal.size() == 1) {
                    active.pendingMoves[i] = legal.get(0).toString();
                    active.pendingErrors[i] = "";
                } else if (active.isRandom.get(i)) {
                    active.pendingMoves[i] = legal.get(ThreadLocalRandom.current().nextInt(legal.size())).toString();
                    active.pendingErrors[i] = "";
                }
            }
        } catch (Exception e) {
            LOG.warn("Could not compute automatic moves for {}: {}", active.matchKey, e.getMessage());
        }
    }

    private List<Move> toMoveList(ActiveMatch active, List<GdlTerm> terms) {
        List<Move> moves = new ArrayList<>(terms.size());
        for (GdlTerm term : terms) {
            try {
                moves.add(active.machine.getMoveFromTerm(term));
            } catch (Exception e) {
                moves.add(new Move(GdlPool.getConstant("noop")));
            }
        }
        return moves;
    }

    private ObjectNode buildPublicSnapshotLocked(ActiveMatch active) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("matchKey", active.matchKey);
        node.put("matchId", active.matchId);
        node.put("gameMetaURL", active.gameMetaUrl);
        node.put("gameName", active.game.getName() != null ? active.game.getName() : extractGameSlug(active.gameMetaUrl));
        node.put("step", active.match.getMoveHistory().size());
        node.put("isCompleted", active.match.isCompleted());
        node.put("isAborted", active.aborted);
        node.put("startClock", active.match.getStartClock());
        node.put("playClock", active.match.getPlayClock());
        node.put("spectatorMatchKey", active.spectatorMatchKey);
        node.put("spectatorPublished", active.finalPublished);
        node.put("lastPublishedError", active.lastPublishedError);

        ArrayNode roles = node.putArray("gameRoleNames");
        ArrayNode names = node.putArray("playerNamesFromHost");
        ArrayNode humans = node.putArray("isPlayerHuman");
        ArrayNode pending = node.putArray("waitingForSeat");
        for (int i = 0; i < active.roleNames.size(); i++) {
            roles.add(active.roleNames.get(i));
            names.add(active.playerNames.get(i));
            humans.add(active.isHuman.get(i));
            pending.add(active.pendingMoves[i] == null && !active.match.isCompleted() && !active.aborted);
        }

        // Current state string for @ggp/ui XSLT rendering
        MachineState state = active.currentState();
        node.put("currentState", state.toString());

        if (active.match.isCompleted() && active.match.getGoalValues() != null) {
            ArrayNode goals = node.putArray("goalValues");
            for (Integer g : active.match.getGoalValues()) {
                goals.add(g);
            }
        }

        // Legal moves per human seat (never exposes seatTokens!)
        ObjectNode legalBySeat = node.putObject("legalMoves");
        if (!active.match.isCompleted() && !active.aborted) {
            for (int i = 0; i < active.roleNames.size(); i++) {
                if (active.isHuman.get(i) && active.pendingMoves[i] == null) {
                    try {
                        ArrayNode seatLegal = legalBySeat.putArray(String.valueOf(i));
                        for (Move m : active.machine.getLegalMoves(state, active.machine.getRoles().get(i))) {
                            seatLegal.add(m.toString());
                        }
                    } catch (Exception ignored) {
                        legalBySeat.putArray(String.valueOf(i));
                    }
                }
            }
        }
        return node;
    }

    private void publishMidMatchIfDue(ActiveMatch active, boolean forceImmediate) {
        long intervalMs = config.midMatchPublishIntervalMs();
        long now = System.currentTimeMillis();
        boolean shouldPublish;
        synchronized (active) {
            shouldPublish = forceImmediate
                || intervalMs <= 0L
                || active.lastMidMatchPublishAtMs == 0L
                || (now - active.lastMidMatchPublishAtMs) >= intervalMs;
            if (shouldPublish) {
                active.lastMidMatchPublishAtMs = now;
            }
        }
        if (shouldPublish) {
            publishAsync(active, false);
        }
    }

    private void publishAsync(ActiveMatch active, boolean notifyOnComplete) {
        executor.submit(() -> {
            publishNow(active);
            if (notifyOnComplete) {
                notifyFinishedIfTerminal(active);
            }
        });
    }

    private void publishNow(ActiveMatch active) {
        String base = config.matchesBaseUrl();
        if (base == null || base.isBlank()) {
            return;
        }
        active.publishLock.lock();
        try {
            try {
                String payload;
                boolean payloadTerminal;
                synchronized (active) {
                    if (active.finalPublished) {
                        return;
                    }
                    payload = active.toMatchJson();
                    payloadTerminal = active.match.isCompleted() || active.aborted;
                }
                var keyPairOpt = keyProvider.getKeyPair();
                if (keyPairOpt.isPresent()) {
                    var pair = keyPairOpt.get();
                    external.JSON.JSONObject signable = new external.JSON.JSONObject(payload);
                    MatchSignatures.signJson(signable, pair.thePublicKey, pair.thePrivateKey);
                    payload = signable.toString();
                }
                String form = "AUTH=" + URLEncoder.encode(active.spectatorAuthToken, StandardCharsets.UTF_8)
                    + "&DATA=" + URLEncoder.encode(payload, StandardCharsets.UTF_8);
                SsrfSafeHttpClient.HttpResult resp = httpClient.post(
                    URI.create(base),
                    "application/x-www-form-urlencoded",
                    form.getBytes(StandardCharsets.UTF_8),
                    Map.of()
                );
                ObjectNode updated = null;
                if (resp.statusCode() == 200) {
                    String key = resp.bodyUtf8().trim();
                    synchronized (active) {
                        boolean keyChanged = !key.isEmpty() && !key.equals(active.spectatorMatchKey);
                        boolean finalChanged = payloadTerminal && !active.finalPublished;
                        if (!key.isEmpty()) {
                            active.spectatorMatchKey = key;
                        }
                        if (payloadTerminal) {
                            active.finalPublished = true;
                        }
                        active.lastPublishedError = "";
                        if ((keyChanged || finalChanged) && shouldPublishSse(active.matchKey)) {
                            updated = buildPublicSnapshotLocked(active);
                        }
                    }
                } else {
                    String err = "HTTP " + resp.statusCode();
                    synchronized (active) {
                        active.lastPublishedError = err;
                        if (payloadTerminal && shouldPublishSse(active.matchKey)) {
                            updated = buildPublicSnapshotLocked(active);
                        }
                    }
                    LOG.warn(
                        "Spectator publish rejected for {} (HTTP {}): {}",
                        active.matchId,
                        resp.statusCode(),
                        resp.bodyUtf8().trim()
                    );
                }
                if (updated != null) {
                    sseBroadcaster.publish("match:" + active.matchKey, "update", updated.toString());
                }
            } catch (Exception e) {
                ObjectNode updated = null;
                synchronized (active) {
                    active.lastPublishedError = e.getClass().getSimpleName();
                    if ((active.match.isCompleted() || active.aborted) && shouldPublishSse(active.matchKey)) {
                        updated = buildPublicSnapshotLocked(active);
                    }
                }
                if (updated != null) {
                    sseBroadcaster.publish("match:" + active.matchKey, "update", updated.toString());
                }
                LOG.warn("Spectator publish failed for {}: {}", active.matchId, e.getMessage());
            }
        } finally {
            active.publishLock.unlock();
        }
    }

    private void notifyFinishedIfTerminal(ActiveMatch active) {
        MatchOutcome outcome = null;
        FinishedMatchRecord archived = null;
        synchronized (active) {
            if (!active.match.isCompleted() && !active.aborted) {
                return;
            }
            if (!active.outcomeNotified) {
                active.outcomeNotified = true;
                outcome = buildOutcomeLocked(active);
                archived = new FinishedMatchRecord(
                    buildPublicSnapshotLocked(active),
                    buildMatchSummaryLocked(active),
                    outcome,
                    Instant.now()
                );
            }
        }
        if (outcome != null) {
            try {
                Consumer<MatchOutcome> listener = completionListener;
                if (listener != null) {
                    try {
                        listener.accept(outcome);
                    } catch (Exception e) {
                        LOG.warn("Match completion listener failed for {}: {}", active.matchId, e.getMessage());
                    }
                }
                if (archived != null) {
                    finishedSnapshots.put(active.matchKey, archived);
                    activeMatches.remove(active.matchKey, active);
                    handedOffMatches.remove(active.matchKey);
                    TiltyardStore distStore = this.busyStore;
                    if (distStore != null) {
                        for (String name : active.registeredBusyPlayers) {
                            distStore.clearPlayerBusy(name, active.matchKey);
                        }
                        distStore.deleteMatchCheckpoint(active.matchKey);
                    }
                    MatchTaskDispatcher dispatcher = this.taskDispatcher;
                    if (dispatcher != null
                        && REGULAR_TOURNAMENT_NAME.equals(outcome.tournamentName())
                        && config.nextRoundDelaySeconds() > 0) {
                        try {
                            dispatcher.scheduleNextRound(Duration.ofSeconds(config.nextRoundDelaySeconds()));
                        } catch (Exception e) {
                            LOG.warn("Failed scheduling next round after {}: {}", active.matchId, e.getMessage());
                        }
                    }
                    evictOldFinishedSnapshots();
                    maybeDrainGdlPool();
                }
            } finally {
                active.finishedFuture.complete(outcome);
            }
        }
    }

    private MatchOutcome buildOutcome(ActiveMatch active) {
        synchronized (active) {
            return buildOutcomeLocked(active);
        }
    }

    private MatchOutcome buildOutcomeLocked(ActiveMatch active) {
        List<Boolean> computerSeats = new ArrayList<>(active.playerUrls.size());
        List<Integer> legals = new ArrayList<>(active.legalMoveCounts.length);
        for (int i = 0; i < active.playerUrls.size(); i++) {
            computerSeats.add(active.playerUrls.get(i) != null);
            legals.add(active.legalMoveCounts[i]);
        }
        return new MatchOutcome(
            active.matchKey,
            active.matchId,
            active.gameMetaUrl,
            active.spectatorMatchKey,
            active.match.isCompleted(),
            active.aborted,
            List.copyOf(active.playerNames),
            List.copyOf(computerSeats),
            List.copyOf(legals),
            active.match.getMoveHistory().size(),
            active.match.getTournamentNameFromHost()
        );
    }

    private Game loadGameFromUrl(String gameUrl) throws Exception {
        String baseUrl = gameUrl.endsWith("/") ? gameUrl : gameUrl + "/";
        SsrfSafeHttpClient.HttpResult metaResult = httpClient.get(URI.create(baseUrl));
        if (metaResult.statusCode() != 200) {
            throw new IllegalArgumentException("Could not load game metadata from " + gameUrl);
        }
        JsonNode meta = MAPPER.readTree(metaResult.bodyUtf8());
        String rulesheetFile = meta.path("rulesheet").asText("");
        if (!isSafeSingleSegment(rulesheetFile)) {
            throw new IllegalArgumentException("Game metadata missing rulesheet for " + gameUrl);
        }
        SsrfSafeHttpClient.HttpResult rulesResult = httpClient.get(URI.create(baseUrl + rulesheetFile));
        if (rulesResult.statusCode() != 200) {
            throw new IllegalArgumentException("Could not load game rulesheet from " + baseUrl + rulesheetFile);
        }
        String description = fetchOptionalAsset(baseUrl, meta.path("description").asText(""));
        String stylesheet = fetchOptionalAsset(baseUrl, meta.path("stylesheet").asText(""));
        return buildGameFromRepositoryMetadata(baseUrl, meta, rulesResult.bodyUtf8(), description, stylesheet);
    }

    static Game buildGameFromRepositoryMetadata(
        String gameUrl,
        JsonNode meta,
        String rawRulesheet,
        String description,
        String stylesheet
    ) {
        String baseUrl = gameUrl.endsWith("/") ? gameUrl : gameUrl + "/";
        String slug = extractGameSlug(baseUrl);
        String name = meta.path("gameName").asText("");
        if (name == null || name.isBlank()) {
            name = slug;
        }
        ObjectNode serialized = MAPPER.createObjectNode();
        serialized.put("theKey", slug);
        serialized.put("theName", name);
        serialized.put("theRepositoryURL", baseUrl);
        serialized.put("theRulesheet", Game.preprocessRulesheet(rawRulesheet));
        if (description != null && !description.isBlank()) {
            serialized.put("theDescription", description);
        }
        if (stylesheet != null && !stylesheet.isBlank()) {
            serialized.put("theStylesheet", stylesheet);
        }
        Game game = Game.loadFromJSON(serialized.toString());
        if (game == null || game.getRules() == null || game.getRules().isEmpty()) {
            throw new IllegalArgumentException("Could not parse game rulesheet from " + gameUrl);
        }
        return game;
    }

    private String fetchOptionalAsset(String baseUrl, String filename) {
        if (!isSafeSingleSegment(filename)) {
            return "";
        }
        try {
            SsrfSafeHttpClient.HttpResult res = httpClient.get(URI.create(baseUrl + filename));
            return res.statusCode() == 200 ? res.bodyUtf8() : "";
        } catch (Exception e) {
            LOG.debug("Optional game asset '{}' skipped for {}: {}", filename, baseUrl, e.getMessage());
            return "";
        }
    }

    private static boolean isSafeSingleSegment(String name) {
        return name != null
            && !name.isBlank()
            && !name.contains("/")
            && !name.contains("\\")
            && !name.contains("..");
    }

    private String validateAndNormalizeGameUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("gameURL is required.");
        }
        URI uri = URI.create(rawUrl.trim());
        String host = uri.getHost();
        if (host == null || !host.equalsIgnoreCase("games.ggp.org")) {
            throw new IllegalArgumentException("Only games.ggp.org games are supported.");
        }
        String path = uri.normalize().getPath();
        if (path == null || path.contains("..") || !path.startsWith("/base/games/")) {
            throw new IllegalArgumentException("Only /base/games/ game URLs are supported.");
        }
        String normalized = "https://games.ggp.org" + (path.endsWith("/") ? path : path + "/");
        return normalized;
    }

    private String validateAndNormalizeBotUrl(String rawUrl) throws Exception {
        String candidate = rawUrl.trim();
        if (!candidate.startsWith("http://") && !candidate.startsWith("https://")) {
            candidate = "http://" + candidate;
        }
        httpClient.validateTargetUri(URI.create(candidate));
        return candidate;
    }

    void reapIdleAndExpiredMatches() {
        reapIdleMatches();
        evictOldFinishedSnapshots();
        long cutoffMs = System.currentTimeMillis() - HANDED_OFF_TTL_MS;
        handedOffMatches.entrySet().removeIf(entry -> entry.getValue().handedOffAtMs() < cutoffMs);
    }

    int reapIdleMatches() {
        if (idleMatchTimeout.isZero() || idleMatchTimeout.isNegative()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        long timeoutMs = idleMatchTimeout.toMillis();
        List<ActiveMatch> idle = new ArrayList<>();
        for (ActiveMatch active : activeMatches.values()) {
            synchronized (active) {
                if (!active.match.isCompleted() && !active.aborted && (now - active.lastActivityAtMs) >= timeoutMs) {
                    idle.add(active);
                }
            }
        }
        int reaped = 0;
        for (ActiveMatch active : idle) {
            long idleSeconds;
            ObjectNode snapshot = null;
            synchronized (active) {
                if (active.match.isCompleted() || active.aborted) {
                    continue;
                }
                idleSeconds = Math.max(0L, (System.currentTimeMillis() - active.lastActivityAtMs) / 1000L);
                active.aborted = true;
                active.match.markAborted();
                snapshot = shouldPublishSse(active.matchKey) ? buildPublicSnapshotLocked(active) : null;
            }
            LOG.info("Auto-aborting idle match {} after {}s of inactivity", active.matchId, idleSeconds);
            if (snapshot != null) {
                sseBroadcaster.publish("match:" + active.matchKey, "update", snapshot.toString());
            }
            if (active.hasComputerPlayers()) {
                sendTerminalBotMessage(active, RequestBuilder.getAbortRequest(active.matchId));
            }
            publishNow(active);
            notifyFinishedIfTerminal(active);
            reaped++;
        }
        return reaped;
    }

    public void shutdownGracefully(Duration timeout) {
        shuttingDown = true;
        reaper.shutdownNow();
        boolean canHandoff = config.isWorkerMode() && busyStore != null && taskDispatcher != null;
        List<ActiveMatch> toShutdown = new ArrayList<>();
        for (ActiveMatch active : activeMatches.values()) {
            synchronized (active) {
                if (!active.match.isCompleted() && !active.aborted && !active.handedOff) {
                    toShutdown.add(active);
                }
            }
        }
        if (toShutdown.isEmpty()) {
            return;
        }
        LOG.info(
            "Graceful shutdown: handling {} active match(es) (checkpointHandoff={})",
            toShutdown.size(),
            canHandoff
        );
        List<CompletableFuture<Void>> futures = new ArrayList<>(toShutdown.size());
        for (ActiveMatch active : toShutdown) {
            futures.add(CompletableFuture.runAsync(() -> {
                boolean handoffThis;
                synchronized (active) {
                    if (active.match.isCompleted() || active.aborted || active.handedOff) {
                        return;
                    }
                    handoffThis = canHandoff && active.started;
                }
                if (handoffThis) {
                    ChunkStatus status = handoffMatchChunk(active);
                    LOG.info("Shutdown checkpoint handoff for {} finished with status={}", active.matchId, status);
                    return;
                }
                ObjectNode snapshot;
                synchronized (active) {
                    if (active.match.isCompleted() || active.aborted || active.handedOff) {
                        return;
                    }
                    active.aborted = true;
                    active.match.markAborted();
                    snapshot = shouldPublishSse(active.matchKey) ? buildPublicSnapshotLocked(active) : null;
                }
                if (snapshot != null) {
                    sseBroadcaster.publish("match:" + active.matchKey, "update", snapshot.toString());
                }
                if (active.hasComputerPlayers()) {
                    sendTerminalBotMessage(active, RequestBuilder.getAbortRequest(active.matchId));
                }
                publishNow(active);
                notifyFinishedIfTerminal(active);
            }, executor));
        }
        try {
            long waitMs = timeout == null ? 5_000L : Math.max(100L, timeout.toMillis());
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(waitMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.warn("Graceful shutdown timed out or interrupted: {}", e.getMessage());
        } finally {
            TiltyardStore distStore = this.busyStore;
            if (distStore != null) {
                for (ActiveMatch active : toShutdown) {
                    boolean handedOff;
                    synchronized (active) {
                        handedOff = active.handedOff;
                    }
                    if (!handedOff) {
                        for (String name : active.registeredBusyPlayers) {
                            distStore.clearPlayerBusy(name, active.matchKey);
                        }
                    }
                }
            }
        }
    }

    private void evictOldFinishedSnapshots() {
        Duration ttl = config.isWorkerMode() ? WORKER_FINISHED_SNAPSHOT_TTL : FINISHED_SNAPSHOT_TTL;
        int maxSnapshots = config.isWorkerMode() ? WORKER_MAX_FINISHED_SNAPSHOTS : MAX_FINISHED_SNAPSHOTS;
        Instant cutoff = Instant.now().minus(ttl);
        finishedSnapshots.entrySet().removeIf(entry -> entry.getValue().finishedAt().isBefore(cutoff));
        if (finishedSnapshots.size() > maxSnapshots) {
            List<Map.Entry<String, FinishedMatchRecord>> entries = new ArrayList<>(finishedSnapshots.entrySet());
            entries.sort((a, b) -> a.getValue().finishedAt().compareTo(b.getValue().finishedAt()));
            int excess = entries.size() - maxSnapshots;
            for (int i = 0; i < excess; i++) {
                finishedSnapshots.remove(entries.get(i).getKey());
            }
        }
    }

    private void maybeDrainGdlPool() {
        if (!activeMatches.isEmpty() || gamesLoading.get() > 0) {
            return;
        }
        int threshold = config.isWorkerMode() ? WORKER_MATCHES_BETWEEN_POOL_DRAINS : MATCHES_BETWEEN_POOL_DRAINS;
        double heapRatio = currentOldGenOrHeapRatio();
        boolean underPressure = heapRatio >= GDL_POOL_DRAIN_OLD_GEN_RATIO;
        if (completedSinceDrain.incrementAndGet() < threshold && !underPressure) {
            return;
        }
        if (gdlPoolLock.writeLock().tryLock()) {
            try {
                if (activeMatches.isEmpty() && gamesLoading.get() == 0) {
                    GdlPool.drainPool();
                    completedSinceDrain.set(0);
                    LOG.info("Drained GdlPool while no matches are active (heapUsedPct={}).", Math.round(heapRatio * 100.0));
                }
            } finally {
                gdlPoolLock.writeLock().unlock();
            }
        }
    }

    private static double currentOldGenOrHeapRatio() {
        double maxOldRatio = -1.0;
        for (MemoryPoolMXBean bean : ManagementFactory.getMemoryPoolMXBeans()) {
            if (bean.getType() != MemoryType.HEAP) {
                continue;
            }
            String lower = bean.getName().toLowerCase(Locale.ROOT);
            if (!lower.contains("old") && !lower.contains("tenured")) {
                continue;
            }
            MemoryUsage usage = bean.getUsage();
            if (usage != null && usage.getMax() > 0L) {
                maxOldRatio = Math.max(maxOldRatio, (double) usage.getUsed() / (double) usage.getMax());
            }
        }
        if (maxOldRatio >= 0.0) {
            return Math.min(1.0, maxOldRatio);
        }
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0L) {
            return 0.0;
        }
        long used = rt.totalMemory() - rt.freeMemory();
        return Math.max(0.0, Math.min(1.0, (double) used / (double) max));
    }

    private static String extractGameSlug(String gameUrl) {
        String trimmed = gameUrl.endsWith("/") ? gameUrl.substring(0, gameUrl.length() - 1) : gameUrl;
        String[] parts = trimmed.split("/");
        for (int i = parts.length - 1; i >= 0; i--) {
            if (!parts[i].isBlank() && !parts[i].matches("v\\d+")) {
                return parts[i];
            }
        }
        return "game";
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
