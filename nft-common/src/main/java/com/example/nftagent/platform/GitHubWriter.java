package com.example.nftagent.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Opens pull requests in the repo: one new branch with one commit that adds or replaces some
 * files, and a pull request into the base branch for a person to review and merge. It never writes
 * to the base branch itself. Used for a run's evidence and for approved stub rules, each only after
 * a person approves on the page.
 */
public class GitHubWriter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API = "https://api.github.com";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String token;
    private final String repo;
    private final String base;

    public GitHubWriter(String token, String repo, String base) {
        this.token = token == null ? "" : token.strip();
        this.repo = repo == null ? "" : repo.strip();
        this.base = base;
    }

    public boolean configured() {
        return !token.isEmpty() && !repo.isEmpty();
    }

    public String repo() {
        return repo;
    }

    public String base() {
        return base;
    }

    /** Puts files (repo path to content) on a new branch and opens a pull request. Returns its link. */
    public String openPullRequest(String branch, String title, String commitMessage, String body, Map<String, String> files)
            throws IOException, InterruptedException {
        if (!configured()) {
            throw new IllegalStateException("GitHub is not set up: set GITHUB_TOKEN and GITHUB_REPO");
        }
        // Whatever an agent proposed, only test assets may go into a pull request.
        Guardrails.checkPullRequestFiles(files);
        String baseSha = call("GET", "/repos/" + repo + "/git/ref/heads/" + base, null).path("object").path("sha").asText();
        String baseTree = call("GET", "/repos/" + repo + "/git/commits/" + baseSha, null).path("tree").path("sha").asText();
        ObjectNode tree = JSON.createObjectNode().put("base_tree", baseTree);
        ArrayNode entries = tree.putArray("tree");
        for (Map.Entry<String, String> file : files.entrySet()) {
            entries.addObject().put("path", file.getKey()).put("mode", "100644").put("type", "blob").put("content", file.getValue());
        }
        String treeSha = call("POST", "/repos/" + repo + "/git/trees", tree).path("sha").asText();
        ObjectNode commit = JSON.createObjectNode().put("message", commitMessage).put("tree", treeSha);
        commit.putArray("parents").add(baseSha);
        String commitSha = call("POST", "/repos/" + repo + "/git/commits", commit).path("sha").asText();
        call("POST", "/repos/" + repo + "/git/refs", JSON.createObjectNode().put("ref", "refs/heads/" + branch).put("sha", commitSha));
        JsonNode pr = call("POST", "/repos/" + repo + "/pulls", JSON.createObjectNode().put("title", title)
                .put("head", branch).put("base", base).put("body", body));
        return pr.path("html_url").asText();
    }

    /** The files changed between two commits, with their patches, from GitHub's compare API. */
    public JsonNode compare(String base, String head) throws IOException, InterruptedException {
        requireCommit(base);
        requireCommit(head);
        return call("GET", "/repos/" + repo + "/compare/" + base + "..." + head, null);
    }

    /** A pull request: its state and whether it was merged. */
    public JsonNode pullRequest(int number) throws IOException, InterruptedException {
        return call("GET", "/repos/" + repo + "/pulls/" + number, null);
    }

    /** The reviews on a pull request, oldest first. */
    public JsonNode reviews(int number) throws IOException, InterruptedException {
        return call("GET", "/repos/" + repo + "/pulls/" + number + "/reviews?per_page=100", null);
    }

    /** Adds a comment to a pull request's conversation. */
    public void comment(int number, String body) throws IOException, InterruptedException {
        String secret = Guardrails.findSecret(body);
        if (secret != null) {
            throw new IllegalArgumentException("Guardrail: the comment contains what looks like a secret (" + secret + ")");
        }
        call("POST", "/repos/" + repo + "/issues/" + number + "/comments", JSON.createObjectNode().put("body", body));
    }

    /** The number at the end of a pull request link, such as .../pull/12; -1 when it has none. */
    public static int number(String prUrl) {
        if (prUrl == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/pull/(\\d+)$").matcher(prUrl);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private static void requireCommit(String commit) {
        if (commit == null || !commit.matches("[0-9a-f]{7,40}")) {
            throw new IllegalArgumentException("Not a commit id: " + commit);
        }
    }

    /** Waits before each retry of a read. */
    static final List<Duration> RETRY_WAITS = List.of(Duration.ofSeconds(3), Duration.ofSeconds(10), Duration.ofSeconds(30));

    /**
     * Sends a request. Reads (GET) are retried after a network error or a 5xx from GitHub, which
     * happen briefly, for example right after the pod starts. Writes are sent once, because
     * repeating one could open a second pull request or post a comment twice.
     */
    private HttpResponse<String> send(String method, HttpRequest request) throws IOException, InterruptedException {
        boolean retry = method.equals("GET");
        for (int attempt = 0; ; attempt++) {
            boolean last = !retry || attempt >= RETRY_WAITS.size();
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 500 || last) {
                    return response;
                }
            } catch (IOException e) {
                if (last) {
                    throw e;
                }
                System.err.println("GitHub " + method + " failed (" + e + "), retrying");
            }
            Thread.sleep(RETRY_WAITS.get(attempt).toMillis());
        }
    }

    private JsonNode call(String method, String path, JsonNode body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(API + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "nft-agent");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        HttpResponse<String> response = send(method, request.build());
        if (response.statusCode() >= 300) {
            String message = response.body();
            try {
                message = JSON.readTree(response.body()).path("message").asText(message);
            } catch (IOException ignored) {
                // Keep the raw body.
            }
            throw new IOException("GitHub returned " + response.statusCode() + " for " + method + " " + path + ": " + message);
        }
        return response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
    }
}
