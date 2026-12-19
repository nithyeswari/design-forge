package com.example.nftagent.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/**
 * The HTTP plumbing every route shares. Errors map to status codes in one place: a bad request
 * (IllegalArgumentException) is 400, a request that clashes with the current state
 * (IllegalStateException) is 409, anything else is 500.
 */
public final class Http {
    public static final ObjectMapper JSON = new ObjectMapper();
    public static final String UUID_PATTERN = "[0-9a-f-]{36}";
    private static final int MAX_BODY_BYTES = 4096;

    private Http() {
    }

    @FunctionalInterface
    public interface Action {
        Object run() throws Exception;
    }

    public static void handle(HttpExchange exchange, Action action) throws IOException {
        try {
            respond(exchange, 200, action.run());
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())));
        } catch (IllegalStateException e) {
            respond(exchange, 409, Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())));
        } catch (Exception e) {
            System.err.println("Request failed: " + e);
            respond(exchange, 500, Map.of("error", "The NFT agent could not complete the request: " + e.getMessage()));
        }
    }

    /** The request path without a trailing slash. */
    public static String path(HttpExchange exchange) {
        return exchange.getRequestURI().getPath().replaceAll("/+$", "");
    }

    public static boolean is(HttpExchange exchange, String method) {
        return exchange.getRequestMethod().equals(method);
    }

    public static String body(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Request body is too large");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    public static JsonNode json(HttpExchange exchange) throws IOException {
        return JSON.readTree(body(exchange));
    }

    /** The id between a prefix and a suffix, such as /nft/runs/{id}/stop. */
    public static UUID id(String path, String prefix, String suffix) {
        return UUID.fromString(path.substring(prefix.length(), path.length() - suffix.length()));
    }

    /** A UUID field, or null when it is missing or malformed. */
    public static UUID optionalId(JsonNode body, String field) {
        String id = body.path(field).asText("");
        return id.matches(UUID_PATTERN) ? UUID.fromString(id) : null;
    }

    public static void notFound(HttpExchange exchange) throws IOException {
        respond(exchange, 404, Map.of("error", "Not found"));
    }

    /** A file or zip. disposition, when set, makes the browser save it under that name. */
    public static void respondBytes(HttpExchange exchange, int status, String contentType, byte[] bytes, String disposition)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if (disposition != null) {
            exchange.getResponseHeaders().set("Content-Disposition", disposition);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    public static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
