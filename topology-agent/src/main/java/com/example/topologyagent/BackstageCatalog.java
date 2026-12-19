package com.example.topologyagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads the system's components from Backstage's catalog plugin at start-up, so the graph is the
 * one people already keep there. An entity is only shown, unless it has the
 * dt-payments/failure-target annotation; the agent's Kubernetes Role limits what it can really change.
 */
final class BackstageCatalog {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE = 100;
    private static final int MAX_PAGES = 5;

    private BackstageCatalog() {
    }

    /** @param system the catalog system whose Components and Resources to read, such as shop */
    static String load(String baseUrl, String token, String system) throws IOException, InterruptedException {
        if (!system.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}")) {
            throw new IllegalArgumentException("BACKSTAGE_SYSTEM is not a system name: " + system);
        }
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        // relations.partOf is always a full reference, however the entity wrote spec.system.
        String first = "filter=" + encode("kind=component,relations.partOf=system:default/" + system)
                + "&filter=" + encode("kind=resource,relations.partOf=system:default/" + system);
        List<JsonNode> entities = new ArrayList<>();
        String query = first;
        for (int page = 0; query != null && page < MAX_PAGES; page++) {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/api/catalog/entities/by-query?limit=" + PAGE + "&" + query))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IOException("The Backstage catalog returned HTTP " + response.statusCode());
            }
            JsonNode body = JSON.readTree(response.body());
            body.path("items").forEach(entities::add);
            String cursor = body.path("pageInfo").path("nextCursor").asText("");
            query = cursor.isEmpty() ? null : "cursor=" + encode(cursor);
        }
        return definition(entities);
    }

    /**
     * The entities as a definition {@link CatalogParser} reads: JSON documents are valid YAML.
     * Dependencies outside the system are left out, because the graph has no node for them.
     */
    static String definition(List<JsonNode> entities) {
        Set<String> names = new HashSet<>();
        entities.forEach(entity -> names.add(entity.path("metadata").path("name").asText()));
        var text = new StringBuilder();
        for (JsonNode entity : entities) {
            ObjectNode document = JSON.createObjectNode();
            document.put("kind", entity.path("kind").asText());
            ObjectNode metadata = document.putObject("metadata");
            for (String field : List.of("name", "title", "annotations")) {
                if (entity.path("metadata").has(field)) {
                    metadata.set(field, entity.path("metadata").get(field));
                }
            }
            ArrayNode dependsOn = document.putObject("spec").putArray("dependsOn");
            for (JsonNode reference : entity.path("spec").path("dependsOn")) {
                String name = reference.asText();
                name = name.substring(name.lastIndexOf('/') + 1);
                name = name.substring(name.lastIndexOf(':') + 1);
                if (names.contains(name)) {
                    dependsOn.add(reference);
                }
            }
            text.append("---\n").append(document).append('\n');
        }
        return text.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
