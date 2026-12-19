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
 * Calls another NFT service. Its errors come back as the exception the same call would have
 * thrown in-process: 400 is an IllegalArgumentException and 409 an IllegalStateException.
 */
public final class AgentClient {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String baseUrl;
    private final Duration timeout;

    public AgentClient(String baseUrl, Duration timeout) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.timeout = timeout;
    }

    public JsonNode post(String path, JsonNode body) throws IOException, InterruptedException {
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IOException("Could not reach " + baseUrl + ": " + e, e);
        }
        if (response.statusCode() == 200) {
            return JSON.readTree(response.body());
        }
        String message;
        try {
            message = JSON.readTree(response.body()).path("error").asText("HTTP " + response.statusCode());
        } catch (IOException e) {
            message = "HTTP " + response.statusCode();
        }
        switch (response.statusCode()) {
            case 400 -> throw new IllegalArgumentException(message);
            case 409 -> throw new IllegalStateException(message);
            default -> throw new IOException(baseUrl + path + " failed: " + message);
        }
    }
}
