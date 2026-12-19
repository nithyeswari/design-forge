package com.example.nftagent.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class OrchestratorTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void keepsOnlyWellFormedActionsItCanCheckWithoutTheDatabase() throws Exception {
        var proposed = JSON.readTree("""
                [
                  {"type": "open_page", "page": "topology", "label": "Open Topology"},
                  {"type": "open_page", "page": "admin", "label": "Not a page"},
                  {"type": "run_test", "testType": "load", "users": 20, "minutes": 5, "label": "Run a load test"},
                  {"type": "run_test", "testType": "load", "users": 999, "minutes": 5, "label": "Too many users"},
                  {"type": "book", "purpose": "INT", "title": "Integration", "start": "2026-11-09T09:00:00Z", "minutes": 60,
                   "designId": null, "label": "Book INT"},
                  {"type": "book", "purpose": "INT", "title": "Bad time", "start": "tomorrow", "minutes": 60, "label": "Bad"},
                  {"type": "delete_everything", "label": "No"},
                  {"type": "open_page", "page": "stubs", "label": ""}
                ]""");
        var kept = Orchestrator.checkActions(proposed, null, null);
        assertEquals(3, kept.size());
        assertEquals("Open Topology", kept.get(0).path("label").asText());
        assertEquals("Run a load test", kept.get(1).path("label").asText());
        assertEquals("Book INT", kept.get(2).path("label").asText());
    }

    @Test
    void keepsAtMostFour() throws Exception {
        var proposed = JSON.createArrayNode();
        for (int i = 0; i < 6; i++) {
            proposed.addObject().put("type", "open_page").put("page", "tests").put("label", "Tests " + i);
        }
        assertEquals(4, Orchestrator.checkActions(proposed, null, null).size());
    }
}
