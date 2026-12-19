package com.example.topologyagent;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/** The actions the agent can take on real infrastructure. */
public interface Infrastructure {
    record Replicas(int desired, int ready) {
    }

    Replicas replicas(String kind, String name) throws IOException, InterruptedException;

    void scale(String kind, String name, int replicas) throws IOException, InterruptedException;

    /** Adds real network delay on traffic from the callers to the target. */
    void addDelay(String chaosName, List<String> callers, String target, String latency)
            throws IOException, InterruptedException;

    void removeChaos(String chaosName) throws IOException, InterruptedException;

    Set<String> activeChaos() throws IOException, InterruptedException;

    /** The app label a Service sends traffic to. */
    String serviceTarget(String service) throws IOException, InterruptedException;

    /** Points a Service at the pods with this app label. */
    void setServiceTarget(String service, String app) throws IOException, InterruptedException;

    String annotation(String kind, String name, String key) throws IOException, InterruptedException;

    void annotate(String kind, String name, String key, String value) throws IOException, InterruptedException;

    /** Sends WireMock global settings, such as the reply delay, to a stub's admin API. */
    void configureStub(String stubService, String settingsJson) throws IOException, InterruptedException;

    /**
     * Calls a stub's WireMock admin API, such as GET /__admin/mappings. Returns the reply body, or
     * null for 404. Other failures throw.
     */
    String stubAdmin(String stubService, String method, String path, String body) throws IOException, InterruptedException;

    /**
     * Whether a call through the component's Service reaches a stub now. Stubs answer
     * /__admin/health and the real services do not. Each node starts routing a changed Service
     * a few seconds after the change.
     */
    boolean serviceReachesStub(String service) throws InterruptedException;

    /** Every Chaos Mesh experiment in the namespace, of the kinds in ChaosLink.KINDS, each with its kind set. */
    List<com.fasterxml.jackson.databind.JsonNode> listChaos() throws IOException, InterruptedException;

    /** Creates a Chaos Mesh experiment, such as a StressChaos. */
    void createChaos(String kind, java.util.Map<String, Object> experiment) throws IOException, InterruptedException;

    /** Deletes a Chaos Mesh experiment of any kind. A missing one is not an error. */
    void removeChaos(String kind, String name) throws IOException, InterruptedException;

    /** The workload's container resources: limits and requests. */
    com.fasterxml.jackson.databind.JsonNode resources(String kind, String name) throws IOException, InterruptedException;

    /**
     * Sets the workload's container resources, which restarts its pods, and records the deployed
     * values (or removes the record when original is null).
     */
    void setResources(String kind, String name, com.fasterxml.jackson.databind.JsonNode resources, String original)
            throws IOException, InterruptedException;

    /** A ConfigMap's data, or an empty map when it does not exist. */
    java.util.Map<String, String> configMapData(String name) throws IOException, InterruptedException;
}
