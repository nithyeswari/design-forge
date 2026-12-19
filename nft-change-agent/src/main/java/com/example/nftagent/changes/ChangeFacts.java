package com.example.nftagent.changes;

import com.example.nftagent.platform.Endpoints;
import com.example.nftagent.platform.Guardrails;
import com.example.nftagent.platform.SourceCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * What changed between two versions, worked out in code so it is exact and the same every time:
 * which files changed, which component of the Backstage catalog owns each one, which endpoints and
 * special values each component gained or lost, and a minimum risk. The Change agent explains
 * these facts; it cannot change them.
 */
public final class ChangeFacts {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final List<String> RISKS = List.of("low", "medium", "high");

    /** One file in GitHub's compare result. */
    public record ChangedFile(String path, String status, int additions, int deletions, String patch) {
    }

    /** One catalog component and the repo paths its code is in. A path ending in / is a folder. */
    public record Component(String name, String target, boolean stubbable, List<String> paths) {
        boolean owns(String file) {
            return paths.stream().anyMatch(p -> p.endsWith("/") ? file.startsWith(p) : file.equals(p));
        }

        List<String> files() {
            return paths.stream().filter(p -> !p.endsWith("/")).toList();
        }
    }

    private ChangeFacts() {
    }

    /** The files from GitHub's compare API. */
    public static List<ChangedFile> fromCompare(JsonNode compare) {
        List<ChangedFile> files = new ArrayList<>();
        for (JsonNode file : compare.path("files")) {
            files.add(new ChangedFile(file.path("filename").asText(), file.path("status").asText(),
                    file.path("additions").asInt(), file.path("deletions").asInt(), file.path("patch").asText("")));
        }
        return files;
    }

    /** The components and their code from the live topology, which topology-agent reads from the catalog. */
    public static List<Component> fromTopology(JsonNode view) {
        List<Component> components = new ArrayList<>();
        for (JsonNode node : view.path("nodes")) {
            List<String> paths = new ArrayList<>();
            node.path("source").forEach(p -> paths.add(p.asText()));
            String target = node.path("failureTarget").isNull() ? null : node.path("failureTarget").asText(null);
            components.add(new Component(node.path("name").asText(), target, node.path("stubbable").asBoolean(), paths));
        }
        return components;
    }

    public static ObjectNode build(String from, String to, List<ChangedFile> files, List<Component> components,
                                   SourceCode before, SourceCode after) {
        ObjectNode facts = JSON.createObjectNode();
        facts.put("from", from);
        facts.put("to", to);
        facts.put("totalFiles", files.size());

        ArrayNode fileRows = facts.putArray("files");
        Set<String> areas = new LinkedHashSet<>();
        ArrayNode suspicious = facts.putArray("suspicious");
        ArrayNode quoted = facts.putArray("quotedInReports");
        for (ChangedFile file : files) {
            ObjectNode row = fileRows.addObject();
            row.put("path", file.path());
            row.put("status", file.status());
            row.put("additions", file.additions());
            row.put("deletions", file.deletions());
            ArrayNode owners = row.putArray("components");
            components.stream().filter(c -> c.owns(file.path())).forEach(c -> owners.add(c.name()));
            String area = area(file.path(), !owners.isEmpty());
            row.put("area", area);
            areas.add(area);
            // Only added lines can carry new instructions.
            List<String> phrases = Guardrails.injectionPhrases(addedLines(file.patch()));
            if (!phrases.isEmpty() && isAgentReport(file.path())) {
                // Change and run reports quote the suspicious text they found, by design. Counting
                // those quotes would flag every later change, so they are listed but do not raise the risk.
                quoted.addObject().put("path", file.path()).set("phrases", JSON.valueToTree(phrases));
            } else if (!phrases.isEmpty()) {
                suspicious.addObject().put("path", file.path()).set("phrases", JSON.valueToTree(phrases));
            }
        }
        facts.set("areas", JSON.valueToTree(areas));

        List<String> reasons = new ArrayList<>();
        int risk = 0;
        ArrayNode changedComponents = facts.putArray("components");
        for (Component component : components) {
            List<String> touched = files.stream().map(ChangedFile::path).filter(component::owns).toList();
            if (touched.isEmpty()) {
                continue;
            }
            ObjectNode row = changedComponents.addObject();
            row.put("name", component.name());
            row.put("target", component.target());
            row.put("stubbable", component.stubbable());
            row.set("files", JSON.valueToTree(touched));
            Set<String> endpointsBefore = endpoints(before, component.files());
            Set<String> endpointsAfter = endpoints(after, component.files());
            Set<String> valuesBefore = before == null ? Set.of() : new TreeSet<>(Endpoints.caseLabels(before, component.files()));
            Set<String> valuesAfter = after == null ? Set.of() : new TreeSet<>(Endpoints.caseLabels(after, component.files()));
            List<String> endpointsAdded = minus(endpointsAfter, endpointsBefore);
            List<String> endpointsRemoved = minus(endpointsBefore, endpointsAfter);
            List<String> valuesAdded = minus(valuesAfter, valuesBefore);
            List<String> valuesRemoved = minus(valuesBefore, valuesAfter);
            row.set("endpointsAdded", JSON.valueToTree(endpointsAdded));
            row.set("endpointsRemoved", JSON.valueToTree(endpointsRemoved));
            row.set("specialValuesAdded", JSON.valueToTree(valuesAdded));
            row.set("specialValuesRemoved", JSON.valueToTree(valuesRemoved));
            if (!endpointsRemoved.isEmpty() || !valuesRemoved.isEmpty()) {
                risk = Math.max(risk, 2);
                reasons.add(component.name() + " no longer has " + String.join(", ", concat(endpointsRemoved, valuesRemoved))
                        + ": callers, stubs and tests that use it may break");
            }
            if (!endpointsAdded.isEmpty() || !valuesAdded.isEmpty()) {
                risk = Math.max(risk, 1);
                reasons.add(component.name() + " gained " + String.join(", ", concat(endpointsAdded, valuesAdded))
                        + ": stubs and tests do not cover it yet");
            }
            if (endpointsAdded.isEmpty() && endpointsRemoved.isEmpty() && valuesAdded.isEmpty() && valuesRemoved.isEmpty()) {
                reasons.add(component.name() + " code changed, with the same endpoints and special values");
            }
        }
        if (areas.contains("catalog")) {
            risk = Math.max(risk, 1);
            reasons.add("The Backstage catalog changed, so components or their code map may differ");
        }
        if (!suspicious.isEmpty()) {
            risk = 2;
            reasons.add("The change adds text that tries to instruct an AI agent. A person must review it");
        }
        facts.put("needsAgent", !changedComponents.isEmpty() || areas.contains("catalog"));
        facts.put("codeRisk", RISKS.get(risk));
        facts.set("riskReasons", JSON.valueToTree(reasons));
        return facts;
    }

    /** Reports the agents write to GitHub (change impact and test evidence), which quote what they found. */
    static boolean isAgentReport(String path) {
        return path.startsWith("nft-changes/") || path.startsWith("nft-results/");
    }

    /** Where a file belongs, for people and for deciding whether the agent is needed. */
    static String area(String path, boolean ownedByComponent) {
        if (ownedByComponent) {
            return "component code";
        }
        if (path.equals("catalog-info.yaml")) {
            return "catalog";
        }
        if (path.startsWith("k6/") || path.startsWith("stubs/") || path.startsWith("nft-results/") || path.startsWith("nft-changes/")) {
            return "test assets";
        }
        if (path.startsWith("k8s/") || path.startsWith("scripts/") || path.startsWith("caddy/") || path.startsWith("otel/")
                || path.startsWith("db/") || path.startsWith("docker-compose") || path.startsWith("dynatrace/")) {
            return "infrastructure";
        }
        if (path.endsWith(".md") || path.startsWith("demo/")) {
            return "docs";
        }
        return "other code";
    }

    static String addedLines(String patch) {
        StringBuilder added = new StringBuilder();
        if (patch == null) {
            return "";
        }
        for (String line : patch.split("\n")) {
            if (line.startsWith("+") && !line.startsWith("+++")) {
                added.append(line, 1, line.length()).append('\n');
            }
        }
        return added.toString();
    }

    private static Set<String> endpoints(SourceCode source, List<String> files) {
        Set<String> set = new TreeSet<>();
        if (source == null) {
            return set;
        }
        for (Endpoints.Endpoint endpoint : Endpoints.extract(source, files)) {
            set.add(endpoint.method() + " " + endpoint.path() + (endpoint.serves() ? "" : " (calls)"));
        }
        return set;
    }

    private static List<String> minus(Set<String> a, Set<String> b) {
        return a.stream().filter(x -> !b.contains(x)).toList();
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }
}
