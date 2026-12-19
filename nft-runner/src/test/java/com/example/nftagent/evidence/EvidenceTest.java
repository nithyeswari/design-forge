package com.example.nftagent.evidence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.nftagent.runs.RunStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EvidenceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void scrubRemovesCredentialsButKeepsTheRest() {
        String text = """
                Authorization: Bearer abcdefghijklmnop.qrstuv
                token dt0c01.ABCDEFGH.IJKLMNOP and key sk-ant-api03-secretvalue
                {"password": "hunter2", "status": "SUCCEEDED"}
                github_pat_11ABCDEFGHIJKLMNOPQRSTUV_xyz
                """;
        String clean = Evidence.scrub(text);
        assertFalse(clean.contains("abcdefghijklmnop"));
        assertFalse(clean.contains("dt0c01.ABCDEFGH"));
        assertFalse(clean.contains("sk-ant-api03"));
        assertFalse(clean.contains("hunter2"));
        assertFalse(clean.contains("github_pat_11ABC"));
        assertTrue(clean.contains("Bearer [removed]"));
        assertTrue(clean.contains("\"status\": \"SUCCEEDED\""));
    }

    @Test
    void folderIsDatedNamedAndShort() {
        UUID id = UUID.fromString("1a2b3c4d-0000-0000-0000-000000000000");
        RunStore.Run run = new RunStore.Run(id, "soak", 20, 30, "COMPLETED", null, JSON.createArrayNode(), null,
                Instant.parse("2026-11-10T08:00:00Z"), Instant.parse("2026-11-10T08:01:00Z"), null, null, null,
                "30-minute soak at normal traffic, bank stubbed!", null, JSON.createArrayNode());
        assertEquals("nft-results/2026-11-10-30-minute-soak-at-normal-traffic-bank-st-1a2b3c4d", Evidence.folder(run));
    }
}
