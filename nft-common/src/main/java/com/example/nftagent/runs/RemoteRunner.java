package com.example.nftagent.runs;

import com.example.nftagent.platform.AgentClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.UUID;

/** Asks nft-runner to start a test, then reads the run from the shared database. */
public final class RemoteRunner implements RunStarter {
    private final AgentClient client;
    private final RunStore store;

    public RemoteRunner(AgentClient client, RunStore store) {
        this.client = client;
        this.store = store;
    }

    @Override
    public RunStore.Run start(JsonNode plan, UUID bookingId) throws Exception {
        ObjectNode body = new ObjectMapper().createObjectNode();
        body.set("plan", plan);
        if (bookingId != null) {
            body.put("bookingId", bookingId.toString());
        }
        UUID id = UUID.fromString(client.post("/nft/runs", body).path("id").asText());
        return store.find(id).orElseThrow(() -> new IOException("nft-runner started run " + id + ", but it is not in the database"));
    }
}
