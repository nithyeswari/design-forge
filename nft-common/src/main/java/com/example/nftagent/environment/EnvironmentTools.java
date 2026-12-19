package com.example.nftagent.environment;

import com.example.nftagent.design.DesignStore;
import com.example.nftagent.runs.Plan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.google.adk.tools.Annotations.Schema;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Read-only tools. Failures come back as an "error" entry. */
public class EnvironmentTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Environment environment;
    private final BookingStore bookings;
    private final DesignStore designs;

    public EnvironmentTools(Environment environment, BookingStore bookings, DesignStore designs) {
        this.environment = environment;
        this.bookings = bookings;
        this.designs = designs;
    }

    @Schema(description = "Get the environment now: the current UTC time, components with versions and pods, faults, stubs, capacity, the running test, the current booking and upcoming bookings")
    public Map<String, Object> getEnvironment() {
        try {
            return Map.of("environment", environment.snapshot());
        } catch (Exception e) {
            return Map.of("error", "Could not read the environment: " + e.getMessage());
        }
    }

    @Schema(description = "Find up to 5 free slots of a given length, from the earliest time, over the next days")
    public Map<String, Object> findFreeSlots(
            @Schema(name = "minutes", description = "Slot length in minutes, 15 to 540") int minutes,
            @Schema(name = "earliest", description = "Earliest start as an ISO UTC time, or empty for now") String earliest,
            @Schema(name = "days", description = "How many days ahead to search, 1 to 30") int days) {
        try {
            Instant from = earliest == null || earliest.isBlank() ? Instant.now() : Instant.parse(earliest);
            if (from.isBefore(Instant.now())) {
                from = Instant.now();
            }
            int length = Math.max(15, Math.min(minutes, 540));
            ArrayNode slots = JSON.createArrayNode();
            for (Slots.Slot slot : Slots.free(environment.allBusy(), from, Duration.ofMinutes(length),
                    Duration.ofDays(Math.max(1, Math.min(days, 30))), 5)) {
                slots.addObject().put("start", slot.start().toString()).put("end", slot.end().toString());
            }
            return Map.of("minutes", length, "slots", slots, "busy", environment.busyJson());
        } catch (Exception e) {
            return Map.of("error", "Could not search for slots: " + e.getMessage());
        }
    }

    @Schema(description = "Check whether a slot is free and allowed, without booking it")
    public Map<String, Object> checkSlot(
            @Schema(name = "start", description = "Start as an ISO UTC time") String start,
            @Schema(name = "minutes", description = "Length in minutes") int minutes) {
        try {
            Instant from = Instant.parse(start);
            Instant to = from.plus(Duration.ofMinutes(minutes));
            BookingStore.validate("check", "check", from, to);
            List<Slots.Busy> clashes = Slots.clashes(environment.allBusy(), from, to);
            return clashes.isEmpty() ? Map.of("ok", true)
                    : Map.of("ok", false, "clashesWith", BookingStore.describe(clashes));
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "problem", e.getMessage());
        } catch (Exception e) {
            return Map.of("error", "Could not check the slot: " + e.getMessage());
        }
    }

    @Schema(description = "Get how busy the environment has been: booked and tested hours, the busy percentage and runs")
    public Map<String, Object> getUtilisation(@Schema(name = "days", description = "Days back, 1 to 90") int days) {
        try {
            return Map.of("utilisation", bookings.utilisation(days));
        } catch (Exception e) {
            return Map.of("error", "Could not read utilisation: " + e.getMessage());
        }
    }

    @Schema(description = "List recent finished test designs, with id, name, type, peak users and length, to attach to a booking")
    public Map<String, Object> listDesigns() {
        try {
            ArrayNode list = JSON.createArrayNode();
            for (DesignStore.Design design : designs.recent(10)) {
                if ("DONE".equals(design.status()) && design.design() != null) {
                    JsonNode plan = design.design().path("plan");
                    list.addObject().put("id", design.id().toString()).put("name", plan.path("name").asText())
                            .put("type", plan.path("type").asText()).put("peakUsers", Plan.peakVus(plan))
                            .put("minutes", Plan.minutes(plan));
                }
            }
            return Map.of("designs", list);
        } catch (Exception e) {
            return Map.of("error", "Could not list designs: " + e.getMessage());
        }
    }
}
