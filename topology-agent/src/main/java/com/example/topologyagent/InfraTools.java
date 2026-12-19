package com.example.topologyagent;

import com.google.adk.tools.Annotations.Schema;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** ADK tools. Failures come back as an "error" entry so the model can report them. */
public class InfraTools {
    private final Topology topology;

    public InfraTools(Topology topology) {
        this.topology = topology;
    }

    @Schema(description = "Get each component's real state: ready pods, desired pods and any active fault")
    public Map<String, Object> getTopology() {
        try {
            List<Map<String, Object>> components = new ArrayList<>();
            for (Topology.NodeView node : topology.view().nodes()) {
                Map<String, Object> component = new LinkedHashMap<>();
                component.put("name", node.name());
                component.put("component", node.failureTarget());
                component.put("fault", node.mode());
                component.put("stubbable", node.stubbable());
                component.put("stubProfile", node.stubProfile());
                component.put("readyPods", node.ready());
                component.put("desiredPods", node.desired());
                component.put("chaosExperiments", node.chaos());
                component.put("resources", node.resources());
                components.add(component);
            }
            return Map.of("components", components);
        } catch (IOException e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while reading the cluster");
        }
    }

    @Schema(description = "Change a component on real infrastructure")
    public Map<String, Object> setComponentState(
            @Schema(name = "component", description = "The component value from getTopology") String component,
            @Schema(name = "state", description = "up restores it, error stops its pods, timeout or slow add real network delay, stub replaces a stubbable component with a stub server") String state,
            @Schema(name = "stubProfile", description = "Only for stub: fast (10 ms replies), realistic (20 to 150 ms) or slow (2 s). Use realistic unless told otherwise") String stubProfile) {
        try {
            topology.setState(component, state, stubProfile);
            return Map.of("component", component, "state", state, "applied", true);
        } catch (IllegalArgumentException | IOException e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while changing the cluster");
        }
    }

    @Schema(description = "Change a component's CPU and memory limits; its pods restart with them. A low CPU limit "
            + "slows it, a low memory limit can get it killed when it runs out. normal puts the deployed values back")
    public Map<String, Object> setResources(
            @Schema(name = "component", description = "The component value from getTopology") String component,
            @Schema(name = "cpu", description = "normal, or a limit: 50m, 100m, 250m, 500m, 1000m or 2000m") String cpu,
            @Schema(name = "memory", description = "normal, or a limit: 128Mi, 192Mi, 256Mi, 384Mi, 512Mi, 768Mi or 1Gi") String memory) {
        try {
            topology.setResources(component, cpu, memory);
            return Map.of("component", component, "cpu", cpu, "memory", memory, "applied", true);
        } catch (IllegalArgumentException | IOException e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while changing resources");
        }
    }

    @Schema(description = "Burn CPU and fill memory inside a component's pods for some minutes, with a Chaos Mesh "
            + "StressChaos. 0 for both removes it")
    public Map<String, Object> setStress(
            @Schema(name = "component", description = "The component value from getTopology") String component,
            @Schema(name = "cpuLoad", description = "CPU load to add, 0 to 100 percent of one core") int cpuLoad,
            @Schema(name = "memoryMb", description = "Memory to fill, 0 to 1024 MB") int memoryMb,
            @Schema(name = "minutes", description = "How long, 1 to 60") int minutes) {
        try {
            topology.setStress(component, cpuLoad, memoryMb, minutes);
            return Map.of("component", component, "cpuLoad", cpuLoad, "memoryMb", memoryMb, "minutes", minutes, "applied", true);
        } catch (IllegalArgumentException | IOException e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while adding stress");
        }
    }

    @Schema(description = "List the responses a stub can give, endpoint by endpoint, from its rules (which come from "
            + "the component's code), and the response chosen now for each endpoint")
    public Map<String, Object> getStubResponses(
            @Schema(name = "component", description = "The component value from getTopology") String component) {
        try {
            return StubResponses.JSON.convertValue(topology.responses(component), Map.class);
        } catch (IllegalArgumentException | IOException e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while reading the stub");
        }
    }

    @Schema(description = "Make a running stub always give one response for an endpoint: one of its rules by name, or a "
            + "custom status and body. Give neither to go back to the rules")
    public Map<String, Object> setStubResponse(
            @Schema(name = "component", description = "The component value from getTopology") String component,
            @Schema(name = "endpoint", description = "Exactly as getStubResponses lists it, such as POST /orders") String endpoint,
            @Schema(name = "rule", description = "A response's rule name from getStubResponses, or empty") String rule,
            @Schema(name = "status", description = "A custom HTTP status, or 0 for none") int status,
            @Schema(name = "body", description = "The custom response body, or empty") String body) {
        try {
            topology.setResponses(component, List.of(new StubResponses.Choice(endpoint,
                    rule == null || rule.isBlank() ? null : rule, status == 0 ? null : status,
                    body == null || body.isEmpty() ? null : body)));
            return Map.of("component", component, "endpoint", endpoint, "applied", true);
        } catch (IllegalArgumentException | IOException e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted while changing the stub");
        }
    }
}
