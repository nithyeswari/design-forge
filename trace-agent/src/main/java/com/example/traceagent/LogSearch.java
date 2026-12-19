package com.example.traceagent;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The Log search page: searches the services' logs in Dynatrace, with no model involved.
 * GET /logs/search?q=&service=&level=&range=&limit= and GET /logs/services.
 * The query is built only from checked values: the time range, level and limit come from fixed
 * lists, the service must be a plain name, and the search text loses quotes and backslashes, so
 * nothing typed can change the query.
 */
final class LogSearch {
    static final Map<String, String> RANGES = Map.of("15m", "15m", "1h", "1h", "6h", "6h", "24h", "24h", "72h", "72h");
    static final Map<String, String> LEVELS = Map.of(
            "problems", "in(loglevel, {\"ERROR\", \"WARN\", \"SEVERE\", \"WARNING\"})",
            "error", "in(loglevel, {\"ERROR\", \"SEVERE\"})",
            "warn", "in(loglevel, {\"WARN\", \"WARNING\"})",
            "info", "loglevel == \"INFO\"");
    private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9._-]{1,80}");
    private static final int MAX_TEXT = 200;
    private static final int MAX_LIMIT = 1000;

    private final DynatraceClient dynatrace;

    LogSearch(DynatraceClient dynatrace) {
        this.dynatrace = dynatrace;
    }

    void handle(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            Main.respond(exchange, 405, Map.of("error", "Use GET"));
            return;
        }
        String path = exchange.getRequestURI().getPath().replaceAll("/+$", "");
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        try {
            if (path.equals("/logs/search")) {
                String dql = dql(query.get("q"), query.get("service"), query.get("level"), query.getOrDefault("range", "1h"),
                        query.getOrDefault("limit", "200"));
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("query", dql);
                result.put("records", dynatrace.query(dql));
                Main.respond(exchange, 200, result);
            } else if (path.equals("/logs/services")) {
                List<String> services = new ArrayList<>();
                for (Map<String, Object> row : dynatrace.query("""
                        fetch logs, from:now()-24h
                        | filter isNotNull(service.name)
                        | summarize lines = count(), by:{service.name}
                        | sort lines desc
                        | limit 50""")) {
                    services.add(String.valueOf(row.get("service.name")));
                }
                Main.respond(exchange, 200, Map.of("services", services));
            } else {
                Main.respond(exchange, 404, Map.of("error", "Not found"));
            }
        } catch (IllegalArgumentException e) {
            Main.respond(exchange, 400, Map.of("error", e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Main.respond(exchange, 502, Map.of("error", "The search was interrupted"));
        } catch (IOException e) {
            Main.respond(exchange, 502, Map.of("error", "Dynatrace could not run the search: " + e.getMessage()));
        }
    }

    /** The DQL for a search, from checked values only. */
    static String dql(String text, String service, String level, String range, String limit) {
        String window = RANGES.get(range);
        if (window == null) {
            throw new IllegalArgumentException("range must be one of 15m, 1h, 6h, 24h or 72h");
        }
        int lines;
        try {
            lines = Math.max(1, Math.min(Integer.parseInt(limit), MAX_LIMIT));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("limit must be a number");
        }
        StringBuilder dql = new StringBuilder("fetch logs, from:now()-").append(window).append("\n| filter isNotNull(service.name)");
        if (service != null && !service.isBlank()) {
            if (!SERVICE.matcher(service).matches()) {
                throw new IllegalArgumentException("Not a service name: " + service);
            }
            dql.append("\n| filter service.name == \"").append(service).append('"');
        }
        if (level != null && !level.isBlank() && !"all".equals(level)) {
            String condition = LEVELS.get(level);
            if (condition == null) {
                throw new IllegalArgumentException("level must be all, problems, error, warn or info");
            }
            dql.append("\n| filter ").append(condition);
        }
        String clean = clean(text);
        if (!clean.isEmpty()) {
            if (clean.matches("[0-9a-fA-F]{32}")) {
                dql.append("\n| filter trace_id == \"").append(clean.toLowerCase()).append('"');
            } else {
                dql.append("\n| filter contains(content, \"").append(clean).append("\", caseSensitive: false)");
            }
        }
        dql.append("\n| fields timestamp, service.name, loglevel, content, trace_id\n| sort timestamp desc\n| limit ").append(lines);
        return dql.toString();
    }

    /** The search text without quotes, backslashes or control characters, so it stays one string. */
    static String clean(String text) {
        if (text == null) {
            return "";
        }
        String clean = text.replaceAll("[\"\\\\\\p{Cntrl}]", " ").strip();
        return clean.length() > MAX_TEXT ? clean.substring(0, MAX_TEXT) : clean;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> values = new HashMap<>();
        if (raw == null) {
            return values;
        }
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                values.put(part.substring(0, eq), URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return values;
    }
}
