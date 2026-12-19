package com.example.nftagent.evidence;

import com.example.nftagent.api.EvidenceRoutes;
import com.example.nftagent.api.RunRoutes;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.runs.Runner;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Runs the k6 tests, opens bookings and keeps evidence of each run. Run exactly one copy. It makes no AI calls. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        RunStore runs = services.runs();
        var runner = new Runner(services.kubernetes(), runs, services.readiness(),
                Services.env("K6_IMAGE", "grafana/k6:1.0.0"), Services.target(), services.topology());
        // nft-analysis-agent picks up runs marked PENDING.
        runner.onResults(id -> {
            try {
                runs.setAnalysis(id, "PENDING", null);
            } catch (Exception e) {
                System.err.println("Could not ask for the analysis of " + id + ": " + e.getMessage());
            }
        });
        runner.guard(services.environment());
        services.environment().start(runner);
        EvidenceStore store = services.store(EvidenceStore::new);
        var evidence = new Evidence(store, runs, services.topology(), services.stubs(), services.source(),
                services.readiness(), services.analysisTools(), Services.k6Script());
        runner.addListener(evidence);
        runner.startPolling();

        HttpServer server = Services.server();
        new RunRoutes(runs, runner, services.readiness(), services.analysisTools()).register(server);
        new EvidenceRoutes(evidence, new GitHubPublisher(store, evidence, runs, services.gitHub()),
                new ScriptsView(services.source(), services.stubs(), services.topology(), runs, Services.k6Script())).register(server);
        server.start();
        System.out.println("nft-runner listening on 8080");
    }
}
