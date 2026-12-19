package com.example.traceagent;

import com.google.adk.tools.Annotations.Schema;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** ADK tools for reading application source. Everything stays inside the configured root. */
public class CodeTools {
    private static final Set<String> EXTENSIONS = Set.of(".java", ".kt", ".scala", ".groovy", ".py", ".js",
            ".ts", ".tsx", ".jsx", ".go", ".rs", ".rb", ".php", ".cs", ".yaml", ".yml", ".sql");
    private static final int MAX_MATCHES = 50;
    private static final int MIN_QUERY_LENGTH = 3;
    private static final long MAX_FILE_BYTES = 200 * 1024;

    private final Path root;

    public CodeTools(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    @Schema(description = "Search the application source for literal text, ignoring case. Returns path, line number and line")
    public Map<String, Object> searchCode(
            @Schema(name = "query", description = "Literal text such as a log message or class name") String query) {
        if (query == null || query.strip().length() < MIN_QUERY_LENGTH) {
            return Map.of("error", "Query must be at least " + MIN_QUERY_LENGTH + " characters");
        }
        String needle = query.strip().toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile).filter(CodeTools::allowed)::iterator) {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    continue;
                }
                List<String> lines;
                try {
                    lines = Files.readAllLines(file);
                } catch (CharacterCodingException e) {
                    continue; // Not UTF-8 text: one such file must not fail the whole search.
                }
                for (int i = 0; i < lines.size() && matches.size() < MAX_MATCHES; i++) {
                    if (lines.get(i).toLowerCase(Locale.ROOT).contains(needle)) {
                        matches.add(root.relativize(file).toString().replace('\\', '/') + ":" + (i + 1) + ": " + lines.get(i).strip());
                    }
                }
            }
        } catch (IOException e) {
            return Map.of("error", "Search failed: " + e.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", matches.size());
        result.put("truncated", matches.size() == MAX_MATCHES);
        result.put("matches", matches);
        return result;
    }

    @Schema(description = "Read one application source file, using a path returned by searchCode")
    public Map<String, Object> readSourceFile(
            @Schema(name = "path", description = "Path relative to the source root") String path) {
        if (path == null || path.isBlank()) {
            return Map.of("error", "Path is required");
        }
        try {
            Path file = root.resolve(path.strip()).normalize();
            // toRealPath also follows symlinks, so a link cannot point outside the root.
            if (!file.startsWith(root) || !Files.isRegularFile(file) || !file.toRealPath().startsWith(root.toRealPath())
                    || !allowed(file)) {
                return Map.of("error", "File not available: " + path);
            }
            if (Files.size(file) > MAX_FILE_BYTES) {
                return Map.of("error", "File is too large to read: " + path);
            }
            return Map.of("path", root.relativize(file).toString().replace('\\', '/'), "content", Files.readString(file));
        } catch (IOException | RuntimeException e) {
            return Map.of("error", "File not available: " + path);
        }
    }

    private static boolean allowed(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return EXTENSIONS.stream().anyMatch(name::endsWith);
    }
}
