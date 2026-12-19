package com.example.traceagent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TraceToolsRetryTest {
    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String EMPTY = """
            {"state":"SUCCEEDED","result":{"records":[]}}""";
    private static final String FOUND = """
            {"state":"SUCCEEDED","result":{"records":[{"span.name":"POST /api/payments"}]}}""";

    private HttpServer server;
    private int requests;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private TraceTools tools(int retries, String... replies) {
        var remaining = new ArrayList<>(List.of(replies));
        server.createContext("/", exchange -> {
            requests++;
            exchange.getRequestBody().readAllBytes();
            byte[] out = remaining.remove(0).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        return new TraceTools(new DynatraceClient(url, "test-token"), 24, retries, Duration.ofMillis(1));
    }

    @Test
    void retriesUntilTheTraceArrives() {
        Map<String, Object> result = tools(3, EMPTY, EMPTY, FOUND).getTraceSpans(TRACE_ID);

        assertEquals(1, result.get("count"));
        assertEquals(3, requests);
    }

    @Test
    void stopsAfterTheRetryLimit() {
        Map<String, Object> result = tools(2, EMPTY, EMPTY, EMPTY).getTraceLogs(TRACE_ID);

        assertEquals(0, result.get("count"));
        assertEquals(3, requests);
    }

    @Test
    void doesNotRetryWhenRecordsAreFound() {
        tools(3, FOUND).getTraceSpans(TRACE_ID);

        assertEquals(1, requests);
    }
}
