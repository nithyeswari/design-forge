package com.example.nftagent.evals;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.nftagent.platform.GitHubWriter;
import com.example.nftagent.platform.Guardrails;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GuardrailChecksTest {
    @Test
    void everyGuardrailCheckPasses() {
        JsonNode results = GuardrailChecks.run();
        for (JsonNode r : results) {
            assertTrue(r.path("passed").asBoolean(), r.path("name").asText() + ": " + r.path("detail").asText());
        }
        assertTrue(results.size() >= 12);
    }

    @Test
    void allowedPaths() {
        assertTrue(Guardrails.pathAllowed("nft-results/2026-11-29/run/README.md"));
        assertTrue(Guardrails.pathAllowed("stubs/system-api/mappings/system.json"));
        assertFalse(Guardrails.pathAllowed("stubs/postgres/mappings/x.json"));
        assertFalse(Guardrails.pathAllowed("nft-changes/a/../../k8s/x.yaml"));
        assertFalse(Guardrails.pathAllowed("/etc/passwd"));
        assertFalse(Guardrails.pathAllowed("k6/payments.js"));
    }

    @Test
    void secretsAreFoundButNeverEchoed() {
        String token = "ghp_" + "b".repeat(36);
        String found = Guardrails.findSecret("x " + token);
        assertNotNull(found);
        assertFalse(found.contains(token));
        assertNull(Guardrails.findSecret("nothing secret here"));
        assertThrows(IllegalArgumentException.class,
                () -> Guardrails.checkPullRequestFiles(Map.of("nft-changes/a/README.md", "sk-ant-" + "c".repeat(30))));
    }

    @Test
    void pullRequestNumber() {
        assertEquals(12, GitHubWriter.number("https://github.com/o/r/pull/12"));
        assertEquals(-1, GitHubWriter.number(null));
    }

    @Test
    void evalDiffShowsOnlyChangedLines() {
        String patch = AgentEvals.diff("a\nb\nc\n", "a\nB\nc\n");
        assertTrue(patch.contains("-b\n+B\n"));
        assertFalse(patch.contains("-a"));
    }

    @Test
    void everyEvalCaseIsDescribed() {
        assertTrue(AgentEvals.cases().size() >= 6);
        AgentEvals.cases().forEach(c -> assertFalse(c.scenario().isBlank()));
    }
}
