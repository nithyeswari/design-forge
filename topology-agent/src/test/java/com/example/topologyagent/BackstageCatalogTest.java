package com.example.topologyagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BackstageCatalogTest {
    @Test
    void readsEveryPageAndKeepsOnlyTheSystemsOwnDependencies() throws Exception {
        List<String> queries = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/catalog/entities/by-query", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            queries.add(exchange.getRequestHeaders().getFirst("Authorization") + " " + query);
            byte[] body = (query.contains("cursor=next") ? """
                    {"items": [{"kind": "Resource", "metadata": {"name": "stock-db"}, "spec": {"type": "database"}}], "pageInfo": {}}"""
                    : """
                    {"items": [{"kind": "Component", "metadata": {"name": "orders", "title": "Orders: \\"v2\\"",
                      "annotations": {"dt-payments/failure-target": "orders"}},
                      "spec": {"dependsOn": ["resource:default/stock-db", "component:default/elsewhere"]}}],
                     "pageInfo": {"nextCursor": "next"}}""").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            List<CatalogEntity> entities = CatalogParser.parse(BackstageCatalog.load(url, "secret", "shop"), null);

            assertEquals(List.of("orders", "stock-db"), entities.stream().map(CatalogEntity::name).toList());
            assertEquals(List.of("stock-db"), entities.get(0).dependsOn());
            assertEquals("Orders: \"v2\"", entities.get(0).title());
            assertEquals(java.util.Set.of("orders"), Components.from(entities).workloads().keySet());
            assertEquals(2, queries.size());
            assertTrue(queries.get(0).startsWith("Bearer secret ") && queries.get(0).contains("system:default/shop"), queries.get(0));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refusesASystemNameThatCouldChangeTheFilter() {
        assertThrows(IllegalArgumentException.class, () -> BackstageCatalog.load("http://x", "t", "shop,kind=api"));
    }
}
