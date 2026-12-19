package com.example.nftagent.runs;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;

/**
 * Starts a planned test. {@link Runner} does it inside nft-runner; every other service asks
 * nft-runner over HTTP with {@link RemoteRunner}, so only one service ever runs k6.
 */
public interface RunStarter {
    /** @param bookingId the booking this test runs in, or null outside bookings */
    RunStore.Run start(JsonNode plan, UUID bookingId) throws Exception;
}
