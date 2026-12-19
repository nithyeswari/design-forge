package com.example.nftagent.changes;

import com.example.nftagent.analysis.AnalysisTools;
import com.example.nftagent.platform.AiCalls;
import com.example.nftagent.platform.GitHubWriter;
import com.example.nftagent.platform.SourceCode;
import com.example.nftagent.platform.TopologyClient;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.runs.RunStarter;
import com.example.nftagent.stubs.StubManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the tests in step with each new version:
 * <ol>
 *   <li>At start-up, compares the deployed commit with the one deployed before.</li>
 *   <li>Works out the facts in code ({@link ChangeFacts}). When no component code or catalog
 *       changed, it stops there: no AI call and no pull request.</li>
 *   <li>Asks the Change agent for a proposal, which code checks ({@link ChangeProposal}).</li>
 *   <li>Opens one pull request with the impact report, the stub rules and the regression plan.</li>
 *   <li>Every minute, checks the pull request. Once a reviewer approves it or it is merged, puts
 *       the stub rules live, starts the regression test, and posts the verdict on the pull request.</li>
 * </ol>
 * Nothing runs or changes before a person approves the pull request.
 */
public class ChangeManager {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration POLL = Duration.ofSeconds(60);
    /** Guardrail: an approved regression test that cannot start within this time is given up. */
    private static final Duration START_LIMIT = Duration.ofHours(6);

    private final ChangeStore store;
    private final ChangeAgent agent;
    private final GitHubWriter github;
    private final TopologyClient topology;
    private final StubManager stubs;
    private final RunStarter runner;
    private final RunStore runs;
    private final AnalysisTools analysis;
    private final ExecutorService analyses = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor();
    private volatile String state = "Starting";

    public ChangeManager(ChangeStore store, ChangeAgent agent, GitHubWriter github, TopologyClient topology,
                         StubManager stubs, RunStarter runner, RunStore runs, AnalysisTools analysis) {
        this.store = store;
        this.agent = agent;
        this.github = github;
        this.topology = topology;
        this.stubs = stubs;
        this.runner = runner;
        this.runs = runs;
        this.analysis = analysis;
    }

    public boolean enabled() {
        return github.configured() && !"false".equalsIgnoreCase(System.getenv().getOrDefault("CHANGE_AGENT_ENABLED", "true"));
    }

    public String deployedCommit() {
        String env = System.getenv().getOrDefault("SOURCE_COMMIT", "").strip();
        return env.isEmpty() ? stubs.source().commit() : env;
    }

    /** Clears analyses a restart interrupted, then detects a new deploy and starts watching pull requests. */
    public void start() {
        try {
            for (ChangeStore.Change change : store.open()) {
                if (change.status().equals("ANALYSING")) {
                    store.setStatus(change.id(), "FAILED", "Interrupted by a restart of the NFT agent. Analyse again.");
                }
            }
        } catch (Exception e) {
            System.err.println("Could not clear interrupted change analyses: " + e.getMessage());
        }
        if (!enabled()) {
            state = github.configured() ? "Switched off (CHANGE_AGENT_ENABLED=false)" : "Off: GitHub is not set up";
            return;
        }
        Thread detect = new Thread(this::detect, "change-detect");
        detect.setDaemon(true);
        detect.start();
        watcher.scheduleWithFixedDelay(this::poll, POLL.toSeconds(), POLL.toSeconds(), TimeUnit.SECONDS);
    }

    private void detect() {
        try {
            // The deployed source downloads in the background; the analysis needs it.
            for (int i = 0; i < 90 && !stubs.source().available(); i++) {
                Thread.sleep(10_000);
            }
            String deployed = deployedCommit();
            if (deployed == null || !deployed.matches("[0-9a-f]{7,40}")) {
                state = "Off: the deployed commit is not known";
                return;
            }
            String last = store.lastDeploy().orElse(null);
            store.recordDeploy(deployed);
            if (last == null) {
                state = "Watching. First version seen: " + deployed.substring(0, 7) + ", nothing to compare with yet";
            } else if (last.equals(deployed)) {
                state = "Watching. Version " + deployed.substring(0, 7) + " was already analysed";
            } else if (store.exists(last, deployed)) {
                state = "Watching. " + last.substring(0, 7) + " -> " + deployed.substring(0, 7) + " was already analysed";
            } else {
                state = "Watching. New version " + deployed.substring(0, 7) + " detected";
                ChangeStore.Change change = store.create(last, deployed, "automatic");
                analyses.submit(() -> analyse(change.id(), AiCalls.Trigger.AUTOMATIC));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            state = "Could not check for a new version: " + e.getMessage();
            System.err.println(state);
        }
    }

    /** A person asks for the change from an earlier commit to the deployed one. One paid Claude call when code changed. */
    public ChangeStore.Change request(String from) throws Exception {
        if (!enabled()) {
            throw new IllegalStateException("The Change agent is off: " + state);
        }
        String commit = from == null ? "" : from.strip();
        if (!commit.matches("[0-9a-f]{7,40}")) {
            throw new IllegalArgumentException("Give the earlier commit id, such as 18a02d5");
        }
        String deployed = deployedCommit();
        if (deployed.startsWith(commit) || commit.startsWith(deployed)) {
            throw new IllegalArgumentException("That is the deployed version. Give an earlier commit");
        }
        for (ChangeStore.Change open : store.open()) {
            if (open.status().equals("ANALYSING")) {
                throw new IllegalStateException("A change is being analysed now. Wait for it to finish.");
            }
        }
        ChangeStore.Change change = store.create(commit, deployed, "person");
        analyses.submit(() -> analyse(change.id(), AiCalls.Trigger.PERSON));
        return change;
    }

    public ObjectNode status() {
        ObjectNode status = JSON.createObjectNode();
        status.put("enabled", enabled());
        status.put("state", state);
        status.put("deployedCommit", deployedCommit());
        status.put("repo", github.repo());
        status.put("maxRegressionMinutes", ChangeProposal.MAX_REGRESSION_MINUTES);
        status.put("maxRegressionUsers", ChangeProposal.MAX_REGRESSION_USERS);
        return status;
    }

    /** How long to wait between attempts to reach topology-agent. */
    static final List<Duration> TOPOLOGY_WAITS = List.of(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(20),
            Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(60));

    /**
     * The live topology, which holds the catalog code map. A deploy restarts topology-agent at the
     * same time as nft-agent, so right after a deploy it may not answer yet: keep trying for about
     * three minutes before giving up.
     */
    private JsonNode topologyWhenReady(UUID id) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return topology.view();
            } catch (java.io.IOException e) {
                if (attempt >= TOPOLOGY_WAITS.size()) {
                    throw new java.io.IOException("topology-agent did not answer: " + e.getMessage(), e);
                }
                store.setStatus(id, "ANALYSING", "Waiting for topology-agent to start, for the component map");
                Thread.sleep(TOPOLOGY_WAITS.get(attempt).toMillis());
            }
        }
    }

    private void analyse(UUID id, AiCalls.Trigger trigger) {
        try {
            ChangeStore.Change change = store.find(id).orElseThrow();
            store.setStatus(id, "ANALYSING", "Comparing " + shortId(change.from()) + " with " + shortId(change.to()));
            JsonNode compare = github.compare(change.from(), change.to());
            List<ChangeFacts.ChangedFile> files = ChangeFacts.fromCompare(compare);
            List<ChangeFacts.Component> components = ChangeFacts.fromTopology(topologyWhenReady(id));
            SourceCode before = SourceCode.at(change.from());
            SourceCode after = stubs.source();
            ObjectNode facts = ChangeFacts.build(change.from(), change.to(), files, components, before, after);
            store.setFacts(id, facts);
            if (!facts.path("needsAgent").asBoolean()) {
                store.setStatus(id, "NO_IMPACT", files.isEmpty() ? "No files changed."
                        : "No component code or catalog changed (" + String.join(", ", strings(facts.path("areas")))
                        + "), so the tests and stubs stay as they are. No AI call was made.");
                return;
            }
            store.setStatus(id, "ANALYSING", "The Change agent is reading the change");
            Map<String, String> patches = new HashMap<>();
            files.forEach(f -> patches.put(f.path(), f.patch()));
            ObjectNode proposal = agent.analyse(new ChangeTools.Context(facts, patches, before, after, components), trigger, id.toString());
            store.setProposal(id, proposal);
            ChangeStore.Change done = store.find(id).orElseThrow();
            String url = github.openPullRequest(branch(done), title(done, proposal), title(done, proposal),
                    ChangeReport.pullRequestBody(done, facts, proposal), prFiles(done, facts, proposal));
            store.setPullRequest(id, url);
            store.setStatus(id, "PR_OPEN", "Waiting for a reviewer to approve or merge the pull request");
        } catch (Exception e) {
            System.err.println("Change " + id + " failed: " + e);
            try {
                store.setStatus(id, "FAILED", "Analysis failed: " + e.getMessage());
            } catch (Exception inner) {
                System.err.println("Could not store the failure: " + inner.getMessage());
            }
        }
    }

    public static Map<String, String> prFiles(ChangeStore.Change change, ObjectNode facts, ObjectNode proposal) throws Exception {
        String folder = "nft-changes/" + shortId(change.to());
        Map<String, String> files = new LinkedHashMap<>();
        files.put(folder + "/README.md", ChangeReport.markdown(change, facts, proposal));
        files.put(folder + "/facts.json", pretty(facts));
        files.put(folder + "/regression-plan.json", pretty(proposal.path("regressionPlan")));
        for (JsonNode update : proposal.path("stubUpdates")) {
            files.put(StubManager.repoFile(update.path("component").asText()), pretty(update.path("rules")));
        }
        return files;
    }

    /** Checks every open change's pull request and test. Also called from the Changes page. */
    public synchronized void poll() {
        try {
            for (ChangeStore.Change change : store.open()) {
                try {
                    switch (change.status()) {
                        case "PR_OPEN" -> checkPullRequest(change);
                        case "APPROVED" -> tryStart(change);
                        case "RUNNING_TEST" -> finishIfDone(change);
                        default -> {
                        }
                    }
                } catch (Exception e) {
                    System.err.println("Change " + change.id() + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("Could not check changes: " + e.getMessage());
        }
    }

    private void checkPullRequest(ChangeStore.Change change) throws Exception {
        int number = GitHubWriter.number(change.prUrl());
        if (number < 0) {
            return;
        }
        JsonNode pr = github.pullRequest(number);
        if (pr.path("merged").asBoolean()) {
            approved(change, "Merged by " + pr.path("merged_by").path("login").asText("a reviewer"));
        } else if (pr.path("state").asText().equals("closed")) {
            store.setStatus(change.id(), "REJECTED", "The pull request was closed without merging. Nothing was run or changed.");
        } else {
            // The latest review from each reviewer counts.
            Map<String, String> latest = new LinkedHashMap<>();
            for (JsonNode review : github.reviews(number)) {
                String state = review.path("state").asText();
                if (state.equals("APPROVED") || state.equals("CHANGES_REQUESTED") || state.equals("DISMISSED")) {
                    latest.put(review.path("user").path("login").asText(), state);
                }
            }
            if (latest.containsValue("APPROVED") && !latest.containsValue("CHANGES_REQUESTED")) {
                String who = latest.entrySet().stream().filter(e -> e.getValue().equals("APPROVED")).map(Map.Entry::getKey)
                        .findFirst().orElse("a reviewer");
                approved(change, "Approved by " + who);
            }
        }
    }

    private void approved(ChangeStore.Change change, String who) throws Exception {
        store.setStatus(change.id(), "APPROVED", who + ". Starting the regression test");
        tryStart(store.find(change.id()).orElseThrow());
    }

    private void tryStart(ChangeStore.Change change) throws Exception {
        String deployed = deployedCommit();
        if (!(deployed.startsWith(change.to()) || change.to().startsWith(deployed))) {
            store.setStatus(change.id(), "SUPERSEDED", "A newer version (" + shortId(deployed)
                    + ") is deployed now, so this change's test was not run. The newer version gets its own analysis.");
            return;
        }
        if (change.updatedAt().isBefore(Instant.now().minus(START_LIMIT)) && change.detail() != null
                && change.detail().startsWith("Waiting")) {
            store.setStatus(change.id(), "FAILED", "The regression test could not start within 6 hours. " + change.detail());
            return;
        }
        ObjectNode result = change.result() == null ? JSON.createObjectNode() : change.result().deepCopy();
        if (!result.path("stubsApplied").asBoolean()) {
            for (JsonNode update : change.proposal().path("stubUpdates")) {
                stubs.applyFromChange(update.path("component").asText(), update.path("rules"), change.id().toString(), change.to());
            }
            result.put("stubsApplied", true);
            store.setResult(change.id(), null, result);
        }
        try {
            RunStore.Run run = runner.start(change.proposal().path("regressionPlan"), null);
            store.setRun(change.id(), run.id());
            store.setStatus(change.id(), "RUNNING_TEST", "Regression test running: " + run.name());
            comment(change, "Approved. The regression test **" + run.name() + "** started (" + run.minutes()
                    + " minutes, up to " + run.vus() + " users). The verdict will be posted here.");
        } catch (IllegalStateException | IllegalArgumentException e) {
            // Readiness, a booking or another test: try again next minute, without touching updated_at's meaning.
            if (change.detail() == null || !change.detail().startsWith("Waiting")) {
                store.setStatus(change.id(), "APPROVED", "Waiting to start: " + e.getMessage());
            }
        }
    }

    private void finishIfDone(ChangeStore.Change change) throws Exception {
        RunStore.Run run = runs.find(change.runId()).orElseThrow();
        if (RunStore.ACTIVE.contains(run.status())) {
            return;
        }
        ObjectNode result = change.result() == null ? JSON.createObjectNode() : change.result().deepCopy();
        result.put("runStatus", run.status());
        result.put("runName", run.name());
        String verdict;
        try {
            ObjectNode assessment = analysis.assess(run);
            result.set("assessment", assessment);
            verdict = assessment.path("verdict").asText("NO_GO");
        } catch (Exception e) {
            result.put("assessmentError", e.getMessage());
            verdict = "NOT_ASSESSED";
        }
        if (run.summary() != null) {
            result.set("summary", run.summary());
        }
        store.setResult(change.id(), verdict, result);
        store.setStatus(change.id(), "DONE", "Regression test " + run.status().toLowerCase() + ": " + verdict.replace('_', ' '));
        comment(change, ChangeReport.verdictComment(run, verdict, result));
    }

    private void comment(ChangeStore.Change change, String body) {
        int number = GitHubWriter.number(change.prUrl());
        if (number < 0) {
            return;
        }
        try {
            github.comment(number, body + "\n\n_Posted by nft-change-agent._");
        } catch (Exception e) {
            System.err.println("Could not comment on " + change.prUrl() + ": " + e.getMessage());
        }
    }

    static String shortId(String commit) {
        return commit == null ? "" : commit.substring(0, Math.min(7, commit.length()));
    }

    private static String branch(ChangeStore.Change change) {
        return "nft-change/" + shortId(change.to()) + "-" + change.id().toString().substring(0, 8);
    }

    private static String title(ChangeStore.Change change, ObjectNode proposal) {
        return "Test updates for " + shortId(change.to()) + " (" + proposal.path("risk").asText() + " risk)";
    }

    private static List<String> strings(JsonNode array) {
        List<String> list = new java.util.ArrayList<>();
        array.forEach(n -> list.add(n.asText()));
        return list;
    }

    private static String pretty(JsonNode node) throws Exception {
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n";
    }
}
