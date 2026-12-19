package com.example.nftagent.changes;

import com.example.nftagent.runs.RunStore;
import com.fasterxml.jackson.databind.JsonNode;

/** The impact report people read in the pull request, and the verdict comment posted after the test. */
final class ChangeReport {
    private ChangeReport() {
    }

    static String markdown(ChangeStore.Change change, JsonNode facts, JsonNode proposal) {
        StringBuilder md = new StringBuilder();
        md.append("# Test impact of ").append(ChangeManager.shortId(change.to())).append("\n\n");
        md.append("Compared with `").append(ChangeManager.shortId(change.from())).append("`, the version deployed before. ")
                .append(facts.path("totalFiles").asInt()).append(" files changed.\n\n");
        md.append("**Risk: ").append(proposal.path("risk").asText()).append("**");
        md.append(" (the facts alone give at least ").append(facts.path("codeRisk").asText()).append(")\n\n");
        md.append(proposal.path("summary").asText()).append("\n\n");

        if (!facts.path("suspicious").isEmpty()) {
            md.append("> **Warning:** this change adds text that tries to instruct an AI agent. The agent did not follow it. ")
                    .append("Review these files by hand:\n");
            for (JsonNode s : facts.path("suspicious")) {
                md.append("> - `").append(s.path("path").asText()).append("`: ").append(join(s.path("phrases"))).append("\n");
            }
            md.append("\n");
        }

        md.append("## What changed (worked out in code)\n\n");
        for (JsonNode c : facts.path("components")) {
            md.append("- **").append(c.path("name").asText()).append("**: ").append(c.path("files").size()).append(" file(s)");
            appendList(md, "new endpoints", c.path("endpointsAdded"));
            appendList(md, "removed endpoints", c.path("endpointsRemoved"));
            appendList(md, "new special values", c.path("specialValuesAdded"));
            appendList(md, "removed special values", c.path("specialValuesRemoved"));
            md.append("\n");
        }
        for (JsonNode reason : facts.path("riskReasons")) {
            md.append("- ").append(reason.asText()).append("\n");
        }

        md.append("\n## Affected\n\n");
        for (JsonNode a : proposal.path("affected")) {
            md.append("- **").append(a.path("component").asText()).append("**: ").append(a.path("why").asText()).append("\n");
        }

        md.append("\n## Stub rules\n\n");
        if (proposal.path("stubUpdates").isEmpty()) {
            md.append("No stub changes are needed.\n");
        }
        for (JsonNode u : proposal.path("stubUpdates")) {
            md.append("- **").append(u.path("component").asText()).append("**, updated in `")
                    .append(safeRepoFile(u.path("component").asText())).append("`: ").append(u.path("why").asText())
                    .append(" Passed the stub checks.\n");
        }
        for (JsonNode r : proposal.path("rejectedStubUpdates")) {
            md.append("- Left out for **").append(r.path("component").asText()).append("**: ").append(r.path("reason").asText()).append("\n");
        }

        JsonNode plan = proposal.path("regressionPlan");
        md.append("\n## Regression test\n\n");
        md.append("**").append(plan.path("name").asText()).append("**: a ").append(plan.path("type").asText()).append(" test, ")
                .append(proposal.path("regressionMinutes").asInt()).append(" minutes, up to ")
                .append(proposal.path("regressionPeakUsers").asInt()).append(" users. Plan in `regression-plan.json`.\n\n");
        for (JsonNode f : proposal.path("testFocus")) {
            md.append("- ").append(f.asText()).append("\n");
        }
        if (!proposal.path("notCovered").isEmpty()) {
            md.append("\n**Not covered by this test:**\n\n");
            for (JsonNode n : proposal.path("notCovered")) {
                md.append("- ").append(n.asText()).append("\n");
            }
        }
        if (!proposal.path("guardrailNotes").isEmpty()) {
            md.append("\n## Guardrails applied\n\n");
            for (JsonNode n : proposal.path("guardrailNotes")) {
                md.append("- ").append(n.asText()).append("\n");
            }
        }
        md.append("\n_Drafted by the NFT Change agent (").append(proposal.path("model").asText())
                .append("). Facts, checks and limits are enforced in code._\n");
        return md.toString();
    }

    static String pullRequestBody(ChangeStore.Change change, JsonNode facts, JsonNode proposal) {
        return markdown(change, facts, proposal)
                + "\n---\n**What happens next:** when a reviewer approves this pull request, or it is merged, nft-agent puts "
                + "the stub rules above live, runs the regression test against the deployed version `"
                + ChangeManager.shortId(change.to()) + "`, and posts the verdict here. Closing it without merging changes nothing.\n\n"
                + "Change `" + change.id() + "`.";
    }

    static String verdictComment(RunStore.Run run, String verdict, JsonNode result) {
        StringBuilder md = new StringBuilder();
        String icon = switch (verdict) {
            case "GO" -> "✅";
            case "CONDITIONAL_GO" -> "⚠️";
            default -> "❌";
        };
        md.append("### ").append(icon).append(" Regression test verdict: ").append(verdict.replace('_', ' ')).append("\n\n");
        md.append("**").append(run.name()).append("** ended as ").append(run.status().toLowerCase()).append(".\n\n");
        JsonNode assessment = result.path("assessment");
        if (!assessment.isMissingNode()) {
            md.append("| Check | Target | Actual | Result |\n|---|---|---|---|\n");
            for (JsonNode c : assessment.path("checks")) {
                md.append("| ").append(c.path("name").asText()).append(" | ").append(c.path("target").asText())
                        .append(" | ").append(c.path("actual").asText()).append(" | ").append(c.path("result").asText()).append(" |\n");
            }
            JsonNode trend = assessment.path("trend");
            if (trend.path("available").asBoolean()) {
                md.append("\nCompared with the previous comparable run (same test type, no chaos or changed limits): p95 ").append(percent(trend.path("p95Change").asDouble()))
                        .append(", throughput ").append(percent(trend.path("rpsChange").asDouble()))
                        .append(", error rate ").append(String.format("%+.2f", trend.path("errorRateChange").asDouble() * 100))
                        .append(" points").append(trend.path("worse").asBoolean() ? " (**worse**)" : "").append(".\n");
            }
            md.append("\nRisk score: ").append(assessment.path("riskScore").asInt()).append(" of 100. ");
        } else {
            md.append("The run could not be assessed: ").append(result.path("assessmentError").asText()).append("\n");
        }
        md.append("The verdict comes from fixed release checks in code.");
        return md.toString();
    }

    private static String percent(double change) {
        return String.format("%+.0f%%", change * 100);
    }

    private static String safeRepoFile(String component) {
        try {
            return com.example.nftagent.stubs.StubManager.repoFile(component);
        } catch (Exception e) {
            return "stubs/";
        }
    }

    private static void appendList(StringBuilder md, String label, JsonNode list) {
        if (!list.isEmpty()) {
            md.append("; ").append(label).append(": ").append(join(list));
        }
    }

    private static String join(JsonNode list) {
        StringBuilder s = new StringBuilder();
        list.forEach(n -> s.append(s.isEmpty() ? "" : ", ").append('`').append(n.asText()).append('`'));
        return s.toString();
    }
}
