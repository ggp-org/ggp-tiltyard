package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Cloud Tasks REST v2 implementation of {@link MatchTaskDispatcher} using JDK 21 HttpClient
 * and Application Default Credentials (no extra client SDK dependency).
 */
public final class CloudTasksMatchDispatcher implements MatchTaskDispatcher {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> CLOUD_PLATFORM_SCOPE = List.of("https://www.googleapis.com/auth/cloud-platform");
    private static final Pattern UNSAFE_TASK_ID_CHARS = Pattern.compile("[^A-Za-z0-9_-]");
    private static final long ROUND_DEDUP_BUCKET_SECONDS = 10L;

    private final String projectId;
    private final String location;
    private final String queue;
    private final String workerBaseUrl;
    private final String oidcServiceAccountEmail;
    private final GoogleCredentials credentials;
    private final ReentrantLock credentialsLock = new ReentrantLock();
    private final HttpClient httpClient;

    public CloudTasksMatchDispatcher(TiltyardConfig config) throws IOException {
        this(
            config.projectId(),
            config.tasksLocation(),
            config.tasksQueue(),
            config.workerBaseUrl(),
            config.tasksOidcServiceAccount(),
            GoogleCredentials.getApplicationDefault().createScoped(CLOUD_PLATFORM_SCOPE),
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        );
    }

    CloudTasksMatchDispatcher(
        String projectId,
        String location,
        String queue,
        String workerBaseUrl,
        String oidcServiceAccountEmail,
        GoogleCredentials credentials,
        HttpClient httpClient
    ) {
        this.projectId = projectId;
        this.location = location;
        this.queue = queue;
        this.workerBaseUrl = stripTrailingSlash(workerBaseUrl);
        this.oidcServiceAccountEmail = oidcServiceAccountEmail;
        this.credentials = credentials;
        this.httpClient = httpClient;
    }

    @Override
    public void enqueueMatchRun(MatchRunTask task) {
        try {
            byte[] json = MAPPER.writeValueAsBytes(task);
            String taskId = "run-" + sanitizeTaskId(task.matchKey());
            createTask(taskId, "/internal/matches/run", json, "600s", null);
        } catch (IOException e) {
            throw new IllegalStateException("Failed enqueuing match run task for " + task.matchKey() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void enqueueMatchContinuation(String matchKey, int continuationSeq) {
        try {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("matchKey", matchKey);
            payload.put("seq", continuationSeq);
            byte[] json = MAPPER.writeValueAsBytes(payload);
            String taskId = "cont-" + sanitizeTaskId(matchKey) + "-" + continuationSeq;
            createTask(taskId, "/internal/matches/continue", json, "600s", null);
        } catch (IOException e) {
            throw new IllegalStateException("Failed enqueuing continuation task for " + matchKey + " seq=" + continuationSeq + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void scheduleNextRound(Duration delay) {
        try {
            Duration effectiveDelay = (delay == null || delay.isNegative()) ? Duration.ZERO : delay;
            Instant target = Instant.now().plus(effectiveDelay);
            long bucket = target.getEpochSecond() / ROUND_DEDUP_BUCKET_SECONDS;
            String taskId = "sched-round-" + bucket;
            createTask(taskId, "/cron/scheduling_round", "{}".getBytes(StandardCharsets.UTF_8), "120s", target);
        } catch (IOException e) {
            throw new IllegalStateException("Failed scheduling next round task: " + e.getMessage(), e);
        }
    }

    private void createTask(String taskId, String relativePath, byte[] bodyBytes, String dispatchDeadline, Instant scheduleTime)
        throws IOException {
        String queuePath = "projects/" + projectId + "/locations/" + location + "/queues/" + queue;
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode taskNode = root.putObject("task");
        taskNode.put("name", queuePath + "/tasks/" + taskId);
        taskNode.put("dispatchDeadline", dispatchDeadline);
        if (scheduleTime != null) {
            taskNode.put("scheduleTime", scheduleTime.toString());
        }

        ObjectNode httpReq = taskNode.putObject("httpRequest");
        httpReq.put("httpMethod", "POST");
        httpReq.put("url", workerBaseUrl + relativePath);
        ObjectNode headers = httpReq.putObject("headers");
        headers.put("Content-Type", "application/json");
        // Cloud Tasks REST v2 requires httpRequest.body to be Base64-encoded.
        httpReq.put("body", Base64.getEncoder().encodeToString(bodyBytes));
        ObjectNode oidc = httpReq.putObject("oidcToken");
        oidc.put("serviceAccountEmail", oidcServiceAccountEmail);
        oidc.put("audience", workerBaseUrl);

        String accessToken = getAccessToken();
        String endpoint = "https://cloudtasks.googleapis.com/v2/" + queuePath + "/tasks";
        HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + accessToken)
            .header("Content-Type", "application/json")
            .header("X-Goog-User-Project", projectId)
            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(root), StandardCharsets.UTF_8))
            .build();

        HttpResponse<String> resp;
        try {
            resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted creating Cloud Task " + taskId, e);
        }

        int code = resp.statusCode();
        if (code == 200 || code == 201 || code == 409) {
            // 409 ALREADY_EXISTS means an identical deduplicated task is already queued.
            return;
        }
        throw new IOException("Cloud Tasks create failed (HTTP " + code + ") for " + taskId + ": " + resp.body());
    }

    private String getAccessToken() throws IOException {
        credentialsLock.lock();
        try {
            credentials.refreshIfExpired();
            if (credentials.getAccessToken() == null || credentials.getAccessToken().getTokenValue() == null) {
                throw new IOException("No access token available from Application Default Credentials");
            }
            return credentials.getAccessToken().getTokenValue();
        } finally {
            credentialsLock.unlock();
        }
    }

    static String sanitizeTaskId(String raw) {
        String cleaned = UNSAFE_TASK_ID_CHARS.matcher(raw == null ? "" : raw).replaceAll("_");
        if (cleaned.isEmpty()) {
            return "empty";
        }
        if (cleaned.length() > 180) {
            return cleaned.substring(0, 180);
        }
        return cleaned.toLowerCase(Locale.ROOT);
    }

    private static String stripTrailingSlash(String url) {
        String out = url == null ? "" : url.trim();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
