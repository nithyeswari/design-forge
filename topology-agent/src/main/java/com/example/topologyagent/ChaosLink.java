package com.example.topologyagent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Links Chaos Mesh experiments, from this page or the Chaos dashboard, to the components they hit.
 * An experiment picks pods with a selector; every pod here has one label, app, named after its
 * workload, so a selector is matched against that. Topology's own delays select the callers and
 * target the component by Service IP, so those are known by their name instead.
 */
final class ChaosLink {
    static final List<String> KINDS = List.of("networkchaos", "podchaos", "stresschaos", "httpchaos", "iochaos", "timechaos");
    static final String TOPOLOGY_PREFIX = "topology-";
    private static final String PAUSE = "experiment.chaos-mesh.org/pause";

    /** One experiment as shown on a component. */
    record Fault(String kind, String name, String summary, String source, String state) {
    }

    private ChaosLink() {
    }

    /** The experiments hitting a component, given its app label and its topology target name. */
    static List<Fault> faultsFor(List<JsonNode> experiments, String app, String target, String namespace) {
        List<Fault> faults = new ArrayList<>();
        for (JsonNode experiment : experiments) {
            String name = experiment.path("metadata").path("name").asText();
            boolean ours = name.startsWith(TOPOLOGY_PREFIX);
            boolean hits;
            if (ours) {
                hits = target != null && name.startsWith(TOPOLOGY_PREFIX + target + "-");
            } else {
                JsonNode spec = experiment.path("spec");
                hits = selects(spec.path("selector"), app, namespace)
                        || selects(spec.path("target").path("selector"), app, namespace);
            }
            if (hits) {
                faults.add(new Fault(kindName(experiment), name, summary(experiment),
                        ours ? "Topology page" : "Chaos dashboard", state(experiment)));
            }
        }
        return faults;
    }

    /** Whether a Chaos Mesh selector picks the pods labelled app=<app>. */
    static boolean selects(JsonNode selector, String app, String namespace) {
        if (selector.isMissingNode() || selector.isNull() || selector.isEmpty()) {
            return false;
        }
        JsonNode namespaces = selector.path("namespaces");
        if (namespaces.isArray() && !namespaces.isEmpty()) {
            boolean listed = false;
            for (JsonNode ns : namespaces) {
                listed |= ns.asText().equals(namespace);
            }
            if (!listed) {
                return false;
            }
        }
        JsonNode pods = selector.path("pods");
        if (pods.isObject() && !pods.isEmpty()) {
            for (JsonNode name : pods.path(namespace)) {
                if (name.asText().startsWith(app + "-")) {
                    return true;
                }
            }
            return false;
        }
        boolean constrained = false;
        JsonNode labels = selector.path("labelSelectors");
        if (labels.isObject() && !labels.isEmpty()) {
            constrained = true;
            var fields = labels.properties().iterator();
            while (fields.hasNext()) {
                var label = fields.next();
                if (!label.getKey().equals(Topology.APP_LABEL) || !label.getValue().asText().equals(app)) {
                    return false;
                }
            }
        }
        for (JsonNode expression : selector.path("expressionSelectors")) {
            constrained = true;
            if (!expression.path("key").asText().equals(Topology.APP_LABEL)) {
                return false;
            }
            boolean listed = false;
            for (JsonNode value : expression.path("values")) {
                listed |= value.asText().equals(app);
            }
            String operator = expression.path("operator").asText("In");
            if (operator.equals("In") != listed) {
                return false;
            }
        }
        return constrained;
    }

    static String kindName(JsonNode experiment) {
        String kind = experiment.path("kind").asText("");
        return kind.isEmpty() ? "Chaos" : kind;
    }

    /** running, paused or not running (finished, or waiting for its schedule). */
    static String state(JsonNode experiment) {
        if ("true".equals(experiment.path("metadata").path("annotations").path(PAUSE).asText())) {
            return "paused";
        }
        String phase = experiment.path("status").path("experiment").path("desiredPhase").asText("");
        boolean injected = false;
        for (JsonNode condition : experiment.path("status").path("conditions")) {
            if (condition.path("type").asText().equals("AllInjected")) {
                injected = condition.path("status").asText().equals("True");
            }
        }
        return phase.equals("Run") && injected ? "running" : phase.equals("Run") ? "starting" : "not running";
    }

    /** A short description, such as "CPU load 80%, 1 worker for 10m". */
    static String summary(JsonNode experiment) {
        JsonNode spec = experiment.path("spec");
        String kind = kindName(experiment);
        List<String> parts = new ArrayList<>();
        switch (kind) {
            case "StressChaos" -> {
                JsonNode cpu = spec.path("stressors").path("cpu");
                JsonNode memory = spec.path("stressors").path("memory");
                if (!cpu.isMissingNode()) {
                    parts.add("CPU load " + cpu.path("load").asInt(100) + "% x" + cpu.path("workers").asInt(1));
                }
                if (!memory.isMissingNode()) {
                    parts.add("memory fill " + memory.path("size").asText("?"));
                }
            }
            case "NetworkChaos" -> {
                String action = spec.path("action").asText("");
                parts.add(switch (action) {
                    case "delay" -> "network delay " + spec.path("delay").path("latency").asText("");
                    case "loss" -> "packet loss " + spec.path("loss").path("loss").asText("") + "%";
                    case "partition" -> "network partition";
                    case "bandwidth" -> "bandwidth limit " + spec.path("bandwidth").path("rate").asText("");
                    default -> "network " + action;
                });
            }
            case "PodChaos" -> parts.add(spec.path("action").asText("pod fault").replace('-', ' '));
            case "HTTPChaos" -> {
                String what = spec.path("abort").asBoolean() ? "requests aborted"
                        : spec.has("delay") ? "delay " + spec.path("delay").asText()
                        : spec.path("replace").has("code") ? "replies replaced with " + spec.path("replace").path("code").asText()
                        : spec.has("replace") ? "replies replaced"
                        : spec.has("patch") ? "replies patched" : "fault";
                parts.add("HTTP " + what);
                if (spec.has("path")) {
                    parts.add("on " + spec.path("path").asText());
                }
            }
            case "IOChaos" -> parts.add("disk " + spec.path("action").asText("fault"));
            case "TimeChaos" -> parts.add("clock offset " + spec.path("timeOffset").asText(""));
            default -> parts.add(kind);
        }
        String duration = spec.path("duration").asText("");
        return String.join(", ", parts) + (duration.isEmpty() ? "" : " for " + duration);
    }

    static Map<String, Object> toMap(Fault fault) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kind", fault.kind());
        map.put("name", fault.name());
        map.put("summary", fault.summary());
        map.put("source", fault.source());
        map.put("state", fault.state());
        return map;
    }
}
