package com.example.nftagent.evidence;

import com.example.nftagent.platform.GitHubWriter;
import com.example.nftagent.runs.RunStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Puts a run's evidence into the repo as a pull request, only when a person approves it on the run
 * page: one new branch with one commit that adds the run's folder under nft-results/, and a pull
 * request into the base branch for someone to review and merge. It never writes to the base branch.
 */
public class GitHubPublisher {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EvidenceStore store;
    private final Evidence evidence;
    private final RunStore runs;
    private final GitHubWriter github;

    public GitHubPublisher(EvidenceStore store, Evidence evidence, RunStore runs, GitHubWriter github) {
        this.store = store;
        this.evidence = evidence;
        this.runs = runs;
        this.github = github;
    }

    /** What approving would do, and what has been done: the folder, branch, files and any pull request. */
    public ObjectNode status(UUID id) throws Exception {
        RunStore.Run run = runs.find(id).orElseThrow(() -> new IllegalArgumentException("No such test run"));
        ObjectNode status = JSON.createObjectNode();
        status.put("configured", github.configured());
        status.put("repo", github.repo());
        status.put("base", github.base());
        status.put("folder", Evidence.folder(run));
        status.put("branch", branch(run));
        status.put("title", title(run));
        status.put("finished", !RunStore.ACTIVE.contains(run.status()));
        store.publish(id).ifPresent(publish -> {
            ObjectNode pr = status.putObject("publish");
            pr.put("status", publish.status());
            pr.put("prUrl", publish.prUrl());
            pr.put("error", publish.error());
            pr.put("at", publish.updatedAt() == null ? null : publish.updatedAt().toString());
        });
        return status;
    }

    /** Opens the pull request. The caller is the person's approval on the run page. */
    public ObjectNode publish(UUID id) throws Exception {
        RunStore.Run run = runs.find(id).orElseThrow(() -> new IllegalArgumentException("No such test run"));
        if (!github.configured()) {
            throw new IllegalStateException("Saving to GitHub is not set up: add GITHUB_TOKEN to .env and deploy again");
        }
        if (RunStore.ACTIVE.contains(run.status())) {
            throw new IllegalStateException("Wait for the test to finish before saving its evidence");
        }
        if (!store.claim(id)) {
            throw new IllegalStateException("This run is already saved to GitHub or being saved now");
        }
        String folder = Evidence.folder(run);
        String branch = branch(run);
        try {
            Map<String, String> files = new LinkedHashMap<>();
            Map<String, String> evidenceFiles = evidence.files(id);
            evidenceFiles.forEach((path, content) -> files.put(folder + "/" + path, content));
            String body = evidenceFiles.get("README.md") + "\n---\nOpened by nft-agent after approval on the NFT run page. "
                    + "Merging adds this run's evidence to `" + folder + "`.";
            String url = github.openPullRequest(branch, title(run), title(run) + "\n\nApproved on the NFT run page at "
                    + Instant.now() + ". Run " + run.id() + ".", body, files);
            store.setPublish(id, "OPEN", branch, folder, url, null);
        } catch (Exception e) {
            store.setPublish(id, "FAILED", branch, folder, null, e.getMessage());
            throw new IllegalStateException("Could not open the pull request: " + e.getMessage(), e);
        }
        return status(id);
    }

    private static String branch(RunStore.Run run) {
        String folder = Evidence.folder(run);
        return "nft-evidence/" + folder.substring(folder.lastIndexOf('/') + 1);
    }

    private static String title(RunStore.Run run) {
        String name = run.name() != null && !run.name().isBlank() ? run.name() : run.type() + " test, " + run.vus() + " users";
        return "NFT evidence: " + name + " (" + Evidence.folder(run).substring("nft-results/".length(), "nft-results/".length() + 10) + ")";
    }
}
