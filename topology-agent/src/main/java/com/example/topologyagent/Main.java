package com.example.topologyagent;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.agents.RunConfig;
import com.google.adk.models.Claude;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * HTTP front end, reached only through payment-service:
 * GET /topology, PUT or DELETE /topology/{component}, DELETE /topology/{component}/stub,
 * GET or PUT /topology/{component}/stub/responses, GET /topology/{component}/stub/mappings, PUT /topology/{component}/resources {"cpu", "memory"},
 * PUT /topology/{component}/stress {"cpuLoad", "memoryMb", "minutes"}, DELETE /topology/chaos/{kind}/{name},
 * GET, PUT or DELETE /topology/catalog, GET /topology/code (snapshot commit and the code map),
 * GET /topology/code/{component},
 * and POST /instruct {"instruction": "..."} which runs the ADK agent.
 */
public final class Main {
    /** The model in use, reported with each answer\'s token counts. */
    private static volatile String model = "unknown";
    private static final int MAX_BODY_BYTES = CatalogParser.MAX_CHARS + 1024;
    private static final String USER = "topology-page";
    private static final ObjectMapper JSON = new ObjectMapper();

    private Main() {
    }

    public static void main(String[] args) throws IOException, GeneralSecurityException {
        var kubernetes = new KubernetesInfrastructure();
        Topology.NAMESPACE_HINT = kubernetes.namespace();
        var topology = topology(kubernetes);
        model = System.getenv().getOrDefault("CLAUDE_MODEL", "claude-opus-5-5");
        // The deployed commit, downloaded from GitHub; a local git archive when GitHub is not set up.
        var source = GitHubArchive.configured() ? SourceCode.load()
                : SourceCode.load(Path.of(System.getenv().getOrDefault("SOURCE_ARCHIVE", SourceCode.DEFAULT_ARCHIVE.toString())));
        var code = new CodeTools(source, topology);
        var agent = TopologyAgent.create(new InfraTools(topology), code, topology.components(),
                System.getenv("SYSTEM_DESCRIPTION"), new Claude(model, AnthropicOkHttpClient.fromEnv()));
        var runner = new InMemoryRunner(agent);

        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/health", e -> respond(e, 200, Map.of("status", "ok")));
        server.createContext("/topology/code", e -> handleCode(e, topology, code, source));
        server.createContext("/topology", e -> handleTopology(e, topology));
        server.createContext("/instruct", e -> handleInstruct(e, runner));
        // Read-only pod states, logs and events for the Pods page; no model involved.
        server.createContext("/pods", new PodsView(kubernetes)::handle);
        server.start();
        System.out.println("topology-agent listening on 8080 with model " + model);
    }

    /**
     * The system to act on: from Backstage's catalog when BACKSTAGE_SYSTEM is set, from
     * CATALOG_FILE, or the bundled payments definition.
     */
    private static Topology topology(KubernetesInfrastructure kubernetes) throws IOException {
        String system = System.getenv().getOrDefault("BACKSTAGE_SYSTEM", "").strip();
        String file = System.getenv().getOrDefault("CATALOG_FILE", "").strip();
        if (!system.isEmpty()) {
            if (!Backstage.configured()) {
                throw new IllegalStateException("BACKSTAGE_SYSTEM needs BACKSTAGE_URL and BACKSTAGE_TOKEN");
            }
            try {
                // Any failure stops the start, and Kubernetes tries again: never act on a different system instead.
                return new Topology(kubernetes, BackstageCatalog.load(Backstage.url(), Backstage.token(), system));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while reading the Backstage catalog", e);
            }
        }
        return file.isEmpty() ? new Topology(kubernetes) : new Topology(kubernetes, Files.readString(Path.of(file)));
    }

    private static void handleTopology(HttpExchange exchange, Topology topology) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            if (path.equals("/topology") && method.equals("GET")) {
                respond(exchange, 200, topology.view());
            } else if (path.equals("/topology/catalog")) {
                handleCatalog(exchange, topology, method);
            } else if (path.matches("/topology/chaos/[a-zA-Z]+/[-a-z0-9.]+") && method.equals("DELETE")) {
                String[] parts = path.split("/");
                topology.removeExperiment(parts[3], parts[4]);
                respond(exchange, 200, topology.view());
            } else if (path.matches("/topology/[a-z0-9-]+/resources") && method.equals("PUT")) {
                var body = JSON.readTree(body(exchange));
                topology.setResources(path.split("/")[2], body.path("cpu").asText("normal"), body.path("memory").asText("normal"));
                respond(exchange, 200, topology.view());
            } else if (path.matches("/topology/[a-z0-9-]+/stress") && method.equals("PUT")) {
                var body = JSON.readTree(body(exchange));
                topology.setStress(path.split("/")[2], body.path("cpuLoad").asInt(0), body.path("memoryMb").asInt(0),
                        body.path("minutes").asInt(10));
                respond(exchange, 200, topology.view());
            } else if (path.matches("/topology/[a-z0-9-]+/stub/mappings") && method.equals("GET")) {
                respond(exchange, 200, topology.liveMappings(path.split("/")[2]));
            } else if (path.matches("/topology/[a-z0-9-]+/stub/responses") && method.equals("GET")) {
                respond(exchange, 200, topology.responses(path.split("/")[2]));
            } else if (path.matches("/topology/[a-z0-9-]+/stub/responses") && method.equals("PUT")) {
                topology.setResponses(path.split("/")[2], StubResponses.choices(JSON.readTree(body(exchange)).path("responses")));
                respond(exchange, 200, topology.view());
            } else if (path.matches("/topology/[a-z0-9-]+/stub") && method.equals("DELETE")) {
                topology.unstub(path.substring("/topology/".length(), path.length() - "/stub".length()));
                respond(exchange, 200, topology.view());
            } else if (path.startsWith("/topology/") && (method.equals("PUT") || method.equals("DELETE"))) {
                String component = path.substring("/topology/".length());
                if (method.equals("DELETE")) {
                    topology.setState(component, "up");
                } else {
                    var body = JSON.readTree(body(exchange));
                    topology.setState(component, body.path("mode").asText(""), body.path("stubProfile").asText(null));
                    if (body.path("mode").asText("").equals("stub") && body.path("responses").size() > 0) {
                        topology.setResponses(component, StubResponses.choices(body.path("responses")));
                    }
                }
                respond(exchange, 200, topology.view());
            } else {
                respond(exchange, 404, Map.of("error", "Not found"));
            }
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            respond(exchange, 503, Map.of("error", "Interrupted"));
        } catch (IOException e) {
            System.err.println("Infrastructure call failed: " + e.getMessage());
            respond(exchange, 502, Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())));
        }
    }

    private static void handleCode(HttpExchange exchange, Topology topology, CodeTools code, SourceCode source)
            throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            respond(exchange, 405, Map.of("error", "Use GET"));
            return;
        }
        String path = exchange.getRequestURI().getPath().replaceAll("/+$", "");
        if (path.equals("/topology/code")) {
            List<Object> components = new ArrayList<>();
            for (CatalogEntity entity : topology.entities()) {
                components.add(code.codeMap(entity));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("available", source.available());
            body.put("commit", source.commit());
            body.put("files", source.fileCount());
            body.put("components", components);
            respond(exchange, 200, body);
        } else {
            Map<String, Object> map = code.getComponentCode(path.substring("/topology/code/".length()));
            respond(exchange, map.containsKey("error") ? 404 : 200, map);
        }
    }

    private static void handleCatalog(HttpExchange exchange, Topology topology, String method)
            throws IOException, InterruptedException {
        switch (method) {
            case "GET" -> {
                byte[] bytes = topology.catalog().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
            case "PUT" -> {
                topology.replaceCatalog(new String(body(exchange), StandardCharsets.UTF_8));
                respond(exchange, 200, topology.view());
            }
            case "DELETE" -> {
                topology.resetCatalog();
                respond(exchange, 200, topology.view());
            }
            default -> respond(exchange, 405, Map.of("error", "Method not allowed"));
        }
    }

    private static void handleInstruct(HttpExchange exchange, InMemoryRunner runner) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, Map.of("error", "Use POST"));
            return;
        }
        String instruction = JSON.readTree(body(exchange)).path("instruction").asText("");
        if (instruction.isBlank()) {
            respond(exchange, 400, Map.of("error", "Body must be JSON with an instruction field"));
            return;
        }
        long[] used = new long[3];
        try {
            respond(exchange, 200, Map.of("answer", run(runner, instruction, used), "usage", usage(used)));
        } catch (RuntimeException e) {
            System.err.println("Agent run failed: " + e);
            respond(exchange, 502, Map.of("error", "Agent run failed: " + e.getMessage(), "usage", usage(used)));
        }
    }

    private static String run(InMemoryRunner runner, String instruction, long[] used) {
        Session session = runner.sessionService().createSession(runner.appName(), USER).blockingGet();
        try {
            var answer = new StringBuilder();
            runner.runAsync(session.userId(), session.id(), Content.fromParts(Part.fromText(instruction)),
                            RunConfig.builder().build())
                    .blockingForEach(event -> {
                        event.usageMetadata().ifPresent(usage -> {
                            used[0]++;
                            used[1] += usage.promptTokenCount().orElse(0);
                            used[2] += usage.candidatesTokenCount().orElse(0);
                        });
                        if (event.finalResponse()) {
                            answer.append(event.stringifyContent());
                        }
                    });
            return answer.toString();
        } finally {
            runner.sessionService().deleteSession(runner.appName(), USER, session.id()).blockingAwait();
        }
    }

    /** The tokens one answer used, sent back so payment-service can record what each paid call cost. */
    private static Map<String, Object> usage(long[] used) {
        return Map.of("model", model, "modelCalls", used[0], "inputTokens", used[1], "outputTokens", used[2]);
    }

    private static byte[] body(HttpExchange exchange) throws IOException {
        try (var in = exchange.getRequestBody()) {
            return in.readNBytes(MAX_BODY_BYTES);
        }
    }

    static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
