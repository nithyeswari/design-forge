package com.example.nftagent.platform;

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
 * The same class is in topology-agent and trace-agent.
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

    /** The deployed commit's tar.gz, from GITHUB_REPO (owner/name) at SOURCE_COMMIT. */
    public static byte[] download() throws IOException, InterruptedException {
        return download(env("SOURCE_COMMIT"));
    }

    /** The repo's tar.gz at any commit, such as the one deployed before this one. */
    public static byte[] download(String commit) throws IOException, InterruptedException {
        String repo = env("GITHUB_REPO");
        // Without a token of its own, the agent reads through Backstage's proxy, which adds one.
        boolean direct = !env("GITHUB_TOKEN").isEmpty();
        String api = direct ? "https://api.github.com" : Backstage.proxy(Backstage.GITHUB);
        String token = direct ? env("GITHUB_TOKEN") : Backstage.token();
        if (!commit.matches("[0-9a-f]{7,40}")) {
            throw new IOException("SOURCE_COMMIT is not a commit id: " + commit);
        }
        HttpResponse<byte[]> first = HTTP.send(HttpRequest.newBuilder(URI.create(api + "/repos/" + repo + "/tarball/" + commit))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "nft-agent")
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        HttpResponse<byte[]> response = first;
        if (first.statusCode() / 100 == 3) {
            String location = first.headers().firstValue("Location").orElseThrow(() -> new IOException("GitHub sent no download link"));
            response = HTTP.send(HttpRequest.newBuilder(URI.create(location)).timeout(Duration.ofMinutes(2))
                    .header("User-Agent", "nft-agent").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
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
