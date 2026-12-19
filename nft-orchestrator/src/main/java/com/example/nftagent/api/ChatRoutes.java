package com.example.nftagent.api;

import static com.example.nftagent.api.Http.JSON;
import static com.example.nftagent.api.Http.UUID_PATTERN;
import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.id;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.json;
import static com.example.nftagent.api.Http.optionalId;
import static com.example.nftagent.api.Http.path;

import com.example.nftagent.orchestrator.Orchestrator;
import com.example.nftagent.platform.SourceCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

/** POST /nft/chat {"message", "chatId"}, GET /nft/chat/{id}, and GET /nft/code (which source the agents read). */
public final class ChatRoutes {
    private final Orchestrator orchestrator;
    private final SourceCode source;

    public ChatRoutes(Orchestrator orchestrator, SourceCode source) {
        this.orchestrator = orchestrator;
        this.source = source;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/chat", e -> handle(e, () -> {
            String path = path(e);
            if (path.equals("/nft/chat") && is(e, "POST")) {
                JsonNode body = json(e);
                return orchestrator.send(optionalId(body, "chatId"), body.path("message").asText(""));
            }
            if (path.matches("/nft/chat/" + UUID_PATTERN) && is(e, "GET")) {
                return orchestrator.history(id(path, "/nft/chat/", ""));
            }
            throw new IllegalArgumentException("Use POST /nft/chat or GET /nft/chat/{id}");
        }));
        server.createContext("/nft/code", e -> handle(e, () -> {
            ObjectNode code = JSON.createObjectNode();
            code.put("available", source.available());
            code.put("commit", source.commit());
            code.put("files", source.fileCount());
            return code;
        }));
    }
}
