package com.example.nftagent.orchestrator;

import com.example.nftagent.design.DesignStore;
import com.example.nftagent.environment.BookingStore;
import com.example.nftagent.platform.AgentClient;
import com.example.nftagent.platform.Readiness;
import com.example.nftagent.platform.TopologyClient;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.stubs.StubManager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.tools.Annotations.Schema;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Orchestrator's tools: each one hands work to a specialist (Test Design, Environment,
 * Analysis, compare, stubs) or reads the state of the NFT lifecycle. None of them books, starts
 * or changes anything; the Orchestrator proposes those as actions a person confirms.
 */
public class OrchestratorTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DESIGN_WAIT_SECONDS = 150;

    private final RunStore store;
    private final AgentClient designer;
    private final AgentClient comparer;
    private final StubManager stubs;
    private final TopologyClient topology;
    private final Readiness readiness;
    private final BookingStore bookings;
    private final DesignStore designs;

    /** designer and comparer are the Test Design and Compare agents, called over HTTP. */
    public OrchestratorTools(RunStore store, DesignStore designs, AgentClient designer, AgentClient comparer, StubManager stubs,
                             TopologyClient topology, Readiness readiness, BookingStore bookings) {
        this.store = store;
        this.designs = designs;
        this.designer = designer;
        this.comparer = comparer;
        this.stubs = stubs;
        this.topology = topology;
        this.readiness = readiness;
        this.bookings = bookings;
    }

    @Schema(description = "Readiness: whether every payment component is up, and warnings such as running chaos "
            + "experiments, changed resource limits and stubs")
    public Map<String, Object> getReadiness() {
        return call(() -> JSON.convertValue(readiness.check(), Map.class));
    }

    @Schema(description = "The topology a test would run against now: each component's state, stubs with chosen "
            + "responses, chaos experiments hitting it, and changed CPU or memory limits")
    public Map<String, Object> getTopologySetup() {
        return call(() -> {
            ArrayNode components = JSON.createArrayNode();
            for (JsonNode node : topology.view().path("nodes")) {
                ObjectNode c = components.addObject();
                c.put("component", node.path("name").asText());
                c.put("state", node.path("mode").isNull() ? "up" : node.path("mode").asText("up"));
                c.set("stubProfile", node.path("stubProfile"));
                c.set("stubResponses", node.path("stubResponses"));
                c.set("chaos", node.path("chaos"));
                c.set("resources", node.path("resources"));
            }
            return Map.of("components", components);
        });
    }

    @Schema(description = "Ask the Test Design agent for a test plan from a request in plain words. Waits for it, "
            + "about a minute, and returns the design id and plan. Only one design runs at a time")
    public Map<String, Object> designTest(
            @Schema(name = "request", description = "The test wanted, in plain words, with any stubs, users or length") String request) {
        return call(() -> {
            UUID id = UUID.fromString(designer.post("/nft/designs", JSON.createObjectNode().put("request", request)).path("id").asText());
            for (int second = 0; second < DESIGN_WAIT_SECONDS; second += 3) {
                Thread.sleep(3000);
                DesignStore.Design now = designs.find(id).orElseThrow();
                if (now.status().equals("DONE")) {
                    JsonNode d = now.design();
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("designId", now.id().toString());
                    result.put("plan", d.path("plan"));
                    result.put("summary", d.path("summary").asText());
                    result.put("minutes", d.path("minutes").asInt());
                    result.put("peakUsers", d.path("peakUsers").asInt());
                    result.put("missingScenarios", d.path("missingScenarios"));
                    return JSON.convertValue(result, Map.class);
                }
                if (now.status().equals("FAILED")) {
                    return Map.of("error", "The design failed: " + now.error());
                }
            }
            return Map.of("designId", id.toString(), "status", "still designing; check again with getDesign");
        });
    }

    @Schema(description = "A design by id: its status, plan and summary")
    public Map<String, Object> getDesign(@Schema(name = "designId", description = "Design UUID") String designId) {
        return call(() -> JSON.convertValue(designs.toJson(designs.find(UUID.fromString(designId))
                .orElseThrow(() -> new IllegalArgumentException("No such design"))), Map.class));
    }

    @Schema(description = "Recent test runs, newest first: id, name, type, users, minutes, status, stubs, verdict, "
            + "p95, error rate and throughput")
    public Map<String, Object> getRecentRuns(@Schema(name = "limit", description = "How many, 1 to 20") int limit) {
        return call(() -> {
            ArrayNode runs = JSON.createArrayNode();
            for (RunStore.Run run : store.recent(Math.max(1, Math.min(limit, 20)))) {
                ObjectNode r = runs.addObject();
                r.put("id", run.id().toString());
                r.put("name", run.name());
                r.put("type", run.type());
                r.put("users", run.vus());
                r.put("minutes", run.minutes());
                r.put("status", run.status());
                r.put("startedAt", run.startedAt() == null ? null : run.startedAt().toString());
                r.set("stubs", run.stubs());
                r.put("verdict", run.analysis() == null ? null : run.analysis().path("verdict").asText(null));
                if (run.summary() != null) {
                    r.put("p95Ms", run.summary().path("p95").asDouble());
                    r.put("errorRate", run.summary().path("errorRate").asDouble());
                    r.put("requestsPerSecond", run.summary().path("rps").asDouble());
                }
            }
            return Map.of("runs", runs);
        });
    }

    @Schema(description = "One run's result and analysis: verdict, risk, checks, headline, root cause and fixes, "
            + "warnings and stubs. Without the samples")
    public Map<String, Object> getRun(@Schema(name = "runId", description = "Run UUID") String runId) {
        return call(() -> {
            ObjectNode run = store.toJson(store.find(UUID.fromString(runId))
                    .orElseThrow(() -> new IllegalArgumentException("No such run")));
            run.remove("samples");
            run.remove("plan");
            return JSON.convertValue(run, Map.class);
        });
    }

    @Schema(description = "Ask the compare agent why two finished runs differ: about a minute the first time")
    public Map<String, Object> compareRuns(
            @Schema(name = "runA", description = "One run UUID") String runA,
            @Schema(name = "runB", description = "The other run UUID") String runB) {
        return call(() -> JSON.convertValue(comparer.post("/nft/compare", JSON.createObjectNode().put("a", runA).put("b", runB)), Map.class));
    }

    @Schema(description = "A layer's live stub rules, where they came from, and whether they match its code")
    public Map<String, Object> getStubRules(@Schema(name = "component", description = "process, system or bank") String component) {
        return call(() -> {
            ObjectNode current = stubs.current(component);
            current.remove("rules");
            return JSON.convertValue(current, Map.class);
        });
    }

    @Schema(description = "Bookings from now on: purpose (NFT or INT), title, owner, start, end, status")
    public Map<String, Object> getBookings() {
        return call(() -> {
            ArrayNode list = JSON.createArrayNode();
            for (BookingStore.Booking booking : bookings.from(java.time.Instant.now(), 30)) {
                list.add(bookings.toJson(booking));
            }
            return Map.of("bookings", list);
        });
    }

    private interface Work {
        Map<String, Object> run() throws Exception;
    }

    private static Map<String, Object> call(Work work) {
        try {
            return work.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "Interrupted");
        } catch (Exception e) {
            return Map.of("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
        }
    }

    static List<String> names() {
        return List.of("getReadiness", "getTopologySetup", "designTest", "getDesign", "getRecentRuns", "getRun",
                "compareRuns", "getStubRules", "getBookings");
    }
}
