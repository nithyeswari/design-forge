package com.example.nftagent.design;

import com.example.nftagent.analysis.Assessment;
import com.example.nftagent.platform.PaymentData;
import com.example.nftagent.runs.Plan;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.runs.Runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.tools.Annotations.Schema;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only ADK tools for the Test Design agent, plus a validator it uses to check its own plan. */
public class DesignTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final RunStore store;
    private final PaymentData payments;
    private final Assessment.Targets targets;

    public DesignTools(RunStore store, PaymentData payments, Assessment.Targets targets) {
        this.store = store;
        this.payments = payments;
        this.targets = targets;
    }

    @Schema(description = "Get real payment traffic, excluding test payments: volume, peak and average payments per minute, outcome mix by status and failure reason, amounts and merchants")
    public Map<String, Object> getTrafficProfile(
            @Schema(name = "days", description = "How many days back to look, 1 to 90") int days) {
        try {
            return Map.of("profile", payments.trafficProfile(days));
        } catch (Exception e) {
            return Map.of("error", "Could not read traffic: " + e.getMessage());
        }
    }

    @Schema(description = "Get the most recent test runs with their type, users, duration, outcome mix, summary figures and verdict, to see what has and has not been tested")
    public Map<String, Object> getTestHistory() {
        try {
            ArrayNode runs = JSON.createArrayNode();
            for (RunStore.Run run : store.recent(20)) {
                ObjectNode row = runs.addObject();
                row.put("name", run.name());
                row.put("type", run.type());
                row.put("vus", run.vus());
                row.put("minutes", run.minutes());
                row.put("status", run.status());
                row.put("startedAt", run.startedAt() == null ? null : run.startedAt().toString());
                row.set("mix", run.plan() == null ? JSON.createObjectNode().put("approve", 100) : run.plan().path("mix"));
                row.set("underChaos", run.warnings());
                if (run.summary() != null) {
                    row.put("p95", run.summary().path("p95").asDouble());
                    row.put("errorRate", run.summary().path("errorRate").asDouble());
                    row.put("rps", run.summary().path("rps").asDouble());
                }
                row.put("verdict", run.analysis() == null ? null : run.analysis().path("verdict").asText(null));
            }
            return Map.of("runs", runs);
        } catch (Exception e) {
            return Map.of("error", "Could not read test history: " + e.getMessage());
        }
    }

    @Schema(description = "Get what a plan may contain: allowed test types and outcomes, the user and duration limits, and the release targets")
    public Map<String, Object> getLimits() {
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("types", Plan.TYPES);
        limits.put("outcomes", Map.of(
                "approve", "bank approves, HTTP 201",
                "declined", "card declined, HTTP 402",
                "insufficientFunds", "insufficient funds, HTTP 402",
                "fraud", "fraud suspected, HTTP 402"));
        limits.put("maxUsers", Runner.MAX_VUS);
        limits.put("maxStages", Plan.MAX_STAGES);
        limits.put("maxMinutes", Map.of("soak", Runner.MAX_SOAK_MINUTES, "otherTypes", Runner.MAX_LOAD_MINUTES));
        limits.put("thinkSeconds", "0.1 to 10; each user sends a payment, then waits this long");
        limits.put("amount", "0.01 to 10000 GBP");
        limits.put("merchants", "1 to 100");
        limits.put("stubs", Map.of("allowed", Plan.STUBBABLE, "profiles", Map.of(
                "fast", "10 ms replies", "realistic", "20 to 150 ms, like the real bank", "slow", "2 s replies")));
        limits.put("targets", Map.of("p95Ms", targets.p95Ms(), "errorRate", targets.errorRate()));
        limits.put("testMachine", "one e2-standard-4 node, so about 200 users is the practical ceiling");
        limits.put("notPossible", "security tests, other endpoints, and turning on chaos faults; suggest a Chaos dashboard experiment to pair with instead");
        return limits;
    }

    @Schema(description = "Check a plan before you return it. Returns ok with the normalised plan, or the list of problems to fix")
    public Map<String, Object> checkPlan(
            @Schema(name = "plan", description = "The plan as a JSON object string") String plan) {
        try {
            JsonNode parsed = JSON.readTree(plan == null ? "" : plan);
            ObjectNode valid = Plan.validate(parsed);
            return Map.of("ok", true, "plan", valid, "peakUsers", Plan.peakVus(valid), "minutes", Plan.minutes(valid));
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "problems", e.getMessage());
        } catch (Exception e) {
            return Map.of("ok", false, "problems", "The plan is not valid JSON: " + e.getMessage());
        }
    }
}
