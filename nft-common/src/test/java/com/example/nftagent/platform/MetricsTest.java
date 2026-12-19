package com.example.nftagent.platform;

import com.example.nftagent.runs.Runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MetricsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Map<String, JsonNode> k6(double requests, double failRate) throws Exception {
        return Metrics.k6(JSON.readTree("""
                {"data": [
                  {"id": "http_reqs", "attributes": {"sample": {"count": %s, "rate": 10}}},
                  {"id": "http_req_failed", "attributes": {"sample": {"rate": %s}}},
                  {"id": "vus", "attributes": {"sample": {"value": 50}}},
                  {"id": "checks", "attributes": {"sample": {"rate": 0.98}}},
                  {"id": "http_req_duration", "attributes": {"sample":
                    {"avg": 120.4, "med": 98.0, "p(90)": 200, "p(95)": 310.55, "p(99)": 640, "max": 1200}}}
                ]}""".formatted(requests, failRate)));
    }

    @Test
    void sampleUsesTheIntervalForRateAndErrors() throws Exception {
        JsonNode pods = JSON.readTree("""
                {"items": [
                  {"metadata": {"name": "system-api-1", "labels": {"app": "system-api"}},
                   "containers": [{"usage": {"cpu": "250000000n", "memory": "204800Ki"}}]},
                  {"metadata": {"name": "postgres-0", "labels": {"app": "postgres"}},
                   "containers": [{"usage": {"cpu": "15m", "memory": "64Mi"}}]}
                ]}""");
        // 1000 requests so far with 2% failed, after 800 requests with 10 failed five seconds ago.
        JsonNode sample = Metrics.sample(k6(1000, 0.02), pods, 800, 10, 5);
        assertEquals(40.0, sample.path("rps").asDouble());
        assertEquals(0.05, sample.path("errorRate").asDouble());
        assertEquals(310.6, sample.path("p95").asDouble());
        assertEquals(50, sample.path("vus").asInt());
        assertEquals(250, sample.path("pods").path("system-api").path("cpu").asLong());
        assertEquals(200, sample.path("pods").path("system-api").path("memory").asLong());
        assertEquals(15, sample.path("pods").path("postgres").path("cpu").asLong());
    }

    @Test
    void summaryAddsPeaksFromSamples() throws Exception {
        List<JsonNode> samples = List.of(
                JSON.readTree("{\"vus\": 20, \"rps\": 18, \"pods\": {\"system-api\": {\"cpu\": 300, \"memory\": 180}}}"),
                JSON.readTree("{\"vus\": 50, \"rps\": 45, \"pods\": {\"system-api\": {\"cpu\": 700, \"memory\": 150}}}"));
        JsonNode summary = Metrics.summary(k6(6000, 0.01), samples, 300);
        assertEquals(6000, summary.path("requests").asLong());
        assertEquals(60, summary.path("failed").asLong());
        assertEquals(20.0, summary.path("rps").asDouble());
        assertEquals(50, summary.path("peakVus").asInt());
        assertEquals(700, summary.path("peakPods").path("system-api").path("cpu").asLong());
        assertEquals(180, summary.path("peakPods").path("system-api").path("memory").asLong());
    }

    @Test
    void parsesKubernetesQuantities() {
        assertEquals(250, Metrics.cpuMillicores("250m"));
        assertEquals(2000, Metrics.cpuMillicores("2"));
        assertEquals(1.5, Metrics.cpuMillicores("1500u"));
        assertEquals(1024, Metrics.memoryMebibytes("1Gi"));
        assertEquals(1, Metrics.memoryMebibytes("1048576"));
    }

    @Test
    void enforcesTestLimits() {
        Runner.validate("load", 200, 60);
        Runner.validate("soak", 10, 480);
        assertThrows(IllegalArgumentException.class, () -> Runner.validate("load", 201, 10));
        assertThrows(IllegalArgumentException.class, () -> Runner.validate("load", 10, 61));
        assertThrows(IllegalArgumentException.class, () -> Runner.validate("soak", 10, 20));
        assertThrows(IllegalArgumentException.class, () -> Runner.validate("spike", 10, 10));
    }
}
