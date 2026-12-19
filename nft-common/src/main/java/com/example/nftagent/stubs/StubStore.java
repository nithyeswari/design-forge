package com.example.nftagent.stubs;

import com.fasterxml.jackson.core.JsonProcessingException;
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

/** Stub rule drafts from the Stub agent, and what was decided about each, kept as a history. */
public class StubStore {
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_stub_drafts (
                id UUID PRIMARY KEY,
                component TEXT NOT NULL,
                note TEXT,
                status TEXT NOT NULL,
                draft JSONB,
                error TEXT,
                source_commit TEXT,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                decided_at TIMESTAMPTZ
            );
            ALTER TABLE nft_stub_drafts ADD COLUMN IF NOT EXISTS pr_url TEXT;
            ALTER TABLE nft_stub_drafts ADD COLUMN IF NOT EXISTS pr_error TEXT;
            """;
    public static final List<String> BUSY = List.of("PENDING", "RUNNING");

    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public record Draft(UUID id, String component, String note, String status, JsonNode draft, String error,
                        String sourceCommit, Instant createdAt, Instant decidedAt, String prUrl, String prError) {
    }

    /** The pull request that put an approved draft's rules in the repo, or why it could not be opened. */
    public void setPullRequest(UUID id, String prUrl, String prError) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_stub_drafts SET pr_url = ?, pr_error = ? WHERE id = ?")) {
            update.setString(1, prUrl);
            update.setString(2, prError);
            update.setObject(3, id);
            update.executeUpdate();
        }
    }

    public StubStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    public Draft create(String component, String note, String commit) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_stub_drafts (id, component, note, status, source_commit) VALUES (?, ?, ?, 'PENDING', ?)")) {
            insert.setObject(1, id);
            insert.setString(2, component);
            insert.setString(3, note);
            insert.setString(4, commit);
            insert.executeUpdate();
        }
        return find(id).orElseThrow();
    }

    public void set(UUID id, String status, JsonNode draft, String error) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_stub_drafts SET status = ?, draft = COALESCE(?::jsonb, draft), error = ? WHERE id = ?")) {
            update.setString(1, status);
            update.setString(2, draft == null ? null : draft.toString());
            update.setString(3, error);
            update.setObject(4, id);
            update.executeUpdate();
        }
    }

    /** APPROVED or DISCARDED, only from DONE, so a draft is decided once. */
    public boolean decide(UUID id, String status) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_stub_drafts SET status = ?, decided_at = now() WHERE id = ? AND status = 'DONE'")) {
            update.setString(1, status);
            update.setObject(2, id);
            return update.executeUpdate() == 1;
        }
    }

    /** An approved draft that a newer approval or a reset replaced. */
    public void supersede(String component, UUID except) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_stub_drafts SET status = 'REPLACED' WHERE component = ? AND status = 'APPROVED' AND id <> ?")) {
            update.setString(1, component);
            update.setObject(2, except == null ? new UUID(0, 0) : except);
            update.executeUpdate();
        }
    }

    public Optional<Draft> find(UUID id) throws SQLException {
        List<Draft> drafts = query("SELECT * FROM nft_stub_drafts WHERE id = ?", id.toString());
        return drafts.isEmpty() ? Optional.empty() : Optional.of(drafts.get(0));
    }

    public List<Draft> recent(String component, int limit) throws SQLException {
        return query("SELECT * FROM nft_stub_drafts WHERE component = ? ORDER BY created_at DESC LIMIT "
                + Math.max(1, Math.min(limit, 50)), component);
    }

    public List<Draft> busy() throws SQLException {
        return query("SELECT * FROM nft_stub_drafts WHERE status IN ('PENDING', 'RUNNING') ORDER BY created_at", null);
    }

    public ObjectNode toJson(Draft draft) {
        ObjectNode node = json.createObjectNode();
        node.put("id", draft.id().toString());
        node.put("component", draft.component());
        node.put("note", draft.note());
        node.put("status", draft.status());
        node.set("draft", draft.draft());
        node.put("error", draft.error());
        node.put("sourceCommit", draft.sourceCommit());
        node.put("createdAt", draft.createdAt().toString());
        node.put("decidedAt", draft.decidedAt() == null ? null : draft.decidedAt().toString());
        node.put("prUrl", draft.prUrl());
        node.put("prError", draft.prError());
        return node;
    }

    private List<Draft> query(String sql, String parameter) throws SQLException {
        List<Draft> result = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(sql)) {
            if (parameter != null) {
                if (sql.contains("id = ?")) {
                    query.setObject(1, UUID.fromString(parameter));
                } else {
                    query.setString(1, parameter);
                }
            }
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String draft = rows.getString("draft");
                    result.add(new Draft(rows.getObject("id", UUID.class), rows.getString("component"),
                            rows.getString("note"), rows.getString("status"),
                            draft == null ? null : json.readTree(draft), rows.getString("error"),
                            rows.getString("source_commit"), instant(rows, "created_at"), instant(rows, "decided_at"),
                            rows.getString("pr_url"), rows.getString("pr_error")));
                }
            }
        } catch (JsonProcessingException e) {
            throw new SQLException("A stored draft is not valid JSON", e);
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
