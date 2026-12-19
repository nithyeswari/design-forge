package com.example.nftagent.design;

import com.example.nftagent.api.DesignRoutes;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Designs test plans from real traffic, and asks nft-runner to run them. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        var designer = new Designer(services.designs(), services.designTools(), services.ai(), Services.k6Script(), Services.target());
        designer.resume();

        HttpServer server = Services.server();
        new DesignRoutes(services.designs(), services.runs(), services.remoteRunner(), designer).register(server);
        server.start();
        System.out.println("nft-test-design-agent listening on 8080");
    }
}
