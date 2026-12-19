package com.example.nftagent.stubs;

import com.example.nftagent.platform.Endpoints;
import com.example.nftagent.platform.GitHubWriter;
import com.example.nftagent.platform.Kubernetes;
import com.example.nftagent.platform.SourceCode;
import com.example.nftagent.platform.TopologyClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The stub rules each stubbable component uses: where they live, how they compare with the
 * component's code, and approving or resetting them. Rules are only changed here, after a
 * person approves a draft that passed StubRules.check.
 */
public class StubManager {
    /** The ConfigMap the stub mounts, its file, the stub's Deployment and Service, and the rules in the repo. */
    record Target(String configMap, String key, String stubName, String repoFile) {
    }

    static final Map<String, Target> TARGETS = Map.of(
            "process", new Target("process-api-stub-mappings", "process.json", "process-api-stub",
                    "stubs/process-api/mappings/process.json"),
            "system", new Target("system-api-stub-mappings", "system.json", "system-api-stub",
                    "stubs/system-api/mappings/system.json"),
            "bank", new Target("bank-gateway-stub-mappings", "authorize.json", "bank-gateway-stub",
                    "stubs/bank-gateway/mappings/authorize.json"));
    static final String SOURCE_ANNOTATION = "dt-payments/stub-source";
    static final String DRAFT_ANNOTATION = "dt-payments/stub-draft";
    static final String COMMIT_ANNOTATION = "dt-payments/stub-commit";
    static final String CODE_HASH_ANNOTATION = "dt-payments/stub-code-hash";
    static final String APPROVED_AT_ANNOTATION = "dt-payments/stub-approved-at";

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Kubernetes kubernetes;
    private final TopologyClient topology;
    private final SourceCode source;
    private final StubStore store;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private GitHubWriter github;

    /** Approved rules are then also proposed to the repo as a pull request. Set once at start-up. */
    public void saveApprovedRulesTo(GitHubWriter github) {
        this.github = github;
    }

    public StubManager(Kubernetes kubernetes, TopologyClient topology, SourceCode source, StubStore store) {
        this.kubernetes = kubernetes;
        this.topology = topology;
        this.source = source;
        this.store = store;
    }

    public SourceCode source() {
        return source;
    }

    static Target target(String component) {
        Target target = TARGETS.get(component);
        if (target == null) {
            throw new IllegalArgumentException("Only these components have stubs: " + TARGETS.keySet());
        }
        return target;
    }

    /** The component's code map: its files, the endpoints it serves and calls, and its case labels. */
    public ObjectNode codeMap(String component) throws IOException, InterruptedException {
        JsonNode node = topology.node(component);
        List<String> paths = paths(node);
        ObjectNode map = JSON.createObjectNode();
        map.put("component", node.path("name").asText());
        map.put("target", node.path("failureTarget").asText(null));
        map.put("buildProfile", node.path("buildProfile").asText(null));
        map.put("commit", source.commit());
        map.set("files", JSON.valueToTree(paths));
        ArrayNode serves = map.putArray("serves");
        ArrayNode calls = map.putArray("calls");
        for (Endpoints.Endpoint endpoint : Endpoints.extract(source, paths)) {
            (endpoint.serves() ? serves : calls).add(endpoint.describe());
        }
        map.set("specialValues", JSON.valueToTree(Endpoints.caseLabels(source, paths)));
        if (!source.available()) {
            map.put("note", "The source snapshot is not mounted, so only the file list is known");
        }
        return map;
    }

    /** Checks rules against the code the component is built from right now. */
    public ObjectNode check(String component, JsonNode rules) throws IOException, InterruptedException {
        List<String> paths = paths(topology.node(component));
        List<Endpoints.Endpoint> served = Endpoints.extract(source, paths).stream().filter(Endpoints.Endpoint::serves).toList();
        return StubRules.check(rules, served, Endpoints.caseLabels(source, paths));
    }

    /** The live rules, where they came from, and whether they still match the code. */
    public ObjectNode current(String component) throws IOException, InterruptedException {
        Target target = target(component);
        JsonNode configMap = kubernetes.get(configMapPath(target));
        ObjectNode result = JSON.createObjectNode();
        result.put("component", component);
        result.put("stubName", target.stubName());
        result.put("repoFile", target.repoFile());
        result.put("sourceCommit", source.commit());
        if (configMap == null) {
            result.put("error", "The stub's rules ConfigMap " + target.configMap() + " does not exist yet");
            return result;
        }
        JsonNode annotations = configMap.path("metadata").path("annotations");
        String origin = annotations.path(SOURCE_ANNOTATION).asText("repo");
        result.put("origin", origin);
        result.put("draftId", annotations.path(DRAFT_ANNOTATION).asText(null));
        result.put("approvedAt", annotations.path(APPROVED_AT_ANNOTATION).asText(null));
        result.put("approvedAtCommit", annotations.path(COMMIT_ANNOTATION).asText(null));
        JsonNode rules = JSON.readTree(configMap.path("data").path(target.key()).asText("{}"));
        result.set("rules", rules);
        result.set("rows", StubRules.rows(rules));

        List<String> drift = new ArrayList<>();
        ObjectNode check = check(component, rules);
        result.set("check", check);
        check.path("problems").forEach(p -> drift.add(p.asText()));
        check.path("warnings").forEach(w -> drift.add(w.asText()));
        if (origin.equals("approved")) {
            String hash = annotations.path(CODE_HASH_ANNOTATION).asText("");
            if (!hash.isEmpty() && !hash.equals(codeHash(component))) {
                drift.add("The component's code has changed since these rules were approved. Draft new rules to catch up.");
            }
        } else {
            String repo = source.content(target.repoFile()).orElse(null);
            if (repo != null && !JSON.readTree(repo).equals(rules)) {
                drift.add("The live rules differ from " + target.repoFile() + " in the deployed commit.");
            }
        }
        result.set("drift", JSON.valueToTree(drift));
        result.put("inStep", drift.isEmpty());
        result.put("running", stubRunning(target));
        return result;
    }

    /** Puts an approved draft live: the ConfigMap for future stub pods, and the running stub now. */
    public ObjectNode approve(UUID id) throws Exception {
        StubStore.Draft draft = store.find(id).orElseThrow(() -> new IllegalArgumentException("No such draft"));
        if (!draft.status().equals("DONE")) {
            throw new IllegalStateException("Only a finished draft that has not been decided can be approved");
        }
        JsonNode rules = draft.draft().path("rules");
        ObjectNode check = check(draft.component(), rules);
        if (!check.path("ok").asBoolean()) {
            throw new IllegalStateException("The draft no longer passes the checks: " + check.path("problems").path(0).asText());
        }
        if (!store.decide(id, "APPROVED")) {
            throw new IllegalStateException("This draft was decided already");
        }
        Map<String, String> annotations = new HashMap<>();
        annotations.put(SOURCE_ANNOTATION, "approved");
        annotations.put(DRAFT_ANNOTATION, id.toString());
        annotations.put(COMMIT_ANNOTATION, String.valueOf(source.commit()));
        annotations.put(CODE_HASH_ANNOTATION, codeHash(draft.component()));
        annotations.put(APPROVED_AT_ANNOTATION, Instant.now().toString());
        String warning = write(draft.component(), rules, annotations);
        proposeToRepo(draft, rules);
        store.supersede(draft.component(), id);
        return withWarning(current(draft.component()), warning);
    }

    /**
     * Puts rules live that a person approved through a change pull request. They are checked again
     * first, and no second pull request is opened: the change's own pull request carries them.
     */
    public ObjectNode applyFromChange(String component, JsonNode rules, String changeId, String commit) throws Exception {
        ObjectNode check = check(component, rules);
        if (!check.path("ok").asBoolean()) {
            throw new IllegalStateException("The change's rules for " + component + " no longer pass the checks: "
                    + check.path("problems").path(0).asText());
        }
        Map<String, String> annotations = new HashMap<>();
        annotations.put(SOURCE_ANNOTATION, "approved");
        annotations.put(DRAFT_ANNOTATION, "change-" + changeId);
        annotations.put(COMMIT_ANNOTATION, commit);
        annotations.put(CODE_HASH_ANNOTATION, codeHash(component));
        annotations.put(APPROVED_AT_ANNOTATION, Instant.now().toString());
        return withWarning(current(component), write(component, rules, annotations));
    }

    /** The repo file a component's stub rules live in, such as stubs/bank-gateway/mappings/authorize.json. */
    public static String repoFile(String component) {
        return target(component).repoFile();
    }

    /** Approves a draft, then switches its layer to the stub with these rules, as Stub on the Topology page does. */
    public ObjectNode approveAndStub(UUID id, String profile) throws Exception {
        ObjectNode result = approve(id);
        StubStore.Draft draft = store.find(id).orElseThrow();
        topology.stub(draft.component(), profile == null || profile.isBlank() ? "realistic" : profile);
        result.put("stubbed", true);
        return result;
    }

    /**
     * Opens a pull request that puts the approved rules in the repo file, so the repo's rules become
     * the approved ones once someone merges it. A failure is recorded on the draft and never undoes
     * the approval.
     */
    private void proposeToRepo(StubStore.Draft draft, JsonNode rules) {
        if (github == null || !github.configured()) {
            return;
        }
        Target target = target(draft.component());
        String shortId = draft.id().toString().substring(0, 8);
        try {
            String content = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rules) + "\n";
            String title = "Stub rules for " + draft.component() + ", approved draft " + shortId;
            String body = "The NFT Stub agent drafted these rules from the " + draft.component() + " code at commit `"
                    + draft.sourceCommit() + "`. Code checked them against the endpoints the code serves, and a person "
                    + "approved them on the NFT Stubs page" + (draft.note() == null ? "." : ", with the note: " + draft.note() + ".")
                    + "\n\nThey are already live on the stub. Merging makes them the repo's rules, which "
                    + "**Use the repo's rules** goes back to.\n\nDraft `" + draft.id() + "`.";
            String url = github.openPullRequest("stub-rules/" + draft.component() + "-" + shortId, title,
                    title + "\n\nDraft " + draft.id() + ", approved on the NFT Stubs page.", body,
                    Map.of(target.repoFile(), content));
            store.setPullRequest(draft.id(), url, null);
        } catch (Exception e) {
            System.err.println("Could not open the pull request for draft " + draft.id() + ": " + e.getMessage());
            try {
                store.setPullRequest(draft.id(), null, e.getMessage());
            } catch (Exception inner) {
                System.err.println("Could not record the pull request failure: " + inner.getMessage());
            }
        }
    }

    /** Goes back to the rules in the repo at the deployed commit. */
    public ObjectNode reset(String component) throws Exception {
        Target target = target(component);
        String repo = source.content(target.repoFile())
                .orElseThrow(() -> new IllegalStateException("The deployed source has no " + target.repoFile()));
        Map<String, String> annotations = new HashMap<>();
        annotations.put(SOURCE_ANNOTATION, "repo");
        annotations.put(DRAFT_ANNOTATION, null);
        annotations.put(COMMIT_ANNOTATION, null);
        annotations.put(CODE_HASH_ANNOTATION, null);
        annotations.put(APPROVED_AT_ANNOTATION, null);
        String warning = write(component, JSON.readTree(repo), annotations);
        store.supersede(component, null);
        return withWarning(current(component), warning);
    }

    private static ObjectNode withWarning(ObjectNode result, String warning) {
        if (warning != null) {
            result.put("warning", warning);
        }
        return result;
    }

    /**
     * Saves the rules for future stub pods, then swaps them into a running stub. Returns a warning
     * if only the first worked: the rules are saved either way.
     */
    private String write(String component, JsonNode rules, Map<String, String> annotations) throws Exception {
        Target target = target(component);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("metadata", Map.of("annotations", annotations));
        patch.put("data", Map.of(target.key(), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rules)));
        kubernetes.patch(configMapPath(target), patch);
        if (stubRunning(target)) {
            try {
                reload(target, rules);
            } catch (IOException e) {
                return "The rules are saved, but the running stub did not take them (" + e.getMessage()
                        + "). It uses them from its next start.";
            }
        }
        return null;
    }

    /**
     * A running stub only reads its files at start, so swap its rules through the admin API too:
     * remove them all, then import the new ones. The stub's rule files are a writable copy.
     */
    private void reload(Target target, JsonNode rules) throws IOException, InterruptedException {
        String admin = "http://" + target.stubName() + ":8080/__admin/mappings";
        send(HttpRequest.newBuilder(URI.create(admin)).timeout(Duration.ofSeconds(10)).DELETE().build());
        ObjectNode body = JSON.createObjectNode();
        body.set("mappings", rules.path("mappings"));
        send(HttpRequest.newBuilder(URI.create(admin + "/import")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
    }

    private void send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("The running stub refused the new rules: HTTP " + response.statusCode());
        }
    }

    private boolean stubRunning(Target target) throws IOException, InterruptedException {
        JsonNode deployment = kubernetes.get("/apis/apps/v1/namespaces/" + kubernetes.namespace() + "/deployments/" + target.stubName());
        return deployment != null && deployment.path("status").path("readyReplicas").asInt(0) > 0;
    }

    /** A fingerprint of the component's files, to notice when its code changes after approval. */
    String codeHash(String component) throws IOException, InterruptedException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String path : paths(topology.node(component))) {
                digest.update(path.getBytes(StandardCharsets.UTF_8));
                digest.update(source.content(path).orElse("").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String configMapPath(Target target) {
        return "/api/v1/namespaces/" + kubernetes.namespace() + "/configmaps/" + target.configMap();
    }

    private static List<String> paths(JsonNode node) {
        List<String> paths = new ArrayList<>();
        node.path("source").forEach(path -> {
            if (!path.asText().endsWith("/")) {
                paths.add(path.asText());
            }
        });
        return paths;
    }

    static Set<String> components() {
        return TARGETS.keySet();
    }
}
