package com.example.nftagent.api;

import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.notFound;
import static com.example.nftagent.api.Http.path;

import com.example.nftagent.evals.AgentEvals;
import com.example.nftagent.evals.EvalStore;
import com.example.nftagent.evals.GuardrailChecks;
import com.example.nftagent.platform.AiCalls;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.util.UUID;

/** Evals: GET /nft/evals, POST /nft/evals/run (paid Claude calls) and GET /nft/evals/{id}. */
public final class EvalRoutes {
    private final EvalStore evalStore;
    private final AgentEvals evals;
    private final AiCalls ai;

    public EvalRoutes(EvalStore evalStore, AgentEvals evals, AiCalls ai) {
        this.evalStore = evalStore;
        this.evals = evals;
        this.ai = ai;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/evals", this::evals);
    }

    private void evals(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        if (path.equals("/nft/evals") && is(exchange, "GET")) {
            handle(exchange, () -> {
                ObjectNode body = Http.JSON.createObjectNode();
                body.set("guardrails", GuardrailChecks.run());
                body.set("cases", evals.describe());
                body.put("model", ai.model());
                body.put("aiCallsToday", ai.callsToday());
                body.put("aiCallsPerDay", AiCalls.MAX_CALLS_PER_DAY);
                body.put("aiCallsPerTurn", AiCalls.MAX_CALLS_PER_TURN);
                ArrayNode runs = body.putArray("runs");
                evalStore.recent(10).forEach(runs::add);
                return body;
            });
        } else if (path.equals("/nft/evals/run") && is(exchange, "POST")) {
            handle(exchange, evals::start);
        } else if (path.matches("/nft/evals/" + Http.UUID_PATTERN) && is(exchange, "GET")) {
            UUID id = UUID.fromString(path.substring("/nft/evals/".length()));
            handle(exchange, () -> evalStore.find(id).orElseThrow(() -> new IllegalArgumentException("No such eval run")));
        } else {
            notFound(exchange);
        }
    }
}
