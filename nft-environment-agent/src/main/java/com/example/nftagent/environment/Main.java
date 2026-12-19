package com.example.nftagent.environment;

import com.example.nftagent.api.EnvironmentRoutes;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Answers questions about the shared test environment, and takes bookings. nft-runner opens them. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        Environment environment = services.environment();
        var agent = new EnvironmentAgent(environment, services.bookings(), services.designs(), services.ai());

        HttpServer server = Services.server();
        new EnvironmentRoutes(environment, agent, services.bookings()).register(server);
        server.start();
        System.out.println("nft-environment-agent listening on 8080");
    }
}
