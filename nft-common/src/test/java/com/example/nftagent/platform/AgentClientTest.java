package com.example.nftagent.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class AgentClientTest {
    @Test
    void errorsKeepTheMeaningTheyHadInsideOneService() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int status = Integer.parseInt(exchange.getRequestURI().getPath().substring(1));
            byte[] body = "{\"id\": \"x\", \"error\": \"why\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new AgentClient("http://127.0.0.1:" + server.getAddress().getPort() + "/", Duration.ofSeconds(5));
            var body = new ObjectMapper().createObjectNode();
            assertEquals("x", client.post("/200", body).path("id").asText());
            assertEquals("why", assertThrows(IllegalArgumentException.class, () -> client.post("/400", body)).getMessage());
            assertEquals("why", assertThrows(IllegalStateException.class, () -> client.post("/409", body)).getMessage());
            assertThrows(IOException.class, () -> client.post("/500", body));
        } finally {
            server.stop(0);
        }
    }
}
