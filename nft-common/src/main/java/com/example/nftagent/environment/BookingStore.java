package com.example.nftagent.environment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Bookings of the shared environment, so teams do not clash. An NFT booking is for performance
 * tests; an INT booking is for integration testing, which needs the real dependencies and no load.
 */
public class BookingStore {
    public static final List<String> PURPOSES = List.of("NFT", "INT");
    public static final Duration MAX_LENGTH = Duration.ofHours(9);
    public static final Duration MAX_AHEAD = Duration.ofDays(30);

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_bookings (
                id UUID PRIMARY KEY,
                title TEXT NOT NULL,
                owner TEXT NOT NULL,
                starts_at TIMESTAMPTZ NOT NULL,
                ends_at TIMESTAMPTZ NOT NULL,
                test_type TEXT,
                vus INT,
                design_id UUID,
                status TEXT NOT NULL,
                run_id UUID,
                note TEXT,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            );
            CREATE INDEX IF NOT EXISTS nft_bookings_time ON nft_bookings (starts_at, ends_at);
            ALTER TABLE nft_bookings ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT 'NFT';
            """;

    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public record Booking(UUID id, String title, String owner, Instant start, Instant end, String testType,
                          Integer vus, UUID designId, String status, UUID runId, String note, Instant createdAt,
                          String purpose) {
        public Slots.Busy busy() {
            return new Slots.Busy(start, end, "%s (%s, %s)".formatted(title, owner, purpose));
        }

        public boolean integration() {
            return "INT".equals(purpose);
        }
    }

    public BookingStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    /**
     * Books a slot if nothing clashes. The table is locked for the check and the insert, so two
     * people cannot book the same time at once. A running test counts as busy until its planned end.
     */
    public Booking create(String purpose, String title, String owner, Instant start, Instant end, String testType,
                          Integer vus, UUID designId, List<Slots.Busy> otherBusy) throws SQLException {
        if (!PURPOSES.contains(purpose)) {
            throw new IllegalArgumentException("A booking is for NFT (performance tests) or INT (integration testing)");
        }
        validate(title, owner, start, end);
        UUID id = UUID.randomUUID();
        try (Connection connection = connect()) {
            connection.setAutoCommit(false);
            try (Statement lock = connection.createStatement()) {
                lock.execute("LOCK TABLE nft_bookings IN SHARE ROW EXCLUSIVE MODE");
            }
            List<Slots.Busy> busy = new ArrayList<>(otherBusy);
            for (Booking booking : list(connection, "status IN ('BOOKED', 'ACTIVE') AND ends_at > now()")) {
                busy.add(booking.busy());
            }
            List<Slots.Busy> clashes = Slots.clashes(busy, start, end);
            if (!clashes.isEmpty()) {
                connection.rollback();
                List<Slots.Slot> free = Slots.free(busy, start, Duration.between(start, end), Duration.ofDays(7), 3);
                throw new IllegalStateException("That time clashes with " + describe(clashes)
                        + (free.isEmpty() ? "." : ". Free slots of the same length start at " + describeSlots(free) + "."));
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO nft_bookings (id, title, owner, starts_at, ends_at, test_type, vus, design_id, status, purpose)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'BOOKED', ?)""")) {
                insert.setObject(1, id);
                insert.setString(2, title.strip());
                insert.setString(3, owner.strip());
                insert.setTimestamp(4, Timestamp.from(start));
                insert.setTimestamp(5, Timestamp.from(end));
                insert.setString(6, testType);
                insert.setObject(7, vus);
                insert.setObject(8, designId);
                insert.setString(9, purpose);
                insert.executeUpdate();
            }
            connection.commit();
        }
        return find(id).orElseThrow();
    }

    static void validate(String title, String owner, Instant start, Instant end) {
        if (title == null || title.isBlank() || title.length() > 80) {
            throw new IllegalArgumentException("Give the booking a title of up to 80 characters");
        }
        if (owner == null || owner.isBlank() || owner.length() > 60) {
            throw new IllegalArgumentException("Say who the booking is for, in up to 60 characters");
        }
        if (start == null || end == null || !end.isAfter(start)) {
            throw new IllegalArgumentException("The booking must end after it starts");
        }
        if (Duration.between(start, end).compareTo(Duration.ofMinutes(15)) < 0
                || Duration.between(start, end).compareTo(MAX_LENGTH) > 0) {
            throw new IllegalArgumentException("A booking must last between 15 minutes and 9 hours");
        }
        if (end.isBefore(Instant.now())) {
            throw new IllegalArgumentException("The booking is in the past");
        }
        if (start.isAfter(Instant.now().plus(MAX_AHEAD))) {
            throw new IllegalArgumentException("Bookings can be made up to 30 days ahead");
        }
    }

    public void cancel(UUID id) throws SQLException {
        Booking booking = find(id).orElseThrow(() -> new IllegalArgumentException("No such booking"));
        if (!booking.status().equals("BOOKED") && !booking.status().equals("ACTIVE")) {
            throw new IllegalStateException("This booking has already ended or been cancelled");
        }
        update(id, "CANCELLED", null, null);
    }

    /** A note is added after any earlier one, so the prepare step and the test start both show. */
    public void update(UUID id, String status, UUID runId, String note) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement("""
                UPDATE nft_bookings SET status = ?, run_id = COALESCE(?, run_id),
                    note = CASE WHEN ?::text IS NULL THEN note WHEN note IS NULL THEN ?::text ELSE note || ' ' || ?::text END
                WHERE id = ?""")) {
            update.setString(1, status);
            update.setObject(2, runId);
            update.setString(3, note);
            update.setString(4, note);
            update.setString(5, note);
            update.setObject(6, id);
            update.executeUpdate();
        }
    }

    public Optional<Booking> find(UUID id) throws SQLException {
        try (Connection connection = connect()) {
            List<Booking> found = list(connection, "id = '" + id + "'");
            return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
        }
    }

    /** Bookings that end after the given time, earliest first. Cancelled ones are left out. */
    public List<Booking> from(Instant from, int limit) throws SQLException {
        try (Connection connection = connect()) {
            return list(connection, "status <> 'CANCELLED' AND ends_at > '" + from + "'::timestamptz ORDER BY starts_at LIMIT "
                    + Math.max(1, Math.min(limit, 200)));
        }
    }

    /** The booking whose slot covers this moment, if any. */
    public Optional<Booking> activeAt(Instant at) throws SQLException {
        try (Connection connection = connect()) {
            List<Booking> found = list(connection, "status IN ('BOOKED', 'ACTIVE') AND starts_at <= '" + at
                    + "'::timestamptz AND ends_at > '" + at + "'::timestamptz ORDER BY starts_at LIMIT 1");
            return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
        }
    }

    public List<Booking> due(Instant at) throws SQLException {
        try (Connection connection = connect()) {
            return list(connection, "status = 'BOOKED' AND starts_at <= '" + at + "'::timestamptz");
        }
    }

    public List<Booking> finished(Instant at) throws SQLException {
        try (Connection connection = connect()) {
            return list(connection, "status IN ('BOOKED', 'ACTIVE') AND ends_at <= '" + at + "'::timestamptz");
        }
    }

    /** How busy the environment has been: booked hours, tested hours and runs, over recent days. */
    public ObjectNode utilisation(int days) throws SQLException {
        int window = Math.max(1, Math.min(days, 90));
        ObjectNode result = json.createObjectNode();
        result.put("days", window);
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement("""
                SELECT
                  (SELECT coalesce(sum(extract(epoch FROM least(ends_at, now()) - greatest(starts_at, now() - make_interval(days => ?)))), 0) / 3600
                     FROM nft_bookings WHERE status <> 'CANCELLED' AND starts_at < now() AND ends_at > now() - make_interval(days => ?)) AS booked_hours,
                  (SELECT coalesce(sum(extract(epoch FROM coalesce(ended_at, now()) - started_at)), 0) / 3600
                     FROM nft_runs WHERE started_at > now() - make_interval(days => ?)) AS tested_hours,
                  (SELECT count(*) FROM nft_runs WHERE created_at > now() - make_interval(days => ?)) AS runs,
                  (SELECT count(*) FROM nft_runs WHERE created_at > now() - make_interval(days => ?) AND status = 'COMPLETED') AS completed,
                  (SELECT count(*) FROM nft_bookings WHERE created_at > now() - make_interval(days => ?) AND status = 'CANCELLED') AS cancelled""")) {
            for (int i = 1; i <= 6; i++) {
                query.setInt(i, window);
            }
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                double booked = rows.getDouble("booked_hours");
                double tested = rows.getDouble("tested_hours");
                result.put("bookedHours", Math.round(booked * 10) / 10.0);
                result.put("testedHours", Math.round(tested * 10) / 10.0);
                result.put("busyPercent", Math.round(Math.max(booked, tested) / (window * 24.0) * 1000) / 10.0);
                result.put("runs", rows.getLong("runs"));
                result.put("completedRuns", rows.getLong("completed"));
                result.put("cancelledBookings", rows.getLong("cancelled"));
            }
        }
        return result;
    }

    public ObjectNode toJson(Booking booking) {
        ObjectNode node = json.createObjectNode();
        node.put("id", booking.id().toString());
        node.put("purpose", booking.purpose());
        node.put("title", booking.title());
        node.put("owner", booking.owner());
        node.put("start", booking.start().toString());
        node.put("end", booking.end().toString());
        node.put("testType", booking.testType());
        if (booking.vus() != null) {
            node.put("vus", booking.vus());
        }
        node.put("designId", booking.designId() == null ? null : booking.designId().toString());
        node.put("status", booking.status());
        node.put("runId", booking.runId() == null ? null : booking.runId().toString());
        node.put("note", booking.note());
        return node;
    }

    static String describe(List<Slots.Busy> clashes) {
        List<String> parts = new ArrayList<>();
        for (Slots.Busy busy : clashes) {
            parts.add("%s, %s to %s UTC".formatted(busy.label(), time(busy.start()), time(busy.end())));
        }
        return String.join("; ", parts);
    }

    static String describeSlots(List<Slots.Slot> slots) {
        List<String> parts = new ArrayList<>();
        for (Slots.Slot slot : slots) {
            parts.add(time(slot.start()) + " UTC");
        }
        return String.join(", ", parts);
    }

    private static String time(Instant instant) {
        return instant.toString().substring(0, 16).replace('T', ' ');
    }

    /** The where clause is built only from fixed text, timestamps and UUIDs, never from user input. */
    private List<Booking> list(Connection connection, String where) throws SQLException {
        List<Booking> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("SELECT * FROM nft_bookings WHERE " + where);
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                Object vus = rows.getObject("vus");
                result.add(new Booking(rows.getObject("id", UUID.class), rows.getString("title"), rows.getString("owner"),
                        rows.getTimestamp("starts_at").toInstant(), rows.getTimestamp("ends_at").toInstant(),
                        rows.getString("test_type"), vus == null ? null : ((Number) vus).intValue(),
                        rows.getObject("design_id", UUID.class), rows.getString("status"),
                        rows.getObject("run_id", UUID.class), rows.getString("note"), rows.getTimestamp("created_at").toInstant(),
                        rows.getString("purpose")));
            }
        }
        return result;
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
