package com.example.nftagent.stubs;

import com.example.nftagent.platform.Endpoints;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StubRulesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Endpoints.Endpoint> SERVED = List.of(
            new Endpoints.Endpoint("POST", "/gateway/authorize", "BankGatewayController.java", 24, "authorize", true));
    private static final Set<String> LABELS = Set.of("tok_declined", "tok_insufficient_funds", "tok_fraud");

    private static JsonNode rules(String json) throws Exception {
        return JSON.readTree(json);
    }

    @Test
    void theRepoRulesMatchTheBanksCode() throws Exception {
        // Repo files are not in the Docker build, so these checks run only in a full checkout.
        Path file = Path.of("../stubs/bank-gateway/mappings/authorize.json");
        assumeTrue(Files.exists(file));
        JsonNode repo = JSON.readTree(Files.readString(file));
        var check = StubRules.check(repo, SERVED, LABELS);
        assertTrue(check.path("ok").asBoolean(), check.toString());
        assertEquals(0, check.path("warnings").size(), check.toString());
        assertEquals(4, StubRules.rows(repo).size());
    }

    @Test
    void eachLayersRepoRulesMatchItsCode() throws Exception {
        String java = "payment-service/src/main/java/com/example/payments/";
        Map<String, String[]> layers = Map.of(
                "stubs/process-api/mappings/process.json", new String[] {java + "ProcessController.java"},
                "stubs/system-api/mappings/system.json", new String[] {java + "SystemController.java"},
                "stubs/bank-gateway/mappings/authorize.json", new String[] {java + "BankGatewayController.java"});
        for (var layer : layers.entrySet()) {
            Path rulesFile = Path.of("..", layer.getKey());
            assumeTrue(Files.exists(rulesFile));
            List<Endpoints.Endpoint> served = new java.util.ArrayList<>();
            for (String file : layer.getValue()) {
                served.addAll(Endpoints.extract(file, Files.readString(Path.of("..", file))).stream()
                        .filter(Endpoints.Endpoint::serves).toList());
            }
            var check = StubRules.check(JSON.readTree(Files.readString(rulesFile)), served, Set.of());
            assertTrue(check.path("ok").asBoolean(), layer.getKey() + ": " + check);
            assertEquals(0, check.path("warnings").size(), layer.getKey() + ": " + check);
        }
    }

    @Test
    void priorityOneIsKeptForChosenResponses() throws Exception {
        var check = StubRules.check(rules("""
                {"mappings": [{"name": "A", "priority": 1, "request": {"method": "POST", "urlPath": "/gateway/authorize"},
                  "response": {"status": 200}}]}"""), SERVED, Set.of());
        assertTrue(check.path("problems").toString().contains("priority 1"), check.toString());
    }

    @Test
    void rejectsUnsafeAndUnknownRules() throws Exception {
        var check = StubRules.check(rules("""
                {"mappings": [
                  {"name": "Forward", "request": {"method": "POST", "urlPath": "/gateway/authorize"},
                   "response": {"proxyBaseUrl": "http://evil.example"}},
                  {"name": "Other", "request": {"method": "GET", "urlPath": "/admin"}, "response": {"status": 200}}
                ]}"""), SERVED, LABELS);
        assertFalse(check.path("ok").asBoolean());
        String problems = check.path("problems").toString();
        assertTrue(problems.contains("proxyBaseUrl"), problems);
        assertTrue(problems.contains("not an endpoint"), problems);
        assertTrue(problems.contains("status"), problems);
    }

    @Test
    void flagsMissingEndpointsDefaultsAndValues() throws Exception {
        var none = StubRules.check(rules("""
                {"mappings": [{"name": "Health", "request": {"method": "GET", "url": "/x"}, "response": {"status": 200}}]}"""),
                SERVED, LABELS);
        assertTrue(none.path("problems").toString().contains("No rule for POST /gateway/authorize"));

        var partial = StubRules.check(rules("""
                {"mappings": [{"name": "Declined", "request": {"method": "POST", "urlPath": "/gateway/authorize",
                  "bodyPatterns": [{"matchesJsonPath": "$[?(@.paymentToken == 'tok_declined')]"}]},
                  "response": {"status": 402, "body": "CARD_DECLINED"}}]}"""), SERVED, LABELS);
        assertTrue(partial.path("ok").asBoolean());
        String warnings = partial.path("warnings").toString();
        assertTrue(warnings.contains("No default rule"), warnings);
        assertTrue(warnings.contains("tok_fraud"), warnings);
        assertFalse(warnings.contains("tok_declined"), warnings);
    }

    @Test
    void diffsByRuleName() throws Exception {
        var diff = StubRules.diff(
                rules("{\"mappings\": [{\"name\": \"A\", \"x\": 1}, {\"name\": \"B\"}]}"),
                rules("{\"mappings\": [{\"name\": \"A\", \"x\": 2}, {\"name\": \"C\"}]}"));
        assertEquals("[\"C\"]", diff.path("added").toString());
        assertEquals("[\"B\"]", diff.path("removed").toString());
        assertEquals("[\"A\"]", diff.path("changed").toString());
    }

    @Test
    void readsTheRealBankControllerEndpoint() throws Exception {
        String path = "payment-service/src/main/java/com/example/payments/BankGatewayController.java";
        assumeTrue(Files.exists(Path.of("..", path)));
        List<Endpoints.Endpoint> endpoints = Endpoints.extract(path, Files.readString(Path.of("..", path)));
        assertEquals(1, endpoints.size());
        assertEquals("/gateway/authorize", endpoints.get(0).path());
        assertTrue(endpoints.get(0).serves());
    }
}
