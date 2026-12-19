package com.example.nftagent.runs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * A designed test plan, validated in code before it can run. The k6 script reads only these
 * fields, so a plan can shape the load but cannot make k6 call anything else.
 */
public final class Plan {
    public static final List<String> TYPES = List.of("load", "soak", "spike", "stress", "volume", "resilience");
    public static final List<String> OUTCOMES = List.of("approve", "declined", "insufficientFunds", "fraud");
    /** Components that can be swapped for a stub server during a test. */
    public static final List<String> STUBBABLE = List.of("process", "system", "bank");
    public static final List<String> STUB_PROFILES = List.of("fast", "realistic", "slow");
    public static final int MAX_STAGES = 12;
    public static final int MIN_SECONDS = 60;

    private static final ObjectMapper JSON = new ObjectMapper();

    private Plan() {
    }

    /** Returns the plan with defaults filled in and the mix scaled to 100, or throws with every problem found. */
    public static ObjectNode validate(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            throw new IllegalArgumentException("The plan must be a JSON object");
        }
        StringBuilder problems = new StringBuilder();
        ObjectNode plan = JSON.createObjectNode();

        String name = raw.path("name").asText("Designed test").strip().replaceAll("[\\p{Cntrl}]", " ");
        plan.put("name", name.isEmpty() ? "Designed test" : name.substring(0, Math.min(80, name.length())));

        String type = raw.path("type").asText("");
        if (!TYPES.contains(type)) {
            problems.append(" type must be one of ").append(TYPES).append('.');
        }
        plan.put("type", type);

        ArrayNode stages = plan.putArray("stages");
        JsonNode rawStages = raw.path("stages");
        if (!rawStages.isArray() || rawStages.isEmpty() || rawStages.size() > MAX_STAGES) {
            problems.append(" stages must be a list of 1 to ").append(MAX_STAGES).append(" stages.");
        } else {
            for (JsonNode stage : rawStages) {
                int seconds = stage.path("durationSeconds").asInt(-1);
                int target = stage.path("target").asInt(-1);
                if (seconds < 10 || seconds > 8 * 3600) {
                    problems.append(" each stage's durationSeconds must be 10 to 28800.");
                }
                if (target < 0 || target > Runner.MAX_VUS) {
                    problems.append(" each stage's target must be 0 to ").append(Runner.MAX_VUS).append(" users.");
                }
                stages.addObject().put("durationSeconds", seconds).put("target", target);
            }
        }
        int total = totalSeconds(plan);
        int maxMinutes = type.equals("soak") ? Runner.MAX_SOAK_MINUTES : Runner.MAX_LOAD_MINUTES;
        if (total < MIN_SECONDS || total > maxMinutes * 60) {
            problems.append(" the stages must add up to between 1 and ").append(maxMinutes)
                    .append(" minutes for a ").append(type.isEmpty() ? "test" : type + " test").append('.');
        }
        if (!stages.isEmpty() && peakVus(plan) < 1) {
            problems.append(" at least one stage needs a target above 0.");
        }

        double think = raw.path("thinkSeconds").asDouble(1);
        if (think < 0.1 || think > 10) {
            problems.append(" thinkSeconds must be 0.1 to 10.");
        }
        plan.put("thinkSeconds", think);

        ObjectNode mix = plan.putObject("mix");
        JsonNode rawMix = raw.path("mix");
        double weights = 0;
        if (!rawMix.isObject() || rawMix.isEmpty()) {
            mix.put("approve", 100);
        } else {
            for (Iterator<Map.Entry<String, JsonNode>> it = rawMix.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> entry = it.next();
                if (!OUTCOMES.contains(entry.getKey())) {
                    problems.append(" mix outcomes must be from ").append(OUTCOMES).append('.');
                    continue;
                }
                double weight = entry.getValue().asDouble(-1);
                if (weight < 0) {
                    problems.append(" mix weights must be 0 or more.");
                    continue;
                }
                weights += weight;
            }
            if (weights <= 0) {
                problems.append(" mix weights must add up to more than 0.");
            } else {
                for (String outcome : OUTCOMES) {
                    double weight = rawMix.path(outcome).asDouble(0);
                    if (weight > 0) {
                        mix.put(outcome, Math.round(weight / weights * 1000) / 10.0);
                    }
                }
            }
        }

        double min = raw.path("amount").path("min").asDouble(1);
        double max = raw.path("amount").path("max").asDouble(500);
        if (min < 0.01 || max > 10_000 || min >= max) {
            problems.append(" amount needs 0.01 <= min < max <= 10000.");
        }
        plan.putObject("amount").put("min", min).put("max", max);

        int merchants = raw.path("merchants").asInt(20);
        if (merchants < 1 || merchants > 100) {
            problems.append(" merchants must be 1 to 100.");
        }
        plan.put("merchants", merchants);

        ArrayNode stubs = plan.putArray("stubs");
        JsonNode rawStubs = raw.path("stubs");
        if (rawStubs.isArray()) {
            for (JsonNode stub : rawStubs) {
                if (!STUBBABLE.contains(stub.asText())) {
                    problems.append(" stubs may only contain ").append(STUBBABLE).append('.');
                } else if (!stubs.toString().contains('"' + stub.asText() + '"')) {
                    stubs.add(stub.asText());
                }
            }
        } else if (!rawStubs.isMissingNode() && !rawStubs.isNull()) {
            problems.append(" stubs must be a list.");
        }
        String profile = raw.path("stubProfile").asText("realistic");
        if (!STUB_PROFILES.contains(profile)) {
            problems.append(" stubProfile must be one of ").append(STUB_PROFILES).append('.');
        }
        plan.put("stubProfile", profile);

        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("The plan is not valid:" + problems);
        }
        return plan;
    }

    public static int totalSeconds(JsonNode plan) {
        int total = 0;
        for (JsonNode stage : plan.path("stages")) {
            total += Math.max(0, stage.path("durationSeconds").asInt());
        }
        return total;
    }

    public static int peakVus(JsonNode plan) {
        int peak = 0;
        for (JsonNode stage : plan.path("stages")) {
            peak = Math.max(peak, stage.path("target").asInt());
        }
        return peak;
    }

    public static int minutes(JsonNode plan) {
        return (int) Math.ceil(totalSeconds(plan) / 60.0);
    }

    /** A standalone k6 script with the plan built in, made from the script nft-agent runs. */
    public static String script(String template, JsonNode plan, String target) {
        String marker = "JSON.parse(__ENV.PLAN) : null; // PLAN-DEFAULT";
        if (!template.contains(marker)) {
            throw new IllegalStateException("The k6 script template is missing its plan marker");
        }
        String header = """
                // %s
                // Designed by the NFT Test Design agent. Run with:  k6 run -e TARGET_URL=%s this-file.js
                // Merchant IDs start with "nft-". Declines (HTTP 402) are expected outcomes.
                """.formatted(plan.path("name").asText().replace("\n", " "), target);
        return header + template.replace(marker, "JSON.parse(__ENV.PLAN) : " + plan.toPrettyString().replace("\n", "\n  ") + ";");
    }
}
