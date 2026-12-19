package com.example.traceagent;

import com.google.adk.tools.Annotations.Schema;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** ADK tools over the payments and test_payments tables. The database role can only SELECT. */
public class PaymentTools {
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern PAYMENT_ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final String COLUMNS = """
            id, merchant_id, amount, currency, status, failure_reason, failed_layer, trace_id,
            created_at::text AS created_at, updated_at::text AS updated_at""";

    private final String url;
    private final String user;
    private final String password;

    public PaymentTools(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    @Schema(description = "Get the stored payment row for a trace ID. A PENDING status means the flow stopped before the outcome was recorded")
    public Map<String, Object> getPaymentByTraceId(
            @Schema(name = "traceId", description = "32-character hexadecimal trace ID") String traceId) {
        String id = traceId == null ? "" : traceId.strip().toLowerCase();
        if (!TRACE_ID.matcher(id).matches()) {
            return Map.of("error", "Invalid trace ID: expected 32 hexadecimal characters");
        }
        return query("trace_id", id);
    }

    @Schema(description = "Get the stored payment row for a payment ID")
    public Map<String, Object> getPayment(
            @Schema(name = "paymentId", description = "Payment UUID") String paymentId) {
        String id = paymentId == null ? "" : paymentId.strip().toLowerCase();
        if (!PAYMENT_ID.matcher(id).matches()) {
            return Map.of("error", "Invalid payment ID: expected a UUID");
        }
        return query("id", id);
    }

    /** column is one of the two constants above, never caller input. */
    private Map<String, Object> query(String column, String value) {
        // Real payments, then NFT load-test payments, which live in test_payments.
        String sql = "SELECT " + COLUMNS + ", false AS test_payment FROM payments WHERE " + column + " = ?"
                + " UNION ALL SELECT " + COLUMNS + ", true AS test_payment FROM test_payments WHERE " + column + " = ?";
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            connection.setReadOnly(true);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, value);
                statement.setString(2, value);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Map.of("found", false, "note", "No stored row. The flow may have failed before the first write");
                    }
                    Map<String, Object> payment = new LinkedHashMap<>();
                    payment.put("found", true);
                    var meta = rows.getMetaData();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        payment.put(meta.getColumnLabel(i), String.valueOf(rows.getObject(i)));
                    }
                    return payment;
                }
            }
        } catch (SQLException e) {
            return Map.of("error", "Database query failed: " + e.getMessage());
        }
    }
}
