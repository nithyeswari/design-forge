package com.example.nftagent.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Asks topology-agent to stub or unstub a component for a test. nft-agent has no permission to
 * change workloads itself; topology-agent does the switch and keeps to its own limits.
 */
public class TopologyClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String baseUrl;

    public TopologyClient(String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
    }

    /** Waits until traffic has moved to the stub, which can take up to 90 seconds. */
    public void stub(String component, String profile) throws IOException, InterruptedException {
        String body = "{\"mode\": \"stub\", \"stubProfile\": \"" + profile + "\"}";
        send(HttpRequest.newBuilder(URI.create(baseUrl + "/topology/" + component)).timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    /** Sends traffic back to the real component and leaves any other state alone. */
    public void unstub(String component) throws IOException, InterruptedException {
        send(HttpRequest.newBuilder(URI.create(baseUrl + "/topology/" + component + "/stub")).timeout(Duration.ofSeconds(30))
                .DELETE().build());
    }

    /** The live topology, including each component's code map from the catalog. */
    public JsonNode view() throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/topology"))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("topology-agent returned HTTP " + response.statusCode() + ": " + response.body());
        }
        return JSON.readTree(response.body());
    }

    /** The catalog node for a component, by name (bank-gateway) or target (bank). */
    /** The exact rules a stubbed component's WireMock serves now, chosen responses included. */
    public JsonNode liveMappings(String component) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/topology/" + component + "/stub/mappings"))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("topology-agent returned " + response.statusCode() + ": " + response.body());
        }
        return JSON.readTree(response.body());
    }

    public JsonNode node(String component) throws IOException, InterruptedException {
        for (JsonNode node : view().path("nodes")) {
            if (node.path("name").asText().equals(component) || node.path("failureTarget").asText().equals(component)) {
                return node;
            }
        }
        throw new IllegalArgumentException("No component called " + component + " in the topology");
    }

    private void send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("topology-agent returned HTTP " + response.statusCode() + ": " + response.body());
        }
    }
}
