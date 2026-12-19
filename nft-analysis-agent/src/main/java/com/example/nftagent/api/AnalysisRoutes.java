package com.example.nftagent.api;

import static com.example.nftagent.api.Http.UUID_PATTERN;

import com.example.nftagent.analysis.Analyst;
import com.example.nftagent.runs.RunStore;
import com.sun.net.httpserver.HttpServer;
import java.util.UUID;

/** POST /nft/runs/{id}/analyse: the Analyse again button, a paid Claude call. */
public final class AnalysisRoutes {
    private final RunStore store;
    private final Analyst analyst;

    public AnalysisRoutes(RunStore store, Analyst analyst) {
        this.store = store;
        this.analyst = analyst;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/runs", exchange -> {
            String path = Http.path(exchange);
            if (path.matches("/nft/runs/" + UUID_PATTERN + "/analyse") && Http.is(exchange, "POST")) {
                Http.handle(exchange, () -> {
                    UUID id = Http.id(path, "/nft/runs/", "/analyse");
                    analyst.requestNow(id);
                    return store.toJson(store.find(id).orElseThrow());
                });
            } else {
                Http.notFound(exchange);
            }
        });
    }
}
