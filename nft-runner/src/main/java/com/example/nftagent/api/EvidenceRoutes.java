package com.example.nftagent.api;

import static com.example.nftagent.api.Http.UUID_PATTERN;
import static com.example.nftagent.api.Http.handle;
import static com.example.nftagent.api.Http.is;
import static com.example.nftagent.api.Http.notFound;
import static com.example.nftagent.api.Http.respond;

import com.example.nftagent.evidence.Evidence;
import com.example.nftagent.evidence.GitHubPublisher;
import com.example.nftagent.evidence.ScriptsView;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A run's evidence: GET /nft/evidence/{id} lists the files and the GitHub status,
 * GET /nft/evidence/{id}/file?path= returns one file, GET /nft/evidence/{id}/zip returns them all,
 * POST /nft/evidence/{id}/logs copies the run's logs from Dynatrace again, and
 * POST /nft/evidence/{id}/github opens the pull request: the person's approval.
 * GET /nft/scripts shows what every test runs and runs against, as deployed now.
 */
public final class EvidenceRoutes {
    private static final Pattern PATH = Pattern.compile("/nft/evidence/(" + UUID_PATTERN + ")(/file|/zip|/logs|/github)?");

    private final Evidence evidence;
    private final GitHubPublisher github;
    private final ScriptsView scripts;

    public EvidenceRoutes(Evidence evidence, GitHubPublisher github, ScriptsView scripts) {
        this.evidence = evidence;
        this.github = github;
        this.scripts = scripts;
    }

    public void register(HttpServer server) {
        server.createContext("/nft/evidence", this::evidence);
        // The Scripts page: k6 script, stub rules and chaos samples as deployed now.
        server.createContext("/nft/scripts", e -> handle(e, scripts::overview));
    }

    private void evidence(HttpExchange exchange) throws IOException {
        Matcher match = PATH.matcher(Http.path(exchange));
        if (!match.matches()) {
            notFound(exchange);
            return;
        }
        UUID id = UUID.fromString(match.group(1));
        String action = match.group(2);
        if (action == null && is(exchange, "GET")) {
            handle(exchange, () -> {
                ObjectNode result = github.status(id);
                result.set("files", evidence.list(id));
                return result;
            });
        } else if ("/file".equals(action) && is(exchange, "GET")) {
            file(exchange, id);
        } else if ("/zip".equals(action) && is(exchange, "GET")) {
            zip(exchange, id);
        } else if ("/logs".equals(action) && is(exchange, "POST")) {
            handle(exchange, () -> {
                evidence.captureLogs(id);
                return evidence.list(id);
            });
        } else if ("/github".equals(action) && is(exchange, "POST")) {
            handle(exchange, () -> github.publish(id));
        } else {
            respond(exchange, 405, Map.of("error", "Method not allowed"));
        }
    }

    private void file(HttpExchange exchange, UUID id) throws IOException {
        String query = exchange.getRequestURI().getRawQuery() == null ? "" : exchange.getRequestURI().getRawQuery();
        String path = null;
        for (String part : query.split("&")) {
            if (part.startsWith("path=")) {
                path = URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8);
            }
        }
        try {
            String content = path == null ? null : evidence.files(id).get(path);
            if (content == null) {
                respond(exchange, 404, Map.of("error", "No such file for this run"));
                return;
            }
            Http.respondBytes(exchange, 200, path.endsWith(".json") ? "application/json; charset=utf-8"
                    : "text/plain; charset=utf-8", content.getBytes(StandardCharsets.UTF_8), null);
        } catch (IllegalArgumentException e) {
            respond(exchange, 404, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            respond(exchange, 500, Map.of("error", "Could not read the file: " + e.getMessage()));
        }
    }

    private void zip(HttpExchange exchange, UUID id) throws IOException {
        try {
            Http.respondBytes(exchange, 200, "application/zip", evidence.zip(id),
                    "attachment; filename=\"nft-evidence-" + id.toString().substring(0, 8) + ".zip\"");
        } catch (IllegalArgumentException e) {
            respond(exchange, 404, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            respond(exchange, 500, Map.of("error", "Could not build the zip: " + e.getMessage()));
        }
    }
}
