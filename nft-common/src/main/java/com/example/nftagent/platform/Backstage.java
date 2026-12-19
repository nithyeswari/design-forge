package com.example.nftagent.platform;

/**
 * Reads data through Backstage's own plugins, so the agent needs one address and one token
 * (BACKSTAGE_URL and BACKSTAGE_TOKEN) instead of a credential for each tool. The proxy plugin keeps
 * the Dynatrace and GitHub credentials in Backstage and adds them to each request.
 * The same class is in trace-agent, topology-agent and nft-common.
 */
public final class Backstage {
    /** Proxy endpoints to set up in Backstage's app-config.yaml: see backstage/app-config.agents.yaml. */
    public static final String DYNATRACE = "dynatrace-grail";
    public static final String GITHUB = "github-api";

    private Backstage() {
    }

    public static boolean configured() {
        return !env("BACKSTAGE_URL").isEmpty() && !token().isEmpty();
    }

    public static String url() {
        return env("BACKSTAGE_URL").replaceAll("/+$", "");
    }

    /** A static external access token, or any other token Backstage accepts. */
    public static String token() {
        return env("BACKSTAGE_TOKEN");
    }

    /** The base address of one proxy endpoint. */
    public static String proxy(String endpoint) {
        return url() + "/api/proxy/" + endpoint;
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.strip();
    }
}
