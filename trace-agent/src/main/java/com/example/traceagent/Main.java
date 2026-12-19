package com.example.traceagent;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.agents.BaseAgent;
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
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * HTTP front end for the agent:
 * POST /ask {"question": "..."} runs the ADK agent;
 * GET /traces/{id} returns the raw Dynatrace data (and the payment row, when a database is set) without calling the model.
 */
public final class Main {
    /** The model in use, reported with each answer\'s token counts. */
    private static volatile String model = "unknown";
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final String USER = "dashboard-user";
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Together these wait up to 60 seconds for a new trace, inside the 180-second page timeout. */
    private static final int EMPTY_RETRIES = 4;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(15);

    private Main() {
    }

    public static void main(String[] args) throws IOException {
        int lookbackHours = Integer.parseInt(System.getenv().getOrDefault("DT_LOOKBACK_HOURS", "72"));
        // Dynatrace directly when DT_APPS_URL is set, otherwise through Backstage's proxy plugin.
        boolean direct = !System.getenv().getOrDefault("DT_APPS_URL", "").isBlank();
        if (!direct && !Backstage.configured()) {
            throw new IllegalStateException("Set BACKSTAGE_URL and BACKSTAGE_TOKEN, or DT_APPS_URL and DT_QUERY_TOKEN");
        }
        var dynatrace = direct
                ? new DynatraceClient(requireEnv("DT_APPS_URL"), System.getenv().getOrDefault("DT_QUERY_TOKEN", ""))
                : new DynatraceClient(Backstage.proxy(Backstage.DYNATRACE), Backstage.token());
        var agentTraces = new TraceTools(dynatrace, lookbackHours, EMPTY_RETRIES, RETRY_DELAY);
        var rawTraces = new TraceTools(dynatrace, lookbackHours);
        // Optional: only the payments app has this database. Without it the agent uses traces, logs and code.
        String dbUrl = System.getenv("DB_URL");
        var payments = dbUrl == null || dbUrl.isBlank() ? null
                : new PaymentTools(dbUrl, requireEnv("DB_USER"), requireEnv("DB_PASSWORD"));
        // On GKE the source comes from GitHub at the deployed commit; locally CODE_ROOT is a mounted folder.
        Path codeRoot;
        if (GitHubArchive.configured()) {
            codeRoot = Path.of(System.getenv().getOrDefault("CODE_CACHE", "/tmp/source"));
            SourceDownload.start(codeRoot);
        } else if (System.getenv("CODE_ROOT") != null && !System.getenv("CODE_ROOT").isBlank()) {
            codeRoot = Path.of(System.getenv("CODE_ROOT"));
        } else {
            // No source configured: start anyway, and the code tools find nothing.
            System.err.println("No GITHUB_REPO and SOURCE_COMMIT with a way to read them, and no CODE_ROOT: the code tools have no source");
            codeRoot = java.nio.file.Files.createDirectories(Path.of("/tmp/source"));
        }
        var code = new CodeTools(codeRoot);
        var runner = new InMemoryRunner(createAgent(agentTraces, payments, code));

        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/health", e -> respond(e, 200, Map.of("status", "ok")));
        server.createContext("/traces/", e -> handleTrace(e, rawTraces, payments));
        server.createContext("/ask", e -> handleAsk(e, runner));
        // The Log search page: Dynatrace log queries built from checked values; no model involved.
        server.createContext("/logs/", new LogSearch(dynatrace)::handle);
        server.start();
        System.out.println("trace-agent listening on 8080");
    }

    /** Uses Claude when an Anthropic key is set, otherwise the Gemini model name. */
    private static BaseAgent createAgent(TraceTools traces, PaymentTools payments, CodeTools code) {
        String system = System.getenv("SYSTEM_DESCRIPTION");
        String anthropicKey = System.getenv("ANTHROPIC_API_KEY");
        if (anthropicKey != null && !anthropicKey.isBlank()) {
            model = System.getenv().getOrDefault("CLAUDE_MODEL", "claude-opus-5-5");
            System.out.println("Using model " + model);
            return TraceAgent.create(traces, payments, code, system, new Claude(model, AnthropicOkHttpClient.fromEnv()));
        }
        model = System.getenv().getOrDefault("GEMINI_MODEL", "gemini-flash-latest");
        System.out.println("Using model " + model);
        return TraceAgent.create(traces, payments, code, system, model);
    }

    private static void handleTrace(HttpExchange exchange, TraceTools traces, PaymentTools payments) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, Map.of("error", "Use GET"));
            return;
        }
        String traceId = exchange.getRequestURI().getPath().substring("/traces/".length());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("spans", traces.getTraceSpans(traceId));
        result.put("logs", traces.getTraceLogs(traceId));
        if (payments != null) {
            result.put("payment", payments.getPaymentByTraceId(traceId));
        }
        respond(exchange, 200, result);
    }

    private static void handleAsk(HttpExchange exchange, InMemoryRunner runner) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, Map.of("error", "Use POST"));
            return;
        }
        String question;
        try (var body = exchange.getRequestBody()) {
            question = JSON.readTree(body.readNBytes(MAX_BODY_BYTES)).path("question").asText("");
        } catch (IOException e) {
            respond(exchange, 400, Map.of("error", "Body must be JSON with a question field"));
            return;
        }
        if (question.isBlank()) {
            respond(exchange, 400, Map.of("error", "Body must be JSON with a question field"));
            return;
        }
        long[] used = new long[3];
        try {
            respond(exchange, 200, Map.of("answer", ask(runner, question, used), "usage", usage(used)));
        } catch (RuntimeException e) {
            System.err.println("Agent run failed: " + e);
            respond(exchange, 502, Map.of("error", "Agent run failed: " + e.getMessage(), "usage", usage(used)));
        }
    }

    private static String ask(InMemoryRunner runner, String question, long[] used) {
        Session session = runner.sessionService().createSession(runner.appName(), USER).blockingGet();
        try {
            var answer = new StringBuilder();
            runner.runAsync(session.userId(), session.id(), Content.fromParts(Part.fromText(question)),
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

    static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set");
        }
        return value;
    }
}
