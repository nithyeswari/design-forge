package com.example.topologyagent;

import com.google.adk.tools.Annotations.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only ADK tools over the deployed source snapshot and the catalog's code map. Nothing here
 * can change code, the repo or the cluster.
 */
public class CodeTools {
    private final SourceCode source;
    private final Topology topology;

    public CodeTools(SourceCode source, Topology topology) {
        this.source = source;
        this.topology = topology;
    }

    @Schema(description = "Get where a component's code is: its build profile, its files, the endpoints it serves "
            + "and calls, and which commit the snapshot is from. Call this before reading code")
    public Map<String, Object> getComponentCode(
            @Schema(name = "component", description = "The name or component value from getTopology")
            String component) {
        for (CatalogEntity entity : topology.entities()) {
            if (entity.name().equals(component) || component.equals(entity.failureTarget())) {
                return codeMap(entity);
            }
        }
        return Map.of("error", "No component called " + component);
    }

    @Schema(description = "List files in the deployed source snapshot, under a folder")
    public Map<String, Object> listSourceFiles(
            @Schema(name = "folder", description = "A folder such as src/main/java, or empty for all")
            String folder) {
        if (!source.available()) {
            return unavailable();
        }
        try {
            return Map.of("commit", String.valueOf(source.commit()), "files", source.list(folder, 200));
        } catch (IllegalArgumentException e) {
            return Map.of("error", e.getMessage());
        }
    }

    @Schema(description = "Read lines of a file in the deployed source snapshot, with line numbers. At most 400 lines")
    public Map<String, Object> readSourceFile(
            @Schema(name = "path", description = "The file's path from the repo root") String path,
            @Schema(name = "startLine", description = "First line, 1 for the start") int startLine,
            @Schema(name = "endLine", description = "Last line, 0 for the end of the file") int endLine) {
        if (!source.available()) {
            return unavailable();
        }
        try {
            return source.read(path, startLine, endLine);
        } catch (IllegalArgumentException e) {
            return Map.of("error", e.getMessage());
        }
    }

    @Schema(description = "Search the deployed source snapshot for plain text, ignoring case. Up to 50 matching lines")
    public Map<String, Object> searchSource(
            @Schema(name = "text", description = "The text to find, such as GATEWAY_TIMEOUT or read-timeout") String text,
            @Schema(name = "folder", description = "Limit to a folder, or empty for the whole repo") String folder) {
        if (!source.available()) {
            return unavailable();
        }
        try {
            return Map.of("matches", source.search(text, folder));
        } catch (IllegalArgumentException e) {
            return Map.of("error", e.getMessage());
        }
    }

    Map<String, Object> codeMap(CatalogEntity entity) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("component", entity.name());
        map.put("target", entity.failureTarget());
        map.put("buildProfile", entity.buildProfile());
        map.put("commit", source.commit());
        List<String> files = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String path : entity.source()) {
            if (path.endsWith("/")) {
                files.add(path + " (folder, " + source.list(path, 1000).size() + " files)");
            } else if (source.content(path).isPresent()) {
                files.add(path);
            } else {
                missing.add(path);
            }
        }
        map.put("files", files);
        if (!missing.isEmpty()) {
            map.put("missingFromSnapshot", missing);
        }
        List<String> serves = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        for (Endpoints.Endpoint endpoint : Endpoints.extract(source, entity.source())) {
            (endpoint.serves() ? serves : calls).add(endpoint.describe());
        }
        map.put("serves", serves);
        map.put("calls", calls);
        if (!source.available()) {
            map.put("note", "The source snapshot is not mounted, so only the file list is known");
        }
        return map;
    }

    private Map<String, Object> unavailable() {
        return Map.of("error", "The source snapshot is not mounted in this pod");
    }
}
