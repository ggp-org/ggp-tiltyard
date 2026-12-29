package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.cloud.secretmanager.v1.AccessSecretVersionResponse;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Intake service for account-free GGP.org bug reports with optional screenshot uploads
 * and private Datastore storage for optional follow-up emails.
 */
public final class BugReportService {
    private static final Logger LOG = LoggerFactory.getLogger(BugReportService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();

    public static final Set<String> ALLOWED_REPOS = Set.of(
        "ggp-org/ggp-website",
        "ggp-org/ggp-repository",
        "ggp-org/ggp-tiltyard"
    );
    public static final int MAX_SCREENSHOTS = 3;
    public static final int MAX_SCREENSHOT_BYTES = 5 * 1024 * 1024;
    public static final int MAX_TOTAL_SCREENSHOT_BYTES = 15 * 1024 * 1024;
    public static final String DEFAULT_PUBLIC_BASE_URL = "https://tiltyard.ggp.org";

    private static final Pattern SCREENSHOT_ID_PATTERN = Pattern.compile("^[0-9a-f-]{32,40}\\.(png|jpg|webp)$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Duration PAT_PRESENT_CACHE_TTL = Duration.ofMinutes(5);
    private static final Duration PAT_MISSING_CACHE_TTL = Duration.ofSeconds(30);
    private static final int MAX_CONSUMED_NONCES = 10_000;

    private static final Map<String, List<FieldSpec>> REPO_FIELDS = Map.of(
        "ggp-org/ggp-website", List.of(new FieldSpec("section", "Section")),
        "ggp-org/ggp-repository", List.of(
            new FieldSpec("game", "Game / Collection"),
            new FieldSpec("issue_type", "Issue type")
        ),
        "ggp-org/ggp-tiltyard", List.of(
            new FieldSpec("area", "Area"),
            new FieldSpec("subject", "Match ID / Player / Tournament")
        )
    );

    private record FieldSpec(String id, String heading) {}

    public interface GitHubIssueClient {
        CreatedIssue createIssue(String token, String repo, String title, String body, List<String> labels)
            throws IOException, InterruptedException;
    }

    public record CreatedIssue(int number, String htmlUrl) {}

    public record UploadedScreenshot(String filename, byte[] bytes) {}

    public record SubmissionRequest(
        String repo,
        String title,
        String whatHappened,
        String expectedBehavior,
        String steps,
        String pageUrl,
        String environment,
        String contactEmail,
        Map<String, String> fields,
        String challengeToken,
        String honeypot,
        List<UploadedScreenshot> screenshots
    ) {}

    public record SubmissionOutcome(
        int httpStatus,
        String errorCode,
        String errorMessage,
        int issueNumber,
        String issueUrl,
        String repo,
        int screenshotCount
    ) {
        public boolean ok() {
            return httpStatus >= 200 && httpStatus < 300;
        }

        public static SubmissionOutcome created(int issueNumber, String issueUrl, String repo, int screenshotCount) {
            return new SubmissionOutcome(201, "", "", issueNumber, issueUrl, repo, screenshotCount);
        }

        public static SubmissionOutcome error(int status, String code, String message) {
            return new SubmissionOutcome(status, code, message, 0, "", "", 0);
        }
    }

    private final AvatarStorage screenshotStorage;
    private final TiltyardStore store;
    private final Supplier<byte[]> challengeKeySupplier;
    private final Supplier<Optional<String>> patSupplier;
    private final GitHubIssueClient gitHubIssueClient;
    private final Clock clock;
    private final Duration minSolveDelay;
    private final Duration maxTokenAge;
    private final String publicBaseUrl;

    private final ConcurrentHashMap<String, Instant> consumedNonces = new ConcurrentHashMap<>();
    private volatile String cachedPat = null;
    private volatile Instant patCacheExpiry = Instant.EPOCH;

    public BugReportService(
        AvatarStorage screenshotStorage,
        TiltyardStore store,
        Supplier<byte[]> challengeKeySupplier,
        String githubPatSecretName,
        String publicBaseUrl
    ) {
        this(
            screenshotStorage,
            store,
            challengeKeySupplier,
            () -> loadSecretFromSecretManager(githubPatSecretName),
            new JavaHttpGitHubIssueClient(),
            Clock.systemUTC(),
            Duration.ofSeconds(2),
            Duration.ofHours(2),
            publicBaseUrl
        );
    }

    public BugReportService(
        AvatarStorage screenshotStorage,
        TiltyardStore store,
        Supplier<byte[]> challengeKeySupplier,
        Supplier<Optional<String>> patSupplier,
        GitHubIssueClient gitHubIssueClient,
        Clock clock,
        Duration minSolveDelay,
        Duration maxTokenAge,
        String publicBaseUrl
    ) {
        this.screenshotStorage = screenshotStorage;
        this.store = store;
        this.challengeKeySupplier = challengeKeySupplier;
        this.patSupplier = patSupplier;
        this.gitHubIssueClient = gitHubIssueClient;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.minSolveDelay = minSolveDelay == null ? Duration.ofSeconds(2) : minSolveDelay;
        this.maxTokenAge = maxTokenAge == null ? Duration.ofHours(2) : maxTokenAge;
        this.publicBaseUrl = stripTrailingSlash(
            (publicBaseUrl == null || publicBaseUrl.isBlank()) ? DEFAULT_PUBLIC_BASE_URL : publicBaseUrl.trim()
        );
    }

    public boolean isConfigured() {
        return resolveGithubPat().isPresent();
    }

    public String issueChallengeToken() {
        long issuedAt = clock.instant().getEpochSecond();
        byte[] nonceBytes = new byte[16];
        RNG.nextBytes(nonceBytes);
        String nonce = bytesToHex(nonceBytes);
        String payload = issuedAt + "." + nonce;
        String sig = B64_URL_ENC.encodeToString(hmacSha256(challengeKeySupplier.get(), payload.getBytes(StandardCharsets.UTF_8)));
        return payload + "." + sig;
    }

    private Optional<SubmissionOutcome> verifyAndConsumeChallengeToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "Missing form verification token. Please reopen the form and try again."));
        }
        String[] parts = token.trim().split("\\.");
        if (parts.length != 3) {
            return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "Invalid form verification token. Please reopen the form and try again."));
        }
        long issuedAt;
        byte[] providedSig;
        try {
            issuedAt = Long.parseLong(parts[0]);
            if (parts[1].length() != 32 || !parts[1].matches("^[0-9a-f]{32}$")) {
                return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "Invalid form verification token."));
            }
            providedSig = B64_URL_DEC.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "Invalid form verification token."));
        }

        String payload = parts[0] + "." + parts[1];
        byte[] expectedSig = hmacSha256(challengeKeySupplier.get(), payload.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "Invalid form verification token. Please reopen the form and try again."));
        }

        Instant now = clock.instant();
        Instant issuedInstant = Instant.ofEpochSecond(issuedAt);
        if (issuedInstant.isAfter(now.plusSeconds(30))) {
            return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "Invalid form verification timestamp."));
        }
        Duration age = Duration.between(issuedInstant, now);
        if (age.compareTo(maxTokenAge) > 0) {
            return Optional.of(SubmissionOutcome.error(400, "challenge_expired", "This form session expired. Please submit again."));
        }
        if (age.compareTo(minSolveDelay) < 0) {
            return Optional.of(SubmissionOutcome.error(400, "too_fast", "Please wait a moment before submitting your bug report."));
        }

        evictExpiredNonces(now);
        if (consumedNonces.size() >= MAX_CONSUMED_NONCES) {
            consumedNonces.clear();
        }
        Instant expiry = issuedInstant.plus(maxTokenAge);
        if (consumedNonces.putIfAbsent(parts[1], expiry) != null) {
            return Optional.of(SubmissionOutcome.error(400, "invalid_challenge", "This submission token was already used. Please submit again."));
        }
        return Optional.empty();
    }

    private void evictExpiredNonces(Instant now) {
        consumedNonces.entrySet().removeIf(entry -> entry.getValue().isBefore(now));
    }

    public static Optional<String> detectScreenshotContentType(byte[] data) {
        if (data == null || data.length < 12 || data.length > MAX_SCREENSHOT_BYTES) {
            return Optional.empty();
        }
        if ((data[0] & 0xFF) == 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47
            && data[4] == 0x0D && data[5] == 0x0A && data[6] == 0x1A && data[7] == 0x0A) {
            return Optional.of("image/png");
        }
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return Optional.of("image/jpeg");
        }
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
            && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return Optional.of("image/webp");
        }
        return Optional.empty();
    }

    public SubmissionOutcome submit(SubmissionRequest req) {
        if (req == null) {
            return SubmissionOutcome.error(400, "invalid_submission", "Invalid submission.");
        }
        if (req.honeypot() != null && !req.honeypot().isBlank()) {
            return SubmissionOutcome.error(400, "invalid_submission", "Invalid submission.");
        }

        String repo = req.repo() == null ? "" : req.repo().trim();
        if (!ALLOWED_REPOS.contains(repo)) {
            return SubmissionOutcome.error(400, "invalid_repo", "Unknown target repository.");
        }

        Optional<SubmissionOutcome> challengeErr = verifyAndConsumeChallengeToken(req.challengeToken());
        if (challengeErr.isPresent()) {
            return challengeErr.get();
        }

        String whatHappened = sanitizeMultiline(req.whatHappened(), 4000);
        if (whatHappened.length() < 5) {
            return SubmissionOutcome.error(400, "invalid_description", "Please describe what happened (at least 5 characters).");
        }
        String rawTitle = sanitizeSingleLine(req.title(), 140);
        String title = rawTitle.isEmpty() ? autoTitleFromDescription(whatHappened) : rawTitle;
        String expectedBehavior = sanitizeMultiline(req.expectedBehavior(), 2000);
        String steps = sanitizeMultiline(req.steps(), 2000);
        String pageUrl = sanitizeHttpUrl(req.pageUrl(), 500);
        String environment = sanitizeSingleLine(req.environment(), 200);
        String contactEmail = req.contactEmail() == null ? "" : req.contactEmail().trim();
        if (!contactEmail.isEmpty()) {
            if (contactEmail.length() > 254 || !EMAIL_PATTERN.matcher(contactEmail).matches()) {
                return SubmissionOutcome.error(400, "invalid_email", "Please provide a valid email address or leave it blank.");
            }
        }

        Map<String, String> sanitizedFields = new LinkedHashMap<>();
        List<FieldSpec> allowedSpecs = REPO_FIELDS.getOrDefault(repo, List.of());
        Map<String, String> rawFields = req.fields() == null ? Map.of() : req.fields();
        for (FieldSpec spec : allowedSpecs) {
            String value = sanitizeSingleLine(rawFields.get(spec.id()), 200);
            if (!value.isEmpty()) {
                sanitizedFields.put(spec.id(), value);
            }
        }

        List<UploadedScreenshot> screenshots = req.screenshots() == null ? List.of() : req.screenshots();
        if (screenshots.size() > MAX_SCREENSHOTS) {
            return SubmissionOutcome.error(400, "too_many_screenshots", "You can attach at most " + MAX_SCREENSHOTS + " screenshots.");
        }
        record ValidatedScreenshot(String contentType, String ext, byte[] bytes) {}
        List<ValidatedScreenshot> validatedScreenshots = new ArrayList<>(screenshots.size());
        long totalBytes = 0L;
        for (UploadedScreenshot shot : screenshots) {
            byte[] bytes = shot == null ? null : shot.bytes();
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            if (bytes.length > MAX_SCREENSHOT_BYTES) {
                return SubmissionOutcome.error(400, "screenshot_too_large", "Each screenshot must be 5 MB or smaller.");
            }
            totalBytes += bytes.length;
            if (totalBytes > MAX_TOTAL_SCREENSHOT_BYTES) {
                return SubmissionOutcome.error(400, "screenshot_too_large", "Total screenshot size must be 15 MB or smaller.");
            }
            Optional<String> contentType = detectScreenshotContentType(bytes);
            if (contentType.isEmpty()) {
                return SubmissionOutcome.error(400, "invalid_screenshot", "Screenshots must be valid PNG, JPEG, or WebP images.");
            }
            String ext = AvatarService.extensionForContentType(contentType.get());
            validatedScreenshots.add(new ValidatedScreenshot(contentType.get(), ext, bytes));
        }

        if (!validatedScreenshots.isEmpty() && screenshotStorage == null) {
            return SubmissionOutcome.error(503, "screenshot_storage_unavailable", "Screenshot storage is currently unavailable. Please remove attachments or use the GitHub link.");
        }

        Optional<String> patOpt = resolveGithubPat();
        if (patOpt.isEmpty()) {
            return SubmissionOutcome.error(
                503,
                "github_not_configured",
                "Direct bug submission is not configured yet. Please use the prefilled GitHub link instead."
            );
        }

        List<String> uploadedKeys = new ArrayList<>();
        List<String> screenshotUrls = new ArrayList<>();
        try {
            for (ValidatedScreenshot shot : validatedScreenshots) {
                String id = UUID.randomUUID().toString() + "." + shot.ext();
                String objectKey = "screenshots/" + id;
                screenshotStorage.put(objectKey, shot.contentType(), shot.bytes());
                uploadedKeys.add(objectKey);
                screenshotUrls.add(publicBaseUrl + "/api/bug-reports/screenshots/" + id);
            }
        } catch (Exception e) {
            LOG.error("Failed uploading bug report screenshot", e);
            cleanupScreenshots(uploadedKeys);
            return SubmissionOutcome.error(502, "storage_error", "Could not store attached screenshots. Please try again.");
        }

        String issueBody = buildIssueBody(
            repo,
            pageUrl,
            sanitizedFields,
            whatHappened,
            expectedBehavior,
            steps,
            environment,
            screenshotUrls,
            !contactEmail.isEmpty()
        );

        CreatedIssue created;
        try {
            created = gitHubIssueClient.createIssue(
                patOpt.get(),
                repo,
                title,
                issueBody,
                List.of("bug", "via-web-form")
            );
        } catch (Exception e) {
            LOG.error("Failed creating GitHub issue in {}", repo, e);
            cleanupScreenshots(uploadedKeys);
            return SubmissionOutcome.error(
                502,
                "github_error",
                "Could not submit the bug report to GitHub right now. Please try again or use the prefilled GitHub link."
            );
        }

        if (!contactEmail.isEmpty() && store != null) {
            try {
                String shortRepo = repo.substring(repo.lastIndexOf('/') + 1);
                store.saveBugReportContact(new TiltyardStore.BugReportContact(
                    shortRepo + "#" + created.number(),
                    repo,
                    created.number(),
                    created.htmlUrl(),
                    contactEmail,
                    pageUrl,
                    clock.millis()
                ));
            } catch (Exception e) {
                LOG.warn("Failed saving private bug report contact for {}#{}", repo, created.number(), e);
            }
        }

        return SubmissionOutcome.created(created.number(), created.htmlUrl(), repo, screenshotUrls.size());
    }

    public Optional<AvatarStorage.StoredAvatar> getScreenshot(String id) {
        if (screenshotStorage == null || id == null || !SCREENSHOT_ID_PATTERN.matcher(id).matches()) {
            return Optional.empty();
        }
        return screenshotStorage.get("screenshots/" + id);
    }

    private void cleanupScreenshots(List<String> keys) {
        if (screenshotStorage == null) {
            return;
        }
        for (String key : keys) {
            try {
                screenshotStorage.delete(key);
            } catch (Exception ignored) {
                // Best-effort rollback
            }
        }
    }

    private Optional<String> resolveGithubPat() {
        Instant now = clock.instant();
        if (now.isBefore(patCacheExpiry)) {
            return Optional.ofNullable(cachedPat).filter(s -> !s.isBlank());
        }
        synchronized (this) {
            if (now.isBefore(patCacheExpiry)) {
                return Optional.ofNullable(cachedPat).filter(s -> !s.isBlank());
            }
            Optional<String> fetched;
            try {
                fetched = patSupplier.get();
            } catch (Exception e) {
                LOG.warn("Bug report GitHub PAT lookup failed: {}", e.getClass().getSimpleName());
                fetched = Optional.empty();
            }
            String clean = fetched.map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
            cachedPat = clean;
            patCacheExpiry = now.plus(clean != null ? PAT_PRESENT_CACHE_TTL : PAT_MISSING_CACHE_TTL);
            return Optional.ofNullable(clean);
        }
    }

    private static Optional<String> loadSecretFromSecretManager(String secretName) {
        if (secretName == null || secretName.isBlank()) {
            return Optional.empty();
        }
        try (SecretManagerServiceClient client = SecretManagerServiceClient.create()) {
            AccessSecretVersionResponse response = client.accessSecretVersion(secretName.trim());
            String raw = response.getPayload().getData().toStringUtf8().trim();
            return raw.isEmpty() ? Optional.empty() : Optional.of(raw);
        } catch (Exception e) {
            LOG.info("GitHub bug-report PAT secret unavailable ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static String buildIssueBody(
        String repo,
        String pageUrl,
        Map<String, String> fields,
        String whatHappened,
        String expectedBehavior,
        String steps,
        String environment,
        List<String> screenshotUrls,
        boolean hasPrivateContact
    ) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("### Page URL\n\n").append(pageUrl.isEmpty() ? "_No response_" : pageUrl).append("\n\n");
        for (FieldSpec spec : REPO_FIELDS.getOrDefault(repo, List.of())) {
            String value = fields.getOrDefault(spec.id(), "");
            if (!value.isEmpty()) {
                sb.append("### ").append(spec.heading()).append("\n\n").append(value).append("\n\n");
            }
        }
        sb.append("### What happened?\n\n").append(whatHappened).append("\n\n");
        if (!expectedBehavior.isEmpty()) {
            sb.append("### Expected behavior\n\n").append(expectedBehavior).append("\n\n");
        }
        if (!steps.isEmpty()) {
            sb.append("### Steps to reproduce\n\n").append(steps).append("\n\n");
        }
        if (!environment.isEmpty()) {
            sb.append("### Browser / Device\n\n").append(environment).append("\n\n");
        }
        if (!screenshotUrls.isEmpty()) {
            sb.append("### Screenshots\n\n");
            for (int i = 0; i < screenshotUrls.size(); i++) {
                sb.append("![Screenshot ").append(i + 1).append("](").append(screenshotUrls.get(i)).append(")\n\n");
            }
        }
        sb.append("---\n*Submitted via the GGP.org web bug report form.*");
        if (hasPrivateContact) {
            sb.append("\n*Reporter provided a private contact email (stored privately).*");
        }
        return sb.toString();
    }

    private static String autoTitleFromDescription(String description) {
        String firstLine = description.lines()
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .findFirst()
            .orElse("Bug report");
        if (firstLine.length() <= 72) {
            return firstLine;
        }
        return firstLine.substring(0, 71).trim() + "…";
    }

    private static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                sb.append(' ');
            } else if (c >= 32 && c != 127) {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().replaceAll("\\s+", " ").trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen).trim();
    }

    private static String sanitizeMultiline(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder sb = new StringBuilder(Math.min(normalized.length(), maxLen));
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '\n' || c == '\t' || (c >= 32 && c != 127)) {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen).trim();
    }

    private static String sanitizeHttpUrl(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            trimmed = trimmed.substring(0, maxLen);
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) && uri.getHost() != null) {
                return trimmed;
            }
        } catch (IllegalArgumentException ignored) {
            return "";
        }
        return "";
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static byte[] hmacSha256(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    public static final class JavaHttpGitHubIssueClient implements GitHubIssueClient {
        private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

        @Override
        public CreatedIssue createIssue(String token, String repo, String title, String body, List<String> labels)
            throws IOException, InterruptedException {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("title", title);
            payload.put("body", body);
            ArrayNode labelNode = payload.putArray("labels");
            for (String label : labels) {
                labelNode.add(label);
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + repo + "/issues"))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + token)
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "ggp-org-bug-reporter/1.0")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
                .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("GitHub API returned HTTP " + response.statusCode());
            }
            JsonNode json = MAPPER.readTree(response.body());
            int number = json.path("number").asInt(0);
            String htmlUrl = json.path("html_url").asText("");
            if (number <= 0 || htmlUrl.isBlank()) {
                throw new IOException("GitHub API response missing issue number or URL");
            }
            return new CreatedIssue(number, htmlUrl);
        }
    }
}
