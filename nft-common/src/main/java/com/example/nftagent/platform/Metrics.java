package com.example.nftagent.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Turns k6 REST metrics and Kubernetes pod metrics into samples and an end-of-run summary. */
public final class Metrics {
    private static final ObjectMapper JSON = new ObjectMapper();

    private Metrics() {
    }

    /** Maps k6's GET /v1/metrics response to metric name and sample values. */
    public static Map<String, JsonNode> k6(JsonNode response) {
        Map<String, JsonNode> result = new HashMap<>();
        for (JsonNode metric : response.path("data")) {
            result.put(metric.path("id").asText(), metric.path("attributes").path("sample"));
        }
        return result;
    }

    /**
     * One point in time. Response times are k6's figures since the test began; request rate and
     * error rate are for the interval since the previous sample.
     */
    public static ObjectNode sample(Map<String, JsonNode> k6, JsonNode podMetrics,
                                    double previousRequests, double previousFailed, double seconds) {
        ObjectNode sample = JSON.createObjectNode();
        double requests = number(k6, "http_reqs", "count");
        double failed = failed(k6);
        double newRequests = Math.max(0, requests - previousRequests);
        sample.put("vus", (int) number(k6, "vus", "value"));
        sample.put("requests", (long) requests);
        sample.put("failed", (long) failed);
        sample.put("rps", seconds > 0 ? round(newRequests / seconds, 1) : 0);
        sample.put("errorRate", newRequests > 0 ? round(Math.max(0, failed - previousFailed) / newRequests, 4) : 0);
        JsonNode duration = k6.getOrDefault("http_req_duration", JSON.createObjectNode());
        sample.put("p50", round(duration.path("med").asDouble(), 1));
        sample.put("p95", round(duration.path("p(95)").asDouble(), 1));
        sample.put("max", round(duration.path("max").asDouble(), 1));
        sample.set("pods", pods(podMetrics));
        return sample;
    }

    /** CPU in millicores and memory in MiB, added up per app label. */
    public static ObjectNode pods(JsonNode podMetrics) {
        Map<String, double[]> byApp = new TreeMap<>();
        for (JsonNode pod : podMetrics == null ? JSON.createArrayNode() : podMetrics.path("items")) {
            String app = pod.path("metadata").path("labels").path("app").asText(pod.path("metadata").path("name").asText());
            double[] usage = byApp.computeIfAbsent(app, key -> new double[2]);
            for (JsonNode container : pod.path("containers")) {
                usage[0] += cpuMillicores(container.path("usage").path("cpu").asText("0"));
                usage[1] += memoryMebibytes(container.path("usage").path("memory").asText("0"));
            }
        }
        ObjectNode result = JSON.createObjectNode();
        byApp.forEach((app, usage) -> {
            ObjectNode node = result.putObject(app);
            node.put("cpu", Math.round(usage[0]));
            node.put("memory", Math.round(usage[1]));
        });
        return result;
    }

    public static ObjectNode summary(Map<String, JsonNode> k6, List<JsonNode> samples, double seconds) {
        ObjectNode summary = JSON.createObjectNode();
        double requests = number(k6, "http_reqs", "count");
        JsonNode duration = k6.getOrDefault("http_req_duration", JSON.createObjectNode());
        summary.put("durationSeconds", Math.round(seconds));
        summary.put("requests", (long) requests);
        summary.put("failed", Math.round(failed(k6)));
        summary.put("errorRate", round(number(k6, "http_req_failed", "rate"), 4));
        summary.put("checksPassed", round(number(k6, "checks", "rate"), 4));
        summary.put("rps", seconds > 0 ? round(requests / seconds, 1) : 0);
        summary.put("avg", round(duration.path("avg").asDouble(), 1));
        summary.put("p50", round(duration.path("med").asDouble(), 1));
        summary.put("p90", round(duration.path("p(90)").asDouble(), 1));
        summary.put("p95", round(duration.path("p(95)").asDouble(), 1));
        
        summary.put("max", round(duration.path("max").asDouble(), 1));
        summary.put("dataReceivedMb", round(number(k6, "data_received", "count") / 1_048_576, 2));

        int peakVus = 0;
        double peakRps = 0;
        Map<String, long[]> peaks = new TreeMap<>();
        for (JsonNode sample : samples) {
            peakVus = Math.max(peakVus, sample.path("vus").asInt());
            peakRps = Math.max(peakRps, sample.path("rps").asDouble());
            sample.path("pods").fields().forEachRemaining(entry -> {
                long[] peak = peaks.computeIfAbsent(entry.getKey(), key -> new long[2]);
                peak[0] = Math.max(peak[0], entry.getValue().path("cpu").asLong());
                peak[1] = Math.max(peak[1], entry.getValue().path("memory").asLong());
            });
        }
        summary.put("peakVus", peakVus);
        summary.put("peakRps", peakRps);
        ObjectNode peakPods = summary.putObject("peakPods");
        peaks.forEach((app, peak) -> {
            ObjectNode node = peakPods.putObject(app);
            node.put("cpu", peak[0]);
            node.put("memory", peak[1]);
        });
        return summary;
    }

    /** Kubernetes CPU quantities: 250m, 1, 123456789n or 1234u. */
    public static double cpuMillicores(String quantity) {
        if (quantity.endsWith("n")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 1)) / 1_000_000;
        }
        if (quantity.endsWith("u")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 1)) / 1_000;
        }
        if (quantity.endsWith("m")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 1));
        }
        return Double.parseDouble(quantity) * 1000;
    }

    /** Kubernetes memory quantities: 123456Ki, 12Mi, 1Gi, or plain bytes. */
    public static double memoryMebibytes(String quantity) {
        if (quantity.endsWith("Ki")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 2)) / 1024;
        }
        if (quantity.endsWith("Mi")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 2));
        }
        if (quantity.endsWith("Gi")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 2)) * 1024;
        }
        if (quantity.endsWith("k")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 1)) * 1000 / 1_048_576;
        }
        if (quantity.endsWith("M")) {
            return Double.parseDouble(quantity.substring(0, quantity.length() - 1)) * 1_000_000 / 1_048_576;
        }
        return Double.parseDouble(quantity) / 1_048_576;
    }

    /** k6 reports failed requests as a rate over all requests. */
    public static double failed(Map<String, JsonNode> k6) {
        return Math.round(number(k6, "http_req_failed", "rate") * number(k6, "http_reqs", "count"));
    }

    private static double number(Map<String, JsonNode> k6, String metric, String field) {
        JsonNode sample = k6.get(metric);
        return sample == null ? 0 : sample.path(field).asDouble(0);
    }

    private static double round(double value, int places) {
        double scale = Math.pow(10, places);
        return Math.round(value * scale) / scale;
    }
}
