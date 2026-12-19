package com.example.nftagent.platform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Runs DQL through the Grail query API, polling when a query outlives the initial request. */
public class DynatraceClient {
    private static final String QUERY_PATH = "/platform/storage/query/v1/query:";
    private static final Duration QUERY_DEADLINE = Duration.ofSeconds(60);
    private static final int WAIT_MILLIS = 5000;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    private final String token;

    public DynatraceClient(String baseUrl, String token) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.token = token;
    }

    public List<Map<String, Object>> query(String dql) throws IOException, InterruptedException {
        String body = json.writeValueAsString(Map.of("query", dql, "requestTimeoutMilliseconds", WAIT_MILLIS));
        JsonNode response = send(request("execute").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());

        Instant deadline = Instant.now().plus(QUERY_DEADLINE);
        while (!"SUCCEEDED".equals(response.path("state").asText())) {
            String state = response.path("state").asText();
            String requestToken = response.path("requestToken").asText("");
            if (!(state.equals("RUNNING") || state.equals("NOT_STARTED")) || requestToken.isEmpty()) {
                throw new IOException("Dynatrace query ended in state " + state);
            }
            if (Instant.now().isAfter(deadline)) {
                throw new IOException("Dynatrace query timed out after " + QUERY_DEADLINE.toSeconds() + "s");
            }
            String params = "poll?request-token=" + URLEncoder.encode(requestToken, StandardCharsets.UTF_8)
                    + "&request-timeout-milliseconds=" + WAIT_MILLIS;
            response = send(request(params).GET().build());
        }
        return json.convertValue(response.path("result").path("records"), new TypeReference<>() {});
    }

    private HttpRequest.Builder request(String operation) {
        return HttpRequest.newBuilder(URI.create(baseUrl + QUERY_PATH + operation))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json");
    }

    private JsonNode send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IOException("Dynatrace returned HTTP " + response.statusCode() + ": " + errorMessage(response.body()));
        }
        return json.readTree(response.body());
    }

    private String errorMessage(String body) {
        try {
            return json.readTree(body).path("error").path("message").asText(body);
        } catch (IOException e) {
            return body;
        }
    }
}
