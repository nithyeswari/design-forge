package com.example.nftagent.runs;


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
 * Test runs, their samples and their analysis status, kept in Postgres so results survive restarts
 * and can be compared. Designs are in DesignStore; the payments table is read through PaymentData.
 */
public class RunStore {
    public static final List<String> ACTIVE = List.of("STARTING", "RUNNING", "STOPPING");

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS nft_runs (
                id UUID PRIMARY KEY,
                test_type TEXT NOT NULL,
                vus INT NOT NULL,
                duration_minutes INT NOT NULL,
                status TEXT NOT NULL,
                detail TEXT,
                warnings JSONB NOT NULL DEFAULT '[]',
                summary JSONB,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                started_at TIMESTAMPTZ,
                ended_at TIMESTAMPTZ
            );
            CREATE TABLE IF NOT EXISTS nft_samples (
                run_id UUID NOT NULL REFERENCES nft_runs(id) ON DELETE CASCADE,
                taken_at TIMESTAMPTZ NOT NULL,
                data JSONB NOT NULL
            );
            CREATE INDEX IF NOT EXISTS nft_samples_run ON nft_samples (run_id, taken_at);
            ALTER TABLE nft_runs ADD COLUMN IF NOT EXISTS analysis_status TEXT;
            ALTER TABLE nft_runs ADD COLUMN IF NOT EXISTS analysis JSONB;
            ALTER TABLE nft_runs ADD COLUMN IF NOT EXISTS name TEXT;
            ALTER TABLE nft_runs ADD COLUMN IF NOT EXISTS plan JSONB;
            ALTER TABLE nft_runs ADD COLUMN IF NOT EXISTS stubs JSONB NOT NULL DEFAULT '[]';
            """;

    private final ObjectMapper json = new ObjectMapper();
    private final String url;
    private final String user;
    private final String password;

    public RunStore(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    public record Run(UUID id, String type, int vus, int minutes, String status, String detail,
                      JsonNode warnings, JsonNode summary, Instant createdAt, Instant startedAt, Instant endedAt,
                      String analysisStatus, JsonNode analysis, String name, JsonNode plan, JsonNode stubs) {
    }

    public void setStubs(UUID id, JsonNode stubs) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_runs SET stubs = ?::jsonb WHERE id = ?")) {
            update.setString(1, stubs.toString());
            update.setObject(2, id);
            update.executeUpdate();
        }
    }

    /** Adds warnings seen during a run, such as a component going down, skipping ones already recorded. */
    public void addWarnings(UUID id, List<String> warnings) throws SQLException {
        if (warnings.isEmpty()) {
            return;
        }
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement("""
                UPDATE nft_runs SET warnings = (
                    SELECT jsonb_agg(DISTINCT w) FROM jsonb_array_elements(warnings || ?::jsonb) AS w)
                WHERE id = ?""")) {
            update.setString(1, json.valueToTree(warnings).toString());
            update.setObject(2, id);
            update.executeUpdate();
        }
    }

    /** PENDING, RUNNING, DONE or FAILED. The analysis keeps what was found even when the model fails. */
    public void setAnalysis(UUID id, String status, JsonNode analysis) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_runs SET analysis_status = ?, analysis = COALESCE(?::jsonb, analysis) WHERE id = ?")) {
            update.setString(1, status);
            update.setString(2, analysis == null ? null : analysis.toString());
            update.setObject(3, id);
            update.executeUpdate();
        }
    }

    public List<Run> pendingAnalyses() throws SQLException {
        return list("SELECT * FROM nft_runs WHERE analysis_status IN ('PENDING', 'RUNNING') ORDER BY created_at");
    }

    /**
     * The baseline for the trend: the most recent earlier run of the same type that finished with
     * results in a clean environment. Runs under chaos experiments or changed limits are left out,
     * because they measure the system under faults, not normal behaviour.
     */
    public Optional<Run> previous(Run run) throws SQLException {
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement("""
                SELECT * FROM nft_runs
                WHERE test_type = ? AND status = 'COMPLETED' AND summary IS NOT NULL AND created_at < ? AND id <> ?
                  AND jsonb_array_length(coalesce(warnings, '[]'::jsonb)) = 0
                ORDER BY abs(vus - ?), created_at DESC LIMIT 1""")) {
            query.setString(1, run.type());
            query.setTimestamp(2, Timestamp.from(run.createdAt()));
            query.setObject(3, run.id());
            query.setInt(4, run.vus());
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(run(rows)) : Optional.empty();
            }
        }
    }

    public Run create(String type, int vus, int minutes, JsonNode warnings, String name, JsonNode plan) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_runs (id, test_type, vus, duration_minutes, status, detail, warnings, name, plan) "
                        + "VALUES (?, ?, ?, ?, 'STARTING', 'Creating the test job', ?::jsonb, ?, ?::jsonb)")) {
            insert.setObject(1, id);
            insert.setString(2, type);
            insert.setInt(3, vus);
            insert.setInt(4, minutes);
            insert.setString(5, warnings.toString());
            insert.setString(6, name);
            insert.setString(7, plan == null ? null : plan.toString());
            insert.executeUpdate();
        }
        return find(id).orElseThrow();
    }

    public void setStatus(UUID id, String status, String detail) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_runs SET status = ?, detail = ?, "
                        + "started_at = CASE WHEN ? = 'RUNNING' THEN COALESCE(started_at, now()) ELSE started_at END "
                        + "WHERE id = ?")) {
            update.setString(1, status);
            update.setString(2, detail);
            update.setString(3, status);
            update.setObject(4, id);
            update.executeUpdate();
        }
    }

    public void finish(UUID id, String status, String detail, JsonNode summary) throws SQLException {
        try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                "UPDATE nft_runs SET status = ?, detail = ?, summary = ?::jsonb, ended_at = now() WHERE id = ?")) {
            update.setString(1, status);
            update.setString(2, detail);
            update.setString(3, summary == null ? null : summary.toString());
            update.setObject(4, id);
            update.executeUpdate();
        }
    }

    public void addSample(UUID id, Instant takenAt, JsonNode data) throws SQLException {
        try (Connection connection = connect(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO nft_samples (run_id, taken_at, data) VALUES (?, ?, ?::jsonb)")) {
            insert.setObject(1, id);
            insert.setTimestamp(2, Timestamp.from(takenAt));
            insert.setString(3, data.toString());
            insert.executeUpdate();
        }
    }

    public Optional<Run> find(UUID id) throws SQLException {
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(
                "SELECT * FROM nft_runs WHERE id = ?")) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(run(rows)) : Optional.empty();
            }
        }
    }

    public List<Run> active() throws SQLException {
        return list("SELECT * FROM nft_runs WHERE status IN ('STARTING', 'RUNNING', 'STOPPING') ORDER BY created_at");
    }

    public List<Run> recent(int limit) throws SQLException {
        return list("SELECT * FROM nft_runs ORDER BY created_at DESC LIMIT " + Math.max(1, Math.min(limit, 100)));
    }

    /** Samples oldest first. Long soak runs are thinned so the page receives at most about 500 points. */
    public ArrayNode samples(UUID id) throws SQLException {
        ArrayNode result = json.createArrayNode();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement("""
                SELECT taken_at, data FROM (
                    SELECT taken_at, data, row_number() OVER (ORDER BY taken_at) AS n, count(*) OVER () AS total
                    FROM nft_samples WHERE run_id = ?) s
                WHERE (n - 1) % GREATEST(1, CEIL(total / 500.0)::int) = 0 OR n = total
                ORDER BY taken_at""")) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    ObjectNode sample = (ObjectNode) json.readTree(rows.getString("data"));
                    sample.put("at", rows.getTimestamp("taken_at").toInstant().toString());
                    result.add(sample);
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Stored sample is not JSON", e);
        }
        return result;
    }

    /** Every sample, for the end-of-run summary. */
    public List<JsonNode> allSamples(UUID id) throws SQLException {
        List<JsonNode> result = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(
                "SELECT data FROM nft_samples WHERE run_id = ? ORDER BY taken_at")) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(json.readTree(rows.getString("data")));
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Stored sample is not JSON", e);
        }
        return result;
    }

    public ObjectNode toJson(Run run) {
        ObjectNode node = json.createObjectNode();
        node.put("id", run.id().toString());
        node.put("type", run.type());
        node.put("vus", run.vus());
        node.put("durationMinutes", run.minutes());
        node.put("status", run.status());
        node.put("detail", run.detail());
        node.set("warnings", run.warnings());
        node.set("summary", run.summary());
        node.put("createdAt", run.createdAt().toString());
        node.put("startedAt", run.startedAt() == null ? null : run.startedAt().toString());
        node.put("endedAt", run.endedAt() == null ? null : run.endedAt().toString());
        node.put("analysisStatus", run.analysisStatus());
        node.set("analysis", run.analysis());
        node.put("name", run.name());
        node.set("plan", run.plan());
        node.set("stubs", run.stubs());
        return node;
    }

    private List<Run> list(String sql) throws SQLException {
        List<Run> runs = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement query = connection.prepareStatement(sql);
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                runs.add(run(rows));
            }
        }
        return runs;
    }

    private Run run(ResultSet rows) throws SQLException {
        try {
            String summary = rows.getString("summary");
            String analysis = rows.getString("analysis");
            String plan = rows.getString("plan");
            return new Run(rows.getObject("id", UUID.class), rows.getString("test_type"), rows.getInt("vus"),
                    rows.getInt("duration_minutes"), rows.getString("status"), rows.getString("detail"),
                    json.readTree(rows.getString("warnings")), summary == null ? null : json.readTree(summary),
                    instant(rows, "created_at"), instant(rows, "started_at"), instant(rows, "ended_at"),
                    rows.getString("analysis_status"), analysis == null ? null : json.readTree(analysis),
                    rows.getString("name"), plan == null ? null : json.readTree(plan), json.readTree(rows.getString("stubs")));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Stored run is not JSON", e);
        }
    }

    private static Instant instant(ResultSet rows, String column) throws SQLException {
        Timestamp value = rows.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
