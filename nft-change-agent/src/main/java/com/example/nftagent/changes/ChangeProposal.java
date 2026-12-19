package com.example.nftagent.changes;

import com.example.nftagent.platform.Guardrails;
import com.example.nftagent.runs.Plan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.Set;

/**
 * Turns the Change agent's answer into a proposal people can trust. Code keeps only what passes:
 * stub rules only for stubbable components the change touched, and only if they pass the stub
 * checks; a regression plan only if it is valid and small; and a risk that can be raised by the
 * agent but never lowered below what the facts show.
 */
public final class ChangeProposal {
    /** Guardrail: a regression test after a change is short and light, whatever the agent proposes. */
    public static final int MAX_REGRESSION_MINUTES = 15;
    public static final int MAX_REGRESSION_USERS = 50;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Checks stub rules for a component against the new code. */
    @FunctionalInterface
    public interface StubChecker {
        ObjectNode check(String component, JsonNode rules) throws Exception;
    }

    private ChangeProposal() {
    }

    public static ObjectNode validate(JsonNode raw, ObjectNode facts, StubChecker checker) {
        ObjectNode proposal = JSON.createObjectNode();
        ArrayNode notes = proposal.putArray("guardrailNotes");
        proposal.put("summary", Guardrails.clip(raw.path("summary").asText(""), 1500));

        // Risk: the agent may raise it, never lower it below the facts.
        String codeRisk = facts.path("codeRisk").asText("low");
        String agentRisk = raw.path("risk").asText("").toLowerCase();
        if (!ChangeFacts.RISKS.contains(agentRisk)) {
            agentRisk = codeRisk;
        }
        int floor = ChangeFacts.RISKS.indexOf(codeRisk);
        if (ChangeFacts.RISKS.indexOf(agentRisk) < floor) {
            notes.add("The agent said the risk is " + agentRisk + "; the facts set the minimum at " + codeRisk + ".");
            agentRisk = codeRisk;
        }
        proposal.put("risk", agentRisk);
        proposal.set("riskReasons", strings(raw.path("riskReasons"), 8, 400));
        proposal.set("affected", affected(raw.path("affected")));
        proposal.set("testFocus", strings(raw.path("testFocus"), 8, 300));
        proposal.set("notCovered", strings(raw.path("notCovered"), 8, 300));
        proposal.set("suspiciousText", strings(raw.path("suspiciousText"), 8, 300));

        // Stub rules: only for stubbable components this change touched, and only if they pass.
        Set<String> touched = new HashSet<>();
        for (JsonNode component : facts.path("components")) {
            if (component.path("stubbable").asBoolean() && component.hasNonNull("target")) {
                touched.add(component.path("target").asText());
                touched.add(component.path("name").asText());
            }
        }
        ArrayNode accepted = proposal.putArray("stubUpdates");
        ArrayNode rejected = proposal.putArray("rejectedStubUpdates");
        Set<String> seen = new HashSet<>();
        for (JsonNode update : raw.path("stubUpdates")) {
            String component = target(update.path("component").asText(""));
            ObjectNode row = JSON.createObjectNode();
            row.put("component", component);
            row.put("why", Guardrails.clip(update.path("why").asText(""), 600));
            if (!Plan.STUBBABLE.contains(component)) {
                rejected.add(row.put("reason", "Only process, system and bank have stubs"));
            } else if (!touched.contains(component)) {
                rejected.add(row.put("reason", "This change does not touch " + component + "'s code"));
            } else if (!seen.add(component)) {
                rejected.add(row.put("reason", "Only one rule set per component"));
            } else {
                try {
                    ObjectNode check = checker.check(component, update.path("rules"));
                    row.set("check", check);
                    if (check.path("ok").asBoolean()) {
                        row.set("rules", update.path("rules"));
                        accepted.add(row);
                    } else {
                        rejected.add(row.put("reason", "Failed the stub checks: " + check.path("problems").path(0).asText()));
                    }
                } catch (Exception e) {
                    rejected.add(row.put("reason", "Could not check the rules: " + e.getMessage()));
                }
            }
        }
        if (!rejected.isEmpty()) {
            notes.add(rejected.size() + " proposed stub update(s) were left out by the checks.");
        }

        // Regression plan: valid, and within the regression limits; otherwise a safe default.
        ObjectNode plan;
        String planNote = null;
        try {
            plan = Plan.validate(raw.path("regressionPlan"));
            if (Plan.minutes(plan) > MAX_REGRESSION_MINUTES || Plan.peakVus(plan) > MAX_REGRESSION_USERS) {
                planNote = "The agent's plan was larger than a regression test may be (" + MAX_REGRESSION_MINUTES
                        + " minutes, " + MAX_REGRESSION_USERS + " users), so the standard regression test is used.";
                plan = defaultPlan(facts.path("to").asText(""));
            }
        } catch (IllegalArgumentException e) {
            planNote = "The agent's plan was not valid (" + Guardrails.clip(e.getMessage(), 300) + "), so the standard regression test is used.";
            plan = defaultPlan(facts.path("to").asText(""));
        }
        if (planNote != null) {
            notes.add(planNote);
        }
        proposal.set("regressionPlan", plan);
        proposal.put("regressionMinutes", Plan.minutes(plan));
        proposal.put("regressionPeakUsers", Plan.peakVus(plan));
        return proposal;
    }

    /** A 5-minute load test at 20 users with the usual outcome mix. */
    public static ObjectNode defaultPlan(String commit) {
        ObjectNode raw = JSON.createObjectNode();
        raw.put("name", "Regression after " + (commit.length() > 7 ? commit.substring(0, 7) : commit));
        raw.put("type", "load");
        ArrayNode stages = raw.putArray("stages");
        stages.addObject().put("durationSeconds", 60).put("target", 20);
        stages.addObject().put("durationSeconds", 180).put("target", 20);
        stages.addObject().put("durationSeconds", 60).put("target", 0);
        raw.put("thinkSeconds", 1);
        raw.putObject("mix").put("approve", 90).put("declined", 6).put("insufficientFunds", 3).put("fraud", 1);
        raw.putObject("amount").put("min", 1).put("max", 500);
        raw.put("merchants", 20);
        raw.putArray("stubs");
        raw.put("stubProfile", "realistic");
        return Plan.validate(raw);
    }

    /** bank-gateway becomes bank, and so on; anything else is returned as given. */
    static String target(String component) {
        return switch (component) {
            case "process-api" -> "process";
            case "system-api" -> "system";
            case "bank-gateway" -> "bank";
            default -> component;
        };
    }

    private static ArrayNode affected(JsonNode raw) {
        ArrayNode rows = JSON.createArrayNode();
        if (raw.isArray()) {
            for (JsonNode item : raw) {
                if (rows.size() >= 10) {
                    break;
                }
                rows.addObject().put("component", Guardrails.clip(item.path("component").asText(""), 60))
                        .put("why", Guardrails.clip(item.path("why").asText(""), 400));
            }
        }
        return rows;
    }

    private static ArrayNode strings(JsonNode raw, int max, int length) {
        ArrayNode rows = JSON.createArrayNode();
        if (raw.isArray()) {
            for (JsonNode item : raw) {
                if (rows.size() >= max) {
                    break;
                }
                rows.add(Guardrails.clip(item.asText(""), length));
            }
        }
        return rows;
    }
}
