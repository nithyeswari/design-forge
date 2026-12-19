package com.example.topologyagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The responses a stub can give, and the ones a person chose. Each stub rule is one response for
 * its endpoint; the rules come from the component's code. A chosen response is an extra rule at
 * priority 1, which no ordinary rule uses, so it wins for that endpoint until it is cleared or the
 * stub stops.
 */
final class StubResponses {
    static final ObjectMapper JSON = new ObjectMapper();
    static final int CHOSEN_PRIORITY = 1;
    static final String CHOSEN_MARK = "chosen";
    private static final List<String> URL_KEYS = List.of("url", "urlPath", "urlPattern", "urlPathPattern");
    private static final int MAX_CHOICES = 20;
    private static final int MAX_BODY = 4000;

    /** One choice: an endpoint, and a rule's name, a custom status and body, or neither to clear it. */
    record Choice(String endpoint, String rule, Integer status, String body) {
        boolean clears() {
            return (rule == null || rule.isBlank()) && status == null;
        }
    }

    private StubResponses() {
    }

    /** Rules saved in a stub's ConfigMap, one file or several, as one mappings list. */
    static JsonNode fromConfigMap(Map<String, String> data) throws JsonProcessingException {
        ObjectNode rules = JSON.createObjectNode();
        ArrayNode mappings = rules.putArray("mappings");
        for (String file : data.values()) {
            JsonNode parsed = JSON.readTree(file);
            if (parsed.has("mappings")) {
                parsed.path("mappings").forEach(mappings::add);
            } else if (parsed.isObject()) {
                mappings.add(parsed);
            }
        }
        return rules;
    }

    /** "POST /system/authorize", from a rule's method and URL. */
    static String endpoint(JsonNode mapping) {
        JsonNode request = mapping.path("request");
        String url = URL_KEYS.stream().filter(request::has).map(k -> request.path(k).asText()).findFirst().orElse("(any URL)");
        return request.path("method").asText("ANY") + " " + url;
    }

    static boolean chosen(JsonNode mapping) {
        return CHOSEN_MARK.equals(mapping.path("metadata").path("dt-payments").asText());
    }

    /** Endpoint by endpoint: every response the rules give, and the one chosen now, if any. */
    static ObjectNode options(JsonNode rules) {
        Map<String, ObjectNode> endpoints = new LinkedHashMap<>();
        List<JsonNode> chosen = new ArrayList<>();
        for (JsonNode mapping : rules.path("mappings")) {
            if (chosen(mapping)) {
                chosen.add(mapping);
                continue;
            }
            String key = endpoint(mapping);
            ObjectNode endpoint = endpoints.computeIfAbsent(key, k -> {
                ObjectNode node = JSON.createObjectNode();
                node.put("endpoint", k);
                node.putArray("responses");
                node.putNull("chosen");
                return node;
            });
            ObjectNode option = ((ArrayNode) endpoint.path("responses")).addObject();
            option.put("rule", mapping.path("name").asText(""));
            describe(option, mapping.path("response"));
            option.put("when", when(mapping.path("request")));
        }
        for (JsonNode mapping : chosen) {
            ObjectNode endpoint = endpoints.get(endpoint(mapping));
            if (endpoint != null) {
                ObjectNode pick = JSON.createObjectNode();
                pick.put("rule", mapping.path("metadata").path("rule").asText(null));
                describe(pick, mapping.path("response"));
                endpoint.set("chosen", pick);
            }
        }
        ObjectNode result = JSON.createObjectNode();
        ArrayNode list = result.putArray("endpoints");
        endpoints.values().forEach(list::add);
        return result;
    }

    /** Lines such as "POST /system/authorize: Fraud suspected (402)" for the chosen responses. */
    static List<String> describeChosen(JsonNode rules) {
        List<String> lines = new ArrayList<>();
        if (rules == null) {
            return lines;
        }
        for (JsonNode mapping : rules.path("mappings")) {
            if (chosen(mapping)) {
                String rule = mapping.path("metadata").path("rule").asText("");
                JsonNode response = mapping.path("response");
                lines.add(endpoint(mapping) + ": " + (rule.isEmpty() || rule.equals("custom") ? "custom" : rule)
                        + " (" + response.path("status").asText("fault") + ")");
            }
        }
        return lines;
    }

    static List<Choice> choices(JsonNode array) {
        if (!array.isArray()) {
            throw new IllegalArgumentException("responses must be a list");
        }
        if (array.size() > MAX_CHOICES) {
            throw new IllegalArgumentException("Choose at most " + MAX_CHOICES + " responses");
        }
        List<Choice> choices = new ArrayList<>();
        for (JsonNode item : array) {
            String endpoint = item.path("endpoint").asText("");
            if (endpoint.isBlank()) {
                throw new IllegalArgumentException("Each response needs its endpoint, such as POST /system/authorize");
            }
            Integer status = item.path("status").isInt() ? item.path("status").asInt() : null;
            if (status != null && (status < 100 || status > 599)) {
                throw new IllegalArgumentException("A status must be between 100 and 599");
            }
            String body = item.path("body").isTextual() ? item.path("body").asText() : null;
            if (body != null && body.length() > MAX_BODY) {
                throw new IllegalArgumentException("Keep a response body under " + MAX_BODY + " characters");
            }
            String rule = item.path("rule").isTextual() ? item.path("rule").asText() : null;
            choices.add(new Choice(endpoint, rule, status, body));
        }
        return choices;
    }

    /** Stable per component and endpoint, so a new choice replaces the old one. */
    static String chosenId(String component, String endpoint) {
        return UUID.nameUUIDFromBytes(("dt-payments:" + component + ":" + endpoint).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** The rule that makes the choice win, or null to go back to the ordinary rules. */
    static ObjectNode chosenMapping(String component, Choice choice, JsonNode rules) {
        if (choice.clears()) {
            return null;
        }
        JsonNode template = null;
        JsonNode picked = null;
        for (JsonNode mapping : rules.path("mappings")) {
            if (chosen(mapping) || !endpoint(mapping).equals(choice.endpoint())) {
                continue;
            }
            template = template == null ? mapping : template;
            if (choice.rule() != null && choice.rule().equals(mapping.path("name").asText())) {
                picked = mapping;
            }
        }
        if (template == null) {
            throw new IllegalArgumentException("The stub has no rules for " + choice.endpoint());
        }
        ObjectNode response;
        String rule;
        if (choice.status() != null) {
            response = JSON.createObjectNode();
            response.put("status", choice.status());
            String body = choice.body() == null ? "" : choice.body();
            response.put("body", body);
            String trimmed = body.strip();
            response.putObject("headers").put("Content-Type",
                    trimmed.startsWith("{") || trimmed.startsWith("[") ? "application/json" : "text/plain");
            rule = "custom";
        } else {
            if (picked == null) {
                throw new IllegalArgumentException(choice.endpoint() + " has no response called " + choice.rule());
            }
            response = picked.path("response").deepCopy();
            rule = choice.rule();
        }
        ObjectNode mapping = JSON.createObjectNode();
        mapping.put("id", chosenId(component, choice.endpoint()));
        mapping.put("name", "Chosen: " + (rule.equals("custom") ? "custom " + choice.status() : rule));
        mapping.put("priority", CHOSEN_PRIORITY);
        ObjectNode request = mapping.putObject("request");
        JsonNode original = template.path("request");
        request.put("method", original.path("method").asText("ANY"));
        for (String key : URL_KEYS) {
            if (original.has(key)) {
                request.set(key, original.path(key));
                break;
            }
        }
        mapping.set("response", response);
        mapping.putObject("metadata").put("dt-payments", CHOSEN_MARK).put("rule", rule);
        return mapping;
    }

    private static void describe(ObjectNode option, JsonNode response) {
        if (response.has("fault")) {
            option.put("status", 0);
            option.put("fault", response.path("fault").asText());
        } else {
            option.put("status", response.path("status").asInt(200));
        }
        String body = response.has("body") ? response.path("body").asText()
                : response.has("jsonBody") ? response.path("jsonBody").toString() : "";
        option.put("body", body.length() > 300 ? body.substring(0, 300) + "..." : body);
        if (response.has("fixedDelayMilliseconds")) {
            option.put("delayMs", response.path("fixedDelayMilliseconds").asInt());
        }
    }

    private static String when(JsonNode request) {
        List<String> conditions = new ArrayList<>();
        request.path("bodyPatterns").forEach(p -> p.fields().forEachRemaining(f -> conditions.add(f.getValue().asText())));
        request.path("headers").fieldNames().forEachRemaining(h -> conditions.add("header " + h));
        request.path("queryParameters").fieldNames().forEachRemaining(q -> conditions.add("query " + q));
        return conditions.isEmpty() ? "any other request" : String.join("; ", conditions);
    }
}
