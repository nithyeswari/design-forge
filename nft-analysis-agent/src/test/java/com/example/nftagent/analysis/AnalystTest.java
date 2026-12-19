package com.example.nftagent.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import org.junit.jupiter.api.Test;

class AnalystTest {
    @Test
    void parsesTheModelsJsonEvenInsideACodeFence() {
        assertEquals("ok", Analyst.parse("```json\n{\"headline\": \"ok\"}\n```").path("headline").asText());
        assertNull(Analyst.parse("I could not analyse this run."));
    }
}
