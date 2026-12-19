package com.example.nftagent.changes;

import com.example.nftagent.api.ChangeRoutes;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Keeps tests and stubs in step with each deployed version. Run exactly one copy. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        ChangeStore store = services.store(ChangeStore::new);
        var agent = new ChangeAgent(services.stubs(), services.designTools(), services.ai());
        var changes = new ChangeManager(store, agent, services.gitHub(), services.topology(), services.stubs(),
                services.remoteRunner(), services.runs(), services.analysisTools());
        changes.start();

        HttpServer server = Services.server();
        new ChangeRoutes(store, changes).register(server);
        server.start();
        System.out.println("nft-change-agent listening on 8080");
    }
}
