package com.example.topologyagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The only workloads the agent may touch, worked out once from the definition it starts with
 * (CATALOG_FILE, or the bundled one). A definition uploaded later cannot add to this list.
 * An entity with dt-payments/failure-target is a component the agent can act on:
 * <ul>
 *   <li>dt-payments/workload: deployment/name or statefulset/name; the default is a Deployment with the entity's name;</li>
 *   <li>dt-payments/replicas: the pods to go back to after a stop; the default is 1;</li>
 *   <li>dt-payments/stub: the stub's Deployment, Service and app label, when there is one.</li>
 * </ul>
 * Callers come from dependsOn: whatever depends on a component calls it.
 *
 * @param resizable components whose CPU and memory limits can change: Deployments of kind Component,
 *                  so databases are left alone
 */
record Components(Map<String, Workload> workloads, Map<String, Stub> stubs, Set<String> resizable) {
    private static final String NAME = "[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?";
    /** Words the HTTP paths under /topology/ already use. */
    private static final Set<String> RESERVED = Set.of("catalog", "chaos", "code");

    record Workload(String kind, String name, List<String> callers, int replicas) {
    }

    /** The Service callers use, the real pods' app label, and the stub's Deployment, Service and app label. */
    record Stub(String service, String realApp, String stubName) {
        String rulesConfigMap() {
            return stubName + "-mappings";
        }
    }

    /** @throws IllegalArgumentException if an annotation is not valid */
    static Components from(List<CatalogEntity> entities) {
        Map<String, String> workloadNames = new LinkedHashMap<>();
        for (CatalogEntity entity : entities) {
            workloadNames.put(entity.name(), workloadName(entity));
        }
        Map<String, Workload> workloads = new LinkedHashMap<>();
        Map<String, Stub> stubs = new LinkedHashMap<>();
        Set<String> resizable = new LinkedHashSet<>();
        for (CatalogEntity entity : entities) {
            String target = entity.failureTarget();
            if (target == null) {
                continue;
            }
            if (!target.matches(NAME) || RESERVED.contains(target)) {
                throw new IllegalArgumentException(entity.name() + " has a failure-target that cannot be used: " + target);
            }
            List<String> callers = new ArrayList<>();
            for (CatalogEntity other : entities) {
                if (other.dependsOn().contains(entity.name())) {
                    callers.add(workloadNames.get(other.name()));
                }
            }
            String kind = workloadKind(entity);
            String name = workloadNames.get(entity.name());
            if (workloads.put(target, new Workload(kind, name, List.copyOf(callers), replicas(entity))) != null) {
                throw new IllegalArgumentException("Two entities have the failure-target " + target);
            }
            String stub = entity.annotations().get("dt-payments/stub");
            if (stub != null) {
                stubs.put(target, new Stub(name, name, valid(entity, stub)));
            }
            if (kind.equals("deployments") && "Component".equals(entity.kind())) {
                resizable.add(target);
            }
        }
        return new Components(workloads, stubs, resizable);
    }

    private static String workloadKind(CatalogEntity entity) {
        String workload = entity.annotations().get("dt-payments/workload");
        if (workload == null) {
            return "deployments";
        }
        return switch (workload.substring(0, Math.max(0, workload.indexOf('/'))).toLowerCase(Locale.ROOT)) {
            case "deployment" -> "deployments";
            case "statefulset" -> "statefulsets";
            default -> throw new IllegalArgumentException(entity.name()
                    + " needs dt-payments/workload as deployment/name or statefulset/name, not " + workload);
        };
    }

    private static String workloadName(CatalogEntity entity) {
        String workload = entity.annotations().get("dt-payments/workload");
        // Only workloads the agent acts on must have a Kubernetes name.
        String name = workload == null ? entity.name() : workload.substring(workload.indexOf('/') + 1);
        return entity.failureTarget() == null ? name : valid(entity, name);
    }

    private static int replicas(CatalogEntity entity) {
        String replicas = entity.annotations().getOrDefault("dt-payments/replicas", "1");
        if (!replicas.matches("[1-9][0-9]?")) {
            throw new IllegalArgumentException(entity.name() + " needs dt-payments/replicas from 1 to 99, not " + replicas);
        }
        return Integer.parseInt(replicas);
    }

    private static String valid(CatalogEntity entity, String name) {
        if (!name.matches(NAME)) {
            throw new IllegalArgumentException(entity.name() + " has a name Kubernetes does not allow: " + name);
        }
        return name;
    }
}
