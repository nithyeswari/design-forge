package com.example.nftagent.changes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/** Every deployed version nft-agent has seen, and each change between two of them with what happened. */
public class ChangeStore {
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_deploys (
                commit_id TEXT PRIMARY KEY,
                seen_at TIMESTAMPTZ NOT NULL DEFAULT now()
            );
            CREATE TABLE IF NOT EXISTS nft_changes (
                id UUID PRIMARY KEY,
                from_commit TEXT NOT NULL,
                to_commit TEXT NOT NULL,
                trigger TEXT NOT NULL,
                status TEXT NOT NULL,
                detail TEXT,
                facts JSONB,
                proposal JSONB,
                pr_url TEXT,
                run_id UUID,
                verdict TEXT,
                result JSONB,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            );
            CREATE INDEX IF NOT EXISTS nft_changes_status ON nft_changes (status);
            """;

    /** Statuses the watcher still acts on. */
    public static final List<String> OPEN = List.of("ANALYSING", "PR_OPEN", "APPROVED", "RUNNING_TEST");

    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public record Change(UUID id, String from, String to, String trigger, String status, String detail, JsonNode facts,
                         JsonNode proposal, String prUrl, UUID runId, String verdict, JsonNode result,
                         Instant createdAt, Instant updatedAt) {
    }

    public ChangeStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    /** The commit seen most recently, before this one is recorded. */
    public Optional<String> lastDeploy() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT commit_id FROM nft_deploys ORDER BY seen_at DESC LIMIT 1")) {
            return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
        }
    }

    public void recordDeploy(String commit) throws SQLException {
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_deploys (commit_id) VALUES (?) ON CONFLICT (commit_id) DO UPDATE SET seen_at = now()")) {
            insert.setString(1, commit);
            insert.executeUpdate();
        }
    }

    public boolean exists(String from, String to) throws SQLException {
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM nft_changes WHERE from_commit = ? AND to_commit = ? AND status <> 'FAILED'")) {
            query.setString(1, from);
            query.setString(2, to);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    public Change create(String from, String to, String trigger) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_changes (id, from_commit, to_commit, trigger, status) VALUES (?, ?, ?, ?, 'ANALYSING')")) {
            insert.setObject(1, id);
            insert.setString(2, from);
            insert.setString(3, to);
            insert.setString(4, trigger);
            insert.executeUpdate();
        }
        return find(id).orElseThrow();
    }

    public void setStatus(UUID id, String status, String detail) throws SQLException {
        update(id, "status = ?, detail = ?", status, detail);
    }

    public void setFacts(UUID id, JsonNode facts) throws SQLException {
        update(id, "facts = ?::jsonb", facts.toString());
    }

    public void setProposal(UUID id, JsonNode proposal) throws SQLException {
        update(id, "proposal = ?::jsonb", proposal.toString());
    }

    public void setPullRequest(UUID id, String prUrl) throws SQLException {
        update(id, "pr_url = ?", prUrl);
    }

    public void setRun(UUID id, UUID runId) throws SQLException {
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE nft_changes SET run_id = ?, updated_at = now() WHERE id = ?")) {
            statement.setObject(1, runId);
            statement.setObject(2, id);
            statement.executeUpdate();
        }
    }

    public void setResult(UUID id, String verdict, JsonNode result) throws SQLException {
        update(id, "verdict = ?, result = ?::jsonb", verdict, result.toString());
    }

    public Optional<Change> find(UUID id) throws SQLException {
        List<Change> found = query("SELECT * FROM nft_changes WHERE id = ?", id);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    public List<Change> recent(int limit) throws SQLException {
        return query("SELECT * FROM nft_changes ORDER BY created_at DESC LIMIT " + Math.max(1, Math.min(limit, 100)));
    }

    public List<Change> open() throws SQLException {
        return query("SELECT * FROM nft_changes WHERE status = ANY (?) ORDER BY created_at", (Object) OPEN.toArray(new String[0]));
    }

    public ObjectNode toJson(Change change) {
        ObjectNode node = json.createObjectNode();
        node.put("id", change.id().toString());
        node.put("from", change.from());
        node.put("to", change.to());
        node.put("trigger", change.trigger());
        node.put("status", change.status());
        node.put("detail", change.detail());
        node.set("facts", change.facts());
        node.set("proposal", change.proposal());
        node.put("prUrl", change.prUrl());
        node.put("runId", change.runId() == null ? null : change.runId().toString());
        node.put("verdict", change.verdict());
        node.set("result", change.result());
        node.put("createdAt", change.createdAt().toString());
        node.put("updatedAt", change.updatedAt().toString());
        return node;
    }

    private void update(UUID id, String set, String... values) throws SQLException {
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE nft_changes SET " + set + ", updated_at = now() WHERE id = ?")) {
            int i = 1;
            for (String value : values) {
                statement.setString(i++, value);
            }
            statement.setObject(i, id);
            statement.executeUpdate();
        }
    }

    private List<Change> query(String sql, Object... params) throws SQLException {
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                if (params[i] instanceof String[] array) {
                    query.setArray(i + 1, connection.createArrayOf("text", array));
                } else {
                    query.setObject(i + 1, params[i]);
                }
            }
            List<Change> changes = new ArrayList<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    changes.add(new Change(rows.getObject("id", UUID.class), rows.getString("from_commit"),
                            rows.getString("to_commit"), rows.getString("trigger"), rows.getString("status"),
                            rows.getString("detail"), read(rows.getString("facts")), read(rows.getString("proposal")),
                            rows.getString("pr_url"), rows.getObject("run_id", UUID.class), rows.getString("verdict"),
                            read(rows.getString("result")), instant(rows.getTimestamp("created_at")),
                            instant(rows.getTimestamp("updated_at"))));
                }
            }
            return changes;
        }
    }

    private JsonNode read(String text) throws SQLException {
        try {
            return text == null ? null : json.readTree(text);
        } catch (Exception e) {
            throw new SQLException("Bad JSON in nft_changes: " + e.getMessage(), e);
        }
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
