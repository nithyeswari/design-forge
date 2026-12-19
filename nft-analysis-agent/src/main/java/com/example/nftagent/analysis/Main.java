package com.example.nftagent.analysis;

import com.example.nftagent.api.AnalysisRoutes;
import com.example.nftagent.service.Services;
import com.sun.net.httpserver.HttpServer;

/** Explains each finished run and its release decision. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        var services = new Services();
        var analyst = new Analyst(services.runs(), services.analysisTools(), services.ai());
        analyst.start();

        HttpServer server = Services.server();
        new AnalysisRoutes(services.runs(), analyst).register(server);
        server.start();
        System.out.println("nft-analysis-agent listening on 8080");
    }
}
