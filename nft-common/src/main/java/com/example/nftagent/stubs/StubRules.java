package com.example.nftagent.stubs;

import com.example.nftagent.platform.Endpoints;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks WireMock stub rules against the component's code, in plain code. The agent drafts the
 * rules; this decides whether they can be approved. Problems block approval, warnings do not.
 */
public final class StubRules {
    static final int MAX_RULES = 30;
    static final int MAX_CHARS = 64 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "ANY");
    private static final List<String> URL_KEYS = List.of("url", "urlPath", "urlPattern", "urlPathPattern");
    /** Rules that would forward traffic, read files or call out are never allowed. */
    private static final Set<String> FORBIDDEN = Set.of("proxyBaseUrl", "proxyUrlPrefixToRemove", "postServeActions",
            "serveEventListeners", "bodyFileName", "webhook");
    private static final Set<String> FAULTS = Set.of("CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE",
            "MALFORMED_RESPONSE_CHUNK", "RANDOM_DATA_THEN_CLOSE");
    private static final ObjectMapper JSON = new ObjectMapper();

    private StubRules() {
    }

    /** Returns ok, problems, warnings, a checks list for the page, and the rules as table rows. */
    public static ObjectNode check(JsonNode rules, List<Endpoints.Endpoint> served, Set<String> caseLabels) {
        List<String> problems = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, String> checks = new LinkedHashMap<>();
        List<String> outside = new ArrayList<>();
        Set<String> covered = new LinkedHashSet<>();
        Set<String> defaults = new LinkedHashSet<>();

        JsonNode mappings = rules == null ? null : rules.path("mappings");
        if (rules == null || !rules.isObject() || !mappings.isArray()) {
            problems.add("The rules must be a JSON object with a mappings list");
        } else if (mappings.isEmpty()) {
            problems.add("There are no rules");
        } else if (mappings.size() > MAX_RULES) {
            problems.add("Too many rules: the limit is " + MAX_RULES);
        } else if (rules.toString().length() > MAX_CHARS) {
            problems.add("The rules are too large: the limit is " + MAX_CHARS / 1024 + " KB");
        } else {
            Set<String> forbidden = new LinkedHashSet<>();
            findForbidden(rules, forbidden);
            for (String key : forbidden) {
                problems.add("Rules may not use " + key + ": stubs must not forward traffic, read files or call out");
            }
            int index = 0;
            for (JsonNode mapping : mappings) {
                index++;
                String label = mapping.path("name").asText("Rule " + index);
                JsonNode request = mapping.path("request");
                JsonNode response = mapping.path("response");
                if (!request.isObject() || !response.isObject()) {
                    problems.add(label + ": needs a request and a response");
                    continue;
                }
                String method = request.path("method").asText("");
                if (!METHODS.contains(method)) {
                    problems.add(label + ": method must be one of " + METHODS);
                }
                List<String> urlKeys = URL_KEYS.stream().filter(request::has).toList();
                if (urlKeys.size() != 1) {
                    problems.add(label + ": name exactly one of url, urlPath, urlPattern or urlPathPattern");
                    continue;
                }
                if (mapping.path("priority").asInt(5) <= 1) {
                    problems.add(label + ": priority 1 is kept for responses chosen on the Topology page; use 2 or more");
                }
                String fault = response.path("fault").asText("");
                if (!fault.isEmpty() && !FAULTS.contains(fault)) {
                    problems.add(label + ": unknown fault " + fault);
                }
                int status = response.path("status").asInt(0);
                if (fault.isEmpty() && (status < 100 || status > 599)) {
                    problems.add(label + ": the response needs a status between 100 and 599");
                }
                String urlKey = urlKeys.get(0);
                String url = request.path(urlKey).asText("");
                boolean pattern = urlKey.endsWith("Pattern");
                Endpoints.Endpoint match = null;
                for (Endpoints.Endpoint endpoint : served) {
                    boolean methodOk = method.equals("ANY") || method.equals(endpoint.method());
                    boolean pathOk = pattern ? endpoint.path().matches(safeRegex(url)) : endpoint.path().equals(stripQuery(url));
                    if (methodOk && pathOk) {
                        match = endpoint;
                        break;
                    }
                }
                if (match == null) {
                    outside.add(label + " (" + method + " " + url + ")");
                    continue;
                }
                String key = match.method() + " " + match.path();
                covered.add(key);
                boolean conditional = request.has("bodyPatterns") || request.has("headers")
                        || request.has("queryParameters") || request.has("cookies");
                if (!conditional) {
                    defaults.add(key);
                }
            }
        }

        int structural = problems.size();
        if (served.isEmpty()) {
            warnings.add("No served endpoints were found in the component's code, so the rules could not be compared with it");
        }
        for (String rule : outside) {
            problems.add(rule + " is not an endpoint the component serves in its code");
        }
        List<String> missing = new ArrayList<>();
        List<String> noDefault = new ArrayList<>();
        for (Endpoints.Endpoint endpoint : served) {
            String key = endpoint.method() + " " + endpoint.path();
            if (!covered.contains(key)) {
                missing.add(key);
            } else if (!defaults.contains(key)) {
                noDefault.add(key);
            }
        }
        for (String endpoint : missing) {
            problems.add("No rule for " + endpoint + ", which the code serves");
        }
        for (String endpoint : noDefault) {
            warnings.add("No default rule for " + endpoint + ": requests that match no condition get a 404 from the stub");
        }
        String text = rules == null ? "" : rules.toString();
        List<String> unhandled = caseLabels.stream().filter(label -> !text.contains(label)).toList();
        if (!unhandled.isEmpty()) {
            warnings.add("The code treats these values specially but no rule mentions them: " + String.join(", ", unhandled));
        }

        checks.put("Valid, safe WireMock rules", structural == 0 ? "" : structural + " problem" + (structural == 1 ? "" : "s"));
        checks.put("Every rule matches an endpoint in the code", outside.isEmpty() ? "" : outside.size() + " do not");
        checks.put("Every endpoint in the code has a rule", missing.isEmpty() ? "" : String.join(", ", missing) + " missing");
        checks.put("Every endpoint has a default reply", noDefault.isEmpty() ? "" : String.join(", ", noDefault));
        checks.put("Covers the values the code handles", unhandled.isEmpty() ? "" : String.join(", ", unhandled) + " not covered");

        ObjectNode result = JSON.createObjectNode();
        result.put("ok", problems.isEmpty());
        result.set("problems", JSON.valueToTree(problems));
        result.set("warnings", JSON.valueToTree(warnings));
        ArrayNode list = result.putArray("checks");
        checks.forEach((name, detail) -> list.addObject().put("name", name).put("ok", detail.isEmpty()).put("detail", detail));
        result.set("endpoints", JSON.valueToTree(served.stream().map(Endpoints.Endpoint::describe).toList()));
        return result;
    }

    /** One row per rule, for the page: name, method, URL, condition, status, body and delay. */
    public static ArrayNode rows(JsonNode rules) {
        ArrayNode rows = JSON.createArrayNode();
        if (rules == null) {
            return rows;
        }
        for (JsonNode mapping : rules.path("mappings")) {
            JsonNode request = mapping.path("request");
            JsonNode response = mapping.path("response");
            String url = URL_KEYS.stream().filter(request::has).map(k -> request.path(k).asText()).findFirst().orElse("");
            List<String> conditions = new ArrayList<>();
            request.path("bodyPatterns").forEach(p -> p.fields().forEachRemaining(f -> conditions.add("body " + f.getKey() + " " + f.getValue().asText())));
            request.path("headers").fields().forEachRemaining(f -> conditions.add("header " + f.getKey()));
            request.path("queryParameters").fields().forEachRemaining(f -> conditions.add("query " + f.getKey()));
            ObjectNode row = rows.addObject();
            row.put("name", mapping.path("name").asText(""));
            row.put("method", request.path("method").asText(""));
            row.put("url", url);
            row.put("when", conditions.isEmpty() ? "any other request" : String.join("; ", conditions));
            row.put("priority", mapping.path("priority").asInt(5));
            row.put("status", response.has("fault") ? response.path("fault").asText() : response.path("status").asText(""));
            String body = response.has("body") ? response.path("body").asText()
                    : response.has("jsonBody") ? response.path("jsonBody").toString() : "";
            row.put("body", body.length() > 120 ? body.substring(0, 120) + "..." : body);
            if (response.has("fixedDelayMilliseconds")) {
                row.put("delayMs", response.path("fixedDelayMilliseconds").asInt());
            }
        }
        return rows;
    }

    /** Rules added, removed and changed between two versions, matched by name. */
    public static ObjectNode diff(JsonNode current, JsonNode draft) {
        Map<String, JsonNode> before = byName(current);
        Map<String, JsonNode> after = byName(draft);
        ObjectNode diff = JSON.createObjectNode();
        ArrayNode added = diff.putArray("added");
        ArrayNode removed = diff.putArray("removed");
        ArrayNode changed = diff.putArray("changed");
        after.forEach((name, rule) -> {
            if (!before.containsKey(name)) {
                added.add(name);
            } else if (!before.get(name).equals(rule)) {
                changed.add(name);
            }
        });
        before.keySet().stream().filter(name -> !after.containsKey(name)).forEach(removed::add);
        return diff;
    }

    private static Map<String, JsonNode> byName(JsonNode rules) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        if (rules != null) {
            int index = 0;
            for (JsonNode mapping : rules.path("mappings")) {
                index++;
                map.put(mapping.path("name").asText("Rule " + index), mapping);
            }
        }
        return map;
    }

    private static void findForbidden(JsonNode node, Set<String> found) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (FORBIDDEN.contains(field.getKey())) {
                    found.add(field.getKey());
                }
                findForbidden(field.getValue(), found);
            }
        } else if (node.isArray()) {
            node.forEach(child -> findForbidden(child, found));
        }
    }

    private static String stripQuery(String url) {
        int query = url.indexOf('?');
        return query < 0 ? url : url.substring(0, query);
    }

    /** A pattern the model wrote; an invalid one matches nothing. */
    private static String safeRegex(String pattern) {
        try {
            java.util.regex.Pattern.compile(pattern);
            return pattern;
        } catch (java.util.regex.PatternSyntaxException e) {
            return "(?!)";
        }
    }
}
