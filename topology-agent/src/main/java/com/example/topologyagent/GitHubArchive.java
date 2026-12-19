package com.example.topologyagent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Downloads the repo at one commit from GitHub, as the tar.gz GitHub makes with git archive. The
 * token is sent only to GitHub or Backstage: GitHub answers with a redirect to a signed download link,
 * which is fetched without it. Read-only: nothing here can change the repo.
 * The same class is in nft-agent and trace-agent.
 */
public final class GitHubArchive {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private GitHubArchive() {
    }

    /** True when GITHUB_REPO and SOURCE_COMMIT are set, with GITHUB_TOKEN or Backstage to read them with. */
    public static boolean configured() {
        return (!env("GITHUB_TOKEN").isEmpty() || Backstage.configured()) && !env("GITHUB_REPO").isEmpty() && !env("SOURCE_COMMIT").isEmpty();
    }

    /**
     * The tar.gz of GITHUB_REPO (owner/name) at SOURCE_COMMIT: the deployed commit, or a branch or tag
     * when the commit is not known. GITHUB_API_URL points at GitHub Enterprise Server.
     */
    public static byte[] download() throws IOException, InterruptedException {
        String repo = env("GITHUB_REPO");
        String api = env("GITHUB_API_URL").isEmpty() ? "https://api.github.com" : env("GITHUB_API_URL").replaceAll("/+$", "");
        if (!api.startsWith("https://")) {
            throw new IOException("GITHUB_API_URL must use https");
        }
        String token = env("GITHUB_TOKEN");
        if (token.isEmpty()) {
            // Backstage's proxy adds its own GitHub credential.
            api = Backstage.proxy(Backstage.GITHUB);
            token = Backstage.token();
        }
        if (!repo.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
            throw new IOException("GITHUB_REPO must be owner/name: " + repo);
        }
        String commit = env("SOURCE_COMMIT");
        if (!commit.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,99}") || commit.contains("..")) {
            throw new IOException("SOURCE_COMMIT is not a commit, branch or tag: " + commit);
        }
        HttpResponse<byte[]> first = HTTP.send(HttpRequest.newBuilder(URI.create(api + "/repos/" + repo + "/tarball/" + commit))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "topology-agent")
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        HttpResponse<byte[]> response = first;
        if (first.statusCode() / 100 == 3) {
            String location = first.headers().firstValue("Location").orElseThrow(() -> new IOException("GitHub sent no download link"));
            response = HTTP.send(HttpRequest.newBuilder(URI.create(location)).timeout(Duration.ofMinutes(2))
                    .header("User-Agent", "topology-agent").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }
        if (response.statusCode() != 200) {
            throw new IOException("GitHub returned " + response.statusCode() + " for " + repo + " at " + commit
                    + (response.statusCode() == 404 ? ": is the commit pushed, and can the token read the repo?" : ""));
        }
        return response.body();
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.strip();
    }
}
