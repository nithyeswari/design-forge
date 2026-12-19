package com.example.topologyagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CPU and memory limits for a workload, and the choices offered. A limit below the request also
 * lowers the request, since Kubernetes requires request <= limit. The deployed values are kept in
 * an annotation the first time they change, so Normal can put them back.
 */
final class Resources {
    static final String ORIGINAL_ANNOTATION = "dt-payments/original-resources";
    static final String NORMAL = "normal";
    static final List<String> CPU = List.of("50m", "100m", "250m", "500m", "1000m", "2000m");
    static final List<String> MEMORY = List.of("128Mi", "192Mi", "256Mi", "384Mi", "512Mi", "768Mi", "1Gi");
    private static final ObjectMapper JSON = new ObjectMapper();

    private Resources() {
    }

    static void validate(String cpu, String memory) {
        if (!NORMAL.equals(cpu) && !CPU.contains(cpu)) {
            throw new IllegalArgumentException("CPU limit must be normal or one of " + CPU);
        }
        if (!NORMAL.equals(memory) && !MEMORY.contains(memory)) {
            throw new IllegalArgumentException("Memory limit must be normal or one of " + MEMORY);
        }
    }

    /** The resources to set: the original, with the chosen limits applied. */
    static ObjectNode apply(JsonNode original, String cpu, String memory) {
        ObjectNode result = original.isObject() ? ((ObjectNode) original).deepCopy() : JSON.createObjectNode();
        ObjectNode limits = result.path("limits").isObject() ? (ObjectNode) result.get("limits") : result.putObject("limits");
        ObjectNode requests = result.path("requests").isObject() ? (ObjectNode) result.get("requests") : result.putObject("requests");
        if (!NORMAL.equals(cpu)) {
            limits.put("cpu", cpu);
            if (requests.has("cpu") && millicores(requests.path("cpu").asText()) > millicores(cpu)) {
                requests.put("cpu", cpu);
            }
        }
        if (!NORMAL.equals(memory)) {
            limits.put("memory", memory);
            if (requests.has("memory") && mebibytes(requests.path("memory").asText()) > mebibytes(memory)) {
                requests.put("memory", memory);
            }
        }
        return result;
    }

    /** What the page shows: current limits and requests, and whether they differ from the deployed ones. */
    static Map<String, Object> describe(JsonNode current, String originalJson) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("cpuLimit", current.path("limits").path("cpu").asText("none"));
        view.put("memoryLimit", current.path("limits").path("memory").asText("none"));
        view.put("cpuRequest", current.path("requests").path("cpu").asText("none"));
        view.put("memoryRequest", current.path("requests").path("memory").asText("none"));
        boolean changed = false;
        if (originalJson != null) {
            try {
                changed = !JSON.readTree(originalJson).equals(current);
            } catch (Exception e) {
                changed = true;
            }
        }
        view.put("changed", changed);
        return view;
    }

    static double millicores(String quantity) {
        return quantity.endsWith("m") ? Double.parseDouble(quantity.substring(0, quantity.length() - 1))
                : Double.parseDouble(quantity) * 1000;
    }

    static double mebibytes(String quantity) {
        Map<String, Double> units = Map.of("Ki", 1.0 / 1024, "Mi", 1.0, "Gi", 1024.0, "K", 1000.0 / 1048576,
                "M", 1_000_000.0 / 1048576, "G", 1_000_000_000.0 / 1048576);
        for (var unit : List.of("Ki", "Mi", "Gi", "K", "M", "G")) {
            if (quantity.endsWith(unit)) {
                return Double.parseDouble(quantity.substring(0, quantity.length() - unit.length())) * units.get(unit);
            }
        }
        return Double.parseDouble(quantity) / 1048576;
    }
}
