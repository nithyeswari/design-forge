package com.example.nftagent.runs;

import com.example.nftagent.platform.Kubernetes;
import com.example.nftagent.platform.Metrics;
import com.example.nftagent.platform.Readiness;
import com.example.nftagent.platform.TopologyClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs one k6 test at a time as a Kubernetes Job on the nft node pool, and polls it every few
 * seconds. k6 runs with --linger, so its REST API stays up after the test ends; the runner then
 * reads the final figures and deletes the Job, which lets the node pool scale back to zero.
 */
public class Runner implements RunStarter {
    public static final int MAX_VUS = 200;
    public static final int MAX_LOAD_MINUTES = 60;
    public static final int MIN_SOAK_MINUTES = 30;
    public static final int MAX_SOAK_MINUTES = 480;
    private static final Duration POLL = Duration.ofSeconds(5);
    /** Extra time beyond the planned duration before a run is stopped as overdue. */
    private static final Duration GRACE = Duration.ofMinutes(20);

    /** What the runner remembers between polls. Lost on restart, which only costs one interval of rate data. */
    private static final class Progress {
        double requests;
        double failed;
        Instant at;
        boolean stopSent;
        int polls;
    }

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Map<UUID, Progress> progress = new ConcurrentHashMap<>();
    private final Kubernetes kubernetes;
    private final RunStore store;
    private final Readiness readiness;
    private final String image;
    private final String target;
    private final TopologyClient topology;
    private Consumer<UUID> onResults = id -> { };
    private final List<RunListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private StartGuard environment;

    public Runner(Kubernetes kubernetes, RunStore store, Readiness readiness, String image, String target,
                  TopologyClient topology) {
        this.kubernetes = kubernetes;
        this.store = store;
        this.readiness = readiness;
        this.image = image;
        this.target = target;
        this.topology = topology;
    }

    public void startPolling() {
        scheduler.scheduleWithFixedDelay(this::pollAll, POLL.toSeconds(), POLL.toSeconds(), TimeUnit.SECONDS);
    }

    public static void validate(String type, int vus, int minutes) {
        if (!"load".equals(type) && !"soak".equals(type)) {
            throw new IllegalArgumentException("Test type must be load or soak");
        }
        if (vus < 1 || vus > MAX_VUS) {
            throw new IllegalArgumentException("Virtual users must be between 1 and " + MAX_VUS);
        }
        if ("load".equals(type) && (minutes < 1 || minutes > MAX_LOAD_MINUTES)) {
            throw new IllegalArgumentException("A load test must last between 1 and " + MAX_LOAD_MINUTES + " minutes");
        }
        if ("soak".equals(type) && (minutes < MIN_SOAK_MINUTES || minutes > MAX_SOAK_MINUTES)) {
            throw new IllegalArgumentException(
                    "A soak test must last between " + MIN_SOAK_MINUTES + " and " + MAX_SOAK_MINUTES + " minutes");
        }
    }

    public RunStore.Run start(String type, int vus, int minutes)
            throws SQLException, IOException, InterruptedException {
        return start(type, vus, minutes, List.of(), "realistic", null);
    }

    /**
     * @param stubs components to stub for this test, from {@link Plan#STUBBABLE}
     * @param bookingId the booking this test runs in, or null outside bookings
     */
    public RunStore.Run start(String type, int vus, int minutes, List<String> stubs, String stubProfile, UUID bookingId)
            throws SQLException, IOException, InterruptedException {
        validate(type, vus, minutes);
        for (String stub : stubs) {
            if (!Plan.STUBBABLE.contains(stub)) {
                throw new IllegalArgumentException("Only " + Plan.STUBBABLE + " can be stubbed");
            }
        }
        if (!Plan.STUB_PROFILES.contains(stubProfile)) {
            throw new IllegalArgumentException("Stub profile must be one of " + Plan.STUB_PROFILES);
        }
        return launch(type, vus, minutes, null, null, stubs, stubProfile, bookingId);
    }

    /** Runs a designed plan. The plan is validated again here, whatever produced it. */
    public RunStore.Run start(JsonNode rawPlan) throws SQLException, IOException, InterruptedException {
        return start(rawPlan, null);
    }

    @Override
    public RunStore.Run start(JsonNode rawPlan, UUID bookingId) throws SQLException, IOException, InterruptedException {
        ObjectNode plan = Plan.validate(rawPlan);
        List<String> stubs = new java.util.ArrayList<>();
        plan.path("stubs").forEach(stub -> stubs.add(stub.asText()));
        return launch(plan.path("type").asText(), Plan.peakVus(plan), Plan.minutes(plan), plan.path("name").asText(), plan,
                stubs, plan.path("stubProfile").asText("realistic"), bookingId);
    }

    /** Checks bookings before a test starts. Set once at start-up. */
    public void guard(StartGuard environment) {
        this.environment = environment;
    }

    private synchronized RunStore.Run launch(String type, int vus, int minutes, String name, ObjectNode plan,
                                             List<String> stubs, String stubProfile, UUID bookingId)
            throws SQLException, IOException, InterruptedException {
        if (!store.active().isEmpty()) {
            throw new IllegalStateException("A test is already running. Stop it or wait for it to finish.");
        }
        if (environment != null) {
            try {
                environment.checkStart(bookingId, minutes);
            } catch (IllegalStateException | IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Could not check bookings: " + e.getMessage(), e);
            }
        }
        ObjectNode report = readiness.check();
        if (!report.path("ready").asBoolean()) {
            StringBuilder reasons = new StringBuilder("The environment is not ready:");
            for (JsonNode check : report.path("checks")) {
                if (!check.path("ok").asBoolean()) {
                    reasons.append(' ').append(check.path("name").asText()).append(" (").append(check.path("detail").asText()).append(')');
                }
            }
            throw new IllegalStateException(reasons.toString());
        }
        RunStore.Run run = store.create(type, vus, minutes, report.path("warnings"), name, plan);
        try {
            store.setStubs(run.id(), applyStubs(run.id(), report.path("stubs"), stubs, stubProfile));
            Map<String, Object> job = job(run);
            kubernetes.create("/apis/batch/v1/namespaces/%s/jobs".formatted(kubernetes.namespace()), job);
            RunStore.Run created = store.find(run.id()).orElseThrow();
            for (RunListener listener : listeners) {
                safely(() -> listener.started(created, job));
            }
        } catch (IOException e) {
            releaseStubs(store.find(run.id()).orElseThrow());
            store.finish(run.id(), "FAILED", "Could not start the test: " + e.getMessage(), null);
            throw e;
        }
        return store.find(run.id()).orElseThrow();
    }

    /**
     * Records what was already stubbed, and stubs what the test asked for. byTest marks the stubs
     * this test made, so only those are undone at the end and a stub someone set by hand stays.
     */
    private ArrayNode applyStubs(UUID runId, JsonNode existing, List<String> requested, String profile)
            throws IOException, InterruptedException, SQLException {
        ArrayNode stubs = json.createArrayNode();
        JsonNode nodes = null;
        try {
            nodes = topology.view().path("nodes");
        } catch (IOException e) {
            System.err.println("Could not read chosen stub responses: " + e.getMessage());
        }
        for (JsonNode stub : existing) {
            ObjectNode entry = stubs.addObject().put("component", stub.path("component").asText())
                    .put("profile", stub.path("profile").asText()).put("byTest", false);
            if (nodes != null) {
                for (JsonNode node : nodes) {
                    if (node.path("failureTarget").asText().equals(stub.path("component").asText())) {
                        entry.set("responses", node.path("stubResponses"));
                    }
                }
            }
        }
        for (String component : requested) {
            if (stubs.toString().contains("\"component\":\"" + component + "\"")) {
                continue;
            }
            store.setStatus(runId, "STARTING", "Starting the " + component + " stub");
            topology.stub(component, profile);
            stubs.addObject().put("component", component).put("profile", profile).put("byTest", true);
        }
        return stubs;
    }

    private void releaseStubs(RunStore.Run run) {
        for (JsonNode stub : run.stubs()) {
            if (stub.path("byTest").asBoolean()) {
                try {
                    topology.unstub(stub.path("component").asText());
                } catch (IOException | InterruptedException e) {
                    System.err.println("Could not unstub " + stub.path("component").asText() + ": " + e.getMessage());
                }
            }
        }
    }

    public void stop(UUID id) throws SQLException {
        RunStore.Run run = store.find(id).orElseThrow(() -> new IllegalArgumentException("No such test run"));
        if (!RunStore.ACTIVE.contains(run.status())) {
            throw new IllegalStateException("This test has already ended");
        }
        store.setStatus(id, "STOPPING", "Stopping the test");
    }

    private void pollAll() {
        try {
            for (RunStore.Run run : store.active()) {
                try {
                    poll(run);
                } catch (Exception e) {
                    System.err.println("Polling run " + run.id() + " failed: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("Listing active runs failed: " + e.getMessage());
        }
    }

    private void poll(RunStore.Run run) throws Exception {
        String namespace = kubernetes.namespace();
        String jobPath = "/apis/batch/v1/namespaces/%s/jobs/%s".formatted(namespace, jobName(run.id()));
        boolean stopping = "STOPPING".equals(run.status());
        if (!stopping && run.startedAt() != null
                && Instant.now().isAfter(run.startedAt().plus(Duration.ofMinutes(run.minutes())).plus(GRACE))) {
            store.setStatus(run.id(), "STOPPING", "Stopping: the test ran well past its planned duration");
            stopping = true;
        }

        if (kubernetes.get(jobPath) == null) {
            end(run, stopping ? "STOPPED" : "FAILED", stopping ? "Stopped" : "The test job disappeared", null);
            return;
        }
        JsonNode pods = kubernetes.get("/api/v1/namespaces/%s/pods?labelSelector=nft-run%%3D%s".formatted(namespace, run.id()));
        JsonNode pod = pods == null || pods.path("items").isEmpty() ? null : pods.path("items").get(0);
        String phase = pod == null ? "" : pod.path("status").path("phase").asText();

        if (pod == null || "Pending".equals(phase)) {
            if (stopping) {
                kubernetes.delete(jobPath);
                end(run, "STOPPED", "Stopped before the test began", null);
            } else {
                store.setStatus(run.id(), "STARTING", pendingReason(pod));
            }
            return;
        }
        if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
            String reason = terminated(pod);
            String podName = pod.path("metadata").path("name").asText();
            String logs = tail(namespace, podName);
            String output = fullLog(namespace, podName);
            kubernetes.delete(jobPath);
            end(run, stopping ? "STOPPED" : "FAILED", "k6 exited early: " + reason + (logs.isBlank() ? "" : "\n" + logs), null, output);
            return;
        }

        String address = "http://" + pod.path("status").path("podIP").asText() + ":6565";
        JsonNode status = k6(address + "/v1/status");
        if (status == null) {
            store.setStatus(run.id(), stopping ? "STOPPING" : "STARTING", stopping ? "Stopping the test" : "Starting k6");
            return;
        }
        Map<String, JsonNode> metrics = Metrics.k6(k6(address + "/v1/metrics"));
        JsonNode podMetrics = kubernetes.get("/apis/metrics.k8s.io/v1beta1/namespaces/%s/pods".formatted(namespace));
        boolean running = status.path("data").path("attributes").path("running").asBoolean();
        boolean seenRunning = run.startedAt() != null;

        if (running || !seenRunning) {
            if (!running) {
                if (stopping) {
                    kubernetes.delete(jobPath);
                    end(run, "STOPPED", "Stopped before the test began", null);
                } else {
                    store.setStatus(run.id(), "STARTING", "Starting k6");
                }
                return;
            }
            if (stopping) {
                requestStop(run.id(), address);
            }
            record(run, metrics, podMetrics);
            if (!stopping) {
                store.setStatus(run.id(), "RUNNING", "Test running");
            }
            watchEnvironment(run);
            return;
        }

        // The test has ended and k6 is lingering: take the final figures, then remove the Job.
        record(run, metrics, podMetrics);
        double seconds = Duration.between(run.startedAt(), Instant.now()).toMillis() / 1000.0;
        ObjectNode summary = Metrics.summary(metrics, store.allSamples(run.id()), seconds);
        String output = fullLog(namespace, pod.path("metadata").path("name").asText());
        kubernetes.delete(jobPath);
        end(run, stopping ? "STOPPED" : "COMPLETED", stopping ? "Stopped early. Results cover the time it ran." : "Completed", summary, output);
    }

    private void record(RunStore.Run run, Map<String, JsonNode> metrics, JsonNode podMetrics) throws SQLException {
        Instant now = Instant.now();
        Progress last = progress.computeIfAbsent(run.id(), id -> new Progress());
        double seconds = last.at == null ? POLL.toSeconds() : Duration.between(last.at, now).toMillis() / 1000.0;
        ObjectNode sample = Metrics.sample(metrics, podMetrics, last.requests, last.failed, seconds);
        last.requests = sample.path("requests").asDouble();
        last.failed = sample.path("failed").asDouble();
        last.at = now;
        store.addSample(run.id(), now, sample);
    }

    private void requestStop(UUID id, String address) {
        Progress last = progress.computeIfAbsent(id, key -> new Progress());
        if (last.stopSent) {
            return;
        }
        try {
            String body = "{\"data\":{\"type\":\"status\",\"id\":\"default\",\"attributes\":{\"stopped\":true}}}";
            http.send(HttpRequest.newBuilder(URI.create(address + "/v1/status")).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
            last.stopSent = true;
        } catch (IOException | InterruptedException e) {
            System.err.println("Could not stop k6: " + e.getMessage());
        }
    }

    /**
     * Every 15 seconds, notes anything that changed the environment mid-run: a component going
     * down, a new chaos experiment, or a stub switched on or off by hand. The release checks then
     * treat the run as tested under faults, which a start-only check would miss.
     */
    private void watchEnvironment(RunStore.Run run) {
        Progress last = progress.computeIfAbsent(run.id(), id -> new Progress());
        if (last.polls++ % 3 != 0) {
            return;
        }
        try {
            ObjectNode report = readiness.check();
            List<String> seen = new java.util.ArrayList<>();
            for (JsonNode check : report.path("checks")) {
                if (!check.path("ok").asBoolean()) {
                    seen.add("During the run: " + check.path("name").asText() + " " + check.path("detail").asText());
                }
            }
            String before = run.warnings().toString();
            for (JsonNode warning : report.path("warnings")) {
                if (!before.contains(warning.asText())) {
                    seen.add("During the run: " + warning.asText());
                }
            }
            String plannedStubs = run.stubs().toString();
            for (JsonNode stub : report.path("stubs")) {
                if (!plannedStubs.contains("\"" + stub.path("component").asText() + "\"")) {
                    seen.add("During the run: " + stub.path("component").asText() + " was switched to its stub");
                }
            }
            for (JsonNode stub : run.stubs()) {
                if (!report.path("stubs").toString().contains("\"" + stub.path("component").asText() + "\"")) {
                    seen.add("During the run: the " + stub.path("component").asText() + " stub was switched off");
                }
            }
            store.addWarnings(run.id(), seen);
        } catch (Exception e) {
            System.err.println("Could not check the environment during run " + run.id() + ": " + e.getMessage());
        }
    }

    private void end(RunStore.Run run, String status, String detail, ObjectNode summary) throws SQLException {
        end(run, status, detail, summary, null);
    }

    private void end(RunStore.Run run, String status, String detail, ObjectNode summary, String k6Log) throws SQLException {
        releaseStubs(run);
        store.finish(run.id(), status, detail, summary);
        progress.remove(run.id());
        RunStore.Run ended = store.find(run.id()).orElse(run);
        for (RunListener listener : listeners) {
            safely(() -> listener.finished(ended, k6Log));
        }
        if (summary != null) {
            onResults.accept(run.id());
        }
    }

    /** Called when a run ends with results, to start its analysis. */
    public void onResults(Consumer<UUID> listener) {
        this.onResults = listener;
    }

    /** Told when each run starts and ends, such as the evidence kept for it. */
    public void addListener(RunListener listener) {
        listeners.add(listener);
    }

    private static void safely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            System.err.println("A run listener failed: " + e);
        }
    }

    /** k6's whole output, up to 2 MB, read before its Job is deleted. Null if it cannot be read. */
    private String fullLog(String namespace, String pod) {
        try {
            return kubernetes.getText("/api/v1/namespaces/%s/pods/%s/log?limitBytes=2097152".formatted(namespace, pod));
        } catch (IOException | InterruptedException e) {
            return null;
        }
    }

    /** Returns k6's JSON, or null while its REST API is not up yet. */
    private JsonNode k6(String url) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? json.readTree(response.body()) : null;
        } catch (IOException | InterruptedException e) {
            return null;
        }
    }

    private static String pendingReason(JsonNode pod) {
        if (pod == null) {
            return "Creating the test pod";
        }
        for (JsonNode condition : pod.path("status").path("conditions")) {
            if ("PodScheduled".equals(condition.path("type").asText()) && "False".equals(condition.path("status").asText())) {
                return "Waiting for the test machine to start. This takes about a minute when it has been idle.";
            }
        }
        for (JsonNode container : pod.path("status").path("containerStatuses")) {
            String reason = container.path("state").path("waiting").path("reason").asText();
            if (!reason.isBlank()) {
                return "Starting the test pod (" + reason + ")";
            }
        }
        return "Starting the test pod";
    }

    private static String terminated(JsonNode pod) {
        for (JsonNode container : pod.path("status").path("containerStatuses")) {
            JsonNode state = container.path("state").path("terminated");
            if (!state.isMissingNode()) {
                return state.path("reason").asText("unknown") + ", exit code " + state.path("exitCode").asInt();
            }
        }
        return pod.path("status").path("reason").asText("unknown reason");
    }

    private String tail(String namespace, String pod) {
        try {
            return kubernetes.getText("/api/v1/namespaces/%s/pods/%s/log?tailLines=15".formatted(namespace, pod)).strip();
        } catch (IOException | InterruptedException e) {
            return "";
        }
    }

    static String jobName(UUID id) {
        return "nft-" + id.toString().substring(0, 8);
    }

    private Map<String, Object> job(RunStore.Run run) {
        Map<String, String> labels = Map.of("app", "nft-k6", "nft-run", run.id().toString());
        List<Map<String, String>> env = new java.util.ArrayList<>(List.of(
                Map.of("name", "TEST_TYPE", "value", run.type()),
                Map.of("name", "VUS", "value", String.valueOf(run.vus())),
                Map.of("name", "DURATION_MINUTES", "value", String.valueOf(run.minutes())),
                Map.of("name", "TARGET_URL", "value", target)));
        if (run.plan() != null) {
            env.add(Map.of("name", "PLAN", "value", run.plan().toString()));
        }
        Map<String, Object> container = Map.of(
                "name", "k6",
                "image", image,
                "args", List.of("run", "--address", "0.0.0.0:6565", "--linger", "--no-color", "/scripts/payments.js"),
                "env", env,
                "ports", List.of(Map.of("containerPort", 6565)),
                "resources", Map.of("requests", Map.of("cpu", "1500m", "memory", "1Gi"), "limits", Map.of("memory", "4Gi")),
                "volumeMounts", List.of(Map.of("name", "scripts", "mountPath", "/scripts")));
        Map<String, Object> podSpec = Map.of(
                "restartPolicy", "Never",
                "nodeSelector", Map.of("workload", "nft"),
                "tolerations", List.of(Map.of("key", "workload", "operator", "Equal", "value", "nft", "effect", "NoSchedule")),
                "containers", List.of(container),
                "volumes", List.of(Map.of("name", "scripts", "configMap", Map.of("name", "nft-k6-scripts"))));
        return Map.of(
                "apiVersion", "batch/v1",
                "kind", "Job",
                "metadata", Map.of("name", jobName(run.id()), "labels", labels),
                "spec", Map.of(
                        "backoffLimit", 0,
                        "activeDeadlineSeconds", run.minutes() * 60L + GRACE.toSeconds() + 600,
                        "ttlSecondsAfterFinished", 3600,
                        "template", Map.of("metadata", Map.of("labels", labels), "spec", podSpec)));
    }

    public ArrayNode limits() {
        ArrayNode limits = json.createArrayNode();
        limits.addObject().put("type", "load").put("maxVus", MAX_VUS).put("minMinutes", 1).put("maxMinutes", MAX_LOAD_MINUTES);
        limits.addObject().put("type", "soak").put("maxVus", MAX_VUS).put("minMinutes", MIN_SOAK_MINUTES).put("maxMinutes", MAX_SOAK_MINUTES);
        return limits;
    }
}
