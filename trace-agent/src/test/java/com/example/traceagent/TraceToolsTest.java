package com.example.traceagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TraceToolsTest {
    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String DONE = """
            {"state":"SUCCEEDED","result":{"records":[{"span.name":"POST /api/payments"}]}}""";

    private final List<String> requests = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    private HttpServer server;
    private TraceTools tools;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        tools = new TraceTools(new DynatraceClient(url, "test-token"), 24);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void reply(int status, String... bodiesInOrder) {
        var remaining = new ArrayList<>(List.of(bodiesInOrder));
        server.createContext("/", exchange -> {
            record(exchange);
            byte[] out = remaining.remove(0).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
    }

    private void record(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI()
                + " " + exchange.getRequestHeaders().getFirst("Authorization"));
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void returnsSpansForValidTraceId() {
        reply(200, DONE);

        Map<String, Object> result = tools.getTraceSpans(TRACE_ID);

        assertEquals(1, result.get("count"));
        assertEquals(false, result.get("truncated"));
        assertTrue(requests.get(0).startsWith("POST /platform/storage/query/v1/query:execute"));
        assertTrue(requests.get(0).endsWith("Bearer test-token"));
        assertTrue(bodies.get(0).contains("toUid(\\\"" + TRACE_ID + "\\\")"));
    }

    @Test
    void normalizesCaseAndWhitespace() {
        reply(200, DONE);

        Map<String, Object> result = tools.getTraceLogs("  " + TRACE_ID.toUpperCase() + "\n");

        assertEquals(TRACE_ID, result.get("traceId"));
        assertTrue(bodies.get(0).contains("trace_id == \\\"" + TRACE_ID + "\\\""));
    }

    @Test
    void pollsUntilQueryCompletes() {
        reply(200, """
                {"state":"RUNNING","requestToken":"abc+/="}""", DONE);

        Map<String, Object> result = tools.getTraceLogs(TRACE_ID);

        assertEquals(1, result.get("count"));
        assertEquals(2, requests.size());
        assertTrue(requests.get(1).startsWith("GET /platform/storage/query/v1/query:poll?request-token=abc%2B%2F%3D"));
    }

    @Test
    void rejectsQueryInjectionWithoutCallingDynatrace() {
        reply(200, DONE);

        for (String bad : List.of("", "abc", TRACE_ID + "\") | fetch logs | limit 1 //", "g".repeat(32))) {
            assertTrue(tools.getTraceSpans(bad).containsKey("error"), bad);
        }
        assertTrue(tools.getTraceSpans(null).containsKey("error"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void reportsDynatraceErrorsWithoutLeakingToken() {
        reply(403, """
                {"error":{"code":403,"message":"Missing scope storage:spans:read"}}""");

        Map<String, Object> result = tools.getTraceSpans(TRACE_ID);

        String error = String.valueOf(result.get("error"));
        assertTrue(error.contains("403") && error.contains("storage:spans:read"), error);
        assertFalse(error.contains("test-token"));
    }

    @Test
    void reportsFailedQueryState() {
        reply(200, """
                {"state":"FAILED"}""");

        assertTrue(String.valueOf(tools.getTraceLogs(TRACE_ID).get("error")).contains("FAILED"));
    }
}
