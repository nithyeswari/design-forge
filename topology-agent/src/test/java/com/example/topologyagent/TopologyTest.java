package com.example.topologyagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TopologyTest {
    private static final class FakeInfrastructure implements Infrastructure {
        final Map<String, Integer> replicas = new HashMap<>();
        final Set<String> chaos = new HashSet<>();
        final List<String> delays = new ArrayList<>();

        @Override
        public Replicas replicas(String kind, String name) {
            int count = replicas.getOrDefault(name, 1);
            return new Replicas(count, count);
        }

        @Override
        public void scale(String kind, String name, int count) {
            replicas.put(name, count);
        }

        @Override
        public void addDelay(String chaosName, List<String> callers, String target, String latency) {
            chaos.add(chaosName);
            delays.add(callers + "->" + target + ":" + latency);
        }

        @Override
        public void removeChaos(String chaosName) {
            chaos.remove(chaosName);
        }

        @Override
        public Set<String> activeChaos() {
            return chaos;
        }

        final Map<String, String> serviceTargets = new HashMap<>();
        final Map<String, String> annotations = new HashMap<>();
        final List<String> stubSettings = new ArrayList<>();

        @Override
        public String serviceTarget(String service) {
            return serviceTargets.getOrDefault(service, service);
        }

        @Override
        public void setServiceTarget(String service, String app) {
            serviceTargets.put(service, app);
        }

        @Override
        public String annotation(String kind, String name, String key) {
            return annotations.get(name + "/" + key);
        }

        @Override
        public void annotate(String kind, String name, String key, String value) {
            annotations.put(name + "/" + key, value);
        }

        @Override
        public void configureStub(String stubService, String settingsJson) {
            stubSettings.add(stubService + " " + settingsJson);
        }

        /** A running stub's rules, as WireMock's admin API would hold them. */
        final List<com.fasterxml.jackson.databind.JsonNode> stubRules = new ArrayList<>();
        final Map<String, String> configMaps = new HashMap<>();

        @Override
        public String stubAdmin(String stubService, String method, String path, String body) throws java.io.IOException {
            var json = StubResponses.JSON;
            if (method.equals("GET")) {
                var result = json.createObjectNode();
                stubRules.forEach(result.putArray("mappings")::add);
                return result.toString();
            }
            if (method.equals("POST")) {
                stubRules.add(json.readTree(body));
                return "{}";
            }
            String id = path.substring(path.lastIndexOf('/') + 1);
            boolean removed = stubRules.removeIf(rule -> rule.path("id").asText().equals(id));
            return removed ? "{}" : null;
        }

        final List<com.fasterxml.jackson.databind.JsonNode> experiments = new ArrayList<>();
        final Map<String, com.fasterxml.jackson.databind.JsonNode> workloadResources = new HashMap<>();

        @Override
        public List<com.fasterxml.jackson.databind.JsonNode> listChaos() {
            var all = new ArrayList<>(experiments);
            for (String name : chaos) {
                all.add(StubResponses.JSON.createObjectNode().put("kind", "NetworkChaos")
                        .set("metadata", StubResponses.JSON.createObjectNode().put("name", name)));
            }
            return all;
        }

        @Override
        public void createChaos(String kind, Map<String, Object> experiment) {
            experiments.add(StubResponses.JSON.valueToTree(experiment));
        }

        @Override
        public void removeChaos(String kind, String name) {
            experiments.removeIf(e -> e.path("metadata").path("name").asText().equals(name));
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode resources(String kind, String name) {
            return workloadResources.computeIfAbsent(name, n -> StubResponses.JSON.createObjectNode()
                    .set("limits", StubResponses.JSON.createObjectNode().put("memory", "512Mi")))
                    .deepCopy();
        }

        @Override
        public void setResources(String kind, String name, com.fasterxml.jackson.databind.JsonNode resources, String original) {
            workloadResources.put(name, resources);
            if (original == null) {
                annotations.remove(name + "/" + Resources.ORIGINAL_ANNOTATION);
            } else {
                annotations.put(name + "/" + Resources.ORIGINAL_ANNOTATION, original);
            }
        }

        @Override
        public boolean serviceReachesStub(String service) {
            return serviceTargets.getOrDefault(service, service).endsWith("-stub");
        }

        @Override
        public Map<String, String> configMapData(String name) {
            return configMaps.containsKey(name) ? Map.of("rules.json", configMaps.get(name)) : Map.of();
        }
    }

    private static final String SYSTEM_RULES = """
            {"mappings": [
              {"name": "Fraud suspected", "priority": 2,
               "request": {"method": "POST", "urlPath": "/system/authorize",
                           "bodyPatterns": [{"matchesJsonPath": "$[?(@.paymentToken == 'tok_fraud')]"}]},
               "response": {"status": 402, "jsonBody": {"approved": false, "failureReason": "FRAUD_SUSPECTED", "failedLayer": "bank"}}},
              {"name": "Approved", "priority": 10, "request": {"method": "POST", "urlPath": "/system/authorize"},
               "response": {"status": 200, "jsonBody": {"approved": true}}},
              {"name": "Saved", "priority": 10, "request": {"method": "POST", "urlPath": "/system/payments"},
               "response": {"status": 200, "jsonBody": {"approved": true}}}
            ]}""";

    @Test
    void listsEachEndpointsResponsesFromTheSavedRules() throws Exception {
        infrastructure.configMaps.put("system-api-stub-mappings", SYSTEM_RULES);
        var options = topology.responses("system");
        assertFalse(options.path("running").asBoolean());
        assertEquals(2, options.path("endpoints").size());
        var authorize = options.path("endpoints").path(0);
        assertEquals("POST /system/authorize", authorize.path("endpoint").asText());
        assertEquals("Fraud suspected", authorize.path("responses").path(0).path("rule").asText());
        assertEquals(402, authorize.path("responses").path(0).path("status").asInt());
        assertEquals("any other request", authorize.path("responses").path(1).path("when").asText());
    }

    @Test
    void aChosenResponseWinsForItsEndpointUntilCleared() throws Exception {
        topology.setState("system", "stub");
        for (var rule : StubResponses.JSON.readTree(SYSTEM_RULES).path("mappings")) {
            infrastructure.stubRules.add(rule);
        }
        topology.setResponses("system", List.of(new StubResponses.Choice("POST /system/authorize", "Fraud suspected", null, null)));
        var chosen = infrastructure.stubRules.get(infrastructure.stubRules.size() - 1);
        assertEquals(1, chosen.path("priority").asInt());
        assertEquals("/system/authorize", chosen.path("request").path("urlPath").asText());
        assertFalse(chosen.path("request").has("bodyPatterns"));
        assertEquals(402, chosen.path("response").path("status").asInt());
        assertEquals(List.of("POST /system/authorize: Fraud suspected (402)"), node("system-api").stubResponses());

        topology.setResponses("system", List.of(new StubResponses.Choice("POST /system/authorize", null, 500, "{\"oops\": true}")));
        assertEquals(4, infrastructure.stubRules.size());
        assertEquals("application/json", infrastructure.stubRules.get(3).path("response").path("headers").path("Content-Type").asText());

        topology.setResponses("system", List.of(new StubResponses.Choice("POST /system/authorize", null, null, null)));
        assertEquals(3, infrastructure.stubRules.size());
        assertEquals(List.of(), node("system-api").stubResponses());

        assertThrows(IllegalArgumentException.class, () -> topology.setResponses("system",
                List.of(new StubResponses.Choice("GET /nowhere", "Approved", null, null))));
    }

    @Test
    void resourceLimitsChangeAndUpPutsThemBack() throws Exception {
        infrastructure.workloadResources.put("system-api", StubResponses.JSON.readTree(
                "{\"limits\": {\"memory\": \"512Mi\"}, \"requests\": {\"cpu\": \"100m\", \"memory\": \"256Mi\"}}"));
        topology.setResources("system", "50m", "192Mi");
        var changed = infrastructure.workloadResources.get("system-api");
        assertEquals("50m", changed.path("limits").path("cpu").asText());
        assertEquals("50m", changed.path("requests").path("cpu").asText());
        assertEquals("192Mi", changed.path("requests").path("memory").asText());
        assertEquals(true, node("system-api").resources().get("changed"));
        topology.setResources("system", "normal", "1Gi");
        assertEquals("1Gi", infrastructure.workloadResources.get("system-api").path("limits").path("memory").asText());
        assertFalse(infrastructure.workloadResources.get("system-api").path("limits").has("cpu"));

        topology.setState("system", "up");
        assertEquals("{\"limits\":{\"memory\":\"512Mi\"},\"requests\":{\"cpu\":\"100m\",\"memory\":\"256Mi\"}}",
                infrastructure.workloadResources.get("system-api").toString());
        assertEquals(false, node("system-api").resources().get("changed"));
        assertThrows(IllegalArgumentException.class, () -> topology.setResources("database", "100m", "normal"));
        assertThrows(IllegalArgumentException.class, () -> topology.setResources("bank", "3m", "normal"));
    }

    @Test
    void stressIsAStressChaosOnTheComponentAndShowsOnIt() throws Exception {
        topology.setStress("bank", 80, 256, 10);
        assertEquals(1, infrastructure.experiments.size());
        var stress = infrastructure.experiments.get(0);
        assertEquals("bank-gateway", stress.path("spec").path("selector").path("labelSelectors").path("app").asText());
        assertEquals("256MB", stress.path("spec").path("stressors").path("memory").path("size").asText());
        var faults = node("bank-gateway").chaos();
        assertEquals(1, faults.size());
        assertEquals("Topology page", faults.get(0).get("source"));
        assertEquals("CPU load 80% x1, memory fill 256MB for 10m", faults.get(0).get("summary"));
        topology.setStress("bank", 0, 0, 10);
        assertTrue(infrastructure.experiments.isEmpty());
        topology.setStress("bank", 50, 0, 5);
        topology.removeExperiment("StressChaos", "topology-bank-stress");
        assertTrue(infrastructure.experiments.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> topology.removeExperiment("PodChaos", "kill-system"));
    }

    @Test
    void dashboardExperimentsShowOnTheComponentsTheySelect() throws Exception {
        infrastructure.experiments.add(StubResponses.JSON.readTree("""
                {"kind": "PodChaos", "metadata": {"name": "kill-system", "annotations": {"experiment.chaos-mesh.org/pause": "true"}},
                 "spec": {"action": "pod-kill", "selector": {"namespaces": ["dt-payments"], "labelSelectors": {"app": "system-api"}}}}"""));
        infrastructure.experiments.add(StubResponses.JSON.readTree("""
                {"kind": "HTTPChaos", "metadata": {"name": "slow-many"},
                 "spec": {"delay": "2s", "selector": {"expressionSelectors": [{"key": "app", "operator": "In", "values": ["process-api", "bank-gateway"]}]}}}"""));
        infrastructure.experiments.add(StubResponses.JSON.readTree("""
                {"kind": "StressChaos", "metadata": {"name": "other-ns"},
                 "spec": {"selector": {"namespaces": ["elsewhere"], "labelSelectors": {"app": "system-api"}}}}"""));
        var system = node("system-api").chaos();
        assertEquals(1, system.size());
        assertEquals("Chaos dashboard", system.get(0).get("source"));
        assertEquals("paused", system.get(0).get("state"));
        assertEquals("pod kill", system.get(0).get("summary"));
        assertEquals(1, node("process-api").chaos().size());
        assertEquals("HTTP delay 2s", node("process-api").chaos().get(0).get("summary"));
        assertEquals(1, node("bank-gateway").chaos().size());
        assertEquals(0, node("payment-service").chaos().size());
    }

    @Test
    void responsesNeedTheStubRunning() {
        assertThrows(IllegalArgumentException.class, () -> topology.setResponses("process",
                List.of(new StubResponses.Choice("POST /process/payments", "Approved", null, null))));
    }

    @Test
    void stubMovesTrafficToTheStubAndKeepsTheRealBankRunning() throws Exception {
        topology.setState("bank", "slow");
        topology.setState("bank", "stub", "slow");

        assertEquals("bank-gateway-stub", infrastructure.serviceTargets.get("bank-gateway"));
        assertEquals(1, infrastructure.replicas("deployments", "bank-gateway").desired());
        assertEquals(1, infrastructure.replicas.get("bank-gateway-stub"));
        assertTrue(infrastructure.chaos.isEmpty(), "the old fault is removed");
        assertEquals(List.of("bank-gateway-stub {\"fixedDelay\": 2000}"), infrastructure.stubSettings);
        assertEquals("stub", node("bank-gateway").mode());
        assertEquals("slow", node("bank-gateway").stubProfile());
        assertTrue(node("bank-gateway").stubbable());
        assertTrue(node("system-api").stubbable());
        assertFalse(node("payments-db").stubbable());
    }

    @Test
    void anyOtherStateSendsTrafficBackToTheRealBankFirst() throws Exception {
        topology.setState("bank", "stub");
        topology.setState("bank", "error");

        assertEquals("bank-gateway", infrastructure.serviceTargets.get("bank-gateway"));
        assertEquals(0, infrastructure.replicas.get("bank-gateway-stub"));
        assertEquals(0, infrastructure.replicas.get("bank-gateway"));
        assertEquals("error", node("bank-gateway").mode());
    }

    @Test
    void unstubLeavesOtherFaultsAlone() throws Exception {
        topology.setState("process", "slow");
        topology.setState("bank", "stub");
        topology.unstub("bank");

        assertEquals("bank-gateway", infrastructure.serviceTargets.get("bank-gateway"));
        assertEquals(Set.of("topology-process-slow"), infrastructure.chaos);
        assertNull(node("bank-gateway").mode());
    }

    @Test
    void onlyHttpLayersCanBeStubbedWithAKnownProfile() {
        assertThrows(IllegalArgumentException.class, () -> topology.setState("database", "stub"));
        assertThrows(IllegalArgumentException.class, () -> topology.setState("bank", "stub", "instant"));
        assertTrue(infrastructure.serviceTargets.isEmpty());
    }

    private final FakeInfrastructure infrastructure = new FakeInfrastructure();
    static {
        Topology.ROUTING_SETTLE_MILLIS = 0;
    }

    private final Topology topology = new Topology(infrastructure);

    private Topology.NodeView node(String name) throws Exception {
        return topology.view().nodes().stream().filter(n -> n.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void downScalesTheRealWorkloadToZero() throws Exception {
        topology.setState("system", "error");

        assertEquals(0, infrastructure.replicas.get("system-api"));
        assertEquals("error", node("system-api").mode());
        assertEquals(0, node("system-api").ready());
    }

    @Test
    void upRestoresPodsAndRemovesFaults() throws Exception {
        topology.setState("bank", "slow");
        topology.setState("bank", "up");

        assertEquals(1, infrastructure.replicas("deployments", "bank-gateway").desired());
        assertTrue(infrastructure.chaos.isEmpty());
        assertNull(node("bank-gateway").mode());
    }

    @Test
    void slowAndTimeoutDelayOnlyTheCallers() throws Exception {
        topology.setState("database", "timeout");

        assertEquals(List.of("[system-api]->postgres:30s"), infrastructure.delays);
        assertEquals("timeout", node("payments-db").mode());
    }

    @Test
    void changingModeReplacesTheOldFault() throws Exception {
        topology.setState("process", "timeout");
        topology.setState("process", "slow");

        assertEquals(Set.of("topology-process-slow"), infrastructure.chaos);
    }

    @Test
    void refusesAnythingOutsideTheAllowList() {
        for (String bad : List.of("caddy", "topology-agent", "trace-agent", "../secrets", "")) {
            assertThrows(IllegalArgumentException.class, () -> topology.setState(bad, "error"), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> topology.setState("bank", "delete"));
        assertTrue(infrastructure.replicas.isEmpty());
    }

    @Test
    void uploadedDefinitionCannotAddATarget() {
        String yaml = """
                kind: Component
                metadata:
                  name: caddy
                  annotations:
                    dt-payments/failure-target: caddy
                """;
        assertThrows(IllegalArgumentException.class, () -> topology.replaceCatalog(yaml));
    }

    @Test
    void nodesWithoutATargetShowNoControls() throws Exception {
        Topology.NodeView node = node("payment-service");

        assertNull(node.failureTarget());
        assertNull(node.ready());
        assertFalse(infrastructure.replicas.containsKey("payment-service"));
    }

    private static final String SHOP = """
            kind: Component
            metadata:
              name: web
            ---
            kind: Component
            metadata:
              name: orders
              annotations:
                dt-payments/failure-target: orders
                dt-payments/replicas: "3"
            spec:
              dependsOn: [component:default/stock]
            ---
            kind: Component
            metadata:
              name: stock
              annotations:
                dt-payments/failure-target: stock
                dt-payments/workload: statefulset/stock-v2
            """;

    @Test
    void worksFromAnotherSystemsDefinition() throws Exception {
        Topology shop = new Topology(infrastructure, SHOP);

        shop.setState("stock", "slow");
        assertEquals(List.of("[orders]->stock-v2:1500ms"), infrastructure.delays);

        shop.setState("orders", "error");
        assertEquals(0, infrastructure.replicas.get("orders"));
        shop.setState("orders", "up");
        assertEquals(3, infrastructure.replicas.get("orders"));

        assertEquals(Set.of("orders"), shop.components().resizable());
        assertThrows(IllegalArgumentException.class, () -> shop.setState("bank", "error"));
        assertThrows(IllegalArgumentException.class, () -> shop.setState("orders", "stub"));
        // Nothing depends on orders, so there is no caller to delay.
        assertThrows(IllegalArgumentException.class, () -> shop.setState("orders", "timeout"));
        String prompt = TopologyAgent.instruction(shop.components(), "A shop");
        assertTrue(prompt.contains("The system: A shop") && prompt.contains("- stock (stock-v2)"), prompt);
        assertFalse(prompt.contains("bank") || prompt.contains("%s"), prompt);
    }

    @Test
    void restoringAScaledUpWorkloadKeepsItsPods() throws Exception {
        infrastructure.replicas.put("bank-gateway", 5);
        topology.setState("bank", "slow");
        topology.setState("bank", "up");

        assertEquals(5, infrastructure.replicas.get("bank-gateway"));
    }

    @Test
    void refusesBadWorkloadSettings() {
        for (String[] bad : new String[][] {{"statefulset/stock-v2", "daemonset/stock"}, {"statefulset/stock-v2", "deployment/../x"},
                {"failure-target: stock", "failure-target: catalog"}, {"replicas: \"3\"", "replicas: \"0\""}}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Topology(infrastructure, SHOP.replace(bad[0], bad[1])), bad[1]);
        }
    }
}
