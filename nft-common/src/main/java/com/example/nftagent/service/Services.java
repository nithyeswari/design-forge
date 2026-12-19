package com.example.nftagent.service;

import com.example.nftagent.analysis.AnalysisTools;
import com.example.nftagent.analysis.Assessment;
import com.example.nftagent.design.DesignStore;
import com.example.nftagent.design.DesignTools;
import com.example.nftagent.environment.BookingStore;
import com.example.nftagent.environment.Environment;
import com.example.nftagent.platform.AgentClient;
import com.example.nftagent.platform.AiCalls;
import com.example.nftagent.platform.Backstage;
import com.example.nftagent.platform.DynatraceClient;
import com.example.nftagent.platform.GitHubArchive;
import com.example.nftagent.platform.GitHubWriter;
import com.example.nftagent.platform.Kubernetes;
import com.example.nftagent.platform.PaymentData;
import com.example.nftagent.platform.Readiness;
import com.example.nftagent.platform.SourceCode;
import com.example.nftagent.platform.TopologyClient;
import com.example.nftagent.runs.RemoteRunner;
import com.example.nftagent.runs.RunStarter;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.stubs.StubManager;
import com.example.nftagent.stubs.StubStore;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The shared pieces each NFT service is built from, made from environment variables the first time
 * a service asks for one. Services share state only through Postgres and HTTP.
 */
public final class Services {
    private static final int DATABASE_ATTEMPTS = 24;

    /** Makes one piece. */
    @FunctionalInterface
    public interface Maker<T> {
        T make() throws Exception;
    }

    /** A store that connects and creates its tables when it is made. */
    @FunctionalInterface
    public interface StoreMaker<T> {
        T make(String url, String user, String password) throws SQLException;
    }

    private final Map<String, Object> made = new HashMap<>();

    @SuppressWarnings("unchecked")
    private <T> T once(String name, Maker<T> maker) throws Exception {
        if (!made.containsKey(name)) {
            made.put(name, maker.make());
        }
        return (T) made.get(name);
    }

    /**
     * Opens a store, trying for two minutes: Postgres can start after this service, and services
     * that start together can collide while creating the same tables.
     */
    public <T> T store(StoreMaker<T> maker) throws SQLException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return maker.make(requireEnv("DB_URL"), requireEnv("DB_USER"), requireEnv("DB_PASSWORD"));
            } catch (SQLException e) {
                if (attempt >= DATABASE_ATTEMPTS) {
                    throw e;
                }
                System.err.println("Database not ready: " + e.getMessage());
                Thread.sleep(5000);
            }
        }
    }

    public Kubernetes kubernetes() throws Exception {
        return once("kubernetes", Kubernetes::new);
    }

    public Readiness readiness() throws Exception {
        return once("readiness", () -> new Readiness(kubernetes()));
    }

    public TopologyClient topology() throws Exception {
        return once("topology", () -> new TopologyClient(env("TOPOLOGY_URL", "http://topology-agent:8080")));
    }

    public RunStore runs() throws Exception {
        return once("runs", () -> store(RunStore::new));
    }

    public DesignStore designs() throws Exception {
        return once("designs", () -> store(DesignStore::new));
    }

    public BookingStore bookings() throws Exception {
        return once("bookings", () -> store(BookingStore::new));
    }

    public StubStore stubStore() throws Exception {
        return once("stubStore", () -> store(StubStore::new));
    }

    public PaymentData payments() throws Exception {
        return once("payments", () -> new PaymentData(requireEnv("DB_URL"), requireEnv("DB_USER"), requireEnv("DB_PASSWORD")));
    }

    public AiCalls ai() throws Exception {
        String model = env("CLAUDE_MODEL", "claude-opus-5-5");
        return once("ai", () -> store((url, user, password) -> new AiCalls(url, user, password, model)));
    }

    /** Directly, or through Backstage's proxy plugin. Null when neither is set up; the tools then say so. */
    public DynatraceClient dynatrace() throws Exception {
        String url = env("DT_APPS_URL", "");
        if (!url.isBlank()) {
            return once("dynatrace", () -> new DynatraceClient(url, env("DT_QUERY_TOKEN", "")));
        }
        return Backstage.configured()
                ? once("dynatrace", () -> new DynatraceClient(Backstage.proxy(Backstage.DYNATRACE), Backstage.token())) : null;
    }

    /** The deployed commit, downloaded from GitHub; a local git archive when GitHub is not set up. */
    public SourceCode source() throws Exception {
        return once("source", () -> GitHubArchive.configured() ? SourceCode.load()
                : SourceCode.load(Path.of(env("SOURCE_ARCHIVE", SourceCode.DEFAULT_ARCHIVE.toString()))));
    }

    /** Opens pull requests, each only after a person approves. */
    public GitHubWriter gitHub() throws Exception {
        return once("gitHub", () -> new GitHubWriter(env("GITHUB_TOKEN", ""), env("GITHUB_REPO", ""), env("GITHUB_BASE", "main")));
    }

    public Assessment.Targets targets() throws Exception {
        return once("targets", Assessment.Targets::fromEnv);
    }

    public AnalysisTools analysisTools() throws Exception {
        return once("analysisTools", () -> new AnalysisTools(runs(), payments(), dynatrace(), kubernetes(), targets()));
    }

    public DesignTools designTools() throws Exception {
        return once("designTools", () -> new DesignTools(runs(), payments(), targets()));
    }

    public StubManager stubs() throws Exception {
        return once("stubs", () -> new StubManager(kubernetes(), topology(), source(), stubStore()));
    }

    public Environment environment() throws Exception {
        return once("environment", () -> new Environment(kubernetes(), runs(), designs(), bookings(), readiness(), topology()));
    }

    /** Starts tests through nft-runner. Starting waits for stubs to be ready, which can take minutes. */
    public RunStarter remoteRunner() throws Exception {
        return once("remoteRunner", () -> new RemoteRunner(
                new AgentClient(env("RUNNER_URL", "http://nft-runner:8080"), Duration.ofMinutes(6)), runs()));
    }

    public static Path k6Script() {
        return Path.of(env("K6_SCRIPT", "/scripts/payments.js"));
    }

    /** The system under test. */
    public static String target() {
        return env("TARGET_URL", "http://payment-service:8080");
    }

    /** A server with GET /health. Add routes, then start it. */
    public static HttpServer server() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/health", exchange -> {
            byte[] ok = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (var out = exchange.getResponseBody()) {
                out.write(ok);
            }
        });
        return server;
    }

    public static String env(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " must be set");
        }
        return value;
    }
}
