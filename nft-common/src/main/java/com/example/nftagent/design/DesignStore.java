package com.example.nftagent.design;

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

/** Test designs from the Test Design agent: the request, its status and the checked plan. */
public class DesignStore {
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_designs (
                id UUID PRIMARY KEY,
                request TEXT NOT NULL,
                status TEXT NOT NULL,
                design JSONB,
                error TEXT,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            );
            """;

    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public DesignStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    public record Design(UUID id, String request, String status, JsonNode design, String error, Instant createdAt) {
    }

    public Design create(String request) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_designs (id, request, status) VALUES (?, ?, 'PENDING')")) {
            insert.setObject(1, id);
            insert.setString(2, request);
            insert.executeUpdate();
        }
        return find(id).orElseThrow();
    }

    public void set(UUID id, String status, JsonNode design, String error) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_designs SET status = ?, design = COALESCE(?::jsonb, design), error = ? WHERE id = ?")) {
            update.setString(1, status);
            update.setString(2, design == null ? null : design.toString());
            update.setString(3, error);
            update.setObject(4, id);
            update.executeUpdate();
        }
    }

    public Optional<Design> find(UUID id) throws SQLException {
        List<Design> designs = designs("SELECT * FROM nft_designs WHERE id = '" + id + "'");
        return designs.isEmpty() ? Optional.empty() : Optional.of(designs.get(0));
    }

    public List<Design> recent(int limit) throws SQLException {
        return designs("SELECT * FROM nft_designs ORDER BY created_at DESC LIMIT " + Math.max(1, Math.min(limit, 50)));
    }

    public List<Design> pending() throws SQLException {
        return designs("SELECT * FROM nft_designs WHERE status IN ('PENDING', 'RUNNING') ORDER BY created_at");
    }

    public ObjectNode toJson(Design design) {
        ObjectNode node = json.createObjectNode();
        node.put("id", design.id().toString());
        node.put("request", design.request());
        node.put("status", design.status());
        node.set("design", design.design());
        node.put("error", design.error());
        node.put("createdAt", design.createdAt().toString());
        return node;
    }

    private List<Design> designs(String sql) throws SQLException {
        List<Design> result = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(sql);
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                String design = rows.getString("design");
                result.add(new Design(rows.getObject("id", UUID.class), rows.getString("request"), rows.getString("status"),
                        design == null ? null : json.readTree(design), rows.getString("error"), instant(rows, "created_at")));
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Stored design is not JSON", e);
        }
        return result;
    }

    private static Instant instant(ResultSet rows, String column) throws SQLException {
        Timestamp value = rows.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
