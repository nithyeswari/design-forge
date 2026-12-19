package com.example.nftagent.orchestrator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Every Orchestrator chat turn, kept as the audit trail of what was asked, answered and offered. */
public class ChatStore {
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_chat (
                id BIGSERIAL PRIMARY KEY,
                chat_id UUID NOT NULL,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
                actions JSONB,
                at TIMESTAMPTZ NOT NULL DEFAULT now()
            );
            CREATE INDEX IF NOT EXISTS nft_chat_by_chat ON nft_chat (chat_id, id);
            """;

    public record Turn(String role, String text, JsonNode actions, Instant at) {
    }

    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public ChatStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    public void add(UUID chatId, String role, String text, JsonNode actions) throws SQLException {
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_chat (chat_id, role, text, actions) VALUES (?, ?, ?, ?::jsonb)")) {
            insert.setObject(1, chatId);
            insert.setString(2, role);
            insert.setString(3, text);
            insert.setString(4, actions == null ? null : actions.toString());
            insert.executeUpdate();
        }
    }

    public List<Turn> history(UUID chatId) throws SQLException {
        List<Turn> turns = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(
                "SELECT role, text, actions, at FROM nft_chat WHERE chat_id = ? ORDER BY id")) {
            query.setObject(1, chatId);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String actions = rows.getString("actions");
                    turns.add(new Turn(rows.getString("role"), rows.getString("text"),
                            actions == null ? json.createArrayNode() : json.readTree(actions),
                            rows.getTimestamp("at").toInstant()));
                }
            }
        } catch (JsonProcessingException e) {
            throw new SQLException("A stored chat turn is not valid JSON", e);
        }
        return turns;
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
