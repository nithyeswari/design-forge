package com.example.nftagent.environment;

import com.example.nftagent.design.DesignStore;
import com.example.nftagent.platform.Kubernetes;
import com.example.nftagent.platform.Metrics;
import com.example.nftagent.platform.Readiness;
import com.example.nftagent.platform.TopologyClient;
import com.example.nftagent.runs.Plan;
import com.example.nftagent.runs.RunStore;
import com.example.nftagent.runs.StartGuard;
import com.example.nftagent.runs.RunStarter;
import com.example.nftagent.runs.Runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Environment Intelligence: a live view of the shared NFT environment (its digital twin),
 * bookings with clash detection, and starting booked tests when their slot opens.
 */
public class Environment implements StartGuard {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The cluster's two general nodes, e2-standard-2, after Kubernetes' own reservations. */
    private static final double CLUSTER_CPU_MILLICORES = 2 * 1930;
    private static final double CLUSTER_MEMORY_MIB = 2 * 5900;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Kubernetes kubernetes;
    private final RunStore runs;
    private final DesignStore designs;
    private final BookingStore bookings;
    private final Readiness readiness;
    private final TopologyClient topology;
    private RunStarter runner;

    public Environment(Kubernetes kubernetes, RunStore runs, DesignStore designs, BookingStore bookings, Readiness readiness,
                       TopologyClient topology) {
        this.kubernetes = kubernetes;
        this.runs = runs;
        this.designs = designs;
        this.bookings = bookings;
        this.readiness = readiness;
        this.topology = topology;
    }

    /** Opens and closes bookings and starts booked tests. Only nft-runner calls this. */
    public void start(RunStarter runner) {
        this.runner = runner;
        scheduler.scheduleWithFixedDelay(this::tick, 15, 30, TimeUnit.SECONDS);
    }

    /** Everything the environment is doing now and next, read live from the cluster and the stores. */
    public ObjectNode snapshot() throws Exception {
        ObjectNode view = JSON.createObjectNode();
        view.put("at", Instant.now().toString());
        ObjectNode report = readiness.check();
        view.put("ready", report.path("ready").asBoolean());
        view.set("faults", report.path("warnings"));
        view.set("stubs", report.path("stubs"));

        String namespace = kubernetes.namespace();
        ArrayNode components = view.putArray("components");
        JsonNode deployments = kubernetes.get("/apis/apps/v1/namespaces/%s/deployments".formatted(namespace));
        JsonNode statefulSets = kubernetes.get("/apis/apps/v1/namespaces/%s/statefulsets".formatted(namespace));
        for (JsonNode list : List.of(deployments, statefulSets)) {
            for (JsonNode workload : list == null ? JSON.createArrayNode() : list.path("items")) {
                String image = workload.path("spec").path("template").path("spec").path("containers").path(0).path("image").asText();
                ObjectNode component = components.addObject();
                component.put("name", workload.path("metadata").path("name").asText());
                component.put("version", image.contains(":") ? image.substring(image.lastIndexOf(':') + 1) : image);
                component.put("desired", workload.path("spec").path("replicas").asInt());
                component.put("ready", workload.path("status").path("readyReplicas").asInt());
            }
        }

        JsonNode pods = kubernetes.get("/api/v1/namespaces/%s/pods".formatted(namespace));
        double cpu = 0;
        double memory = 0;
        boolean testPod = false;
        for (JsonNode pod : pods == null ? JSON.createArrayNode() : pods.path("items")) {
            String phase = pod.path("status").path("phase").asText();
            if (!phase.equals("Running") && !phase.equals("Pending")) {
                continue;
            }
            if ("nft-k6".equals(pod.path("metadata").path("labels").path("app").asText())) {
                testPod = true;
                continue;
            }
            for (JsonNode container : pod.path("spec").path("containers")) {
                JsonNode requests = container.path("resources").path("requests");
                cpu += Metrics.cpuMillicores(requests.path("cpu").asText("0"));
                memory += Metrics.memoryMebibytes(requests.path("memory").asText("0"));
            }
        }
        ObjectNode capacity = view.putObject("capacity");
        capacity.put("appCpuRequestedMillicores", Math.round(cpu));
        capacity.put("appCpuPercent", Math.round(cpu / CLUSTER_CPU_MILLICORES * 100));
        capacity.put("appMemoryRequestedMib", Math.round(memory));
        capacity.put("appMemoryPercent", Math.round(memory / CLUSTER_MEMORY_MIB * 100));
        capacity.put("testMachine", testPod ? "in use" : "idle (scales to zero about 10 minutes after a test)");
        capacity.put("testMachineType", "e2-standard-4, 0 to 1 nodes");
        capacity.put("maxUsers", Runner.MAX_VUS);

        List<RunStore.Run> active = runs.active();
        view.set("currentRun", active.isEmpty() ? null : runs.toJson(active.get(0)));
        Optional<BookingStore.Booking> now = bookings.activeAt(Instant.now());
        view.set("currentBooking", now.isEmpty() ? null : bookings.toJson(now.get()));
        ArrayNode upcoming = view.putArray("bookings");
        for (BookingStore.Booking booking : bookings.from(Instant.now(), 20)) {
            upcoming.add(bookings.toJson(booking));
        }
        view.set("utilisation", bookings.utilisation(7));
        return view;
    }

    /** Bookings that are still to come or under way, plus a running test until its planned end. */
    public List<Slots.Busy> busy() throws Exception {
        List<Slots.Busy> busy = new ArrayList<>();
        for (RunStore.Run run : runs.active()) {
            Instant start = run.startedAt() != null ? run.startedAt() : run.createdAt();
            busy.add(new Slots.Busy(start, start.plus(Duration.ofMinutes(run.minutes())), "a test that is running"));
        }
        return busy;
    }

    /** Everything that blocks the calendar, for free-slot searches. */
    public List<Slots.Busy> allBusy() throws Exception {
        List<Slots.Busy> busy = busy();
        for (BookingStore.Booking booking : bookings.from(Instant.now(), 200)) {
            if (booking.status().equals("BOOKED") || booking.status().equals("ACTIVE")) {
                busy.add(booking.busy());
            }
        }
        return busy;
    }

    public BookingStore.Booking book(String purpose, String title, String owner, Instant start, int minutes,
                                     String testType, Integer vus, UUID designId) throws Exception {
        String kind = purpose == null || purpose.isBlank() ? "NFT" : purpose.strip().toUpperCase(java.util.Locale.ROOT);
        if (kind.equals("INT") && ((testType != null && !testType.isBlank()) || vus != null || designId != null)) {
            throw new IllegalArgumentException("An INT booking is for integration testing, so it cannot have a test type, users or a design");
        }
        if (testType != null && !testType.isBlank() && !Plan.TYPES.contains(testType)) {
            throw new IllegalArgumentException("Test type must be one of " + Plan.TYPES);
        }
        if (vus != null && (vus < 1 || vus > Runner.MAX_VUS)) {
            throw new IllegalArgumentException("Users must be 1 to " + Runner.MAX_VUS);
        }
        if (designId != null && designs.find(designId).filter(d -> "DONE".equals(d.status())).isEmpty()) {
            throw new IllegalArgumentException("That design does not exist or is not finished");
        }
        return bookings.create(kind, title, owner, start, start.plus(Duration.ofMinutes(minutes)),
                testType == null || testType.isBlank() ? null : testType, vus, designId, busy());
    }

    /**
     * Called before any test starts. Inside someone's booking only that booking's tests may run,
     * and they must finish within it. Outside bookings, a test must not run into the next one.
     */
    @Override
    public void checkStart(UUID bookingId, int minutes) throws Exception {
        Instant now = Instant.now();
        Instant plannedEnd = now.plus(Duration.ofMinutes(minutes));
        Optional<BookingStore.Booking> current = bookings.activeAt(now);
        if (current.isPresent()) {
            BookingStore.Booking booking = current.get();
            if (booking.integration()) {
                throw new IllegalStateException("The environment is booked by %s for integration testing (\"%s\") until %s UTC. Load tests would disturb it, so pick a free slot."
                        .formatted(booking.owner(), booking.title(), booking.end().toString().substring(11, 16)));
            }
            if (!booking.id().equals(bookingId)) {
                throw new IllegalStateException("The environment is booked by %s for \"%s\" until %s UTC. Run your test inside your own booking, or pick a free slot."
                        .formatted(booking.owner(), booking.title(), booking.end().toString().substring(11, 16)));
            }
            if (plannedEnd.isAfter(booking.end().plus(Slots.GAP))) {
                throw new IllegalStateException("This test would run past the end of the booking at %s UTC. Shorten it or extend the booking."
                        .formatted(booking.end().toString().substring(11, 16)));
            }
            return;
        }
        if (bookingId != null) {
            throw new IllegalStateException("That booking is not active now");
        }
        List<Slots.Busy> upcoming = new ArrayList<>();
        for (BookingStore.Booking booking : bookings.from(now, 50)) {
            if (booking.status().equals("BOOKED")) {
                upcoming.add(booking.busy());
            }
        }
        List<Slots.Busy> clashes = Slots.clashes(upcoming, now, plannedEnd);
        if (!clashes.isEmpty()) {
            List<Slots.Slot> free = Slots.free(allBusy(), now, Duration.ofMinutes(minutes), Duration.ofDays(7), 3);
            throw new IllegalStateException("This test would run into a booking: " + BookingStore.describe(clashes)
                    + (free.isEmpty() ? "." : ". Free slots of this length start at " + BookingStore.describeSlots(free) + "."));
        }
    }

    /** Opens and closes bookings, and starts a booked design when its slot opens. */
    private void tick() {
        try {
            Instant now = Instant.now();
            for (BookingStore.Booking booking : bookings.finished(now)) {
                bookings.update(booking.id(), "DONE", null, null);
            }
            for (BookingStore.Booking booking : bookings.due(now)) {
                bookings.update(booking.id(), "ACTIVE", null, prepare(booking));
                if (!booking.integration() && booking.designId() != null && booking.runId() == null) {
                    startBooked(booking);
                }
            }
        } catch (Exception e) {
            System.err.println("Booking check failed: " + e.getMessage());
        }
    }

    /**
     * Gets the environment ready when a booking opens, and says what was done. INT needs the real
     * dependencies, so any stub is switched off. NFT stubs come from the test plan, so they are
     * switched on when the booked test starts, and off again when it ends.
     */
    String prepare(BookingStore.Booking booking) {
        List<String> notes = new ArrayList<>();
        try {
            if (booking.integration()) {
                boolean stubbed = false;
                for (JsonNode node : topology.view().path("nodes")) {
                    if ("stub".equals(node.path("mode").asText())) {
                        topology.unstub(node.path("failureTarget").asText());
                        notes.add("Switched " + node.path("name").asText() + " from its stub back to the real service");
                        stubbed = true;
                    }
                }
                if (!stubbed) {
                    notes.add("Real dependencies already in place, no stubs");
                }
            } else if (booking.designId() != null) {
                JsonNode plan = designs.find(booking.designId()).map(d -> d.design().path("plan")).orElse(null);
                List<String> stubs = new ArrayList<>();
                if (plan != null) {
                    plan.path("stubs").forEach(s -> stubs.add(s.asText()));
                }
                notes.add(stubs.isEmpty() ? "The test plan uses the real dependencies"
                        : "The test plan stubs " + String.join(", ", stubs) + " (" + plan.path("stubProfile").asText("realistic")
                                + "); they are switched on when the test starts and off when it ends");
            }
            List<String> warnings = new ArrayList<>();
            readiness.check().path("warnings").forEach(w -> warnings.add(w.asText()));
            if (!warnings.isEmpty()) {
                notes.add("Check before testing: " + String.join("; ", warnings));
            }
        } catch (Exception e) {
            notes.add("Could not prepare the environment: " + e.getMessage());
        }
        return notes.isEmpty() ? null : "Prepared: " + String.join(". ", notes) + ".";
    }

    private void startBooked(BookingStore.Booking booking) {
        try {
            JsonNode plan = designs.find(booking.designId()).orElseThrow().design().path("plan");
            RunStore.Run run = runner.start(plan, booking.id());
            bookings.update(booking.id(), "ACTIVE", run.id(), "Started the booked design automatically");
        } catch (Exception e) {
            try {
                bookings.update(booking.id(), "ACTIVE", null, "Could not start the booked design: " + e.getMessage());
            } catch (Exception inner) {
                System.err.println("Could not record the failed start: " + inner.getMessage());
            }
        }
    }

    /** Busy periods as JSON, for the agent. */
    public ArrayNode busyJson() throws Exception {
        ArrayNode result = JSON.createArrayNode();
        Map<Instant, Slots.Busy> sorted = new TreeMap<>();
        for (Slots.Busy busy : allBusy()) {
            sorted.put(busy.start(), busy);
        }
        for (Slots.Busy busy : sorted.values()) {
            result.addObject().put("start", busy.start().toString()).put("end", busy.end().toString()).put("what", busy.label());
        }
        return result;
    }
}
