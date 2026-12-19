package com.example.nftagent.evals;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Each run of the agent evals, with every case's checks, so scores can be compared over time. */
public class EvalStore {
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_eval_runs (
                id UUID PRIMARY KEY,
                status TEXT NOT NULL,
                model TEXT,
                source_commit TEXT,
                passed INT NOT NULL DEFAULT 0,
                total INT NOT NULL DEFAULT 0,
                results JSONB NOT NULL DEFAULT '[]',
                error TEXT,
                started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                finished_at TIMESTAMPTZ
            );
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public EvalStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
            // A restart stops a run part-way.
            statement.execute("UPDATE nft_eval_runs SET status = 'FAILED', error = 'Interrupted by a restart', finished_at = now() WHERE status = 'RUNNING'");
        }
    }

    public UUID create(String model, String commit, int total) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_eval_runs (id, status, model, source_commit, total) VALUES (?, 'RUNNING', ?, ?, ?)")) {
            insert.setObject(1, id);
            insert.setString(2, model);
            insert.setString(3, commit);
            insert.setInt(4, total);
            insert.executeUpdate();
        }
        return id;
    }

    public void progress(UUID id, ArrayNode results) throws SQLException {
        int passed = 0;
        for (JsonNode r : results) {
            passed += r.path("passed").asBoolean() ? 1 : 0;
        }
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_eval_runs SET results = ?::jsonb, passed = ? WHERE id = ?")) {
            update.setString(1, results.toString());
            update.setInt(2, passed);
            update.setObject(3, id);
            update.executeUpdate();
        }
    }

    public void finish(UUID id, String status, String error) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_eval_runs SET status = ?, error = ?, finished_at = now() WHERE id = ?")) {
            update.setString(1, status);
            update.setString(2, error);
            update.setObject(3, id);
            update.executeUpdate();
        }
    }

    public boolean running() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT 1 FROM nft_eval_runs WHERE status = 'RUNNING'")) {
            return rows.next();
        }
    }

    public Optional<ObjectNode> find(UUID id) throws SQLException {
        List<ObjectNode> rows = query("SELECT * FROM nft_eval_runs WHERE id = ?", id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<ObjectNode> recent(int limit) throws SQLException {
        return query("SELECT * FROM nft_eval_runs ORDER BY started_at DESC LIMIT " + Math.max(1, Math.min(limit, 50)));
    }

    private List<ObjectNode> query(String sql, Object... params) throws SQLException {
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                query.setObject(i + 1, params[i]);
            }
            List<ObjectNode> rows = new ArrayList<>();
            try (ResultSet r = query.executeQuery()) {
                while (r.next()) {
                    ObjectNode row = json.createObjectNode();
                    row.put("id", r.getObject("id", UUID.class).toString());
                    row.put("status", r.getString("status"));
                    row.put("model", r.getString("model"));
                    row.put("sourceCommit", r.getString("source_commit"));
                    row.put("passed", r.getInt("passed"));
                    row.put("total", r.getInt("total"));
                    row.set("results", json.readTree(r.getString("results")));
                    row.put("error", r.getString("error"));
                    row.put("startedAt", r.getTimestamp("started_at").toInstant().toString());
                    row.put("finishedAt", r.getTimestamp("finished_at") == null ? null : r.getTimestamp("finished_at").toInstant().toString());
                    rows.add(row);
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new SQLException(e);
            }
            return rows;
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
