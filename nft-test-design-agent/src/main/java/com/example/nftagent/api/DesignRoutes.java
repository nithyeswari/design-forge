package com.example.nftagent.api;

import static com.example.nftagent.api.Http.JSON;
import static com.example.nftagent.api.Http.UUID_PATTERN;
import static com.example.nftagent.api.Http.body;
import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.id;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.json;
import static com.example.nftagent.api.Http.notFound;
import static com.example.nftagent.api.Http.optionalId;
import static com.example.nftagent.api.Http.path;

import com.example.nftagent.design.DesignStore;
import com.example.nftagent.design.Designer;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.runs.RunStarter;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.util.UUID;

/**
 * Test designs: GET /nft/designs, POST /nft/designs {"request"} (a paid Claude call),
 * GET /nft/designs/{id} and POST /nft/designs/{id}/run {"bookingId"}.
 */
public final class DesignRoutes {
    private final DesignStore designs;
    private final RunStore runs;
    private final RunStarter runner;
    private final Designer designer;

    public DesignRoutes(DesignStore designs, RunStore runs, RunStarter runner, Designer designer) {
        this.designs = designs;
        this.runs = runs;
        this.runner = runner;
        this.designer = designer;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/designs", this::designs);
    }

    private void designs(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        if (path.equals("/nft/designs") && is(exchange, "GET")) {
            handle(exchange, () -> {
                ArrayNode list = JSON.createArrayNode();
                for (DesignStore.Design design : designs.recent(10)) {
                    list.add(designs.toJson(design));
                }
                return list;
            });
        } else if (path.equals("/nft/designs") && is(exchange, "POST")) {
            handle(exchange, () -> designs.toJson(designer.request(json(exchange).path("request").asText(""))));
        } else if (path.matches("/nft/designs/" + UUID_PATTERN) && is(exchange, "GET")) {
            handle(exchange, () -> designs.toJson(designs.find(id(path, "/nft/designs/", ""))
                    .orElseThrow(() -> new IllegalArgumentException("No such design"))));
        } else if (path.matches("/nft/designs/" + UUID_PATTERN + "/run") && is(exchange, "POST")) {
            handle(exchange, () -> {
                UUID id = id(path, "/nft/designs/", "/run");
                DesignStore.Design design = designs.find(id).orElseThrow(() -> new IllegalArgumentException("No such design"));
                if (!"DONE".equals(design.status())) {
                    throw new IllegalStateException("This design is not ready to run");
                }
                String raw = body(exchange);
                UUID booking = raw.isBlank() ? null : optionalId(JSON.readTree(raw), "bookingId");
                return runs.toJson(runner.start(design.design().path("plan"), booking));
            });
        } else {
            notFound(exchange);
        }
    }
}
