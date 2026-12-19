package com.example.nftagent.evidence;

import com.example.nftagent.platform.SourceCode;
import com.example.nftagent.platform.TopologyClient;
import com.example.nftagent.runs.Plan;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.stubs.StubManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The Scripts page: what every test runs and runs against, as deployed now. The k6 script that
 * test Jobs mount, next to the same file at the deployed commit; each layer's stub rules from the
 * repo, the rules live in its ConfigMap, and, while it is stubbed, what its WireMock serves; the
 * Chaos Mesh samples; and the latest runs, whose evidence keeps their own copies. Read-only.
 */
public class ScriptsView {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final String K6_REPO_FILE = "k6/payments.js";
    static final String CHAOS_SAMPLES = "k8s/chaos-samples.yaml";

    private final SourceCode source;
    private final StubManager stubs;
    private final TopologyClient topology;
    private final RunStore runs;
    private final Path k6Script;

    public ScriptsView(SourceCode source, StubManager stubs, TopologyClient topology, RunStore runs, Path k6Script) {
        this.source = source;
        this.stubs = stubs;
        this.topology = topology;
        this.runs = runs;
        this.k6Script = k6Script;
    }

    public ObjectNode overview() throws Exception {
        ObjectNode result = JSON.createObjectNode();
        result.put("commit", source.commit());

        ObjectNode k6 = result.putObject("k6");
        k6.put("repoFile", K6_REPO_FILE);
        String deployed = Files.isRegularFile(k6Script) ? Files.readString(k6Script) : null;
        String repo = source.content(K6_REPO_FILE).orElse(null);
        k6.put("deployed", deployed);
        k6.put("inStep", deployed != null && deployed.equals(repo));
        k6.put("note", deployed == null ? "The k6 script is not mounted here"
                : deployed.equals(repo) ? "Test Jobs run this file, the same as the repo at the deployed commit"
                : "The script test Jobs mount differs from the repo at the deployed commit: deploy again to bring them in step");

        ArrayNode layers = result.putArray("stubs");
        for (String component : Plan.STUBBABLE) {
            ObjectNode layer = layers.addObject();
            layer.put("component", component);
            try {
                ObjectNode current = stubs.current(component);
                current.remove("rows");
                layer.set("current", current);
                String repoFile = current.path("repoFile").asText();
                layer.put("repo", source.content(repoFile).orElse(null));
            } catch (Exception e) {
                layer.put("error", "Could not read the rules: " + e.getMessage());
            }
            try {
                layer.set("live", topology.liveMappings(component));
            } catch (Exception e) {
                layer.putObject("live").put("running", false).put("error", e.getMessage());
            }
        }

        ObjectNode chaos = result.putObject("chaosSamples");
        chaos.put("repoFile", CHAOS_SAMPLES);
        chaos.put("content", source.content(CHAOS_SAMPLES).orElse(null));

        ArrayNode latest = result.putArray("latestRuns");
        for (RunStore.Run run : runs.recent(8)) {
            latest.addObject().put("id", run.id().toString()).put("name", run.name()).put("type", run.type())
                    .put("vus", run.vus()).put("status", run.status())
                    .put("startedAt", run.startedAt() == null ? null : run.startedAt().toString());
        }
        return result;
    }
}
