package com.example.nftagent.analysis;

import com.example.nftagent.platform.DynatraceClient;
import com.example.nftagent.platform.Kubernetes;
import com.example.nftagent.platform.PaymentData;
import com.example.nftagent.runs.RunStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.tools.Annotations.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Read-only ADK tools for analysing one test run. Each returns plain data, and failures come back
 * as an "error" entry so the model can report them instead of guessing.
 */
public class AnalysisTools {
    private static final Pattern RUN_ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final int TIMELINE_POINTS = 60;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final RunStore store;
    /** Dynatrace has a run's last logs and spans about a minute and a half after it ends. */
    public static final java.time.Duration DATA_DELAY = java.time.Duration.ofSeconds(90);

    private final PaymentData payments;
    private final DynatraceClient dynatrace;
    private final Kubernetes kubernetes;
    private final Assessment.Targets targets;

    public AnalysisTools(RunStore store, PaymentData payments, DynatraceClient dynatrace, Kubernetes kubernetes, Assessment.Targets targets) {
        this.store = store;
        this.payments = payments;
        this.dynatrace = dynatrace;
        this.kubernetes = kubernetes;
        this.targets = targets;
    }

    @Schema(description = "Get the test run's settings, summary figures, the release checks with the verdict and risk score, and the trend against the previous comparable run")
    public Map<String, Object> getRunAssessment(@Schema(name = "runId", description = "Test run UUID") String runId) {
        return guarded(runId, run -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("run", store.toJson(run).without(List.of("analysis", "analysisStatus")));
            result.put("assessment", assess(run));
            return result;
        });
    }

    @Schema(description = "Get the test timeline, about 60 points: users, requests per second, p95 so far, error rate per interval, and CPU (millicores) and memory (MiB) per component")
    public Map<String, Object> getRunTimeline(@Schema(name = "runId", description = "Test run UUID") String runId) {
        return guarded(runId, run -> {
            List<JsonNode> samples = store.allSamples(run.id());
            ArrayNode points = JSON.createArrayNode();
            int step = Math.max(1, (int) Math.ceil(samples.size() / (double) TIMELINE_POINTS));
            for (int i = 0; i < samples.size(); i += step) {
                ObjectNode point = ((ObjectNode) samples.get(i).deepCopy());
                point.put("second", i * 5);
                point.remove(List.of("requests", "failed"));
                points.add(point);
            }
            return Map.of("intervalSeconds", 5 * step, "points", points);
        });
    }

    @Schema(description = "Get the slowest and most failing operations from Dynatrace spans during the run, by service and span name, with p50, p95 and max in milliseconds")
    public Map<String, Object> getSlowestOperations(@Schema(name = "runId", description = "Test run UUID") String runId) {
        return guarded(runId, run -> query("operations", """
                fetch spans, from:toTimestamp("%s"), to:toTimestamp("%s")
                | summarize calls = count(), failed = countIf(span.status_code == "error"),
                    p50 = percentile(duration, 50), p95 = percentile(duration, 95), max = max(duration),
                    by:{service.name, span.name}
                | fieldsAdd p50_ms = toLong(p50) / 1000000, p95_ms = toLong(p95) / 1000000, max_ms = toLong(max) / 1000000
                | fields service.name, span.name, calls, failed, p50_ms, p95_ms, max_ms
                | sort p95_ms desc
                | limit 25""".formatted(start(run), end(run))));
    }

    @Schema(description = "Get the most frequent warning and error log messages from Dynatrace during the run, by service")
    public Map<String, Object> getErrorLogs(@Schema(name = "runId", description = "Test run UUID") String runId) {
        return guarded(runId, run -> query("logs", """
                fetch logs, from:toTimestamp("%s"), to:toTimestamp("%s")
                | filter in(loglevel, {"ERROR", "WARN", "SEVERE", "WARNING"})
                | summarize count = count(), first = min(timestamp), last = max(timestamp), by:{service.name, loglevel, content}
                | sort count desc
                | limit 20""".formatted(start(run), end(run))));
    }

    @Schema(description = "Get the test payments made during the run from the payments table, grouped by status, failure reason and the layer that failed")
    public Map<String, Object> getPaymentOutcomes(@Schema(name = "runId", description = "Test run UUID") String runId) {
        return guarded(runId, run -> Map.of("outcomes", payments.paymentOutcomes(Instant.parse(start(run)), Instant.parse(end(run)))));
    }

    @Schema(description = "Get each payment component's pods now: restarts, the last termination reason such as OOMKilled, and resource requests and limits")
    public Map<String, Object> getPodHealth() {
        try {
            JsonNode pods = kubernetes.get("/api/v1/namespaces/%s/pods".formatted(kubernetes.namespace()));
            ArrayNode result = JSON.createArrayNode();
            for (JsonNode pod : pods.path("items")) {
                String app = pod.path("metadata").path("labels").path("app").asText();
                if (app.equals("nft-k6")) {
                    continue;
                }
                for (JsonNode status : pod.path("status").path("containerStatuses")) {
                    ObjectNode row = result.addObject();
                    row.put("component", app);
                    row.put("pod", pod.path("metadata").path("name").asText());
                    row.put("startedAt", pod.path("status").path("startTime").asText());
                    row.put("restarts", status.path("restartCount").asInt());
                    JsonNode last = status.path("lastState").path("terminated");
                    if (!last.isMissingNode()) {
                        row.put("lastTermination", last.path("reason").asText() + " at " + last.path("finishedAt").asText());
                    }
                    for (JsonNode container : pod.path("spec").path("containers")) {
                        if (container.path("name").asText().equals(status.path("name").asText())) {
                            row.set("resources", container.path("resources"));
                        }
                    }
                }
            }
            return Map.of("pods", result);
        } catch (Exception e) {
            return Map.of("error", "Could not read pods: " + e.getMessage());
        }
    }

    public ObjectNode assess(RunStore.Run run) throws Exception {
        RunStore.Run previous = store.previous(run).orElse(null);
        return Assessment.assess(run, store.allSamples(run.id()), previous, targets);
    }

    private Map<String, Object> query(String key, String dql) {
        if (dynatrace == null) {
            return Map.of("error", "Dynatrace is not configured for the NFT agent");
        }
        try {
            List<Map<String, Object>> records = dynatrace.query(dql);
            return Map.of("count", records.size(), key, records);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while querying Dynatrace");
        } catch (Exception e) {
            return Map.of("error", "Dynatrace query failed: " + e.getMessage());
        }
    }

    /**
     * The run's logs from Dynatrace, newest first, for the run page. Dynatrace keeps them all,
     * unlike payment-service's in-memory list, which a restart or a busy test empties.
     */
    public Map<String, Object> runLogs(String runId, boolean problemsOnly) {
        return logs(runId, problemsOnly, 300);
    }

    /** Up to limit log lines from the run's window, newest first; problems only keeps WARN and ERROR. */
    public Map<String, Object> logs(String runId, boolean problemsOnly, int limit) {
        int lines = Math.max(1, Math.min(limit, 5000));
        return guarded(runId, run -> query("logs", """
                fetch logs, from:toTimestamp("%s"), to:toTimestamp("%s")
                | filter isNotNull(service.name)%s
                | fields timestamp, service.name, loglevel, content, trace_id
                | sort timestamp desc
                | limit LINES""".replace("LINES", String.valueOf(lines)).formatted(start(run), end(run),
                problemsOnly ? "\n| filter in(loglevel, {\"ERROR\", \"WARN\", \"SEVERE\", \"WARNING\"})" : "")));
    }

    private static String start(RunStore.Run run) {
        return (run.startedAt() != null ? run.startedAt() : run.createdAt()).toString();
    }

    private static String end(RunStore.Run run) {
        return (run.endedAt() != null ? run.endedAt() : Instant.now()).toString();
    }

    @FunctionalInterface
    private interface RunAction {
        Map<String, Object> apply(RunStore.Run run) throws Exception;
    }

    /** The run ID comes from the model. Only a validated ID is used. */
    private Map<String, Object> guarded(String runId, RunAction action) {
        String id = runId == null ? "" : runId.strip().toLowerCase();
        if (!RUN_ID.matcher(id).matches()) {
            return Map.of("error", "Invalid run ID: expected a UUID");
        }
        try {
            RunStore.Run run = store.find(UUID.fromString(id)).orElse(null);
            return run == null ? Map.of("error", "No such test run") : action.apply(run);
        } catch (Exception e) {
            return Map.of("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }
}
