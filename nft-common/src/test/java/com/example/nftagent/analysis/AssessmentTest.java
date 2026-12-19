package com.example.nftagent.analysis;

import com.example.nftagent.runs.RunStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AssessmentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Assessment.Targets TARGETS = new Assessment.Targets(800, 0.01);

    private static RunStore.Run run(String status, String summary, String warnings) throws Exception {
        return new RunStore.Run(UUID.randomUUID(), "load", 20, 5, status, "", JSON.readTree(warnings),
                JSON.readTree(summary), Instant.now(), Instant.now(), Instant.now(), null, null, null, null, JSON.createArrayNode());
    }

    /** 20 users with a 1 s pause and 100 ms median should sustain about 18 req/s. */
    private static final String HEALTHY = """
            {"p95": 300, "p50": 100, "errorRate": 0.001, "failed": 1, "requests": 1000, "peakVus": 20, "peakRps": 18, "rps": 15}""";

    @Test
    void healthyRunIsGo() throws Exception {
        JsonNode result = Assessment.assess(run("COMPLETED", HEALTHY, "[]"), List.of(), null, TARGETS);
        assertEquals("GO", result.path("verdict").asText());
        assertEquals(0, result.path("riskScore").asInt());
    }

    @Test
    void slowResponsesAreNoGo() throws Exception {
        String slow = HEALTHY.replace("\"p95\": 300", "\"p95\": 1500");
        JsonNode result = Assessment.assess(run("COMPLETED", slow, "[]"), List.of(), null, TARGETS);
        assertEquals("NO_GO", result.path("verdict").asText());
        assertEquals("fail", check(result, "p95 response time"));
    }

    @Test
    void faultsAndEarlyStopAreConditional() throws Exception {
        JsonNode result = Assessment.assess(run("STOPPED", HEALTHY, "[\"Chaos experiment active: NetworkChaos x\"]"),
                List.of(), null, TARGETS);
        assertEquals("CONDITIONAL_GO", result.path("verdict").asText());
        assertEquals(24, result.path("riskScore").asInt());
    }

    @Test
    void lowThroughputFails() throws Exception {
        String starved = HEALTHY.replace("\"peakRps\": 18", "\"peakRps\": 9");
        JsonNode result = Assessment.assess(run("COMPLETED", starved, "[]"), List.of(), null, TARGETS);
        assertEquals("fail", check(result, "Throughput"));
    }

    @Test
    void shortRunSkipsMemoryCheckWithoutChangingTheVerdict() throws Exception {
        JsonNode result = Assessment.assess(run("COMPLETED", HEALTHY, "[]"), List.of(), null, TARGETS);
        assertEquals("skipped", check(result, "Memory growth"));
        assertEquals("GO", result.path("verdict").asText());
    }

    @Test
    void steadyMemoryGrowthIsFlagged() {
        List<JsonNode> samples = new ArrayList<>();
        for (int i = 0; i < 240; i++) {
            samples.add(JSON.createObjectNode().put("vus", 50)
                    .set("pods", JSON.createObjectNode().set("system-api", JSON.createObjectNode().put("memory", 200 + i))));
        }
        ArrayNode checks = JSON.createArrayNode();
        Assessment.memoryGrowth(checks, samples);
        assertEquals("fail", checks.get(0).path("result").asText());
        assertTrue(checks.get(0).path("actual").asText().startsWith("system-api"));
    }

    @Test
    void trendMarksRegressions() throws Exception {
        RunStore.Run before = run("COMPLETED", HEALTHY, "[]");
        RunStore.Run after = run("COMPLETED", HEALTHY.replace("\"p95\": 300", "\"p95\": 450"), "[]");
        JsonNode trend = Assessment.trend(after, before);
        assertTrue(trend.path("worse").asBoolean());
        assertEquals(0.5, trend.path("p95Change").asDouble());
        assertFalse(Assessment.trend(after, null).path("available").asBoolean());
    }

    private static String check(JsonNode result, String name) {
        for (JsonNode check : result.path("checks")) {
            if (check.path("name").asText().equals(name)) {
                return check.path("result").asText();
            }
        }
        return "";
    }
}
