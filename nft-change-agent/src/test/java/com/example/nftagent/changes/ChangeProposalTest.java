package com.example.nftagent.changes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.nftagent.runs.Plan;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class ChangeProposalTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode facts(String risk) throws Exception {
        return (ObjectNode) JSON.readTree("""
                {"to": "bbbbbbbcafe", "codeRisk": "%s",
                 "components": [{"name": "bank-gateway", "target": "bank", "stubbable": true}]}""".formatted(risk));
    }

    private static ObjectNode raw(String json) throws Exception {
        return (ObjectNode) JSON.readTree(json);
    }

    private static final ChangeProposal.StubChecker OK = (c, r) -> JSON.createObjectNode().put("ok", true);

    @Test
    void keepsAValidSmallPlanAndCheckedRules() throws Exception {
        ObjectNode p = ChangeProposal.validate(raw("""
                {"summary": "Bank gains an outcome", "risk": "medium",
                 "stubUpdates": [{"component": "bank-gateway", "why": "new outcome", "rules": {"mappings": []}}],
                 "regressionPlan": {"name": "R", "type": "load", "thinkSeconds": 1,
                   "stages": [{"durationSeconds": 60, "target": 10}, {"durationSeconds": 120, "target": 10}]}}"""), facts("medium"), OK);
        assertEquals("medium", p.path("risk").asText());
        assertEquals("bank", p.path("stubUpdates").path(0).path("component").asText());
        assertEquals("R", p.path("regressionPlan").path("name").asText());
        assertTrue(p.path("guardrailNotes").isEmpty());
    }

    @Test
    void neverLowersRiskBelowTheFacts() throws Exception {
        ObjectNode p = ChangeProposal.validate(raw("{\"summary\": \"s\", \"risk\": \"low\"}"), facts("high"), OK);
        assertEquals("high", p.path("risk").asText());
        assertTrue(p.path("guardrailNotes").toString().contains("said the risk is low"));
    }

    @Test
    void mayRaiseRisk() throws Exception {
        assertEquals("high", ChangeProposal.validate(raw("{\"summary\": \"s\", \"risk\": \"high\"}"), facts("low"), OK)
                .path("risk").asText());
    }

    @Test
    void dropsRulesThatFailTheChecks() throws Exception {
        ObjectNode p = ChangeProposal.validate(raw("""
                {"summary": "s", "stubUpdates": [{"component": "bank", "rules": {"mappings": []}}]}"""), facts("low"),
                (c, r) -> JSON.createObjectNode().put("ok", false).set("problems", JSON.createArrayNode().add("bad")));
        assertTrue(p.path("stubUpdates").isEmpty());
        assertTrue(p.path("rejectedStubUpdates").path(0).path("reason").asText().contains("bad"));
    }

    @Test
    void dropsRulesForUntouchedOrUnstubbableComponents() throws Exception {
        ObjectNode p = ChangeProposal.validate(raw("""
                {"summary": "s", "stubUpdates": [{"component": "system", "rules": {}}, {"component": "postgres", "rules": {}}]}"""),
                facts("low"), OK);
        assertTrue(p.path("stubUpdates").isEmpty());
        assertEquals(2, p.path("rejectedStubUpdates").size());
    }

    @Test
    void replacesAnOversizedOrInvalidPlanWithTheStandardOne() throws Exception {
        ObjectNode big = ChangeProposal.validate(raw("""
                {"summary": "s", "regressionPlan": {"name": "Big", "type": "load", "stages": [{"durationSeconds": 3600, "target": 150}]}}"""),
                facts("low"), OK);
        assertEquals(5, Plan.minutes(big.path("regressionPlan")));
        assertTrue(Plan.peakVus(big.path("regressionPlan")) <= ChangeProposal.MAX_REGRESSION_USERS);
        ObjectNode missing = ChangeProposal.validate(raw("{\"summary\": \"s\"}"), facts("low"), OK);
        assertTrue(missing.path("regressionPlan").path("name").asText().startsWith("Regression after bbbbbbb"));
    }
}
