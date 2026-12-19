package com.example.nftagent.analysis;

import com.example.nftagent.runs.RunStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The release decision's checks, worked out in code so the verdict is repeatable: the model
 * explains a verdict but never sets it. Each check passes, is a minor breach, fails, or is skipped
 * when the run gives too little data to judge it (a skipped check does not count either way).
 * Any failure gives No-Go, any minor breach gives Conditional Go, and otherwise Go.
 */
public final class Assessment {
    /** Components whose memory is checked for growth during a soak. */
    private static final Set<String> COMPONENTS = Set.of("payment-service", "process-api", "system-api", "bank-gateway", "postgres");
    /** A hold shorter than this is too short to judge memory growth. */
    private static final double MIN_HOLD_SECONDS = 10 * 60;
    /** k6 waits 1 second between payments. */
    private static final double THINK_SECONDS = 1.0;

    private static final ObjectMapper JSON = new ObjectMapper();

    public record Targets(double p95Ms, double errorRate) {
        public static Targets fromEnv() {
            return new Targets(Double.parseDouble(System.getenv().getOrDefault("NFT_TARGET_P95_MS", "800")),
                    Double.parseDouble(System.getenv().getOrDefault("NFT_TARGET_ERROR_RATE", "0.01")));
        }
    }

    private Assessment() {
    }

    public static ObjectNode assess(RunStore.Run run, List<JsonNode> samples, RunStore.Run previous, Targets targets) {
        JsonNode s = run.summary();
        ArrayNode checks = JSON.createArrayNode();

        double p95 = s.path("p95").asDouble();
        check(checks, "p95 response time", "at most %s ms".formatted(fmt(targets.p95Ms())), fmt(p95) + " ms",
                p95 <= targets.p95Ms() ? "pass" : p95 <= targets.p95Ms() * 1.25 ? "minor" : "fail",
                "95% of payments must complete within the target");

        double errorRate = s.path("errorRate").asDouble();
        check(checks, "Error rate", "at most " + percent(targets.errorRate()), percent(errorRate),
                errorRate <= targets.errorRate() ? "pass" : errorRate <= targets.errorRate() * 2 ? "minor" : "fail",
                "%d of %d requests failed".formatted(s.path("failed").asLong(), s.path("requests").asLong()));

        // Each user sends one payment, then pauses, so this is what the system should sustain.
        double think = run.plan() == null ? THINK_SECONDS : run.plan().path("thinkSeconds").asDouble(THINK_SECONDS);
        double expected = s.path("peakVus").asDouble() / (think + s.path("p50").asDouble() / 1000);
        double achieved = s.path("peakRps").asDouble();
        double ratio = expected > 0 ? achieved / expected : 1;
        check(checks, "Throughput", "at least 90%% of %s req/s".formatted(fmt1(expected)), "%s req/s (%s)".formatted(fmt1(achieved), percent(ratio)),
                ratio >= 0.9 ? "pass" : ratio >= 0.7 ? "minor" : "fail",
                "Peak requests per second against what the users should have sent");

        check(checks, "Test completed", "ran for the planned time", run.status().equals("COMPLETED") ? "yes" : "stopped early",
                run.status().equals("COMPLETED") ? "pass" : "minor", "A stopped test only covers part of the plan");

        int faults = run.warnings().size();
        check(checks, "Clean environment", "no chaos experiments or changed limits", faults == 0 ? "none" : faults + " found",
                faults == 0 ? "pass" : "minor", faults == 0 ? "Nothing else was disturbing the system"
                        : "Results reflect the system under faults, not normal conditions");

        List<String> stubbed = new ArrayList<>();
        run.stubs().forEach(stub -> stubbed.add(stub.path("component").asText() + " (" + stub.path("profile").asText() + ")"));
        check(checks, "Dependencies", "recorded", stubbed.isEmpty() ? "all real" : "stubbed: " + String.join(", ", stubbed),
                "pass", stubbed.isEmpty() ? "Every component was the real one"
                        : "A WireMock stub answered in place of the real component, so results exclude its real behaviour");

        memoryGrowth(checks, samples);

        int fails = 0;
        int minors = 0;
        for (JsonNode check : checks) {
            fails += check.path("result").asText().equals("fail") ? 1 : 0;
            minors += check.path("result").asText().equals("minor") ? 1 : 0;
        }
        ObjectNode trend = trend(run, previous);
        boolean worse = trend.path("worse").asBoolean();

        ObjectNode result = JSON.createObjectNode();
        result.put("verdict", fails > 0 ? "NO_GO" : minors > 0 ? "CONDITIONAL_GO" : "GO");
        result.put("riskScore", Math.min(100, fails * 35 + minors * 12 + (worse ? 10 : 0)));
        result.set("checks", checks);
        result.set("trend", trend);
        return result;
    }

    /**
     * Compares average memory early and late in the steady part of the test. A rise that keeps
     * going under steady load suggests a leak.
     */
    static void memoryGrowth(ArrayNode checks, List<JsonNode> samples) {
        int peakVus = samples.stream().mapToInt(x -> x.path("vus").asInt()).max().orElse(0);
        List<JsonNode> hold = new ArrayList<>();
        for (JsonNode sample : samples) {
            if (peakVus > 0 && sample.path("vus").asInt() >= peakVus * 0.9) {
                hold.add(sample);
            }
        }
        double holdSeconds = hold.size() * 5.0;
        if (holdSeconds < MIN_HOLD_SECONDS) {
            check(checks, "Memory growth", "under 25% during the steady load", "not assessed",
                    "skipped", "The steady part was under 10 minutes, too short to judge. Not counted in the verdict");
            return;
        }
        int edge = Math.max(1, hold.size() / 5);
        Map<String, Double> early = average(hold.subList(0, edge));
        Map<String, Double> late = average(hold.subList(hold.size() - edge, hold.size()));
        String worstApp = null;
        double worst = 0;
        for (Map.Entry<String, Double> entry : early.entrySet()) {
            Double after = late.get(entry.getKey());
            if (after != null && entry.getValue() > 0) {
                double growth = after / entry.getValue() - 1;
                if (growth > worst) {
                    worst = growth;
                    worstApp = entry.getKey();
                }
            }
        }
        check(checks, "Memory growth", "under 25% during the steady load",
                worstApp == null ? "no growth" : "%s +%s".formatted(worstApp, percent(worst)),
                worst <= 0.25 ? "pass" : worst <= 0.5 ? "minor" : "fail",
                "Average memory in the first and last fifth of the steady load");
    }

    private static Map<String, Double> average(List<JsonNode> samples) {
        Map<String, double[]> totals = new HashMap<>();
        for (JsonNode sample : samples) {
            sample.path("pods").fields().forEachRemaining(entry -> {
                if (COMPONENTS.contains(entry.getKey())) {
                    double[] total = totals.computeIfAbsent(entry.getKey(), key -> new double[2]);
                    total[0] += entry.getValue().path("memory").asDouble();
                    total[1]++;
                }
            });
        }
        Map<String, Double> result = new HashMap<>();
        totals.forEach((app, total) -> result.put(app, total[0] / total[1]));
        return result;
    }

    /** Change against the previous finished run of the same type, so regressions stand out. */
    static ObjectNode trend(RunStore.Run run, RunStore.Run previous) {
        ObjectNode trend = JSON.createObjectNode();
        if (previous == null || previous.summary() == null) {
            trend.put("available", false);
            return trend;
        }
        JsonNode now = run.summary();
        JsonNode before = previous.summary();
        trend.put("available", true);
        trend.put("previousRunId", previous.id().toString());
        trend.put("previousStartedAt", previous.startedAt() == null ? null : previous.startedAt().toString());
        trend.put("previousVus", previous.vus());
        double p95Change = change(now.path("p95").asDouble(), before.path("p95").asDouble());
        double rpsChange = change(now.path("rps").asDouble(), before.path("rps").asDouble());
        double errorChange = now.path("errorRate").asDouble() - before.path("errorRate").asDouble();
        trend.put("p95Change", Math.round(p95Change * 1000) / 1000.0);
        trend.put("rpsChange", Math.round(rpsChange * 1000) / 1000.0);
        trend.put("errorRateChange", Math.round(errorChange * 10000) / 10000.0);
        trend.put("worse", p95Change > 0.2 || errorChange > 0.005);
        return trend;
    }

    private static double change(double now, double before) {
        return before > 0 ? now / before - 1 : 0;
    }

    private static void check(ArrayNode checks, String name, String target, String actual, String result, String note) {
        checks.addObject().put("name", name).put("target", target).put("actual", actual).put("result", result).put("note", note);
    }

    private static String fmt(double value) {
        return String.valueOf(Math.round(value));
    }

    private static String fmt1(double value) {
        return String.valueOf(Math.round(value * 10) / 10.0);
    }

    private static String percent(double value) {
        double scaled = value * 100;
        return (scaled < 10 ? String.valueOf(Math.round(scaled * 100) / 100.0) : String.valueOf(Math.round(scaled))) + "%";
    }
}
