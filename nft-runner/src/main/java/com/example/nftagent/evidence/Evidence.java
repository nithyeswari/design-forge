package com.example.nftagent.evidence;

import com.example.nftagent.analysis.AnalysisTools;
import com.example.nftagent.platform.Readiness;
import com.example.nftagent.platform.SourceCode;
import com.example.nftagent.platform.TopologyClient;
import com.example.nftagent.runs.RunListener;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.stubs.StubManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Keeps everything about a test run so it can be checked later, even after Dynatrace has dropped
 * its logs or the k6 script has changed. Captured as it happens, never by the model:
 * <ul>
 *   <li>at start: the plan, the k6 script and the exact Job that ran it, the topology (states,
 *       stubs, Chaos Mesh experiments and limits), each stubbed layer's rules and the exact
 *       mappings its WireMock served, the deployed commit and the readiness checks;</li>
 *   <li>at the end: k6's own output;</li>
 *   <li>90 seconds later, once Dynatrace has the data: every WARN and ERROR log from the services
 *       during the run (up to 5,000 lines) and the slowest operations.</li>
 * </ul>
 * The results, verdict and analysis are read from the run when asked for, so they are always the
 * latest. Every file is scrubbed of anything that looks like a credential before it is stored.
 */
public class Evidence implements RunListener {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int MAX_LOG_LINES = 5000;
    private static final List<Pattern> SECRETS = List.of(
            Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}"),
            Pattern.compile("dt0[a-z][0-9]{2}\\.[A-Za-z0-9._-]+"),
            Pattern.compile("sk-ant-[A-Za-z0-9_-]+"),
            Pattern.compile("gh[pousr]_[A-Za-z0-9]{20,}"),
            Pattern.compile("github_pat_[A-Za-z0-9_]{20,}"),
            Pattern.compile("(?i)(\"?(?:password|passwd|secret|token|api[_-]?key)\"?\\s*[:=]\\s*\"?)[^\"\\s,}]+"));

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final EvidenceStore store;
    private final RunStore runs;
    private final TopologyClient topology;
    private final StubManager stubs;
    private final SourceCode source;
    private final Readiness readiness;
    private final AnalysisTools tools;
    private final Path k6Script;

    public Evidence(EvidenceStore store, RunStore runs, TopologyClient topology, StubManager stubs, SourceCode source,
                    Readiness readiness, AnalysisTools tools, Path k6Script) {
        this.store = store;
        this.runs = runs;
        this.topology = topology;
        this.stubs = stubs;
        this.source = source;
        this.readiness = readiness;
        this.tools = tools;
        this.k6Script = k6Script;
    }

    @Override
    public void started(RunStore.Run run, Map<String, Object> job) {
        UUID id = run.id();
        keep(id, "plan.json", () -> json(run.plan() != null ? run.plan()
                : JSON.createObjectNode().put("type", run.type()).put("users", run.vus()).put("minutes", run.minutes())
                        .put("note", "A quick test from the Start a test form: the k6 script's built-in stages for this type.")));
        keep(id, "k6/payments.js", () -> Files.readString(k6Script));
        keep(id, "k6/job.json", () -> JSON.writeValueAsString(job));
        keep(id, "topology.json", () -> json(topology.view()));
        for (JsonNode stub : run.stubs()) {
            String component = stub.path("component").asText();
            keep(id, "stubs/" + component + ".json", () -> json(stubs.current(component)));
            // What WireMock really serves, including responses chosen on the Topology page.
            keep(id, "stubs/" + component + "-live.json", () -> json(topology.liveMappings(component)));
        }
        keep(id, "environment.json", () -> {
            ObjectNode environment = JSON.createObjectNode();
            environment.put("capturedAt", Instant.now().toString());
            environment.put("deployedCommit", String.valueOf(source.commit()));
            environment.set("readiness", readiness.check());
            environment.set("stubs", run.stubs());
            environment.set("warningsAtStart", run.warnings());
            return json(environment);
        });
    }

    @Override
    public void finished(RunStore.Run run, String k6Log) {
        if (k6Log != null) {
            keep(run.id(), "k6/output.log", () -> k6Log);
        }
        // Dynatrace has a run's last logs and spans about a minute and a half after it ends.
        scheduler.schedule(() -> captureLogs(run.id()), AnalysisTools.DATA_DELAY.toSeconds(), TimeUnit.SECONDS);
    }

    /** Copies the run's problem logs and slowest operations from Dynatrace. Also used to fill in an older run. */
    public void captureLogs(UUID id) {
        keep(id, "logs/problems.json", () -> json(JSON.valueToTree(tools.logs(id.toString(), true, MAX_LOG_LINES))));
        keep(id, "logs/slowest-operations.json", () -> json(JSON.valueToTree(tools.getSlowestOperations(id.toString()))));
    }

    /** Every file for the run, captured ones and those read from the run now, by path. */
    public Map<String, String> files(UUID id) throws Exception {
        RunStore.Run run = runs.find(id).orElseThrow(() -> new IllegalArgumentException("No such test run"));
        Map<String, String> files = new LinkedHashMap<>();
        Map<String, String> captured = new LinkedHashMap<>();
        for (EvidenceStore.File file : store.files(id)) {
            captured.put(file.path(), file.content());
        }
        files.put("README.md", readme(run, captured));
        ObjectNode result = runs.toJson(run);
        result.remove("analysis");
        result.remove("summary");
        files.put("results/run.json", json(result));
        if (run.summary() != null) {
            files.put("results/summary.json", json(run.summary()));
        }
        files.put("results/samples.json", json(runs.samples(id)));
        if (run.analysis() != null) {
            files.put("results/analysis.json", json(run.analysis()));
        }
        files.putAll(captured);
        files.replaceAll((path, content) -> scrub(content));
        return files;
    }

    /** The list for the run page: each file's path, size and what it is. */
    public ArrayNode list(UUID id) throws Exception {
        ArrayNode list = JSON.createArrayNode();
        Map<String, String> files = files(id);
        for (Map.Entry<String, String> file : files.entrySet()) {
            list.addObject().put("path", file.getKey()).put("bytes", file.getValue().getBytes(StandardCharsets.UTF_8).length)
                    .put("about", about(file.getKey()));
        }
        return list;
    }

    /** All the files in one zip, under the folder they would have in the repo. */
    public byte[] zip(UUID id) throws Exception {
        RunStore.Run run = runs.find(id).orElseThrow(() -> new IllegalArgumentException("No such test run"));
        String folder = folder(run);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files(id).entrySet()) {
                zip.putNextEntry(new ZipEntry(folder + "/" + file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** Where the run's files go in the repo: nft-results/2026-11-10-soak-30-min-1a2b3c4d. */
    public static String folder(RunStore.Run run) {
        Instant at = run.startedAt() != null ? run.startedAt() : run.createdAt();
        String name = run.name() != null && !run.name().isBlank() ? run.name() : run.type() + " " + run.vus() + " users";
        String slug = name.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (slug.length() > 40) {
            slug = slug.substring(0, 40).replaceAll("-$", "");
        }
        return "nft-results/" + DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC).format(at) + "-" + slug + "-"
                + run.id().toString().substring(0, 8);
    }

    static String scrub(String text) {
        String clean = text;
        for (Pattern secret : SECRETS) {
            clean = secret.matcher(clean).replaceAll(match -> match.groupCount() > 0 && match.group(1) != null
                    ? java.util.regex.Matcher.quoteReplacement(match.group(1)) + "[removed]" : "[removed]");
        }
        return clean;
    }

    private String readme(RunStore.Run run, Map<String, String> captured) throws Exception {
        JsonNode analysis = run.analysis();
        JsonNode summary = run.summary();
        StringBuilder md = new StringBuilder();
        md.append("# ").append(run.name() != null && !run.name().isBlank() ? run.name() : "NFT " + run.type() + " test").append("\n\n");
        md.append("| | |\n|---|---|\n");
        row(md, "Run", run.id().toString());
        row(md, "Type", run.type() + ", " + run.vus() + " users, " + run.minutes() + " minutes");
        row(md, "Status", run.status() + (run.detail() == null ? "" : " (" + run.detail().lines().findFirst().orElse("") + ")"));
        row(md, "Started", run.startedAt() == null ? "-" : run.startedAt().toString());
        row(md, "Ended", run.endedAt() == null ? "-" : run.endedAt().toString());
        if (analysis != null && analysis.has("verdict")) {
            row(md, "Verdict", analysis.path("verdict").asText().replace('_', ' ') + ", risk " + analysis.path("riskScore").asText());
        }
        if (summary != null) {
            row(md, "Results", summary.path("requests").asText("-") + " requests, " + summary.path("rps").asText("-")
                    + " per second, p95 " + summary.path("p95").asText("-") + " ms, error rate " + summary.path("errorRate").asText("-"));
        }
        row(md, "Deployed commit", commit(captured));
        row(md, "Stubbed", stubbed(run));
        row(md, "Chaos experiments", chaos(captured.get("topology.json")));
        md.append("\n");
        if (analysis != null && analysis.hasNonNull("headline")) {
            md.append("**Analysis:** ").append(analysis.path("headline").asText()).append("\n\n");
        }
        md.append("## Files\n\n");
        Set<String> paths = new LinkedHashSet<>(List.of("results/run.json", "results/summary.json", "results/samples.json",
                "results/analysis.json"));
        paths.addAll(captured.keySet());
        for (String path : paths) {
            md.append("- `").append(path).append("`: ").append(about(path)).append('\n');
        }
        if (!captured.containsKey("k6/payments.js")) {
            md.append("\nThis run is older than evidence capture, so the script, topology and k6 output were not kept.\n");
        }
        md.append("\nCaptured by nft-agent as the test ran. Service logs are copied from Dynatrace, WARN and ERROR only, ")
                .append("up to ").append(MAX_LOG_LINES).append(" lines. Anything that looked like a credential was removed.\n");
        return md.toString();
    }

    private static void row(StringBuilder md, String key, String value) {
        md.append("| ").append(key).append(" | ").append(value.replace("|", "/")).append(" |\n");
    }

    private static String commit(Map<String, String> captured) {
        try {
            String environment = captured.get("environment.json");
            return environment == null ? "-" : JSON.readTree(environment).path("deployedCommit").asText("-");
        } catch (IOException e) {
            return "-";
        }
    }

    private static String stubbed(RunStore.Run run) {
        StringBuilder text = new StringBuilder();
        for (JsonNode stub : run.stubs()) {
            text.append(text.isEmpty() ? "" : ", ").append(stub.path("component").asText())
                    .append(" (").append(stub.path("profile").asText()).append(')');
        }
        return text.isEmpty() ? "nothing" : text.toString();
    }

    /** Chaos Mesh experiments named anywhere in the topology: objects with a kind, a name and a state. */
    private static String chaos(String topologyJson) {
        if (topologyJson == null) {
            return "-";
        }
        Set<String> found = new LinkedHashSet<>();
        try {
            collect(JSON.readTree(topologyJson), found);
        } catch (IOException e) {
            return "-";
        }
        return found.isEmpty() ? "none" : String.join(", ", found);
    }

    private static void collect(JsonNode node, Set<String> found) {
        if (node.isObject() && node.has("kind") && node.has("name") && node.has("state")
                && node.path("kind").asText().endsWith("Chaos")) {
            found.add(node.path("kind").asText() + " " + node.path("name").asText() + " (" + node.path("state").asText() + ")");
        }
        node.forEach(child -> collect(child, found));
    }

    private static String about(String path) {
        return switch (path) {
            case "README.md" -> "summary of the run";
            case "plan.json" -> "the test plan k6 ran";
            case "k6/payments.js" -> "the k6 script, as deployed when the test started";
            case "k6/job.json" -> "the Kubernetes Job that ran k6, with the plan and target";
            case "k6/output.log" -> "k6's own output";
            case "topology.json" -> "every component's state, stubs, Chaos Mesh experiments and limits at the start";
            case "environment.json" -> "deployed commit, readiness checks and stubs at the start";
            case "results/run.json" -> "the run record: status, warnings, stubs";
            case "results/summary.json" -> "final figures: requests, rates, latency, errors";
            case "results/samples.json" -> "figures every 5 seconds";
            case "results/analysis.json" -> "checks, verdict and risk worked out in code, and the AI explanation";
            case "logs/problems.json" -> "WARN and ERROR logs from the services during the run, from Dynatrace";
            case "logs/slowest-operations.json" -> "slowest operations during the run, from Dynatrace";
            default -> path.startsWith("stubs/") && path.endsWith("-live.json")
                    ? "the exact rules this layer's WireMock served at the start, chosen responses included"
                    : path.startsWith("stubs/") ? "this layer's stub rules (repo or approved) when the test started" : "";
        };
    }

    private static String json(JsonNode node) throws IOException {
        return JSON.writeValueAsString(node);
    }

    @FunctionalInterface
    private interface Capture {
        String read() throws Exception;
    }

    /** Stores one file. A failure is logged and never affects the test. */
    private void keep(UUID id, String path, Capture capture) {
        try {
            String content = capture.read();
            if (content != null) {
                store.put(id, path, scrub(content));
            }
        } catch (Exception e) {
            System.err.println("Could not keep " + path + " for run " + id + ": " + e.getMessage());
        }
    }
}
