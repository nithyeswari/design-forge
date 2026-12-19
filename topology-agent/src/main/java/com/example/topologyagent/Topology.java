package com.example.topologyagent;

import com.example.topologyagent.Components.Stub;
import com.example.topologyagent.Components.Workload;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Joins the Backstage graph with the real state of the cluster. */
public class Topology {
    /** The pod label that names a workload, which Services and chaos experiments select on. */
    static final String APP_LABEL = System.getenv().getOrDefault("APP_LABEL", "app");
    /** WireMock global settings for each reply profile. */
    static final Map<String, String> STUB_PROFILES = Map.of(
            "fast", "{\"fixedDelay\": 10}",
            "realistic", "{\"delayDistribution\": {\"type\": \"uniform\", \"lower\": 20, \"upper\": 150}}",
            "slow", "{\"fixedDelay\": 2000}");
    static final String DEFAULT_STUB_PROFILE = "realistic";
    static final String PROFILE_ANNOTATION = "dt-payments/stub-profile";
    private static final String TIMEOUT_LATENCY = "30s";
    private static final String SLOW_LATENCY = "1500ms";
    private static final String DEFAULT_CATALOG = "catalog-info.yaml";
    private static final int STUB_READY_SECONDS = 90;
    /** Experiments only ever target this namespace's pods. */
    static String NAMESPACE_HINT = "dt-payments";
    private static final int ROUTING_SECONDS = 30;
    static long ROUTING_SETTLE_MILLIS = 2000;

    public record NodeView(String name, String title, String kind, List<String> dependsOn,
                           String failureTarget, String mode, Integer ready, Integer desired,
                           boolean stubbable, String stubProfile, List<String> source, String buildProfile,
                           List<String> stubResponses, List<Map<String, Object>> chaos, Map<String, Object> resources) {
    }

    public record View(List<NodeView> nodes) {
    }

    private final Infrastructure infrastructure;
    private final String startCatalog;
    private final Components components;
    private List<CatalogEntity> entities = List.of();
    private String catalog = "";

    /** With the bundled definition. */
    public Topology(Infrastructure infrastructure) {
        this(infrastructure, defaultCatalog());
    }

    /** @param startCatalog the trusted definition, which decides the workloads the agent may touch */
    public Topology(Infrastructure infrastructure, String startCatalog) {
        this.infrastructure = infrastructure;
        this.startCatalog = startCatalog;
        this.components = Components.from(CatalogParser.parse(startCatalog, null));
        replaceCatalog(startCatalog);
    }

    /** What the agent may act on. */
    Components components() {
        return components;
    }

    /** The catalog entities, for the code tools. */
    public synchronized List<CatalogEntity> entities() {
        return entities;
    }

    public synchronized String catalog() {
        return catalog;
    }

    /** @throws IllegalArgumentException if the definition is not valid */
    public synchronized void replaceCatalog(String yaml) {
        entities = CatalogParser.parse(yaml, components.workloads().keySet());
        catalog = yaml;
    }

    public void resetCatalog() {
        replaceCatalog(startCatalog);
    }

    /**
     * Everything shown comes from the cluster, so this cannot disagree with GKE. Every Chaos Mesh
     * experiment, wherever it was made, is listed on the components it hits.
     */
    public synchronized View view() throws IOException, InterruptedException {
        List<com.fasterxml.jackson.databind.JsonNode> experiments = infrastructure.listChaos();
        Set<String> chaos = new java.util.HashSet<>();
        for (var experiment : experiments) {
            if ("NetworkChaos".equals(ChaosLink.kindName(experiment))) {
                chaos.add(experiment.path("metadata").path("name").asText());
            }
        }
        List<NodeView> nodes = new ArrayList<>();
        for (CatalogEntity entity : entities) {
            Workload workload = workload(entity.failureTarget());
            String app = workload == null ? entity.name() : workload.name();
            List<Map<String, Object>> faults = ChaosLink.faultsFor(experiments, app, entity.failureTarget(), NAMESPACE_HINT)
                    .stream().map(ChaosLink::toMap).toList();
            if (workload == null) {
                nodes.add(new NodeView(entity.name(), entity.title(), entity.kind(), entity.dependsOn(),
                        null, null, null, null, false, null, entity.source(), entity.buildProfile(), List.of(),
                        faults, null));
                continue;
            }
            Infrastructure.Replicas replicas = infrastructure.replicas(workload.kind(), workload.name());
            Stub stub = components.stubs().get(entity.failureTarget());
            String profile = null;
            if (stub != null && stubbed(stub)) {
                String annotated = infrastructure.annotation("deployments", stub.stubName(), PROFILE_ANNOTATION);
                profile = annotated == null ? DEFAULT_STUB_PROFILE : annotated;
            }
            String mode = profile != null ? "stub" : mode(entity.failureTarget(), replicas, chaos);
            List<String> chosen = profile == null ? List.of() : StubResponses.describeChosen(chosenRules(stub));
            Map<String, Object> resources = null;
            if (components.resizable().contains(entity.failureTarget())) {
                resources = Resources.describe(infrastructure.resources(workload.kind(), workload.name()),
                        infrastructure.annotation(workload.kind(), workload.name(), Resources.ORIGINAL_ANNOTATION));
            }
            nodes.add(new NodeView(entity.name(), entity.title(), entity.kind(), entity.dependsOn(),
                    entity.failureTarget(), mode, replicas.ready(), replicas.desired(), stub != null, profile,
                    entity.source(), entity.buildProfile(), chosen, faults, resources));
        }
        return new View(nodes);
    }

    private boolean stubbed(Stub stub) throws IOException, InterruptedException {
        return stub.stubName().equals(infrastructure.serviceTarget(stub.service()));
    }

    private static String mode(String component, Infrastructure.Replicas replicas, Set<String> chaos) {
        if (replicas.desired() == 0) {
            return "error";
        }
        if (chaos.contains(chaosName(component, "timeout"))) {
            return "timeout";
        }
        return chaos.contains(chaosName(component, "slow")) ? "slow" : null;
    }

    /** @param state up, error, timeout, slow or stub */
    public void setState(String component, String state) throws IOException, InterruptedException {
        setState(component, state, null);
    }

    /**
     * @param state up, error, timeout, slow or stub
     * @param stubProfile for stub: fast, realistic or slow; null means realistic
     */
    public synchronized void setState(String component, String state, String stubProfile)
            throws IOException, InterruptedException {
        Workload workload = workload(component);
        if (workload == null) {
            throw new IllegalArgumentException("Unknown component: " + component);
        }
        if (state == null || !Set.of("up", "error", "timeout", "slow", "stub").contains(state)) {
            throw new IllegalArgumentException("Unknown state: " + state);
        }
        Stub stub = components.stubs().get(component);
        String profile = stubProfile == null || stubProfile.isBlank() ? DEFAULT_STUB_PROFILE : stubProfile;
        if (state.equals("stub")) {
            if (stub == null) {
                throw new IllegalArgumentException(component + " cannot be stubbed. These can: " + components.stubs().keySet());
            }
            if (!STUB_PROFILES.containsKey(profile)) {
                throw new IllegalArgumentException("Stub profile must be fast, realistic or slow");
            }
        }
        if ((state.equals("timeout") || state.equals("slow")) && workload.callers().isEmpty()) {
            throw new IllegalArgumentException("Nothing in the definition depends on " + component
                    + ", so there are no callers to delay");
        }
        // Any other state acts on the real pods, so traffic must go back to them first.
        if (stub != null && !state.equals("stub")) {
            unstub(stub);
        }
        // Up puts everything this page changed back: stress and resource limits too.
        if (state.equals("up")) {
            infrastructure.removeChaos("stresschaos", chaosName(component, "stress"));
            if (components.resizable().contains(component)) {
                setResources(component, Resources.NORMAL, Resources.NORMAL);
            }
        }
        infrastructure.removeChaos(chaosName(component, "timeout"));
        infrastructure.removeChaos(chaosName(component, "slow"));
        // A running workload keeps the pods it has; only a stopped one is brought back.
        if (state.equals("error")) {
            infrastructure.scale(workload.kind(), workload.name(), 0);
        } else if (infrastructure.replicas(workload.kind(), workload.name()).desired() == 0) {
            infrastructure.scale(workload.kind(), workload.name(), workload.replicas());
        }
        if (state.equals("timeout") || state.equals("slow")) {
            infrastructure.addDelay(chaosName(component, state), workload.callers(), workload.name(),
                    state.equals("timeout") ? TIMEOUT_LATENCY : SLOW_LATENCY);
        }
        if (state.equals("stub")) {
            startStub(stub, profile);
        }
    }

    /** Points traffic back at the real pods and stops the stub. Leaves any other state alone. */
    public synchronized void unstub(String component) throws IOException, InterruptedException {
        Stub stub = components.stubs().get(component);
        if (stub == null) {
            throw new IllegalArgumentException(component + " has no stub");
        }
        unstub(stub);
    }

    private void unstub(Stub stub) throws IOException, InterruptedException {
        if (stubbed(stub)) {
            infrastructure.setServiceTarget(stub.service(), stub.realApp());
            // Keep the stub until calls reach the real pods, so none are lost in the switch.
            awaitRouting(stub, false);
        }
        infrastructure.scale("deployments", stub.stubName(), 0);
    }

    /**
     * Waits until calls through the Service reach the stub (or no longer do), seen three times in
     * a row, plus a moment for other nodes, which update at about the same time. Gives up after
     * ROUTING_SECONDS without failing: the switch is made, it is only slow to arrive.
     */
    private void awaitRouting(Stub stub, boolean toStub) throws InterruptedException {
        int inARow = 0;
        for (int attempt = 0; attempt < ROUTING_SECONDS * 2 && inARow < 3; attempt++) {
            inARow = infrastructure.serviceReachesStub(stub.service()) == toStub ? inARow + 1 : 0;
            if (inARow < 3) {
                Thread.sleep(500);
            }
        }
        Thread.sleep(ROUTING_SETTLE_MILLIS);
    }

    /** The real pods keep running, so switching back is instant. Traffic moves only once the stub is ready. */
    private void startStub(Stub stub, String profile) throws IOException, InterruptedException {
        infrastructure.scale("deployments", stub.stubName(), 1);
        for (int second = 0; infrastructure.replicas("deployments", stub.stubName()).ready() < 1; second++) {
            if (second >= STUB_READY_SECONDS) {
                infrastructure.scale("deployments", stub.stubName(), 0);
                throw new IOException("The stub did not become ready within " + STUB_READY_SECONDS + " seconds");
            }
            Thread.sleep(1000);
        }
        infrastructure.configureStub(stub.stubName(), STUB_PROFILES.get(profile));
        infrastructure.annotate("deployments", stub.stubName(), PROFILE_ANNOTATION, profile);
        infrastructure.setServiceTarget(stub.service(), stub.stubName());
        awaitRouting(stub, true);
    }

    /**
     * Sets a workload's CPU and memory limits, or puts the deployed ones back with "normal". Its
     * pods restart with the new limits. A low CPU limit slows it; a low memory limit can get it
     * killed and restarted when it runs out.
     */
    public synchronized void setResources(String component, String cpu, String memory)
            throws IOException, InterruptedException {
        if (!components.resizable().contains(component)) {
            throw new IllegalArgumentException("CPU and memory can only change for " + components.resizable());
        }
        Resources.validate(cpu, memory);
        Workload workload = workload(component);
        String saved = infrastructure.annotation(workload.kind(), workload.name(), Resources.ORIGINAL_ANNOTATION);
        var current = infrastructure.resources(workload.kind(), workload.name());
        boolean normal = Resources.NORMAL.equals(cpu) && Resources.NORMAL.equals(memory);
        if (saved == null && normal) {
            return;
        }
        String original = saved != null ? saved : current.toString();
        var base = StubResponses.JSON.readTree(original);
        var wanted = normal ? base : Resources.apply(base, cpu, memory);
        if (wanted.equals(current) && (normal ? saved == null : saved != null)) {
            return;
        }
        infrastructure.setResources(workload.kind(), workload.name(), wanted, normal ? null : original);
    }

    /** Kinds this page can remove, whoever made them; others are removed in the Chaos dashboard. */
    static final Set<String> REMOVABLE = Set.of("networkchaos", "stresschaos");

    /** Removes one chaos experiment, from this page or the dashboard, of a kind this agent may delete. */
    public synchronized void removeExperiment(String kind, String name) throws IOException, InterruptedException {
        String lower = kind == null ? "" : kind.toLowerCase(java.util.Locale.ROOT);
        if (!REMOVABLE.contains(lower)) {
            throw new IllegalArgumentException("Remove " + kind + " experiments in the Chaos dashboard");
        }
        if (name == null || !name.matches("[a-z0-9]([-a-z0-9.]*[a-z0-9])?")) {
            throw new IllegalArgumentException("Not a valid experiment name");
        }
        infrastructure.removeChaos(lower, name);
    }

    /**
     * Burns CPU and fills memory inside a component's pods with a Chaos Mesh StressChaos, for a set
     * time. 0 for both removes it.
     */
    public synchronized void setStress(String component, int cpuLoad, int memoryMb, int minutes)
            throws IOException, InterruptedException {
        Workload workload = workload(component);
        if (workload == null) {
            throw new IllegalArgumentException("Unknown component: " + component);
        }
        if (cpuLoad < 0 || cpuLoad > 100) {
            throw new IllegalArgumentException("CPU load must be 0 to 100%");
        }
        if (memoryMb < 0 || memoryMb > 1024) {
            throw new IllegalArgumentException("Memory fill must be 0 to 1024 MB");
        }
        if (minutes < 1 || minutes > 60) {
            throw new IllegalArgumentException("Stress lasts 1 to 60 minutes");
        }
        String name = chaosName(component, "stress");
        infrastructure.removeChaos("stresschaos", name);
        if (cpuLoad == 0 && memoryMb == 0) {
            return;
        }
        Map<String, Object> stressors = new java.util.LinkedHashMap<>();
        if (cpuLoad > 0) {
            stressors.put("cpu", Map.of("workers", 1, "load", cpuLoad));
        }
        if (memoryMb > 0) {
            stressors.put("memory", Map.of("workers", 1, "size", memoryMb + "MB"));
        }
        infrastructure.createChaos("stresschaos", Map.of(
                "apiVersion", "chaos-mesh.org/v1alpha1",
                "kind", "StressChaos",
                "metadata", Map.of("name", name),
                "spec", Map.of(
                        "mode", "all",
                        "selector", Map.of("labelSelectors", Map.of(APP_LABEL, workload.name())),
                        "stressors", stressors,
                        "duration", minutes + "m")));
    }

    /**
     * The responses a stub can give, endpoint by endpoint, from its rules: the running stub's, or
     * the saved rules when it is not running. Each rule is one response, with the one chosen now.
     */
    public synchronized com.fasterxml.jackson.databind.node.ObjectNode responses(String component)
            throws IOException, InterruptedException {
        Stub stub = stub(component);
        boolean running = stubbed(stub) && infrastructure.replicas("deployments", stub.stubName()).ready() > 0;
        com.fasterxml.jackson.databind.JsonNode rules;
        if (running) {
            rules = StubResponses.JSON.readTree(infrastructure.stubAdmin(stub.stubName(), "GET", "/__admin/mappings", null));
        } else {
            rules = StubResponses.fromConfigMap(infrastructure.configMapData(stub.rulesConfigMap()));
        }
        var result = StubResponses.options(rules);
        result.put("component", component);
        result.put("running", running);
        return result;
    }

    /**
     * The exact rules a stub serves now, read from WireMock itself, chosen responses included, or
     * null when the component is not stubbed. Kept with each test run as evidence.
     */
    public synchronized com.fasterxml.jackson.databind.node.ObjectNode liveMappings(String component)
            throws IOException, InterruptedException {
        Stub stub = stub(component);
        var result = StubResponses.JSON.createObjectNode();
        result.put("component", component);
        boolean running = stubbed(stub) && infrastructure.replicas("deployments", stub.stubName()).ready() > 0;
        result.put("running", running);
        if (running) {
            result.put("profile", infrastructure.annotation("deployments", stub.stubName(), PROFILE_ANNOTATION));
            result.set("mappings", StubResponses.JSON.readTree(infrastructure.stubAdmin(stub.stubName(), "GET", "/__admin/mappings", null)));
            result.set("chosen", StubResponses.JSON.valueToTree(StubResponses.describeChosen(chosenRules(stub))));
        }
        return result;
    }

    /**
     * Makes a running stub give the chosen responses. Each choice names an endpoint and either one
     * of its rules, a custom status and body, or nothing to go back to the rules.
     */
    public synchronized void setResponses(String component, List<StubResponses.Choice> choices)
            throws IOException, InterruptedException {
        Stub stub = stub(component);
        if (!stubbed(stub) || infrastructure.replicas("deployments", stub.stubName()).ready() < 1) {
            throw new IllegalArgumentException(component + " is not stubbed. Stub it first, then choose its responses.");
        }
        var rules = StubResponses.JSON.readTree(infrastructure.stubAdmin(stub.stubName(), "GET", "/__admin/mappings", null));
        for (StubResponses.Choice choice : choices) {
            String id = StubResponses.chosenId(component, choice.endpoint());
            infrastructure.stubAdmin(stub.stubName(), "DELETE", "/__admin/mappings/" + id, null);
            var mapping = StubResponses.chosenMapping(component, choice, rules);
            if (mapping != null) {
                infrastructure.stubAdmin(stub.stubName(), "POST", "/__admin/mappings", mapping.toString());
            }
        }
    }

    private com.fasterxml.jackson.databind.JsonNode chosenRules(Stub stub) {
        try {
            String body = infrastructure.stubAdmin(stub.stubName(), "GET", "/__admin/mappings", null);
            return body == null ? null : StubResponses.JSON.readTree(body);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    private Stub stub(String component) {
        Stub stub = component == null ? null : components.stubs().get(component);
        if (stub == null) {
            throw new IllegalArgumentException(component + " has no stub. These do: " + components.stubs().keySet());
        }
        return stub;
    }

    /** Map.of rejects a null key, and nodes without a failure target have one. */
    private Workload workload(String component) {
        return component == null ? null : components.workloads().get(component);
    }

    private static String chaosName(String component, String state) {
        return "topology-" + component + "-" + state;
    }

    private static String defaultCatalog() {
        try (InputStream file = Topology.class.getClassLoader().getResourceAsStream(DEFAULT_CATALOG)) {
            return new String(file.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
