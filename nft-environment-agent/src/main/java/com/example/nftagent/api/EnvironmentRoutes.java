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

import com.example.nftagent.environment.BookingStore;
import com.example.nftagent.environment.Environment;
import com.example.nftagent.environment.EnvironmentAgent;
import com.example.nftagent.environment.Slots;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * The shared environment and its bookings: GET /nft/environment, POST /nft/environment/ask
 * {"question"} (a paid Claude call), GET /nft/slots?minutes=, GET /nft/bookings, POST /nft/bookings
 * and POST /nft/bookings/{id}/cancel.
 */
public final class EnvironmentRoutes {
    private final Environment environment;
    private final EnvironmentAgent agent;
    private final BookingStore bookings;

    public EnvironmentRoutes(Environment environment, EnvironmentAgent agent, BookingStore bookings) {
        this.environment = environment;
        this.agent = agent;
        this.bookings = bookings;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/environment", this::environment);
        server.createContext("/nft/bookings", this::bookings);
        server.createContext("/nft/slots", e -> handle(e, () -> slots(e)));
    }

    private void environment(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        if (path.equals("/nft/environment") && is(exchange, "GET")) {
            handle(exchange, environment::snapshot);
        } else if (path.equals("/nft/environment/ask") && is(exchange, "POST")) {
            handle(exchange, () -> agent.ask(json(exchange).path("question").asText("")));
        } else {
            notFound(exchange);
        }
    }

    private ArrayNode slots(HttpExchange exchange) throws Exception {
        int minutes = 60;
        String query = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
        for (String part : query.split("&")) {
            if (part.startsWith("minutes=")) {
                minutes = Integer.parseInt(part.substring("minutes=".length()));
            }
        }
        ArrayNode slots = JSON.createArrayNode();
        for (Slots.Slot slot : Slots.free(environment.allBusy(), Instant.now(),
                Duration.ofMinutes(Math.max(15, Math.min(minutes, 540))), Duration.ofDays(7), 5)) {
            slots.addObject().put("start", slot.start().toString()).put("end", slot.end().toString());
        }
        return slots;
    }

    private void bookings(HttpExchange exchange) throws IOException {
        String path = path(exchange);
        if (path.equals("/nft/bookings") && is(exchange, "GET")) {
            handle(exchange, () -> {
                ArrayNode list = JSON.createArrayNode();
                for (BookingStore.Booking booking : bookings.from(Instant.now().minus(Duration.ofDays(2)), 100)) {
                    list.add(bookings.toJson(booking));
                }
                return list;
            });
        } else if (path.equals("/nft/bookings") && is(exchange, "POST")) {
            handle(exchange, () -> {
                JsonNode body = json(exchange);
                Instant start;
                try {
                    start = Instant.parse(body.path("start").asText(""));
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("start must be an ISO time, such as 2026-11-08T18:00:00Z");
                }
                return bookings.toJson(environment.book(body.path("purpose").asText("NFT"),
                        body.path("title").asText(""), body.path("owner").asText(""), start,
                        body.path("minutes").asInt(0), body.path("testType").asText(null),
                        body.path("vus").isInt() ? body.path("vus").asInt() : null, optionalId(body, "designId")));
            });
        } else if (path.matches("/nft/bookings/" + UUID_PATTERN + "/cancel") && is(exchange, "POST")) {
            handle(exchange, () -> {
                UUID id = id(path, "/nft/bookings/", "/cancel");
                bookings.cancel(id);
                return bookings.toJson(bookings.find(id).orElseThrow());
            });
        } else {
            notFound(exchange);
        }
    }
}
