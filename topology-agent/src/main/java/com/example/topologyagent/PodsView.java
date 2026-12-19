package com.example.topologyagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The Pods page: every pod in the namespace with its state, restarts, last termination, CPU and
 * memory, its logs, and the namespace's recent warning events. Read-only: it only lists and reads,
 * and never calls the model. GET /pods and GET /pods/{name}/logs?container=&lines=&previous=true.
 */
final class PodsView {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern NAME = Pattern.compile("[a-z0-9]([a-z0-9-]{0,251}[a-z0-9])?");
    private static final int MAX_LINES = 2000;

    private final KubernetesInfrastructure kubernetes;

    PodsView(KubernetesInfrastructure kubernetes) {
        this.kubernetes = kubernetes;
    }

    void handle(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            Main.respond(exchange, 405, Map.of("error", "Use GET"));
            return;
        }
        String path = exchange.getRequestURI().getPath().replaceAll("/+$", "");
        try {
            if (path.equals("/pods")) {
                Main.respond(exchange, 200, overview());
            } else if (path.startsWith("/pods/") && path.endsWith("/logs")) {
                String pod = path.substring("/pods/".length(), path.length() - "/logs".length());
                Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
                Main.respond(exchange, 200, logs(pod, query.get("container"), query.getOrDefault("lines", "200"),
                        "true".equals(query.get("previous"))));
            } else {
                Main.respond(exchange, 404, Map.of("error", "Not found"));
            }
        } catch (IllegalArgumentException e) {
            Main.respond(exchange, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            Main.respond(exchange, 502, Map.of("error", "Could not read from Kubernetes: " + e.getMessage()));
        }
    }

    /** Every pod, newest problems first, with usage from the metrics API, and recent warning events. */
    ObjectNode overview() throws IOException, InterruptedException {
        String ns = kubernetes.namespace();
        JsonNode pods = kubernetes.read("/api/v1/namespaces/" + ns + "/pods");
        Map<String, double[]> usage = new HashMap<>();
        try {
            for (JsonNode item : kubernetes.read("/apis/metrics.k8s.io/v1beta1/namespaces/" + ns + "/pods").path("items")) {
                double cpu = 0;
                double memory = 0;
                for (JsonNode container : item.path("containers")) {
                    cpu += millicores(container.path("usage").path("cpu").asText("0"));
                    memory += mebibytes(container.path("usage").path("memory").asText("0"));
                }
                usage.put(item.path("metadata").path("name").asText(), new double[] {cpu, memory});
            }
        } catch (IOException e) {
            // Metrics can be briefly unavailable; the pods are still listed.
        }
        ObjectNode result = JSON.createObjectNode();
        result.put("namespace", ns);
        result.put("readAt", Instant.now().toString());
        ArrayNode list = result.putArray("pods");
        for (JsonNode pod : pods.path("items")) {
            list.add(pod(pod, usage.get(pod.path("metadata").path("name").asText())));
        }
        result.set("events", events(ns));
        return result;
    }

    private static ObjectNode pod(JsonNode pod, double[] usage) {
        JsonNode meta = pod.path("metadata");
        JsonNode status = pod.path("status");
        ObjectNode row = JSON.createObjectNode();
        row.put("name", meta.path("name").asText());
        row.put("app", meta.path("labels").path(Topology.APP_LABEL).asText(meta.path("labels").path("job-name").asText("")));
        row.put("phase", status.path("phase").asText());
        row.put("node", pod.path("spec").path("nodeName").asText(""));
        row.put("startedAt", status.path("startTime").asText(null));
        row.put("terminating", !meta.path("deletionTimestamp").isMissingNode());
        int ready = 0;
        int total = 0;
        int restarts = 0;
        ArrayNode containers = row.putArray("containers");
        String problem = null;
        String lastTermination = null;
        for (JsonNode container : status.path("containerStatuses")) {
            total++;
            if (container.path("ready").asBoolean()) {
                ready++;
            }
            restarts += container.path("restartCount").asInt();
            String image = container.path("image").asText();
            containers.addObject().put("name", container.path("name").asText())
                    .put("image", image.substring(image.lastIndexOf('/') + 1));
            JsonNode waiting = container.path("state").path("waiting");
            if (!waiting.isMissingNode() && problem == null) {
                problem = waiting.path("reason").asText() + (waiting.has("message") ? ": " + waiting.path("message").asText() : "");
            }
            JsonNode last = container.path("lastState").path("terminated");
            if (!last.isMissingNode()) {
                lastTermination = last.path("reason").asText() + " (exit " + last.path("exitCode").asText() + ") at "
                        + last.path("finishedAt").asText();
            }
        }
        if (problem == null && "Pending".equals(status.path("phase").asText())) {
            for (JsonNode condition : status.path("conditions")) {
                if ("False".equals(condition.path("status").asText()) && condition.has("message")) {
                    problem = condition.path("reason").asText() + ": " + condition.path("message").asText();
                    break;
                }
            }
        }
        row.put("ready", ready + "/" + total);
        row.put("allReady", total > 0 && ready == total);
        row.put("restarts", restarts);
        row.put("problem", problem);
        row.put("lastTermination", lastTermination);
        if (usage != null) {
            row.put("cpuMillicores", Math.round(usage[0]));
            row.put("memoryMi", Math.round(usage[1]));
        }
        return row;
    }

    /** The namespace's last 40 events, warnings first, newest first. */
    private ArrayNode events(String ns) throws IOException, InterruptedException {
        List<JsonNode> events = new ArrayList<>();
        kubernetes.read("/api/v1/namespaces/" + ns + "/events").path("items").forEach(events::add);
        events.sort((a, b) -> {
            int warn = Boolean.compare("Warning".equals(b.path("type").asText()), "Warning".equals(a.path("type").asText()));
            return warn != 0 ? warn : when(b).compareTo(when(a));
        });
        ArrayNode list = JSON.createArrayNode();
        for (JsonNode event : events.subList(0, Math.min(40, events.size()))) {
            list.addObject().put("type", event.path("type").asText())
                    .put("reason", event.path("reason").asText())
                    .put("object", event.path("involvedObject").path("kind").asText() + "/" + event.path("involvedObject").path("name").asText())
                    .put("message", event.path("message").asText())
                    .put("count", event.path("count").asInt(1))
                    .put("at", when(event));
        }
        return list;
    }

    private static String when(JsonNode event) {
        for (String field : List.of("lastTimestamp", "eventTime", "firstTimestamp")) {
            if (event.hasNonNull(field) && !event.path(field).asText().isEmpty()) {
                return event.path(field).asText();
            }
        }
        return event.path("metadata").path("creationTimestamp").asText("");
    }

    /** A pod's log, newest last. Only a pod that exists in this namespace can be read. */
    ObjectNode logs(String pod, String container, String lines, boolean previous) throws IOException, InterruptedException {
        if (!NAME.matcher(pod).matches()) {
            throw new IllegalArgumentException("Not a pod name: " + pod);
        }
        if (container != null && !container.isBlank() && !NAME.matcher(container).matches()) {
            throw new IllegalArgumentException("Not a container name: " + container);
        }
        int tail;
        try {
            tail = Math.max(1, Math.min(Integer.parseInt(lines), MAX_LINES));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("lines must be a number");
        }
        String path = "/api/v1/namespaces/" + kubernetes.namespace() + "/pods/" + pod + "/log?timestamps=true&tailLines=" + tail
                + (container == null || container.isBlank() ? "" : "&container=" + container)
                + (previous ? "&previous=true" : "");
        ObjectNode result = JSON.createObjectNode();
        result.put("pod", pod);
        result.put("container", container);
        result.put("previous", previous);
        result.put("lines", tail);
        result.put("log", kubernetes.readText(path));
        return result;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> values = new HashMap<>();
        if (raw == null) {
            return values;
        }
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                values.put(part.substring(0, eq), URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    /** Kubernetes CPU quantities: 250m, 1, or nanocores such as 1234567n. */
    static double millicores(String quantity) {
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

    /** Kubernetes memory quantities: 123456Ki, 300Mi, 1Gi, or bytes. */
    static double mebibytes(String quantity) {
        String[][] units = {{"Ki", "1024"}, {"Mi", "1048576"}, {"Gi", "1073741824"}, {"K", "1000"}, {"M", "1000000"}, {"G", "1000000000"}};
        for (String[] unit : units) {
            if (quantity.endsWith(unit[0])) {
                return Double.parseDouble(quantity.substring(0, quantity.length() - unit[0].length())) * Double.parseDouble(unit[1]) / 1_048_576;
            }
        }
        return Double.parseDouble(quantity) / 1_048_576;
    }
}
