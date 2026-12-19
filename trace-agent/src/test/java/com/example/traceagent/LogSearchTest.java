package com.example.traceagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LogSearchTest {
    @Test
    void buildsTheQueryFromCheckedValues() {
        String dql = LogSearch.dql("timeout", "system-api", "problems", "6h", "50");
        assertTrue(dql.startsWith("fetch logs, from:now()-6h"));
        assertTrue(dql.contains("service.name == \"system-api\""));
        assertTrue(dql.contains("in(loglevel, {\"ERROR\""));
        assertTrue(dql.contains("contains(content, \"timeout\", caseSensitive: false)"));
        assertTrue(dql.endsWith("| limit 50"));
    }

    @Test
    void searchTextCannotBreakOutOfTheString() {
        String dql = LogSearch.dql("x\") | fetch spans | filter (\"", null, null, "1h", "10");
        assertEquals(2, dql.chars().filter(c -> c == '"').count(), dql);
        assertFalse(dql.contains("\\"));
    }

    @Test
    void aTraceIdSearchesByTrace() {
        String dql = LogSearch.dql("0123456789ABCDEF0123456789abcdef", null, "all", "24h", "200");
        assertTrue(dql.contains("trace_id == \"0123456789abcdef0123456789abcdef\""));
    }

    @Test
    void refusesValuesOutsideTheLists() {
        assertThrows(IllegalArgumentException.class, () -> LogSearch.dql("", null, null, "7d", "10"));
        assertThrows(IllegalArgumentException.class, () -> LogSearch.dql("", "bad\" name", null, "1h", "10"));
        assertThrows(IllegalArgumentException.class, () -> LogSearch.dql("", null, "debug", "1h", "10"));
        assertEquals("| limit 1000", LogSearch.dql("", null, null, "1h", "99999").lines().reduce((a, b) -> b).orElseThrow());
    }
}
