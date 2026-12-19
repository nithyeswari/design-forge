package com.example.topologyagent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/** Reads Backstage catalog YAML. The input can come from a user, so it is parsed safely and limited. */
final class CatalogParser {
    static final int MAX_CHARS = 256 * 1024;
    private static final int MAX_ENTITIES = 50;
    private static final String FAILURE_TARGET = "dt-payments/failure-target";
    private static final String SOURCE = "dt-payments/source";
    private static final String BUILD_PROFILE = "dt-payments/build-profile";
    private static final int MAX_SOURCE_PATHS = 30;
    private static final Set<String> KINDS = Set.of("Component", "Resource");

    private CatalogParser() {
    }

    /**
     * @param failureTargets the targets allowed, or null to allow any: only for the trusted start-up definition
     * @throws IllegalArgumentException with a message safe to show the user
     */
    static List<CatalogEntity> parse(String yaml, Set<String> failureTargets) {
        if (yaml == null || yaml.isBlank()) {
            throw new IllegalArgumentException("The definition is empty");
        }
        if (yaml.length() > MAX_CHARS) {
            throw new IllegalArgumentException("The definition is too large");
        }
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(MAX_CHARS);
        options.setMaxAliasesForCollections(10);

        List<CatalogEntity> entities = new ArrayList<>();
        try {
            for (Object document : new Yaml(new SafeConstructor(options)).loadAll(yaml)) {
                if (document instanceof Map<?, ?> map && KINDS.contains(map.get("kind"))) {
                    entities.add(toEntity(map, failureTargets));
                }
            }
        } catch (YAMLException e) {
            throw new IllegalArgumentException("Not valid YAML: " + e.getMessage().lines().findFirst().orElse(""));
        }
        validate(entities);
        return entities;
    }

    private static CatalogEntity toEntity(Map<?, ?> document, Set<String> failureTargets) {
        Map<?, ?> metadata = section(document, "metadata");
        Map<?, ?> spec = section(document, "spec");
        if (!(metadata.get("name") instanceof String name) || name.isBlank()) {
            throw new IllegalArgumentException("Every entity needs metadata.name");
        }
        String title = metadata.get("title") instanceof String t && !t.isBlank() ? t : name;

        List<String> dependsOn = new ArrayList<>();
        if (spec.get("dependsOn") instanceof List<?> references) {
            for (Object reference : references) {
                dependsOn.add(entityName(String.valueOf(reference)));
            }
        }

        Map<?, ?> annotations = section(metadata, "annotations");
        Object target = annotations.get(FAILURE_TARGET);
        if (target != null && failureTargets != null && !failureTargets.contains(target)) {
            throw new IllegalArgumentException(name + " has an unknown " + FAILURE_TARGET + ": " + target);
        }
        List<String> source = new ArrayList<>();
        if (annotations.get(SOURCE) instanceof String paths) {
            for (String path : paths.split(",")) {
                String clean = path.strip();
                if (clean.isEmpty()) {
                    continue;
                }
                if (clean.startsWith("/") || clean.contains("..") || clean.contains("\\")) {
                    throw new IllegalArgumentException(name + " has a " + SOURCE + " path outside the repo: " + clean);
                }
                source.add(clean);
            }
        }
        if (source.size() > MAX_SOURCE_PATHS) {
            throw new IllegalArgumentException(name + " lists too many " + SOURCE + " paths: the limit is " + MAX_SOURCE_PATHS);
        }
        String profile = annotations.get(BUILD_PROFILE) instanceof String p && !p.isBlank() ? p.strip() : null;
        Map<String, String> text = new HashMap<>();
        annotations.forEach((key, value) -> {
            if (value != null) {
                text.put(String.valueOf(key), String.valueOf(value).strip());
            }
        });
        return new CatalogEntity(name, title, (String) document.get("kind"), dependsOn,
                target == null ? null : String.valueOf(target), List.copyOf(source), profile, Map.copyOf(text));
    }

    private static Map<?, ?> section(Map<?, ?> parent, String key) {
        return parent.get(key) instanceof Map<?, ?> map ? map : Map.of();
    }

    /** component:default/process-api becomes process-api. */
    private static String entityName(String reference) {
        String name = reference.substring(reference.lastIndexOf('/') + 1);
        return name.substring(name.lastIndexOf(':') + 1);
    }

    private static void validate(List<CatalogEntity> entities) {
        if (entities.isEmpty()) {
            throw new IllegalArgumentException("No Component or Resource entities found");
        }
        if (entities.size() > MAX_ENTITIES) {
            throw new IllegalArgumentException("Too many entities: the limit is " + MAX_ENTITIES);
        }
        Map<String, CatalogEntity> byName = new HashMap<>();
        for (CatalogEntity entity : entities) {
            if (byName.put(entity.name(), entity) != null) {
                throw new IllegalArgumentException("Duplicate entity: " + entity.name());
            }
        }
        for (CatalogEntity entity : entities) {
            for (String dependency : entity.dependsOn()) {
                if (!byName.containsKey(dependency)) {
                    throw new IllegalArgumentException(entity.name() + " depends on unknown entity: " + dependency);
                }
            }
        }
        Set<String> done = new HashSet<>();
        for (CatalogEntity entity : entities) {
            rejectCycle(entity, byName, new HashSet<>(), done);
        }
    }

    private static void rejectCycle(CatalogEntity entity, Map<String, CatalogEntity> byName,
                                    Set<String> path, Set<String> done) {
        if (done.contains(entity.name())) {
            return;
        }
        if (!path.add(entity.name())) {
            throw new IllegalArgumentException("Dependency cycle at: " + entity.name());
        }
        for (String dependency : entity.dependsOn()) {
            rejectCycle(byName.get(dependency), byName, path, done);
        }
        path.remove(entity.name());
        done.add(entity.name());
    }
}
