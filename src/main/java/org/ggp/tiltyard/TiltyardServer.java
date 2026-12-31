package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.datastore.Datastore;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.FirebaseAuth;
import io.javalin.Javalin;
import io.javalin.config.SizeUnit;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.ggp.base.server.request.RequestBuilder;
import org.ggp.base.util.presence.InfoResponse;
import org.ggp.cloud.datastore.DatastoreClients;
import org.ggp.cloud.http.SsrfSafeHttpClient;
import org.ggp.cloud.security.FirebaseTokenVerifier;
import org.ggp.cloud.security.OidcTokenVerifier;
import org.ggp.cloud.security.RateLimiter;
import org.ggp.cloud.sse.SseBroadcaster;
import org.ggp.cloud.web.SecurityHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Modernized Java 21 / Javalin 6 Cloud Run server for {@code tiltyard.ggp.org}.
 */
public final class TiltyardServer {
    private static final Logger LOG = LoggerFactory.getLogger(TiltyardServer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9_-]{2,49}$");
    private static final Set<String> ISO_COUNTRIES = Set.of(Locale.getISOCountries());
    private static final String SPA_CSP =
        "default-src 'self'; "
            + "script-src 'self' https://apis.google.com; "
            + "style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data: https://games.ggp.org https://storage.googleapis.com https://*.ggpht.com https://*.googleusercontent.com; "
            + "connect-src 'self' https://www.ggp.org https://tiltyard.ggp.org https://games.ggp.org https://matches.ggp.org https://database.ggp.org https://ggp-apollo-hrd.firebaseapp.com https://apis.google.com https://identitytoolkit.googleapis.com https://securetoken.googleapis.com https://www.googleapis.com; "
            + "frame-src 'self' https://*.firebaseapp.com https://accounts.google.com https://apis.google.com; "
            + "frame-ancestors 'none'; "
            + "base-uri 'self'";
    private static final String SANDBOX_CSP =
        "default-src 'none'; "
            + "img-src https: data:; "
            + "style-src 'unsafe-inline'; "
            + "script-src 'self' https://tiltyard.ggp.org 'unsafe-eval'; "
            + "frame-ancestors 'self'";

    private final TiltyardConfig config;
    private final TiltyardStore store;
    private final SigningKeyProvider keyProvider;
    private final AvatarStorage avatarStorage;
    private final SsrfSafeHttpClient httpClient;
    private final SseBroadcaster sseBroadcaster;
    private final DirectMatchHost matchHost;
    private final TiltyardScheduler scheduler;
    private final Function<String, Optional<FirebaseTokenVerifier.VerifiedUser>> authHeaderVerifier;
    private final OidcTokenVerifier oidcVerifier;
    private final RateLimiter readLimiter;
    private final RateLimiter writeLimiter;
    private final RateLimiter bugChallengeLimiter;
    private final RateLimiter bugReportLimiter;
    private final SessionCookieManager sessionCookies;
    private final BugReportService bugReportService;
    private final MatchTaskDispatcher taskDispatcher;
    private final Path staticRoot;

    private static final int MAX_CONCURRENT_ADHOC_MATCHES_PER_IP = 3;
    private final java.util.concurrent.ConcurrentHashMap<String, String> activeAdHocMatchesByKey =
        new java.util.concurrent.ConcurrentHashMap<>();
    private volatile String cachedGamesMetadata = null;
    private volatile Instant gamesMetadataExpiry = Instant.EPOCH;

    public TiltyardServer(
        TiltyardConfig config,
        TiltyardStore store,
        SigningKeyProvider keyProvider,
        AvatarStorage avatarStorage,
        SsrfSafeHttpClient httpClient,
        SseBroadcaster sseBroadcaster,
        DirectMatchHost matchHost,
        FirebaseTokenVerifier firebaseVerifier,
        OidcTokenVerifier oidcVerifier
    ) {
        this(
            config,
            store,
            keyProvider,
            avatarStorage,
            httpClient,
            httpClient,
            sseBroadcaster,
            matchHost,
            firebaseVerifier == null ? null : firebaseVerifier::verifyAuthorizationHeader,
            oidcVerifier
        );
    }

    public TiltyardServer(
        TiltyardConfig config,
        TiltyardStore store,
        SigningKeyProvider keyProvider,
        AvatarStorage avatarStorage,
        SsrfSafeHttpClient httpClient,
        SseBroadcaster sseBroadcaster,
        DirectMatchHost matchHost,
        Function<String, Optional<FirebaseTokenVerifier.VerifiedUser>> authHeaderVerifier,
        OidcTokenVerifier oidcVerifier
    ) {
        this(
            config,
            store,
            keyProvider,
            avatarStorage,
            httpClient,
            httpClient,
            sseBroadcaster,
            matchHost,
            authHeaderVerifier,
            oidcVerifier
        );
    }

    public TiltyardServer(
        TiltyardConfig config,
        TiltyardStore store,
        SigningKeyProvider keyProvider,
        AvatarStorage avatarStorage,
        SsrfSafeHttpClient httpClient,
        SsrfSafeHttpClient pingHttpClient,
        SseBroadcaster sseBroadcaster,
        DirectMatchHost matchHost,
        Function<String, Optional<FirebaseTokenVerifier.VerifiedUser>> authHeaderVerifier,
        OidcTokenVerifier oidcVerifier
    ) {
        this(
            config,
            store,
            keyProvider,
            avatarStorage,
            null,
            null,
            httpClient,
            pingHttpClient,
            sseBroadcaster,
            matchHost,
            authHeaderVerifier,
            oidcVerifier,
            null
        );
    }

    public TiltyardServer(
        TiltyardConfig config,
        TiltyardStore store,
        SigningKeyProvider keyProvider,
        AvatarStorage avatarStorage,
        AvatarStorage bugScreenshotStorage,
        BugReportService customBugReportService,
        SsrfSafeHttpClient httpClient,
        SsrfSafeHttpClient pingHttpClient,
        SseBroadcaster sseBroadcaster,
        DirectMatchHost matchHost,
        Function<String, Optional<FirebaseTokenVerifier.VerifiedUser>> authHeaderVerifier,
        OidcTokenVerifier oidcVerifier
    ) {
        this(
            config, store, keyProvider, avatarStorage, bugScreenshotStorage, customBugReportService,
            httpClient, pingHttpClient, sseBroadcaster, matchHost, authHeaderVerifier, oidcVerifier, null
        );
    }

    public TiltyardServer(
        TiltyardConfig config,
        TiltyardStore store,
        SigningKeyProvider keyProvider,
        AvatarStorage avatarStorage,
        AvatarStorage bugScreenshotStorage,
        BugReportService customBugReportService,
        SsrfSafeHttpClient httpClient,
        SsrfSafeHttpClient pingHttpClient,
        SseBroadcaster sseBroadcaster,
        DirectMatchHost matchHost,
        Function<String, Optional<FirebaseTokenVerifier.VerifiedUser>> authHeaderVerifier,
        OidcTokenVerifier oidcVerifier,
        MatchTaskDispatcher taskDispatcher
    ) {
        this.config = config;
        this.store = store;
        this.keyProvider = keyProvider;
        this.avatarStorage = avatarStorage;
        this.httpClient = httpClient;
        this.sseBroadcaster = sseBroadcaster;
        this.matchHost = matchHost;
        this.authHeaderVerifier = authHeaderVerifier;
        this.oidcVerifier = oidcVerifier;
        this.taskDispatcher = taskDispatcher;
        this.readLimiter = new RateLimiter(config.readRateLimitPerMinute(), Duration.ofMinutes(1));
        this.writeLimiter = new RateLimiter(config.writeRateLimitPerMinute(), Duration.ofMinutes(1));
        this.bugChallengeLimiter = new RateLimiter(30, Duration.ofMinutes(1));
        this.bugReportLimiter = new RateLimiter(5, Duration.ofMinutes(15));
        if (config.isWorkerMode()) {
            this.sessionCookies = null;
            this.bugReportService = null;
        } else {
            this.sessionCookies = new SessionCookieManager(config.sessionSecretName());
            this.bugReportService = customBugReportService != null
                ? customBugReportService
                : new BugReportService(
                    bugScreenshotStorage,
                    store,
                    () -> this.sessionCookies.deriveSubkey("ggp-bug-report-challenge-v1"),
                    config.githubBugPatSecretName(),
                    BugReportService.DEFAULT_PUBLIC_BASE_URL
                );
        }
        this.staticRoot = Path.of(config.staticDir()).toAbsolutePath().normalize();
        this.scheduler = new TiltyardScheduler(
            config,
            store,
            matchHost,
            pingHttpClient != null ? pingHttpClient : httpClient,
            this::loadGamesMetadataJson
        );
        if (taskDispatcher != null) {
            this.matchHost.setTaskDispatcher(taskDispatcher);
            this.scheduler.setTaskDispatcher(taskDispatcher);
        }
        this.matchHost.setCompletionListener(this.scheduler::handleMatchOutcome);
    }

    public Javalin createApp() {
        Javalin app = Javalin.create(javalinConfig -> {
            javalinConfig.showJavalinBanner = false;
            javalinConfig.http.maxRequestSize = 18L * 1024L * 1024L;
            javalinConfig.jetty.multipartConfig.maxFileSize(6L, SizeUnit.MB);
            javalinConfig.jetty.multipartConfig.maxTotalRequestSize(18L, SizeUnit.MB);
            javalinConfig.jetty.multipartConfig.maxInMemoryFileSize(2, SizeUnit.MB);
        });

        app.options("/*", ctx -> {
            applyApiHeaders(ctx, true);
            ctx.status(204);
        });

        app.get("/health", ctx -> {
            applyApiHeaders(ctx, false);
            TiltyardStore.SchedulerState schedulerState = store.getSchedulerState();
            ObjectNode out = MAPPER.createObjectNode();
            out.put("status", "ok");
            out.put("service", "ggp-tiltyard");
            out.put("serviceMode", config.isWorkerMode() ? "worker" : "web");
            out.put("signingKeySource", keyProvider.getSource());
            out.put("sessionKeySource", sessionCookies == null ? "disabled" : sessionCookies.getKeySource());
            out.put("hostId", keyProvider.getHostId());
            out.put("schedulerDrained", schedulerState.isDrained());
            out.put("schedulerDrainedExceptTournament", schedulerState.isDrainedExceptTournament());
            out.put("activeMatches", matchHost.activeMatchCount());
            ctx.contentType("application/json; charset=utf-8").result(out.toString());
        });

        app.get("/_ah/warmup", ctx -> {
            applyApiHeaders(ctx, false);
            ctx.contentType("application/json; charset=utf-8").result("{\"status\":\"warm\"}");
        });

        app.post("/cron/scheduling_round", this::handleCronSchedulingRound);
        app.post("/internal/matches/run", this::handleInternalRunMatch);
        app.post("/internal/matches/continue", this::handleInternalContinueMatch);

        if (config.isWorkerMode()) {
            app.get("/*", ctx -> {
                applyApiHeaders(ctx, false);
                ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Not found\"}");
            });
            app.exception(Exception.class, (e, ctx) -> {
                LOG.error("Unhandled error on {}", ctx.path(), e);
                applyApiHeaders(ctx, false);
                ctx.status(500).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Internal server error\"}");
            });
            return app;
        }

        // Public web identity client config (safe public parameters only) & cross-subdomain SSO session
        app.get("/api/auth/config", this::handleAuthConfig);
        app.post("/api/auth/session", this::handleEstablishSession);
        app.post("/api/auth/logout", this::handleLogoutSession);
        app.get("/data/login", this::handleLoginInfo);

        // Players registry & avatars
        app.get("/data/players", this::handleListPlayers);
        app.get("/data/players/", this::handleListPlayers);
        app.get("/data/players/{name}", this::handleGetPlayer);
        app.get("/api/players/{name}/avatar.svg", this::handleGetIdenticon);
        app.get("/api/players/{name}/avatar", this::handleGetAvatar);
        app.post("/data/updatePlayer", this::handleUpdatePlayer);
        app.post("/data/pingPlayer/{name}", this::handlePingPlayer);
        app.post("/data/uploadPlayerImage/{name}", this::handleUploadPlayerImage);

        // Tournaments
        app.get("/data/tournaments", this::handleListTournaments);
        app.get("/data/tournaments/", this::handleListTournaments);
        app.get("/data/tournaments/{key}", this::handleGetTournament);
        app.post("/tournaments/submitTournamentAction", this::handleTournamentAction);
        app.post("/api/admin/tournaments", this::handleCreateTournament);
        app.post("/api/admin/tournaments/{key}/state", this::handleUpdateTournamentState);

        // Games metadata cache for UI
        app.get("/api/games", this::handleGetGames);

        // Bug report intake & screenshot proxy (account-free, CORS-allowlisted)
        app.get("/api/bug-reports/challenge", this::handleBugReportChallenge);
        app.post("/api/bug-reports", this::handleSubmitBugReport);
        app.get("/api/bug-reports/screenshots/{id}", this::handleGetBugScreenshot);

        // Direct match hosting (guest-friendly with 256-bit seat capability tokens)
        app.get("/api/matches", this::handleListMatches);
        app.get("/api/matches/{matchKey}", this::handleGetMatch);
        app.get("/events/match/{matchKey}", this::handleMatchEvents);
        app.post("/scheduling/start_match", this::handleStartMatch);
        app.post("/hosting/select_move", this::handleSelectMove);
        app.post("/hosting/abort/{matchKey}", this::handleAbortMatch);
        app.get("/scheduling/pending", ctx -> {
            applyApiHeaders(ctx, false);
            ctx.contentType("application/json; charset=utf-8").result("{\"pending\":[]}");
        });

        // Scheduler & admin controls
        app.get("/api/scheduler", ctx -> {
            applyApiHeaders(ctx, false);
            if (!checkRateLimit(ctx, readLimiter)) return;
            TiltyardStore.SchedulerState s = store.getSchedulerState();
            ObjectNode out = MAPPER.createObjectNode();
            out.put("isDrained", s.isDrained());
            out.put("isDrainedExceptTournament", s.isDrainedExceptTournament());
            ctx.contentType("application/json; charset=utf-8").result(out.toString());
        });
        app.get("/api/admin/summary", this::handleAdminSummary);
        app.post("/api/admin/scheduler", this::handleUpdateScheduler);
        app.post("/api/admin/scheduler/run", this::handleAdminRunScheduler);

        // Static React SPA & client-side routes fallback
        app.get("/*", this::handleStaticOrSpa);

        app.exception(Exception.class, (e, ctx) -> {
            LOG.error("Unhandled error on {}", ctx.path(), e);
            applyApiHeaders(ctx, false);
            ctx.status(500).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Internal server error\"}");
        });

        return app;
    }

    private void handleAuthConfig(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        ctx.header("Cache-Control", "public, max-age=300");
        ObjectNode out = MAPPER.createObjectNode();
        boolean configured = config.firebaseAuthEnabled()
            && !config.firebaseApiKey().isBlank()
            && !config.firebaseAuthDomain().isBlank()
            && !config.firebaseAppId().isBlank();
        out.put("enabled", configured);
        ArrayNode providers = out.putArray("providers");
        if (configured) {
            out.put("apiKey", config.firebaseApiKey());
            out.put("authDomain", config.firebaseAuthDomain());
            out.put("projectId", config.projectId());
            out.put("appId", config.firebaseAppId());
            providers.add("google");
            providers.add("password");
        }
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleEstablishSession(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        ctx.header("Cache-Control", "private, no-store");
        if ("cross-site".equalsIgnoreCase(ctx.header("Sec-Fetch-Site"))) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Cross-site session requests are not permitted.\"}");
            return;
        }
        String origin = ctx.header("Origin");
        if (origin != null && !config.allowedOrigins().contains(origin)) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Origin is not allowed.\"}");
            return;
        }
        if (authHeaderVerifier == null) {
            ctx.status(401).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Sign-in required for this action.\"}");
            return;
        }
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt =
            authHeaderVerifier.apply(ctx.header("Authorization"));
        if (userOpt.isEmpty()) {
            ctx.status(401).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Sign-in required for this action.\"}");
            return;
        }
        FirebaseTokenVerifier.VerifiedUser user = userOpt.get();

        String displayName = "";
        String photoUrl = "";
        String providerId = "";
        String rawBody = ctx.body();
        if (rawBody != null && !rawBody.isBlank()) {
            try {
                com.fasterxml.jackson.databind.JsonNode body = MAPPER.readTree(rawBody);
                displayName = body.path("displayName").asText("");
                photoUrl = body.path("photoURL").asText("");
                providerId = body.path("providerId").asText("");
            } catch (Exception ignored) {
                // Ignore malformed optional metadata hints
            }
        }

        boolean secureHostCookie = useSecureHostCookie(ctx);
        Instant now = Instant.now();
        String cookieValue = sessionCookies.issueCookieValue(
            user.uid(),
            user.email(),
            user.emailVerified(),
            displayName,
            photoUrl,
            providerId,
            now
        );
        ctx.header("Set-Cookie", SessionCookieManager.buildSetCookieHeader(cookieValue, secureHostCookie));

        Optional<SessionCookieManager.SessionClaims> claimsOpt =
            sessionCookies.verifyCookieValue(cookieValue, now);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("loggedIn", true);
        out.put("userId", user.uid());
        out.put("emailAddress", user.email() != null ? user.email() : "");
        out.put("emailVerified", user.emailVerified());
        out.put("isAdmin", user.admin());
        claimsOpt.ifPresent(c -> {
            out.put("sessionId", c.sessionId());
            out.put("displayName", c.displayName());
            out.put("photoURL", c.photoUrl());
            out.put("providerId", c.providerId());
        });
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleLogoutSession(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        ctx.header("Cache-Control", "private, no-store");
        if (!isAllowedCookieMutation(ctx)) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Origin is not allowed.\"}");
            return;
        }
        ctx.header("Set-Cookie", SessionCookieManager.buildClearCookieHeader(useSecureHostCookie(ctx)));
        ObjectNode out = MAPPER.createObjectNode();
        out.put("loggedIn", false);
        out.put("isAdmin", false);
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleLoginInfo(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, readLimiter)) return;
        ctx.header("Cache-Control", "private, no-store");
        Instant now = Instant.now();
        boolean hasBearerHeader = ctx.header("Authorization") != null && !ctx.header("Authorization").isBlank();
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = verifyOptionalUser(ctx);
        ObjectNode out = MAPPER.createObjectNode();
        if (userOpt.isPresent()) {
            FirebaseTokenVerifier.VerifiedUser user = userOpt.get();
            out.put("loggedIn", true);
            out.put("userId", user.uid());
            out.put("emailAddress", user.email() != null ? user.email() : "");
            out.put("emailVerified", user.emailVerified());
            out.put("isAdmin", user.admin());
            extractValidSessionClaims(ctx, now)
                .filter(c -> c.uid().equals(user.uid()))
                .ifPresent(c -> {
                    out.put("sessionId", c.sessionId());
                    out.put("displayName", c.displayName());
                    out.put("photoURL", c.photoUrl());
                    out.put("providerId", c.providerId());
                    if (!hasBearerHeader) {
                        sessionCookies.renewCookieValue(c, now).ifPresent(renewed ->
                            ctx.header(
                                "Set-Cookie",
                                SessionCookieManager.buildSetCookieHeader(
                                    renewed.cookieValue(),
                                    useSecureHostCookie(ctx),
                                    renewed.maxAgeSeconds()
                                )
                            )
                        );
                    }
                });
        } else {
            out.put("loggedIn", false);
            out.put("isAdmin", false);
        }
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleListPlayers(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, readLimiter)) return;
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = verifyOptionalUser(ctx);
        ObjectNode out = MAPPER.createObjectNode();
        for (PlayerRecord p : store.listPlayers()) {
            out.set(p.name(), playerToJson(p, isPersonalOwner(p, userOpt), canManage(p, userOpt)));
        }
        ctx.header(
            "Cache-Control",
            userOpt.isPresent() ? "private, no-store" : "public, max-age=30, s-maxage=60, stale-while-revalidate=300"
        );
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleGetPlayer(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, readLimiter)) return;
        String name = ctx.pathParam("name");
        Optional<PlayerRecord> playerOpt = store.getPlayer(name);
        if (playerOpt.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Player not found\"}");
            return;
        }
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = verifyOptionalUser(ctx);
        PlayerRecord player = playerOpt.get();
        ctx.header(
            "Cache-Control",
            userOpt.isPresent() ? "private, no-store" : "public, max-age=30, s-maxage=60, stale-while-revalidate=300"
        );
        ctx.contentType("application/json; charset=utf-8")
            .result(playerToJson(player, isPersonalOwner(player, userOpt), canManage(player, userOpt)).toString());
    }

    private void handleGetIdenticon(Context ctx) {
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        ctx.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'");
        ctx.header("Cache-Control", "public, max-age=86400");
        String name = ctx.pathParam("name");
        ctx.contentType("image/svg+xml; charset=utf-8").result(AvatarService.generateIdenticonSvg(name));
    }

    private void handleGetAvatar(Context ctx) {
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        String name = ctx.pathParam("name");
        Optional<PlayerRecord> playerOpt = store.getPlayer(name);
        if (playerOpt.isPresent() && avatarStorage != null && !playerOpt.get().avatarObjectKey().isBlank()) {
            Optional<AvatarStorage.StoredAvatar> stored = avatarStorage.get(playerOpt.get().avatarObjectKey());
            if (stored.isPresent()) {
                ctx.header("Cache-Control", "public, max-age=3600");
                ctx.contentType(stored.get().contentType()).result(stored.get().bytes());
                return;
            }
        }
        ctx.redirect("/api/players/" + name + "/avatar.svg", io.javalin.http.HttpStatus.FOUND);
    }

    private void handleUpdatePlayer(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = requireVerifiedUser(ctx);
        if (userOpt.isEmpty()) return;
        FirebaseTokenVerifier.VerifiedUser user = userOpt.get();

        if (!user.emailVerified() && !user.admin()) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Verified email address required to manage players.\"}");
            return;
        }

        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            String name = body.path("name").asText("").trim();
            if (!SAFE_NAME.matcher(name).matches() || (name.equalsIgnoreCase("random") && !name.equals("Random"))) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Player name must be 2-49 alphanumeric, dash, or underscore characters.\"}");
                return;
            }

            Optional<PlayerRecord> existingOpt = store.getPlayer(name);
            if (existingOpt.isPresent()) {
                if (!existingOpt.get().isOwnedBy(user.uid(), user.email(), user.emailVerified(), user.admin())) {
                    ctx.status(403).contentType("application/json; charset=utf-8")
                        .result("{\"error\":\"Not authorized to modify this player.\"}");
                    return;
                }
            } else if (!user.admin()) {
                long ownedCount = store.listPlayers().stream()
                    .filter(p -> p.isOwnedBy(user.uid(), user.email(), user.emailVerified(), false))
                    .count();
                if (ownedCount >= config.maxPlayersPerUser()) {
                    ctx.status(429).contentType("application/json; charset=utf-8")
                        .result("{\"error\":\"Player quota exceeded (max " + config.maxPlayersPerUser() + " per account).\"}");
                    return;
                }
            }

            String rawUrl = sanitizeHttpUrl(body.path("theURL").asText(""));
            if (!rawUrl.isEmpty()) {
                httpClient.validateTargetUri(URI.create(rawUrl));
            }
            String countryCode = body.path("countryCode").asText("").trim().toUpperCase(Locale.ROOT);
            if (!countryCode.isEmpty() && !ISO_COUNTRIES.contains(countryCode)) {
                countryCode = "";
            }
            String gdlVersion = body.path("gdlVersion").asText("GDLv1");
            if (!"GDLv1".equals(gdlVersion) && !"GDLv2".equals(gdlVersion)) {
                gdlVersion = "GDLv1";
            }

            Set<String> ownerEmails = new HashSet<>();
            Set<String> ownerLocalIds = new HashSet<>();
            String imageLarge = "";
            String imageThumb = "";
            String avatarObjectKey = "";
            long lastActiveAt = 0L;
            boolean isNewPlayer = existingOpt.isEmpty();
            boolean alreadyPersonalOwner = existingOpt.isPresent()
                && existingOpt.get().isPersonallyOwnedBy(user.uid(), user.email(), user.emailVerified());
            if (existingOpt.isPresent()) {
                PlayerRecord old = existingOpt.get();
                ownerEmails.addAll(old.ownerEmails());
                ownerLocalIds.addAll(old.ownerLocalIds());
                imageLarge = old.imageLargeUrl();
                imageThumb = old.imageThumbUrl();
                avatarObjectKey = old.avatarObjectKey();
                lastActiveAt = old.lastActiveAt();
            }
            if (isNewPlayer || alreadyPersonalOwner) {
                if (user.email() != null && !user.email().isBlank()) {
                    ownerEmails.add(user.email().trim().toLowerCase(Locale.ROOT));
                }
                ownerLocalIds.add(user.uid());
            }

            boolean enabled = body.path("isEnabled").asBoolean(false);
            boolean pingable = body.path("isPingable").asBoolean(true);
            String infoStatus = enabled ? "waiting" : "";
            String infoError = "";
            String infoFull = "";
            if (enabled && pingable && !rawUrl.isEmpty()) {
                try {
                    SsrfSafeHttpClient.HttpResult ping = httpClient.post(
                        URI.create(rawUrl),
                        DirectMatchHost.GGP_CONTENT_TYPE,
                        RequestBuilder.getInfoRequest().getBytes(StandardCharsets.UTF_8),
                        DirectMatchHost.GGP_HEADERS,
                        Duration.ofSeconds(4),
                        64 * 1024
                    );
                    infoFull = ping.bodyUtf8();
                    if (ping.statusCode() != 200) {
                        infoStatus = "error";
                        infoError = "HTTP " + ping.statusCode();
                    } else {
                        InfoResponse info = InfoResponse.create(infoFull);
                        String status = info.getStatus() == null ? "" : info.getStatus().trim().toLowerCase(Locale.ROOT);
                        if ("available".equals(status) || "busy".equals(status)) {
                            infoStatus = status;
                            lastActiveAt = System.currentTimeMillis();
                        } else {
                            infoStatus = "error";
                            infoError = "Invalid info response";
                        }
                    }
                } catch (Exception e) {
                    infoStatus = "error";
                    infoError = e.getClass().getSimpleName();
                }
            } else if (enabled && !pingable) {
                lastActiveAt = System.currentTimeMillis();
            }

            PlayerRecord updated = new PlayerRecord(
                name,
                rawUrl,
                enabled,
                pingable,
                body.path("isRegisteredForTourney").asBoolean(false),
                gdlVersion,
                body.path("visibleEmail").asText("").trim(),
                sanitizeHttpUrl(body.path("visibleWebsite").asText("")),
                sanitizeHttpUrl(body.path("exponentURL").asText("")),
                sanitizeHttpUrl(body.path("exponentVizURL").asText("")),
                countryCode,
                infoStatus,
                infoError,
                infoFull,
                0,
                0,
                imageLarge,
                imageThumb,
                avatarObjectKey,
                Set.copyOf(ownerEmails),
                Set.copyOf(ownerLocalIds),
                lastActiveAt
            );
            final PlayerRecord finalUpdated = updated;
            if (isNewPlayer) {
                if (!store.createPlayerIfAbsent(finalUpdated)) {
                    ctx.status(409).contentType("application/json; charset=utf-8")
                        .result("{\"error\":\"Player name was just claimed by another user.\"}");
                    return;
                }
            } else {
                Optional<PlayerRecord> merged = store.updatePlayer(name, cur -> new PlayerRecord(
                    cur.name(),
                    finalUpdated.url(),
                    finalUpdated.enabled(),
                    finalUpdated.pingable(),
                    finalUpdated.registeredForTourney(),
                    finalUpdated.gdlVersion(),
                    finalUpdated.visibleEmail(),
                    finalUpdated.visibleWebsite(),
                    finalUpdated.exponentUrl(),
                    finalUpdated.exponentVizUrl(),
                    finalUpdated.countryCode(),
                    finalUpdated.infoStatus(),
                    finalUpdated.infoError(),
                    finalUpdated.infoFull(),
                    0,
                    0,
                    cur.imageLargeUrl(),
                    cur.imageThumbUrl(),
                    cur.avatarObjectKey(),
                    finalUpdated.ownerEmails(),
                    finalUpdated.ownerLocalIds(),
                    Math.max(cur.lastActiveAt(), finalUpdated.lastActiveAt())
                ));
                if (merged.isEmpty()) {
                    store.createPlayerIfAbsent(finalUpdated);
                }
            }
            ctx.contentType("application/json; charset=utf-8")
                .result(playerToJson(updated, updated.isPersonallyOwnedBy(user.uid(), user.email(), user.emailVerified()), true).toString());
        } catch (SsrfSafeHttpClient.SsrfBlockedException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Player URL is not permitted.\"}");
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid player update request.\"}");
        }
    }

    private void handlePingPlayer(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = requireVerifiedUser(ctx);
        if (userOpt.isEmpty()) return;
        FirebaseTokenVerifier.VerifiedUser user = userOpt.get();

        String name = ctx.pathParam("name");
        Optional<PlayerRecord> playerOpt = store.getPlayer(name);
        if (playerOpt.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Player not found\"}");
            return;
        }
        PlayerRecord old = playerOpt.get();
        if (!old.isOwnedBy(user.uid(), user.email(), user.emailVerified(), user.admin())) {
            ctx.status(403).contentType("application/json; charset=utf-8").result("{\"error\":\"Not authorized\"}");
            return;
        }
        if (old.url() == null || old.url().isBlank()) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Player has no endpoint URL configured.\"}");
            return;
        }

        try {
            String rawUrl = old.url().trim();
            String candidate = (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) ? rawUrl : "http://" + rawUrl;
            httpClient.validateTargetUri(URI.create(candidate));
        } catch (SsrfSafeHttpClient.SsrfBlockedException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Player URL is not permitted.\"}");
            return;
        } catch (IllegalArgumentException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Player URL is invalid.\"}");
            return;
        }

        TiltyardScheduler.PingOutcome outcome = scheduler.pingAndPersistPlayer(old, false);
        ctx.contentType("application/json; charset=utf-8")
            .result(playerToJson(outcome.updated(), outcome.updated().isPersonallyOwnedBy(user.uid(), user.email(), user.emailVerified()), true).toString());
    }

    private void handleUploadPlayerImage(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = requireVerifiedUser(ctx);
        if (userOpt.isEmpty()) return;

        String name = ctx.pathParam("name");
        Optional<PlayerRecord> playerOpt = store.getPlayer(name);
        if (playerOpt.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Player not found\"}");
            return;
        }
        PlayerRecord old = playerOpt.get();
        FirebaseTokenVerifier.VerifiedUser user = userOpt.get();
        if (!old.isOwnedBy(user.uid(), user.email(), user.emailVerified(), user.admin())) {
            ctx.status(403).contentType("application/json; charset=utf-8").result("{\"error\":\"Not authorized\"}");
            return;
        }
        if (avatarStorage == null) {
            ctx.status(503).contentType("application/json; charset=utf-8").result("{\"error\":\"Avatar storage not configured\"}");
            return;
        }
        UploadedFile file = ctx.uploadedFile("file");
        byte[] bytes;
        try {
            if (file != null) {
                try (InputStream is = file.content()) {
                    bytes = is.readNBytes(AvatarService.MAX_AVATAR_BYTES + 1);
                }
            } else {
                if (ctx.req().getContentLengthLong() > 2_500_000L) {
                    ctx.status(413).contentType("application/json; charset=utf-8")
                        .result("{\"error\":\"Image must be PNG, JPEG, or WebP and <= 2 MiB.\"}");
                    return;
                }
                bytes = ctx.bodyAsBytes();
            }
        } catch (IOException e) {
            ctx.status(400).contentType("application/json; charset=utf-8").result("{\"error\":\"Failed reading image upload\"}");
            return;
        }
        Optional<String> contentType = AvatarService.detectImageContentType(bytes);
        if (contentType.isEmpty()) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Image must be PNG, JPEG, or WebP and <= 2 MiB.\"}");
            return;
        }
        String ext = AvatarService.extensionForContentType(contentType.get());
        String newObjectKey = "avatars/" + name + "/" + System.currentTimeMillis() + "." + ext;
        avatarStorage.put(newObjectKey, contentType.get(), bytes);
        if (!old.avatarObjectKey().isBlank()) {
            try {
                avatarStorage.delete(old.avatarObjectKey());
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
        String avatarUrl = "/api/players/" + name + "/avatar";
        PlayerRecord updated = new PlayerRecord(
            old.name(), old.url(), old.enabled(), old.pingable(), old.registeredForTourney(),
            old.gdlVersion(), old.visibleEmail(), old.visibleWebsite(), old.exponentUrl(),
            old.exponentVizUrl(), old.countryCode(), old.infoStatus(), old.infoError(), old.infoFull(),
            old.strikes(), old.pingStrikes(), avatarUrl, avatarUrl, newObjectKey,
            old.ownerEmails(), old.ownerLocalIds(), old.lastActiveAt()
        );
        store.savePlayer(updated);
        ctx.contentType("application/json; charset=utf-8")
            .result(playerToJson(updated, updated.isPersonallyOwnedBy(user.uid(), user.email(), user.emailVerified()), true).toString());
    }

    private void handleBugReportChallenge(Context ctx) {
        applyApiHeaders(ctx, true);
        ctx.header("Cache-Control", "no-store");
        String origin = ctx.header("Origin");
        if (origin != null && !origin.isBlank() && !config.allowedOrigins().contains(origin)) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Origin is not allowed.\"}");
            return;
        }
        if ("cross-site".equalsIgnoreCase(ctx.header("Sec-Fetch-Site"))) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Cross-site requests are not permitted.\"}");
            return;
        }
        if (!checkRateLimit(ctx, bugChallengeLimiter)) return;
        ObjectNode out = MAPPER.createObjectNode();
        out.put("token", bugReportService.issueChallengeToken());
        out.put("configured", bugReportService.isConfigured());
        out.put("maxScreenshots", BugReportService.MAX_SCREENSHOTS);
        out.put("maxScreenshotBytes", BugReportService.MAX_SCREENSHOT_BYTES);
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleSubmitBugReport(Context ctx) {
        applyApiHeaders(ctx, true);
        ctx.header("Cache-Control", "no-store");
        String origin = ctx.header("Origin");
        if (origin != null && !origin.isBlank() && !config.allowedOrigins().contains(origin)) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Origin is not allowed.\"}");
            return;
        }
        if ("cross-site".equalsIgnoreCase(ctx.header("Sec-Fetch-Site"))) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Cross-site requests are not permitted.\"}");
            return;
        }
        if (!checkRateLimit(ctx, bugReportLimiter)) return;

        String rawPayload;
        List<BugReportService.UploadedScreenshot> screenshots = new ArrayList<>();
        String contentType = ctx.contentType() == null ? "" : ctx.contentType().toLowerCase(Locale.ROOT);
        try {
            if (contentType.contains("multipart/form-data")) {
                rawPayload = ctx.formParam("payload");
                List<UploadedFile> files = ctx.uploadedFiles("screenshots");
                if (files.size() > BugReportService.MAX_SCREENSHOTS) {
                    ctx.status(400).contentType("application/json; charset=utf-8")
                        .result("{\"errorCode\":\"too_many_screenshots\",\"error\":\"You can attach at most 3 screenshots.\"}");
                    return;
                }
                for (UploadedFile file : files) {
                    try (InputStream is = file.content()) {
                        byte[] data = is.readNBytes(BugReportService.MAX_SCREENSHOT_BYTES + 1);
                        if (data.length > BugReportService.MAX_SCREENSHOT_BYTES) {
                            ctx.status(400).contentType("application/json; charset=utf-8")
                                .result("{\"errorCode\":\"screenshot_too_large\",\"error\":\"Each screenshot must be 5 MB or smaller.\"}");
                            return;
                        }
                        screenshots.add(new BugReportService.UploadedScreenshot(file.filename(), data));
                    }
                }
            } else {
                if (ctx.req().getContentLengthLong() > 128_000L) {
                    ctx.status(413).contentType("application/json; charset=utf-8")
                        .result("{\"error\":\"Bug report payload is too large.\"}");
                    return;
                }
                rawPayload = ctx.body();
            }
        } catch (IOException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Failed reading bug report request.\"}");
            return;
        }

        if (rawPayload == null || rawPayload.isBlank()) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Missing bug report payload.\"}");
            return;
        }

        JsonNode json;
        try {
            json = MAPPER.readTree(rawPayload);
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid JSON payload.\"}");
            return;
        }

        Map<String, String> fields = new LinkedHashMap<>();
        JsonNode fieldsNode = json.path("fields");
        if (fieldsNode.isObject()) {
            fieldsNode.fields().forEachRemaining(entry -> {
                if (entry.getValue().isTextual()) {
                    fields.put(entry.getKey(), entry.getValue().asText(""));
                }
            });
        }

        BugReportService.SubmissionRequest req = new BugReportService.SubmissionRequest(
            json.path("repo").asText(""),
            json.path("title").asText(""),
            json.path("whatHappened").asText(""),
            json.path("expectedBehavior").asText(""),
            json.path("steps").asText(""),
            json.path("pageUrl").asText(""),
            json.path("environment").asText(""),
            json.path("contactEmail").asText(""),
            fields,
            json.path("challengeToken").asText(""),
            json.path("website").asText(""),
            screenshots
        );

        BugReportService.SubmissionOutcome outcome = bugReportService.submit(req);
        ObjectNode out = MAPPER.createObjectNode();
        if (outcome.ok()) {
            out.put("issueNumber", outcome.issueNumber());
            out.put("issueUrl", outcome.issueUrl());
            out.put("repo", outcome.repo());
            out.put("screenshotCount", outcome.screenshotCount());
        } else {
            out.put("errorCode", outcome.errorCode());
            out.put("error", outcome.errorMessage());
        }
        ctx.status(outcome.httpStatus()).contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleGetBugScreenshot(Context ctx) {
        if (!checkRateLimit(ctx, readLimiter)) return;
        String id = ctx.pathParam("id");
        Optional<AvatarStorage.StoredAvatar> stored = bugReportService.getScreenshot(id);
        if (stored.isEmpty()) {
            applyHeaders(ctx, SecurityHeaders.apiDefaults());
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Not found\"}");
            return;
        }
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Content-Security-Policy", "default-src 'none'; sandbox");
        ctx.header("Cross-Origin-Resource-Policy", "cross-origin");
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("X-Frame-Options", "DENY");
        ctx.header("Content-Disposition", "inline");
        ctx.header("Cache-Control", "public, max-age=31536000, immutable");
        ctx.contentType(stored.get().contentType()).result(stored.get().bytes());
    }

    private void handleListTournaments(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        ArrayNode arr = MAPPER.createArrayNode();
        for (TournamentRecord t : store.listTournaments()) {
            arr.add(tournamentToJson(t));
        }
        ctx.header("Cache-Control", "public, max-age=60, s-maxage=120, stale-while-revalidate=600");
        ctx.contentType("application/json; charset=utf-8").result(arr.toString());
    }

    private void handleGetTournament(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        String key = ctx.pathParam("key");
        Optional<TournamentRecord> tOpt = store.getTournament(key);
        if (tOpt.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Tournament not found\"}");
            return;
        }
        ctx.contentType("application/json; charset=utf-8").result(tournamentToJson(tOpt.get()).toString());
    }

    private void handleTournamentAction(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        Optional<FirebaseTokenVerifier.VerifiedUser> adminOpt = requireAdmin(ctx);
        if (adminOpt.isEmpty()) return;

        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            String key = body.path("theTournament").asText("").trim();
            String action = body.path("theAction").asText("").trim();
            if (!SAFE_NAME.matcher(key).matches() || action.isEmpty() || action.length() > 500) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Invalid tournament key or action.\"}");
                return;
            }
            Optional<TournamentRecord> tOpt = store.getTournament(key);
            if (tOpt.isEmpty()) {
                ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Tournament not found\"}");
                return;
            }
            TournamentRecord old = tOpt.get();
            List<String> actions = new ArrayList<>(old.adminActions());
            actions.add(action);
            TournamentRecord updated = new TournamentRecord(
                old.tournamentKey(), old.hasBegun(), old.hasFinished(),
                old.playersInvolved(), List.copyOf(actions),
                old.cachedDisplayDataJson(), old.configYaml()
            );
            store.saveTournament(updated);
            ctx.contentType("application/json; charset=utf-8").result(tournamentToJson(updated).toString());
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8").result("{\"error\":\"Invalid request\"}");
        }
    }

    private void handleCreateTournament(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        if (requireAdmin(ctx).isEmpty()) return;

        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            String id = body.path("id").asText("").trim();
            if (!SAFE_NAME.matcher(id).matches()) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Tournament key must be 2-49 alphanumeric, dash, or underscore characters.\"}");
                return;
            }
            if (store.getTournament(id).isPresent()) {
                ctx.status(409).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Tournament already exists.\"}");
                return;
            }

            String displayName = body.path("name").asText("").trim();
            if (displayName.isEmpty()) {
                displayName = id;
            } else if (displayName.length() > 120) {
                displayName = displayName.substring(0, 120);
            }

            List<String> players = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            JsonNode playersNode = body.path("players");
            if (playersNode.isArray()) {
                for (JsonNode item : playersNode) {
                    String pName = item.asText("").trim();
                    if (!pName.isEmpty() && SAFE_NAME.matcher(pName).matches() && seen.add(pName)) {
                        players.add(pName);
                    }
                }
            } else if (body.path("useRegisteredPlayers").asBoolean(false)) {
                for (PlayerRecord p : store.listPlayers()) {
                    if (p.enabled() && p.registeredForTourney() && seen.add(p.name())) {
                        players.add(p.name());
                    }
                }
            }

            boolean hasBegun = body.path("hasBegun").asBoolean(false);
            String configYaml = body.path("configYaml").asText("").trim();
            if (configYaml.length() > 65536) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"configYaml exceeds maximum length.\"}");
                return;
            }
            if (configYaml.isEmpty()) {
                configYaml = "tournamentKey: " + id + "\nname: " + displayName + "\n";
            }

            ObjectNode display = MAPPER.createObjectNode();
            display.put("id", id);
            display.put("name", displayName);
            display.put("hasBegun", hasBegun);
            display.put("hasFinished", false);
            ArrayNode playersArr = display.putArray("players");
            players.forEach(playersArr::add);
            display.put("standings", "");
            display.putArray("adminActions");

            TournamentRecord created = new TournamentRecord(
                id,
                hasBegun,
                false,
                List.copyOf(players),
                List.of(),
                display.toString(),
                configYaml
            );
            store.saveTournament(created);
            ctx.status(201).contentType("application/json; charset=utf-8").result(tournamentToJson(created).toString());
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid tournament creation payload.\"}");
        }
    }

    private void handleUpdateTournamentState(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        if (requireAdmin(ctx).isEmpty()) return;

        String key = ctx.pathParam("key");
        Optional<TournamentRecord> tOpt = store.getTournament(key);
        if (tOpt.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Tournament not found\"}");
            return;
        }
        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            TournamentRecord old = tOpt.get();

            boolean hasBegun = body.has("hasBegun") ? body.path("hasBegun").asBoolean(old.hasBegun()) : old.hasBegun();
            boolean hasFinished = body.has("hasFinished") ? body.path("hasFinished").asBoolean(old.hasFinished()) : old.hasFinished();
            List<String> players = old.playersInvolved();
            if (body.has("players") && body.path("players").isArray()) {
                List<String> nextPlayers = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                for (JsonNode item : body.path("players")) {
                    String pName = item.asText("").trim();
                    if (!pName.isEmpty() && SAFE_NAME.matcher(pName).matches() && seen.add(pName)) {
                        nextPlayers.add(pName);
                    }
                }
                players = List.copyOf(nextPlayers);
            }
            String configYaml = old.configYaml();
            if (body.has("configYaml")) {
                String nextYaml = body.path("configYaml").asText("").trim();
                if (nextYaml.length() > 65536) {
                    ctx.status(400).contentType("application/json; charset=utf-8")
                        .result("{\"error\":\"configYaml exceeds maximum length.\"}");
                    return;
                }
                configYaml = nextYaml;
            }

            ObjectNode display;
            try {
                JsonNode parsed = MAPPER.readTree(old.cachedDisplayDataJson());
                display = parsed instanceof ObjectNode obj ? obj.deepCopy() : MAPPER.createObjectNode();
            } catch (Exception ignored) {
                display = MAPPER.createObjectNode();
            }
            display.put("id", old.tournamentKey());
            if (body.has("name")) {
                String nextName = body.path("name").asText("").trim();
                if (!nextName.isEmpty()) {
                    display.put("name", nextName.length() > 120 ? nextName.substring(0, 120) : nextName);
                }
            } else if (!display.has("name")) {
                display.put("name", old.tournamentKey());
            }
            display.put("hasBegun", hasBegun);
            display.put("hasFinished", hasFinished);
            ArrayNode playersArr = display.putArray("players");
            players.forEach(playersArr::add);

            TournamentRecord updated = new TournamentRecord(
                old.tournamentKey(),
                hasBegun,
                hasFinished,
                players,
                old.adminActions(),
                display.toString(),
                configYaml
            );
            store.saveTournament(updated);
            ctx.status(200).contentType("application/json; charset=utf-8").result(tournamentToJson(updated).toString());
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid tournament update payload.\"}");
        }
    }

    private Optional<String> loadGamesMetadataRaw() {
        Instant now = Instant.now();
        if (cachedGamesMetadata != null && now.isBefore(gamesMetadataExpiry)) {
            return Optional.of(cachedGamesMetadata);
        }
        try {
            SsrfSafeHttpClient.HttpResult res = httpClient.get(URI.create(config.gameRepoUrl() + "games/metadata"));
            if (res.statusCode() == 200) {
                cachedGamesMetadata = res.bodyUtf8();
                gamesMetadataExpiry = now.plusSeconds(300);
                return Optional.of(cachedGamesMetadata);
            }
        } catch (Exception e) {
            LOG.warn("Failed fetching game metadata from {}: {}", config.gameRepoUrl(), e.getMessage());
        }
        return Optional.ofNullable(cachedGamesMetadata);
    }

    private Optional<JsonNode> loadGamesMetadataJson() {
        return loadGamesMetadataRaw().flatMap(raw -> {
            try {
                return Optional.of(MAPPER.readTree(raw));
            } catch (Exception e) {
                LOG.warn("Failed parsing games metadata JSON: {}", e.getMessage());
                return Optional.empty();
            }
        });
    }

    private void handleGetGames(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        Instant now = Instant.now();
        boolean wasFresh = cachedGamesMetadata != null && now.isBefore(gamesMetadataExpiry);
        Optional<String> rawOpt = loadGamesMetadataRaw();
        if (rawOpt.isPresent()) {
            boolean freshNow = Instant.now().isBefore(gamesMetadataExpiry);
            ctx.header(
                "Cache-Control",
                (wasFresh || freshNow)
                    ? "public, max-age=300, s-maxage=300, stale-while-revalidate=600"
                    : "public, max-age=60, s-maxage=60, stale-while-revalidate=300"
            );
            ctx.contentType("application/json; charset=utf-8").result(rawOpt.get());
        } else {
            ctx.status(502).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Game repository temporarily unavailable\"}");
        }
    }

    private void handleListMatches(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        ctx.header("Cache-Control", "public, max-age=5, s-maxage=5, stale-while-revalidate=30");
        ctx.contentType("application/json; charset=utf-8").result(matchHost.listMatches().toString());
    }

    private void handleGetMatch(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        Optional<ObjectNode> snapshot = matchHost.getMatchSnapshot(ctx.pathParam("matchKey"));
        if (snapshot.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Match not found\"}");
            return;
        }
        ctx.contentType("application/json; charset=utf-8").result(snapshot.get().toString());
    }

    private void handleMatchEvents(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!checkRateLimit(ctx, readLimiter)) return;
        String matchKey = ctx.pathParam("matchKey");
        Long lastEventId = null;
        String rawLast = ctx.header("Last-Event-ID");
        if (rawLast != null && !rawLast.isBlank()) {
            try {
                lastEventId = Long.parseLong(rawLast.trim());
            } catch (NumberFormatException ignored) {
                lastEventId = null;
            }
        }
        ctx.res().setStatus(200);
        ctx.res().setContentType("text/event-stream; charset=utf-8");
        ctx.res().setHeader("Cache-Control", "no-cache, no-transform");
        ctx.res().setHeader("X-Accel-Buffering", "no");
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(ctx.res().getOutputStream(), StandardCharsets.UTF_8))) {
            sseBroadcaster.stream(
                "match:" + matchKey,
                lastEventId,
                writer,
                SseBroadcaster.DEFAULT_MAX_CONNECTION_DURATION,
                SseBroadcaster.DEFAULT_HEARTBEAT_INTERVAL
            );
        } catch (Exception e) {
            LOG.debug("SSE stream closed for {}: {}", matchKey, e.getMessage());
        }
    }

    private void handleStartMatch(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        try {
            String clientIp = RateLimiter.normalizeKey(RateLimiter.extractClientIp(
                ctx.header("X-Forwarded-For"), ctx.req().getRemoteAddr(), config.trustedProxyHops()
            ));
            activeAdHocMatchesByKey.entrySet().removeIf(e -> !matchHost.isMatchActive(e.getKey()));
            long ipActiveCount = activeAdHocMatchesByKey.values().stream().filter(clientIp::equals).count();
            if (ipActiveCount >= MAX_CONCURRENT_ADHOC_MATCHES_PER_IP) {
                ctx.status(429).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Too many concurrent matches from this IP (max " + MAX_CONCURRENT_ADHOC_MATCHES_PER_IP + ").\"}");
                return;
            }

            JsonNode body = MAPPER.readTree(ctx.body());
            String gameUrl = body.path("gameURL").asText("");
            JsonNode codesNode = body.path("playerCodes");
            if (!codesNode.isArray() || codesNode.isEmpty() || codesNode.size() > 16) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"playerCodes must be a non-empty array.\"}");
                return;
            }
            List<String> playerCodes = new ArrayList<>();
            for (JsonNode c : codesNode) {
                playerCodes.add(c.asText(""));
            }
            int previewClock = body.path("previewClock").asInt(-1);
            int startClock = body.path("startClock").asInt(15);
            int playClock = body.path("playClock").asInt(15);

            DirectMatchHost.StartMatchResult started = matchHost.startMatch(
                new DirectMatchHost.StartMatchRequest(gameUrl, playerCodes, previewClock, startClock, playClock, "tiltyard_requested"),
                store.listPlayers()
            );
            activeAdHocMatchesByKey.put(started.matchKey(), clientIp);

            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("matchKey", started.matchKey());
            resp.put("matchId", started.matchId());
            ObjectNode tokensNode = resp.putObject("humanSeatTokens");
            for (Map.Entry<Integer, String> e : started.humanSeatTokens().entrySet()) {
                tokensNode.put(String.valueOf(e.getKey()), e.getValue());
            }
            resp.set("match", started.snapshot());
            ctx.status(200).contentType("application/json; charset=utf-8").result(resp.toString());
        } catch (IllegalArgumentException | SsrfSafeHttpClient.SsrfBlockedException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (DirectMatchHost.CapacityExceededException e) {
            ctx.status(429).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (Exception e) {
            LOG.warn("start_match failed: {}", e.getMessage());
            ctx.status(500).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Failed to start match.\"}");
        }
    }

    private void handleSelectMove(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            String matchKey = body.path("matchKey").asText("");
            int playerIndex = body.path("playerIndex").asInt(-1);
            int forStep = body.path("forStep").asInt(-1);
            String move = body.path("theMove").asText("");
            String seatToken = body.path("seatToken").asText("");
            if (seatToken.isBlank()) {
                seatToken = ctx.header("X-Seat-Token");
            }

            DirectMatchHost.MoveResult result = matchHost.submitHumanMove(matchKey, playerIndex, forStep, move, seatToken);
            ObjectNode out = MAPPER.createObjectNode();
            out.put("status", result.message());
            if (result.snapshot() != null) {
                out.set("match", result.snapshot());
            }
            ctx.status(result.statusCode()).contentType("application/json; charset=utf-8").result(out.toString());
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid move payload.\"}");
        }
    }

    private void handleAbortMatch(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        String matchKey = ctx.pathParam("matchKey");
        String seatToken = ctx.header("X-Seat-Token");
        if (seatToken == null || seatToken.isBlank()) {
            try {
                JsonNode body = MAPPER.readTree(ctx.body());
                seatToken = body.path("seatToken").asText("");
            } catch (Exception ignored) {
                seatToken = "";
            }
        }
        boolean isAdmin = verifyOptionalUser(ctx).map(FirebaseTokenVerifier.VerifiedUser::admin).orElse(false);
        DirectMatchHost.MoveResult result = matchHost.abortMatch(matchKey, seatToken, isAdmin);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("status", result.message());
        if (result.snapshot() != null) {
            out.set("match", result.snapshot());
        }
        ctx.status(result.statusCode()).contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleUpdateScheduler(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        if (requireAdmin(ctx).isEmpty()) return;
        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            boolean isDrained = body.path("isDrained").asBoolean(true);
            boolean isDrainedExcept = body.path("isDrainedExceptTournament").asBoolean(false);
            TiltyardStore.SchedulerState prev = store.getSchedulerState();
            TiltyardStore.SchedulerState next = new TiltyardStore.SchedulerState(isDrained, isDrainedExcept);
            store.saveSchedulerState(next);
            if (prev.isDrained() && !next.isDrained() && taskDispatcher != null) {
                try {
                    taskDispatcher.scheduleNextRound(Duration.ofSeconds(2));
                } catch (Exception e) {
                    LOG.warn("Failed scheduling immediate round after unpause: {}", e.getMessage());
                }
            }
            ObjectNode out = MAPPER.createObjectNode();
            out.put("isDrained", next.isDrained());
            out.put("isDrainedExceptTournament", next.isDrainedExceptTournament());
            ctx.contentType("application/json; charset=utf-8").result(out.toString());
        } catch (Exception e) {
            ctx.status(400).contentType("application/json; charset=utf-8").result("{\"error\":\"Invalid scheduler payload\"}");
        }
    }

    private void handleAdminSummary(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, readLimiter)) return;
        Optional<FirebaseTokenVerifier.VerifiedUser> adminOpt = requireAdmin(ctx);
        if (adminOpt.isEmpty()) return;
        ctx.header("Cache-Control", "private, no-store");

        List<PlayerRecord> allPlayers = store.listPlayers();
        long activePlayers = allPlayers.stream().filter(PlayerRecord::isCurrentlyActive).count();
        long tourneyRegistered = allPlayers.stream().filter(p -> p.enabled() && p.registeredForTourney()).count();
        long erroredPlayers = allPlayers.stream()
            .filter(p -> p.enabled() && "error".equalsIgnoreCase(p.infoStatus()))
            .count();

        List<TournamentRecord> allTournaments = store.listTournaments();
        long finishedTournaments = allTournaments.stream().filter(TournamentRecord::hasFinished).count();
        long activeTournaments = allTournaments.stream().filter(t -> t.hasBegun() && !t.hasFinished()).count();
        long scheduledTournaments = allTournaments.stream().filter(t -> !t.hasBegun() && !t.hasFinished()).count();

        TiltyardStore.SchedulerState schedulerState = store.getSchedulerState();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("totalPlayers", allPlayers.size());
        out.put("activePlayers", activePlayers);
        out.put("tourneyRegisteredPlayers", tourneyRegistered);
        out.put("erroredPlayers", erroredPlayers);
        out.put("totalTournaments", allTournaments.size());
        out.put("activeTournaments", activeTournaments);
        out.put("scheduledTournaments", scheduledTournaments);
        out.put("finishedTournaments", finishedTournaments);
        out.put("activeMatches", matchHost.activeMatchCount());
        ObjectNode schedNode = out.putObject("scheduler");
        schedNode.put("isDrained", schedulerState.isDrained());
        schedNode.put("isDrainedExceptTournament", schedulerState.isDrainedExceptTournament());
        out.put("signingKeySource", keyProvider.getSource());
        out.put("hostId", keyProvider.getHostId());
        out.put("adminEmail", adminOpt.get().email() != null ? adminOpt.get().email() : "");
        ctx.contentType("application/json; charset=utf-8").result(out.toString());
    }

    private void handleAdminRunScheduler(Context ctx) {
        applyApiHeaders(ctx, true);
        if (!checkRateLimit(ctx, writeLimiter)) return;
        if (requireAdmin(ctx).isEmpty()) return;

        boolean await = false;
        String rawBody = ctx.body();
        if (rawBody != null && !rawBody.isBlank()) {
            try {
                await = MAPPER.readTree(rawBody).path("await").asBoolean(false);
            } catch (Exception ignored) {
                await = false;
            }
        }
        if (taskDispatcher != null) {
            await = false;
        }
        TiltyardScheduler.RoundResult result = scheduler.runSchedulingRound(await, TiltyardScheduler.DEFAULT_AWAIT_MATCH_DURATION);
        ctx.contentType("application/json; charset=utf-8").result(result.toJson().toString());
    }

    private boolean requireOidc(Context ctx) {
        if (oidcVerifier == null) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"OIDC verification not configured\"}");
            return false;
        }
        if (oidcVerifier.verifyAuthorizationHeader(ctx.header("Authorization")).isEmpty()) {
            ctx.status(401).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Unauthorized\"}");
            return false;
        }
        return true;
    }

    private void handleCronSchedulingRound(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!requireOidc(ctx)) return;
        boolean await = taskDispatcher == null;
        TiltyardScheduler.RoundResult result = scheduler.runSchedulingRound(await, TiltyardScheduler.DEFAULT_AWAIT_MATCH_DURATION);
        ctx.contentType("application/json; charset=utf-8").result(result.toJson().toString());
    }

    private void handleInternalRunMatch(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!requireOidc(ctx)) return;
        try {
            MatchTaskDispatcher.MatchRunTask task = MAPPER.readValue(ctx.body(), MatchTaskDispatcher.MatchRunTask.class);
            if (task == null || task.matchKey() == null || task.matchKey().isBlank() || task.playerCodes() == null) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Invalid match run task payload\"}");
                return;
            }
            List<PlayerRecord> participating = new ArrayList<>();
            Set<String> fetchedNames = new HashSet<>();
            for (String code : task.playerCodes()) {
                if (code != null && code.startsWith("tiltyard://")) {
                    String name = code.substring("tiltyard://".length());
                    if (fetchedNames.add(name)) {
                        store.getPlayer(name).ifPresent(participating::add);
                    }
                }
            }
            DirectMatchHost.ChunkRunResult result = matchHost.runScheduledMatchChunk(
                task,
                participating,
                Duration.ofSeconds(config.matchChunkSeconds())
            );
            ctx.status(200).contentType("application/json; charset=utf-8").result(result.toJson().toString());
        } catch (DirectMatchHost.CapacityExceededException e) {
            ctx.header("Retry-After", "5");
            ctx.status(429).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (IllegalArgumentException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (Exception e) {
            LOG.error("Failed executing scheduled match task", e);
            ctx.status(500).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Match execution failed\"}");
        }
    }

    private void handleInternalContinueMatch(Context ctx) {
        applyApiHeaders(ctx, false);
        if (!requireOidc(ctx)) return;
        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            String matchKey = body.path("matchKey").asText("").trim();
            int seq = body.path("seq").asInt(-1);
            if (matchKey.isEmpty() || seq < 0) {
                ctx.status(400).contentType("application/json; charset=utf-8")
                    .result("{\"error\":\"Invalid continuation payload\"}");
                return;
            }
            DirectMatchHost.ChunkRunResult result = matchHost.continueScheduledMatchChunk(
                matchKey,
                seq,
                Duration.ofSeconds(config.matchChunkSeconds())
            );
            ctx.status(200).contentType("application/json; charset=utf-8").result(result.toJson().toString());
        } catch (DirectMatchHost.CapacityExceededException e) {
            ctx.header("Retry-After", "5");
            ctx.status(429).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (IllegalArgumentException e) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } catch (Exception e) {
            LOG.error("Failed continuing scheduled match task", e);
            ctx.status(500).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Match continuation failed\"}");
        }
    }

    private void handleStaticOrSpa(Context ctx) {
        String reqPath = ctx.path();
        if (reqPath.startsWith("/api/") || reqPath.startsWith("/data/")
            || reqPath.startsWith("/scheduling/") || reqPath.startsWith("/hosting/tasks/")
            || reqPath.startsWith("/cron/") || reqPath.startsWith("/events/")) {
            applyApiHeaders(ctx, false);
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Not found\"}");
            return;
        }
        if ("/ggp-sandbox.html".equals(reqPath)) {
            applyHeaders(ctx, SecurityHeaders.htmlDefaults(SANDBOX_CSP));
            ctx.header("X-Frame-Options", "SAMEORIGIN");
            ctx.header("Cross-Origin-Resource-Policy", "cross-origin");
            ctx.header("X-Robots-Tag", "noindex, nofollow");
            ctx.header("Cache-Control", "no-cache");
        } else if ("/ggp-sandbox.js".equals(reqPath)) {
            applyHeaders(ctx, SecurityHeaders.htmlDefaults(SANDBOX_CSP));
            ctx.header("X-Frame-Options", "SAMEORIGIN");
            ctx.header("Cross-Origin-Resource-Policy", "cross-origin");
            ctx.header("X-Robots-Tag", "noindex, nofollow");
            ctx.header("Cache-Control", "no-cache");
        } else {
            applyHeaders(ctx, SecurityHeaders.htmlDefaults(SPA_CSP));
        }
        if (!Files.isDirectory(staticRoot)) {
            ctx.status(200).contentType("text/plain; charset=utf-8")
                .result("ggp-tiltyard API running (static UI bundle not found).\n");
            return;
        }
        String relative = reqPath.startsWith("/") ? reqPath.substring(1) : reqPath;
        if (!relative.isEmpty() && !relative.contains("..")) {
            Path candidate = staticRoot.resolve(relative).normalize();
            if (candidate.startsWith(staticRoot) && Files.isRegularFile(candidate)) {
                if (relative.startsWith("assets/")) {
                    ctx.header("Cache-Control", "public, max-age=31536000, immutable");
                } else if (!"ggp-sandbox.html".equals(relative) && !"ggp-sandbox.js".equals(relative)) {
                    ctx.header("Cache-Control", "public, max-age=86400");
                }
                serveStaticFile(ctx, candidate);
                return;
            }
        }
        Path index = staticRoot.resolve("index.html");
        if (Files.isRegularFile(index)) {
            ctx.header("Cache-Control", "no-cache");
            serveStaticFile(ctx, index);
        } else {
            ctx.status(404).result("Not found");
        }
    }

    private static void serveStaticFile(Context ctx, Path file) {
        try {
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".html")) ctx.contentType("text/html; charset=utf-8");
            else if (name.endsWith(".js") || name.endsWith(".mjs")) ctx.contentType("application/javascript; charset=utf-8");
            else if (name.endsWith(".css")) ctx.contentType("text/css; charset=utf-8");
            else if (name.endsWith(".svg")) ctx.contentType("image/svg+xml");
            else if (name.endsWith(".png")) ctx.contentType("image/png");
            else if (name.endsWith(".ico")) ctx.contentType("image/x-icon");
            else if (name.endsWith(".json")) ctx.contentType("application/json; charset=utf-8");
            else if (name.endsWith(".txt")) ctx.contentType("text/plain; charset=utf-8");
            else if (name.endsWith(".xml")) ctx.contentType("application/xml; charset=utf-8");
            else ctx.contentType("application/octet-stream");
            ctx.result(Files.readAllBytes(file));
        } catch (IOException e) {
            ctx.status(500).result("Failed to read static asset");
        }
    }

    private Optional<FirebaseTokenVerifier.VerifiedUser> verifyOptionalUser(Context ctx) {
        String authHeader = ctx.header("Authorization");
        if (authHeader != null && !authHeader.isBlank()) {
            if (authHeaderVerifier == null) {
                return Optional.empty();
            }
            return authHeaderVerifier.apply(authHeader);
        }

        String method = ctx.req().getMethod();
        boolean safeMethod = "GET".equalsIgnoreCase(method)
            || "HEAD".equalsIgnoreCase(method)
            || "OPTIONS".equalsIgnoreCase(method);
        if (!safeMethod && !isAllowedCookieMutation(ctx)) {
            return Optional.empty();
        }

        return extractValidSessionClaims(ctx, Instant.now()).map(claims -> {
            boolean isAdmin = FirebaseTokenVerifier.resolveAdmin(
                false,
                claims.email(),
                claims.emailVerified(),
                config.adminEmails()
            );
            return new FirebaseTokenVerifier.VerifiedUser(
                claims.uid(),
                claims.email(),
                claims.emailVerified(),
                isAdmin
            );
        });
    }

    private Optional<SessionCookieManager.SessionClaims> extractValidSessionClaims(Context ctx, Instant now) {
        String raw = ctx.cookie(SessionCookieManager.SESSION_COOKIE_NAME);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        return sessionCookies.verifyCookieValue(raw, now);
    }

    private static boolean useSecureHostCookie(Context ctx) {
        boolean https = "https".equalsIgnoreCase(ctx.scheme())
            || "https".equalsIgnoreCase(ctx.header("X-Forwarded-Proto"));
        if (https) {
            return true;
        }
        String host = ctx.host();
        if (host == null) {
            return true;
        }
        String cleanHost = host.toLowerCase(Locale.ROOT);
        return !(cleanHost.startsWith("127.0.0.1") || cleanHost.startsWith("localhost"));
    }

    private boolean isAllowedCookieMutation(Context ctx) {
        String secFetchSite = ctx.header("Sec-Fetch-Site");
        if ("cross-site".equalsIgnoreCase(secFetchSite)) {
            return false;
        }
        String origin = ctx.header("Origin");
        if (origin != null && !origin.isBlank()) {
            return config.allowedOrigins().contains(origin);
        }
        return "same-origin".equalsIgnoreCase(secFetchSite);
    }

    private Optional<FirebaseTokenVerifier.VerifiedUser> requireVerifiedUser(Context ctx) {
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = verifyOptionalUser(ctx);
        if (userOpt.isEmpty()) {
            ctx.status(401).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Sign-in required for this action.\"}");
        }
        return userOpt;
    }

    private Optional<FirebaseTokenVerifier.VerifiedUser> requireAdmin(Context ctx) {
        Optional<FirebaseTokenVerifier.VerifiedUser> userOpt = requireVerifiedUser(ctx);
        if (userOpt.isEmpty()) {
            return Optional.empty();
        }
        if (!userOpt.get().admin()) {
            ctx.status(403).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Admin privileges required.\"}");
            return Optional.empty();
        }
        return userOpt;
    }

    private static boolean isPersonalOwner(PlayerRecord p, Optional<FirebaseTokenVerifier.VerifiedUser> userOpt) {
        return userOpt.map(u -> p.isPersonallyOwnedBy(u.uid(), u.email(), u.emailVerified())).orElse(false);
    }

    private static boolean canManage(PlayerRecord p, Optional<FirebaseTokenVerifier.VerifiedUser> userOpt) {
        return userOpt.map(u -> p.isOwnedBy(u.uid(), u.email(), u.emailVerified(), u.admin())).orElse(false);
    }

    private ObjectNode playerToJson(PlayerRecord p, boolean isOwner, boolean canManage) {
        ObjectNode node = MAPPER.createObjectNode();
        long now = System.currentTimeMillis();
        node.put("name", p.name());
        node.put("isEnabled", p.enabled());
        node.put("isPingable", p.pingable());
        node.put("isRegisteredForTourney", p.registeredForTourney());
        node.put("gdlVersion", p.gdlVersion());
        node.put("visibleWebsite", p.visibleWebsite());
        node.put("exponentURL", p.exponentUrl());
        node.put("exponentVizURL", p.exponentVizUrl());
        node.put("infoStatus", p.infoStatus());
        node.put("lastActiveAt", p.lastActiveAt());
        node.put("activityState", p.activityState(now));
        node.put("imageURL", p.effectiveLargeImageUrl());
        node.put("thumbURL", p.effectiveThumbImageUrl());
        node.put("isOwner", isOwner);
        node.put("canManage", canManage);
        if (canManage) {
            node.put("visibleEmail", p.visibleEmail());
            node.put("theURL", p.url());
            node.put("countryCode", p.countryCode());
            node.put("infoError", p.infoError());
            node.put("infoFull", p.infoFull());
            node.put("strikes", p.strikes());
            node.put("pingStrikes", p.pingStrikes());
        } else {
            node.put("visibleEmail", "");
        }
        return node;
    }

    private ObjectNode tournamentToJson(TournamentRecord t) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", t.tournamentKey());
        node.put("hasBegun", t.hasBegun());
        node.put("hasFinished", t.hasFinished());
        ArrayNode players = node.putArray("players");
        t.playersInvolved().forEach(players::add);
        ArrayNode actions = node.putArray("adminActions");
        t.adminActions().forEach(actions::add);
        try {
            JsonNode display = MAPPER.readTree(t.cachedDisplayDataJson());
            if (display.has("name")) {
                node.put("name", display.path("name").asText(t.tournamentKey()));
            } else {
                node.put("name", t.tournamentKey());
            }
            node.set("displayData", display);
        } catch (Exception e) {
            node.put("name", t.tournamentKey());
            node.putObject("displayData");
        }
        return node;
    }

    private static String sanitizeHttpUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) && uri.getHost() != null) {
                return trimmed;
            }
        } catch (IllegalArgumentException ignored) {
            // reject invalid URL
        }
        return "";
    }

    private boolean checkRateLimit(Context ctx, RateLimiter limiter) {
        String ip = RateLimiter.extractClientIp(
            ctx.header("X-Forwarded-For"),
            ctx.req().getRemoteAddr(),
            config.trustedProxyHops()
        );
        RateLimiter.Decision d = limiter.check(ip);
        ctx.header("X-RateLimit-Remaining", String.valueOf(d.remaining()));
        if (!d.allowed()) {
            ctx.header("Retry-After", String.valueOf(d.retryAfterSeconds()));
            ctx.status(429).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Rate limit exceeded\"}");
            return false;
        }
        return true;
    }

    private void applyApiHeaders(Context ctx, boolean credentialed) {
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        ctx.header("X-Robots-Tag", "noindex, nofollow");
        if (credentialed) {
            applyHeaders(ctx, SecurityHeaders.allowlistedCorsHeaders(ctx.header("Origin"), config.allowedOrigins()));
        } else {
            applyHeaders(ctx, SecurityHeaders.publicCorsHeaders());
        }
    }

    private static void applyHeaders(Context ctx, Map<String, String> headers) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            ctx.header(e.getKey(), e.getValue());
        }
    }

    private static String escapeJson(String s) {
        if (s == null) return "Error";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static FirebaseTokenVerifier initFirebaseVerifier(TiltyardConfig config) {
        if (!config.firebaseAuthEnabled()) {
            return null;
        }
        try {
            if (FirebaseApp.getApps().isEmpty()) {
                FirebaseOptions options = FirebaseOptions.builder()
                    .setCredentials(GoogleCredentials.getApplicationDefault())
                    .setProjectId(config.projectId())
                    .build();
                FirebaseApp.initializeApp(options);
            }
            return new FirebaseTokenVerifier(FirebaseAuth.getInstance(), config.adminEmails());
        } catch (Exception e) {
            LOG.warn("Firebase Auth verifier disabled (init failed): {}", e.getClass().getSimpleName());
            return null;
        }
    }

    public static void main(String[] args) {
        TiltyardConfig config = TiltyardConfig.fromEnv();
        Datastore datastore = DatastoreClients.createDefault();
        TiltyardStore store = new DatastoreTiltyardStore(datastore);
        SigningKeyProvider keyProvider = new SigningKeyProvider(
            config.signingSecretName(), datastore, config.allowDatastoreKeyFallback()
        );
        AvatarStorage avatarStorage = null;
        AvatarStorage bugScreenshotStorage = null;
        FirebaseTokenVerifier firebaseVerifier = null;
        if (!config.isWorkerMode()) {
            try {
                avatarStorage = new AvatarStorage.GcsAvatarStorage(config.avatarsBucket());
            } catch (Exception e) {
                LOG.warn("GCS avatar storage disabled: {}", e.getClass().getSimpleName());
            }
            try {
                bugScreenshotStorage = new AvatarStorage.GcsAvatarStorage(config.bugScreenshotsBucket());
            } catch (Exception e) {
                LOG.warn("GCS bug screenshot storage disabled: {}", e.getClass().getSimpleName());
            }
            firebaseVerifier = initFirebaseVerifier(config);
        }
        SsrfSafeHttpClient httpClient = new SsrfSafeHttpClient(
            Duration.ofSeconds(5),
            Duration.ofSeconds(30),
            2 * 1024 * 1024,
            3
        );
        SsrfSafeHttpClient pingHttpClient = new SsrfSafeHttpClient(
            Duration.ofSeconds(3),
            Duration.ofSeconds(4),
            64 * 1024,
            2
        );
        SseBroadcaster sseBroadcaster = new SseBroadcaster();
        DirectMatchHost matchHost = new DirectMatchHost(config, keyProvider, httpClient, sseBroadcaster);
        matchHost.setBusyStore(store);
        OidcTokenVerifier oidcVerifier = config.oidcAudience().isBlank()
            ? null
            : new OidcTokenVerifier(config.oidcAudience(), config.oidcAllowedEmails());

        MatchTaskDispatcher taskDispatcher = null;
        if (config.isCloudTasksConfigured()) {
            try {
                taskDispatcher = new CloudTasksMatchDispatcher(config);
                LOG.info("Cloud Tasks dispatcher enabled (queue={}/{}, worker={})",
                    config.tasksLocation(), config.tasksQueue(), config.workerBaseUrl());
            } catch (Exception e) {
                LOG.error("Cloud Tasks dispatcher disabled (init failed): {}", e.getMessage(), e);
            }
        }

        TiltyardServer server = new TiltyardServer(
            config,
            store,
            keyProvider,
            avatarStorage,
            bugScreenshotStorage,
            null,
            httpClient,
            pingHttpClient,
            sseBroadcaster,
            matchHost,
            firebaseVerifier == null ? null : firebaseVerifier::verifyAuthorizationHeader,
            oidcVerifier,
            taskDispatcher
        );
        LOG.info("Starting ggp-tiltyard on port {} (mode={}, project={}, fallbackKey={}, maxActive={}, chunkSec={}, publishIntervalMs={})",
            config.port(),
            config.isWorkerMode() ? "worker" : "web",
            config.projectId(),
            config.allowDatastoreKeyFallback(),
            config.maxActiveMatches(),
            config.matchChunkSeconds(),
            config.midMatchPublishIntervalMs());
        Javalin app = server.createApp();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Duration shutdownTimeout = config.isWorkerMode() ? Duration.ofMillis(1800) : Duration.ofSeconds(6);
            if (config.isWorkerMode()) {
                LOG.info("Received shutdown signal; checkpointing active matches for continuation...");
            } else {
                LOG.info("Received shutdown signal; aborting active matches cleanly...");
            }
            matchHost.shutdownGracefully(shutdownTimeout);
            try {
                app.stop();
            } catch (Exception ignored) {
            }
        }, "tiltyard-shutdown"));
        app.start(config.port());
    }
}
