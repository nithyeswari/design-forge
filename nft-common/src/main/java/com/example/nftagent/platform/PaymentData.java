package com.example.nftagent.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads the payment system's tables: real traffic from payments for the Test Design
 * agent's workload models, and the outcomes of a run's test payments for the Analysis agent.
 * Test payments (merchant nft-...) are written to test_payments, never to payments.
 */
public class PaymentData {
    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public PaymentData(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    /**
     * Real traffic, excluding test payments: volume, peak rate, outcome mix and amounts. This is
     * the production-like telemetry the Test Design agent bases workload models on.
     */
    public ObjectNode trafficProfile(int days) throws SQLException {
        ObjectNode profile = json.createObjectNode();
        int window = Math.max(1, Math.min(days, 90));
        profile.put("days", window);
        try (Connection connection = connect()) {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT count(*) AS payments, min(created_at)::text AS first, max(created_at)::text AS last,
                           percentile_cont(0.5) WITHIN GROUP (ORDER BY amount) AS amount_p50,
                           percentile_cont(0.95) WITHIN GROUP (ORDER BY amount) AS amount_p95,
                           min(amount) AS amount_min, max(amount) AS amount_max, count(DISTINCT merchant_id) AS merchants
                    FROM payments WHERE created_at > now() - make_interval(days => ?)""")) {
                query.setInt(1, window);
                try (ResultSet rows = query.executeQuery()) {
                    rows.next();
                    profile.put("payments", rows.getLong("payments"));
                    profile.put("first", rows.getString("first"));
                    profile.put("last", rows.getString("last"));
                    profile.put("merchants", rows.getLong("merchants"));
                    profile.putObject("amount").put("min", rows.getDouble("amount_min")).put("p50", rows.getDouble("amount_p50"))
                            .put("p95", rows.getDouble("amount_p95")).put("max", rows.getDouble("amount_max"));
                }
            }
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT max(c) AS peak_per_minute, avg(c) AS average_per_busy_minute FROM (
                        SELECT date_trunc('minute', created_at) AS m, count(*) AS c FROM payments
                        WHERE created_at > now() - make_interval(days => ?) GROUP BY 1) t""")) {
                query.setInt(1, window);
                try (ResultSet rows = query.executeQuery()) {
                    rows.next();
                    profile.put("peakPaymentsPerMinute", rows.getLong("peak_per_minute"));
                    profile.put("averagePaymentsPerBusyMinute", Math.round(rows.getDouble("average_per_busy_minute") * 10) / 10.0);
                }
            }
            ArrayNode outcomes = profile.putArray("outcomes");
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT status, coalesce(failure_reason, '') AS reason, count(*) AS payments,
                           round(100.0 * count(*) / sum(count(*)) OVER (), 1) AS percent
                    FROM payments WHERE created_at > now() - make_interval(days => ?)
                    GROUP BY 1, 2 ORDER BY 3 DESC LIMIT 15""")) {
                query.setInt(1, window);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        outcomes.addObject().put("status", rows.getString("status")).put("failureReason", rows.getString("reason"))
                                .put("payments", rows.getLong("payments")).put("percent", rows.getDouble("percent"));
                    }
                }
            }
        }
        return profile;
    }

    /** Test payments made during the run, grouped by outcome, with how long the stored flow took. */
    public ArrayNode paymentOutcomes(Instant from, Instant to) throws SQLException {
        ArrayNode result = json.createArrayNode();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement("""
                SELECT status, failure_reason, failed_layer, count(*) AS payments,
                       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM updated_at - created_at) * 1000)::numeric, 1) AS p50_ms,
                       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM updated_at - created_at) * 1000)::numeric, 1) AS p95_ms
                FROM test_payments
                WHERE created_at BETWEEN ? AND ?
                GROUP BY status, failure_reason, failed_layer
                ORDER BY payments DESC LIMIT 20""")) {
            query.setTimestamp(1, Timestamp.from(from));
            query.setTimestamp(2, Timestamp.from(to));
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    ObjectNode row = result.addObject();
                    row.put("status", rows.getString("status"));
                    row.put("failureReason", rows.getString("failure_reason"));
                    row.put("failedLayer", rows.getString("failed_layer"));
                    row.put("payments", rows.getLong("payments"));
                    row.put("storedFlowP50Ms", rows.getDouble("p50_ms"));
                    row.put("storedFlowP95Ms", rows.getDouble("p95_ms"));
                }
            }
        }
        return result;
    }


    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
