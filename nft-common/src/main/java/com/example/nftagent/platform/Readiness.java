package com.example.nftagent.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;

/**
 * Checks the environment before a test: every payment component must be up. Active chaos
 * experiments are allowed, because testing under faults is valid, but are reported as warnings.
 */
public class Readiness {
    private static final List<String[]> COMPONENTS = List.of(
            new String[] {"deployments", "payment-service"},
            new String[] {"deployments", "process-api"},
            new String[] {"deployments", "system-api"},
            new String[] {"deployments", "bank-gateway"},
            new String[] {"statefulsets", "postgres"});
    private static final List<String> CHAOS_KINDS =
            List.of("networkchaos", "httpchaos", "stresschaos", "podchaos", "iochaos", "timechaos");

    private final ObjectMapper json = new ObjectMapper();
    private final Kubernetes kubernetes;

    public Readiness(Kubernetes kubernetes) {
        this.kubernetes = kubernetes;
    }

    public ObjectNode check() throws IOException, InterruptedException {
        String namespace = kubernetes.namespace();
        ArrayNode checks = json.createArrayNode();
        ArrayNode warnings = json.createArrayNode();
        boolean ready = true;
        for (String[] component : COMPONENTS) {
            JsonNode workload = kubernetes.get("/apis/apps/v1/namespaces/%s/%s/%s".formatted(namespace, component[0], component[1]));
            int desired = workload == null ? 0 : workload.path("spec").path("replicas").asInt(0);
            int available = workload == null ? 0 : workload.path("status").path("readyReplicas").asInt(0);
            boolean ok = desired > 0 && available >= desired;
            // Limits changed on the Topology page are allowed, like chaos, but noted on the run.
            String original = workload == null ? null
                    : workload.path("metadata").path("annotations").path("dt-payments/original-resources").asText(null);
            JsonNode resources = workload == null ? null
                    : workload.path("spec").path("template").path("spec").path("containers").path(0).path("resources");
            if (original != null && !json.readTree(original).equals(resources)) {
                warnings.add("Resource limits changed: %s CPU limit %s, memory limit %s".formatted(component[1],
                        resources.path("limits").path("cpu").asText("none"), resources.path("limits").path("memory").asText("none")));
            }
            ready &= ok;
            ObjectNode check = checks.addObject();
            check.put("name", component[1]);
            check.put("ok", ok);
            check.put("detail", workload == null ? "Not found"
                    : desired == 0 ? "Down: scaled to 0 pods" : "Pods ready: %d of %d".formatted(available, desired));
        }

        for (String kind : CHAOS_KINDS) {
            JsonNode list = kubernetes.get("/apis/chaos-mesh.org/v1alpha1/namespaces/%s/%s".formatted(namespace, kind));
            for (JsonNode item : list == null ? json.createArrayNode() : list.path("items")) {
                boolean paused = "true".equals(item.path("metadata").path("annotations")
                        .path("experiment.chaos-mesh.org/pause").asText());
                boolean running = "Run".equals(item.path("status").path("experiment").path("desiredPhase").asText());
                if (running && !paused) {
                    warnings.add("Chaos experiment active: %s %s".formatted(item.path("kind").asText(),
                            item.path("metadata").path("name").asText()));
                }
            }
        }

        ObjectNode result = json.createObjectNode();
        result.put("ready", ready);
        result.set("checks", checks);
        result.set("warnings", warnings);
        result.set("stubs", stubs());
        return result;
    }

    /** Components whose Service currently sends traffic to a stub server instead of the real pods. */
    public ArrayNode stubs() throws IOException, InterruptedException {
        ArrayNode stubs = json.createArrayNode();
        String namespace = kubernetes.namespace();
        for (var entry : java.util.Map.of("process", "process-api", "system", "system-api", "bank", "bank-gateway").entrySet()) {
            String name = entry.getValue();
            JsonNode service = kubernetes.get("/api/v1/namespaces/%s/services/%s".formatted(namespace, name));
            if (service != null && (name + "-stub").equals(service.path("spec").path("selector").path("app").asText())) {
                JsonNode stub = kubernetes.get("/apis/apps/v1/namespaces/%s/deployments/%s-stub".formatted(namespace, name));
                String profile = stub == null ? "realistic"
                        : stub.path("metadata").path("annotations").path("dt-payments/stub-profile").asText("realistic");
                stubs.addObject().put("component", entry.getKey()).put("service", name).put("profile", profile);
            }
        }
        return stubs;
    }
}
