package com.example.nftagent.evidence;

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
 * The files captured for each test run (the k6 script and Job, the plan, the topology, stub rules,
 * k6's output and log copies from Dynatrace), and the pull request each run was published in.
 */
public class EvidenceStore {
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_run_files (
                run_id      UUID NOT NULL REFERENCES nft_runs(id) ON DELETE CASCADE,
                path        TEXT NOT NULL,
                content     TEXT NOT NULL,
                captured_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (run_id, path)
            );
            CREATE TABLE IF NOT EXISTS nft_run_publish (
                run_id      UUID PRIMARY KEY REFERENCES nft_runs(id) ON DELETE CASCADE,
                status      TEXT NOT NULL,
                branch      TEXT,
                folder      TEXT,
                pr_url      TEXT,
                error       TEXT,
                updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
            );
            """;

    public record File(String path, String content, Instant capturedAt) {
    }

    /** PUBLISHING while the pull request is being made, then OPEN with its link, or FAILED with why. */
    public record Publish(String status, String branch, String folder, String prUrl, String error, Instant updatedAt) {
    }

    private final String url;
    private final String user;
    private final String password;

    public EvidenceStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    public void put(UUID runId, String path, String content) throws SQLException {
        try (Connection connection = connect(); PreparedStatement upsert = connection.prepareStatement("""
                INSERT INTO nft_run_files (run_id, path, content) VALUES (?, ?, ?)
                ON CONFLICT (run_id, path) DO UPDATE SET content = EXCLUDED.content, captured_at = now()""")) {
            upsert.setObject(1, runId);
            upsert.setString(2, path);
            upsert.setString(3, content);
            upsert.executeUpdate();
        }
    }

    public List<File> files(UUID runId) throws SQLException {
        List<File> files = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(
                "SELECT path, content, captured_at FROM nft_run_files WHERE run_id = ? ORDER BY path")) {
            query.setObject(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    files.add(new File(rows.getString("path"), rows.getString("content"),
                            rows.getTimestamp("captured_at").toInstant()));
                }
            }
        }
        return files;
    }

    public Optional<Publish> publish(UUID runId) throws SQLException {
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(
                "SELECT * FROM nft_run_publish WHERE run_id = ?")) {
            query.setObject(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                Timestamp at = rows.getTimestamp("updated_at");
                return Optional.of(new Publish(rows.getString("status"), rows.getString("branch"), rows.getString("folder"),
                        rows.getString("pr_url"), rows.getString("error"), at == null ? null : at.toInstant()));
            }
        }
    }

    /** Marks the run as being published. False when it is already being published or has a pull request. */
    public boolean claim(UUID runId) throws SQLException {
        try (Connection connection = connect(); PreparedStatement upsert = connection.prepareStatement("""
                INSERT INTO nft_run_publish (run_id, status) VALUES (?, 'PUBLISHING')
                ON CONFLICT (run_id) DO UPDATE SET status = 'PUBLISHING', error = NULL, updated_at = now()
                WHERE nft_run_publish.status = 'FAILED'""")) {
            upsert.setObject(1, runId);
            return upsert.executeUpdate() == 1;
        }
    }

    public void setPublish(UUID runId, String status, String branch, String folder, String prUrl, String error)
            throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement("""
                UPDATE nft_run_publish SET status = ?, branch = ?, folder = ?, pr_url = ?, error = ?, updated_at = now()
                WHERE run_id = ?""")) {
            update.setString(1, status);
            update.setString(2, branch);
            update.setString(3, folder);
            update.setString(4, prUrl);
            update.setString(5, error);
            update.setObject(6, runId);
            update.executeUpdate();
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
