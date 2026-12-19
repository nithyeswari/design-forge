package com.example.nftagent.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class PlanTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode json(String text) throws Exception {
        return JSON.readTree(text);
    }

    @Test
    void acceptsAPlanAndScalesTheMixTo100() throws Exception {
        JsonNode plan = Plan.validate(json("""
                {"name": "Spike", "type": "spike", "thinkSeconds": 0.5, "merchants": 40,
                 "stages": [{"durationSeconds": 120, "target": 20}, {"durationSeconds": 60, "target": 150}, {"durationSeconds": 120, "target": 20}],
                 "mix": {"approve": 18, "declined": 2}, "amount": {"min": 5, "max": 900}}"""));
        assertEquals(90.0, plan.path("mix").path("approve").asDouble());
        assertEquals(10.0, plan.path("mix").path("declined").asDouble());
        assertEquals(150, Plan.peakVus(plan));
        assertEquals(5, Plan.minutes(plan));
    }

    @Test
    void reportsEveryProblem() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Plan.validate(json("""
                {"type": "chaos", "stages": [{"durationSeconds": 5, "target": 500}], "mix": {"refund": 10},
                 "thinkSeconds": 0, "amount": {"min": 10, "max": 1}, "merchants": 0}""")));
        String message = error.getMessage();
        for (String expected : new String[] {"type must be", "durationSeconds", "target must be", "mix outcomes", "thinkSeconds", "amount", "merchants"}) {
            assertTrue(message.contains(expected), "missing: " + expected + " in " + message);
        }
    }

    @Test
    void onlyTheBankCanBeStubbedWithAKnownProfile() throws Exception {
        String base = "{\"type\": \"load\", \"stages\": [{\"durationSeconds\": 60, \"target\": 5}], %s}";
        JsonNode plan = Plan.validate(json(base.formatted("\"stubs\": [\"bank\", \"bank\"], \"stubProfile\": \"fast\"")));
        assertEquals("[\"bank\"]", plan.path("stubs").toString());
        assertEquals("fast", plan.path("stubProfile").asText());
        assertEquals("[]", Plan.validate(json(base.formatted("\"merchants\": 5"))).path("stubs").toString());
        assertThrows(IllegalArgumentException.class, () -> Plan.validate(json(base.formatted("\"stubs\": [\"database\"]"))));
        assertThrows(IllegalArgumentException.class, () -> Plan.validate(json(base.formatted("\"stubProfile\": \"instant\""))));
    }

    @Test
    void onlySoakMayRunLongerThanAnHour() throws Exception {
        String twoHours = "{\"type\": \"%s\", \"stages\": [{\"durationSeconds\": 7200, \"target\": 50}]}";
        assertThrows(IllegalArgumentException.class, () -> Plan.validate(json(twoHours.formatted("load"))));
        assertEquals(120, Plan.minutes(Plan.validate(json(twoHours.formatted("soak")))));
    }

    @Test
    void buildsAStandaloneScriptFromTheRealTemplate() throws Exception {
        Path file = Path.of("../nft-runner/k6/payments.js");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(file), "k6 script not in the build context");
        String template = Files.readString(file);
        JsonNode plan = Plan.validate(json("{\"name\": \"Load\", \"type\": \"load\", \"stages\": [{\"durationSeconds\": 60, \"target\": 5}]}"));
        String script = Plan.script(template, plan, "http://payment-service:8080");
        assertTrue(script.startsWith("// Load"));
        assertTrue(script.contains("JSON.parse(__ENV.PLAN) : {"));
        assertTrue(script.contains("\"durationSeconds\" : 60"));
    }
}
