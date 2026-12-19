package com.example.nftagent.api;

import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.json;
import static com.example.nftagent.api.Http.notFound;
import static com.example.nftagent.api.Http.path;
import static com.example.nftagent.api.Http.respond;

import com.example.nftagent.changes.ChangeManager;
import com.example.nftagent.changes.ChangeStore;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** Changes: GET and POST /nft/changes, POST /nft/changes/check and GET /nft/changes/{id}. */
public final class ChangeRoutes {
    private final ChangeStore store;
    private final ChangeManager changes;

    public ChangeRoutes(ChangeStore store, ChangeManager changes) {
        this.store = store;
        this.changes = changes;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/changes", this::changes);
    }

    private void changes(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        if (path.equals("/nft/changes") && is(exchange, "GET")) {
            handle(exchange, () -> {
                ObjectNode body = changes.status();
                ArrayNode list = body.putArray("changes");
                for (ChangeStore.Change change : store.recent(20)) {
                    list.add(store.toJson(change));
                }
                return body;
            });
        } else if (path.equals("/nft/changes") && is(exchange, "POST")) {
            handle(exchange, () -> store.toJson(changes.request(json(exchange).path("from").asText(""))));
        } else if (path.equals("/nft/changes/check") && is(exchange, "POST")) {
            handle(exchange, () -> {
                changes.poll();
                return Map.of("checked", true);
            });
        } else if (path.matches("/nft/changes/" + Http.UUID_PATTERN) && is(exchange, "GET")) {
            UUID id = UUID.fromString(path.substring("/nft/changes/".length()));
            handle(exchange, () -> store.toJson(store.find(id).orElseThrow(() -> new IllegalArgumentException("No such change"))));
        } else if (path.startsWith("/nft/changes")) {
            respond(exchange, 405, Map.of("error", "Method not allowed"));
        } else {
            notFound(exchange);
        }
    }
}
