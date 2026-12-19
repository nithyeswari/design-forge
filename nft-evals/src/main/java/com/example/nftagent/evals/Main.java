package com.example.nftagent.evals;

import com.example.nftagent.api.EvalRoutes;
import com.example.nftagent.changes.ChangeAgent;
import com.example.nftagent.design.Designer;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Checks the guardrails, and grades the Change and Test Design agents on fixed scenarios, in code. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        EvalStore store = services.store(EvalStore::new);
        var changeAgent = new ChangeAgent(services.stubs(), services.designTools(), services.ai());
        // Runs designs in memory only, so it never touches the Test Design agent's own work.
        var designer = new Designer(services.designs(), services.designTools(), services.ai(), Services.k6Script(), Services.target());
        var evals = new AgentEvals(store, changeAgent, designer, services.topology(), services.source(), services.ai());

        HttpServer server = Services.server();
        new EvalRoutes(store, evals, services.ai()).register(server);
        server.start();
        System.out.println("nft-evals listening on 8080");
    }
}
