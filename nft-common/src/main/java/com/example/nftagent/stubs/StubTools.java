package com.example.nftagent.stubs;

import com.example.nftagent.platform.SourceCode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.tools.Annotations.Schema;
import java.util.Map;

/**
 * Read-only ADK tools for the Stub agent: the deployed source snapshot, the component's code map,
 * the live rules and the rule checker. None of them changes anything; approving is a person's step.
 */
public class StubTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final StubManager stubs;

    public StubTools(StubManager stubs) {
        this.stubs = stubs;
    }

    @Schema(description = "Get where a component's code is: its files, the endpoints it serves and calls, the "
            + "special values its code switches on, and the snapshot's commit. Call this first")
    public Map<String, Object> getComponentCode(
            @Schema(name = "component", description = "process, system or bank") String component) {
        try {
            return JSON.convertValue(stubs.codeMap(component), Map.class);
        } catch (Exception e) {
            return error(e);
        }
    }

    @Schema(description = "List files in the deployed source snapshot, under a folder")
    public Map<String, Object> listSourceFiles(
            @Schema(name = "folder", description = "A folder such as payment-service/src/main/java, or empty for all") String folder) {
        SourceCode source = stubs.source();
        if (!source.available()) {
            return Map.of("error", "The source snapshot is not mounted in this pod");
        }
        try {
            return Map.of("commit", String.valueOf(source.commit()), "files", source.list(folder, 200));
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @Schema(description = "Read lines of a file in the deployed source snapshot, with line numbers. At most 400 lines")
    public Map<String, Object> readSourceFile(
            @Schema(name = "path", description = "The file's path from the repo root") String path,
            @Schema(name = "startLine", description = "First line, 1 for the start") int startLine,
            @Schema(name = "endLine", description = "Last line, 0 for the end of the file") int endLine) {
        try {
            return stubs.source().read(path, startLine, endLine);
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @Schema(description = "Search the deployed source snapshot for plain text, ignoring case. Up to 50 matching lines")
    public Map<String, Object> searchSource(
            @Schema(name = "text", description = "The text to find") String text,
            @Schema(name = "folder", description = "Limit to a folder, or empty for the whole repo") String folder) {
        try {
            return Map.of("matches", stubs.source().search(text, folder));
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    @Schema(description = "Get the stub's live rules, where they came from, and how they compare with the code now")
    public Map<String, Object> getCurrentStubRules(
            @Schema(name = "component", description = "process, system or bank") String component) {
        try {
            var current = stubs.current(component);
            current.remove("rows");
            return JSON.convertValue(current, Map.class);
        } catch (Exception e) {
            return error(e);
        }
    }

    @Schema(description = "Check draft rules against the component's code. Returns ok, problems that block approval, "
            + "and warnings. Only return rules this accepted")
    public Map<String, Object> checkStubRules(
            @Schema(name = "component", description = "process, system or bank") String component,
            @Schema(name = "rulesJson", description = "The WireMock rules as a JSON string: {\"mappings\": [...]}") String rulesJson) {
        try {
            JsonNode rules = JSON.readTree(rulesJson);
            var result = stubs.check(component, rules);
            result.remove("endpoints");
            return JSON.convertValue(result, Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return Map.of("ok", false, "problems", java.util.List.of("Not valid JSON: " + e.getOriginalMessage()));
        } catch (Exception e) {
            return error(e);
        }
    }

    private static Map<String, Object> error(Exception e) {
        return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
    }
}
