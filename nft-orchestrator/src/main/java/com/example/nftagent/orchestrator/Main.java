package com.example.nftagent.orchestrator;

import com.example.nftagent.api.ChatRoutes;
import com.example.nftagent.environment.EnvironmentTools;
import com.example.nftagent.platform.AgentClient;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;
import java.time.Duration;

/** The chat that hands work to the other agents. It only proposes actions; a person confirms them. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        var designer = new AgentClient(Services.env("DESIGN_URL", "http://nft-test-design-agent:8080"), Duration.ofSeconds(30));
        var comparer = new AgentClient(Services.env("COMPARE_URL", "http://nft-compare-agent:8080"), Duration.ofMinutes(5));
        var tools = new OrchestratorTools(services.runs(), services.designs(), designer, comparer, services.stubs(),
                services.topology(), services.readiness(), services.bookings());
        var orchestrator = new Orchestrator(tools,
                new EnvironmentTools(services.environment(), services.bookings(), services.designs()),
                services.store(ChatStore::new), services.runs(), services.designs(), services.ai());

        HttpServer server = Services.server();
        new ChatRoutes(orchestrator, services.source()).register(server);
        server.start();
        System.out.println("nft-orchestrator listening on 8080");
    }
}
