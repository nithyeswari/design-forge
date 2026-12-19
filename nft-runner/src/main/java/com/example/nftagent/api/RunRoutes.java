package com.example.nftagent.api;

import static com.example.nftagent.api.Http.JSON;
import static com.example.nftagent.api.Http.UUID_PATTERN;
import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.id;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.json;
import static com.example.nftagent.api.Http.notFound;
import static com.example.nftagent.api.Http.optionalId;
import static com.example.nftagent.api.Http.path;

import com.example.nftagent.analysis.AnalysisTools;
import com.example.nftagent.platform.Readiness;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.runs.Runner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Test runs: GET /nft/readiness, GET /nft/runs, POST /nft/runs {"type", "vus", "durationMinutes"},
 * or {"plan", "bookingId"}, GET /nft/runs/{id}, POST /nft/runs/{id}/stop and
 * GET /nft/runs/{id}/logs. nft-analysis-agent answers POST /nft/runs/{id}/analyse.
 */
public final class RunRoutes {
    private final RunStore store;
    private final Runner runner;
    private final Readiness readiness;
    private final AnalysisTools tools;

    public RunRoutes(RunStore store, Runner runner, Readiness readiness, AnalysisTools tools) {
        this.store = store;
        this.runner = runner;
        this.readiness = readiness;
        this.tools = tools;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/readiness", e -> handle(e, () -> {
            ObjectNode report = readiness.check();
            report.set("limits", runner.limits());
            return report;
        }));
        server.createContext("/nft/runs", this::runs);
    }

    private void runs(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        if (path.equals("/nft/runs") && is(exchange, "GET")) {
            handle(exchange, () -> {
                ArrayNode runs = JSON.createArrayNode();
                for (RunStore.Run run : store.recent(20)) {
                    runs.add(store.toJson(run));
                }
                return runs;
            });
        } else if (path.equals("/nft/runs") && is(exchange, "POST")) {
            handle(exchange, () -> {
                JsonNode body = json(exchange);
                if (body.path("plan").isObject()) {
                    // A designed plan, from the Test Design or Change agent. The runner checks it again.
                    return store.toJson(runner.start(body.path("plan"), optionalId(body, "bookingId")));
                }
                List<String> stubs = new ArrayList<>();
                body.path("stubs").forEach(stub -> stubs.add(stub.asText()));
                RunStore.Run run = runner.start(body.path("type").asText(""), body.path("vus").asInt(0),
                        body.path("durationMinutes").asInt(0), stubs, body.path("stubProfile").asText("realistic"),
                        optionalId(body, "bookingId"));
                return store.toJson(run);
            });
        } else if (path.matches("/nft/runs/" + UUID_PATTERN) && is(exchange, "GET")) {
            handle(exchange, () -> {
                UUID id = id(path, "/nft/runs/", "");
                RunStore.Run run = store.find(id).orElseThrow(() -> new IllegalArgumentException("No such test run"));
                ObjectNode result = store.toJson(run);
                result.set("samples", store.samples(id));
                return result;
            });
        } else if (path.matches("/nft/runs/" + UUID_PATTERN + "/stop") && is(exchange, "POST")) {
            handle(exchange, () -> {
                UUID id = id(path, "/nft/runs/", "/stop");
                runner.stop(id);
                return store.toJson(store.find(id).orElseThrow());
            });
        } else if (path.matches("/nft/runs/" + UUID_PATTERN + "/logs") && is(exchange, "GET")) {
            handle(exchange, () -> {
                String query = exchange.getRequestURI().getQuery();
                return tools.runLogs(id(path, "/nft/runs/", "/logs").toString(),
                        query != null && query.contains("level=problems"));
            });
        } else {
            notFound(exchange);
        }
    }
}
