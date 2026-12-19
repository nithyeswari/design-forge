package com.example.topologyagent;

import java.util.List;
import java.util.Map;

/**
 * A Backstage Component or Resource. failureTarget is null when the agent cannot act on it.
 * source and buildProfile are the code map: the repo files that make up the component.
 * annotations holds the plain text annotations, which {@link Components} reads.
 */
public record CatalogEntity(String name, String title, String kind, List<String> dependsOn, String failureTarget,
                            List<String> source, String buildProfile, Map<String, String> annotations) {
    public CatalogEntity(String name, String title, String kind, List<String> dependsOn, String failureTarget) {
        this(name, title, kind, dependsOn, failureTarget, List.of(), null, Map.of());
    }
}
