package com.example.nftagent.stubs;

import com.example.nftagent.api.StubRoutes;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Drafts stub rules from code, which a person approves. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        StubManager stubs = services.stubs();
        stubs.saveApprovedRulesTo(services.gitHub());
        var agent = new StubAgent(services.stubStore(), stubs, services.ai());
        agent.resume();

        HttpServer server = Services.server();
        new StubRoutes(services.stubStore(), stubs, agent).register(server);
        server.start();
        System.out.println("nft-stub-agent listening on 8080");
    }
}
