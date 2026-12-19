package com.example.nftagent.compare;

import com.example.nftagent.api.Http;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;
import java.util.UUID;

/** Explains why two finished runs differ: POST /nft/compare {"a": run id, "b": run id}. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        var comparer = new Comparer(services.runs(), services.analysisTools(), services.ai());

        HttpServer server = Services.server();
        server.createContext("/nft/compare", exchange -> Http.handle(exchange, () -> {
            if (!Http.is(exchange, "POST")) {
                throw new IllegalArgumentException("Use POST with {\"a\": run id, \"b\": run id}");
            }
            var body = Http.json(exchange);
            return comparer.explain(UUID.fromString(body.path("a").asText("")), UUID.fromString(body.path("b").asText("")));
        }));
        server.start();
        System.out.println("nft-compare-agent listening on 8080");
    }
}
