package com.example.nftagent.api;

import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.json;
import static com.example.nftagent.api.Http.notFound;
import static com.example.nftagent.api.Http.path;
import static com.example.nftagent.api.Http.respond;

import com.example.nftagent.stubs.StubAgent;
import com.example.nftagent.stubs.StubManager;
import com.example.nftagent.stubs.StubStore;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stub rules: GET /nft/stubs/{component}, POST /nft/stubs/{component}/drafts {"note"} (a paid
 * Claude call), POST /nft/stubs/{component}/reset, GET /nft/stubs/drafts/{id},
 * POST /nft/stubs/drafts/{id}/approve (add ?stub=fast|realistic|slow to stub the layer too)
 * and POST /nft/stubs/drafts/{id}/discard.
 */
public final class StubRoutes {
    private static final Pattern DRAFT = Pattern.compile("/nft/stubs/drafts/([0-9a-f-]{36})(/approve|/discard)?");
    private static final Pattern COMPONENT = Pattern.compile("/nft/stubs/([a-z]+)(/drafts|/reset)?");

    private final StubStore store;
    private final StubManager stubs;
    private final StubAgent agent;

    public StubRoutes(StubStore store, StubManager stubs, StubAgent agent) {
        this.store = store;
        this.stubs = stubs;
        this.agent = agent;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/stubs", this::stubs);
    }

    private void stubs(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        Matcher draft = DRAFT.matcher(path);
        Matcher component = COMPONENT.matcher(path);
        if (draft.matches()) {
            draft(exchange, UUID.fromString(draft.group(1)), draft.group(2));
        } else if (component.matches() && !component.group(1).equals("drafts")) {
            component(exchange, component.group(1), component.group(2));
        } else {
            notFound(exchange);
        }
    }

    private void draft(HttpExchange exchange, UUID id, String action) throws IOException {
        if (action == null && is(exchange, "GET")) {
            handle(exchange, () -> store.toJson(store.find(id).orElseThrow(() -> new IllegalArgumentException("No such draft"))));
        } else if ("/approve".equals(action) && is(exchange, "POST")) {
            // ?stub=realistic also switches the layer to its stub, with that reply delay.
            String query = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
            String profile = query.matches("(.*&)?stub=(fast|realistic|slow)(&.*)?") ? query.replaceAll(".*stub=(fast|realistic|slow).*", "$1") : null;
            handle(exchange, () -> profile == null ? stubs.approve(id) : stubs.approveAndStub(id, profile));
        } else if ("/discard".equals(action) && is(exchange, "POST")) {
            handle(exchange, () -> {
                if (!store.decide(id, "DISCARDED")) {
                    throw new IllegalStateException("Only a finished draft that has not been decided can be discarded");
                }
                return store.toJson(store.find(id).orElseThrow());
            });
        } else {
            respond(exchange, 405, Map.of("error", "Method not allowed"));
        }
    }

    private void component(HttpExchange exchange, String name, String action) throws IOException {
        if (action == null && is(exchange, "GET")) {
            handle(exchange, () -> {
                ObjectNode current = stubs.current(name);
                ArrayNode drafts = current.putArray("drafts");
                for (StubStore.Draft d : store.recent(name, 10)) {
                    drafts.add(store.toJson(d));
                }
                return current;
            });
        } else if ("/drafts".equals(action) && is(exchange, "POST")) {
            handle(exchange, () -> store.toJson(agent.request(name, json(exchange).path("note").asText(""))));
        } else if ("/reset".equals(action) && is(exchange, "POST")) {
            handle(exchange, () -> stubs.reset(name));
        } else {
            respond(exchange, 405, Map.of("error", "Method not allowed"));
        }
    }
}
