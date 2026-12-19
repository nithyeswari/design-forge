package com.example.nftagent.platform;

import com.google.adk.agents.RunConfig;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Runs agent turns and records what each one cost in the ai_usage table, so every paid Claude
 * call shows on the Usage page: which agent, what for, whether a person or the system started
 * it, and the tokens Anthropic billed. A row is written even when the turn fails, because tokens
 * spent before the failure are still billed.
 */
public final class AiCalls {
    public static final String SERVICE = "nft-agent";
    /** Guardrail: one agent turn may make at most this many model calls (tool loops included). */
    public static final int MAX_CALLS_PER_TURN = intEnv("AI_MAX_CALLS_PER_TURN", 40);
    /** Guardrail: nft-agent stops calling Claude for the rest of the UTC day after this many model calls. */
    public static final int MAX_CALLS_PER_DAY = intEnv("AI_MAX_CALLS_PER_DAY", 600);

    /** Who started the call: a person clicking, or the system on its own (such as analysis after a test). */
    public enum Trigger { PERSON, AUTOMATIC }

    /** What one agent turn used. Each model call is one paid request to Claude. */
    public record Usage(int modelCalls, long inputTokens, long outputTokens) {
    }

    private final String url;
    private final String user;
    private final String password;
    private final String model;

    public AiCalls(String url, String user, String password, String model) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        this.model = model;
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute(SCHEMA);
        }
    }

    public String model() {
        return model;
    }

    /** One turn in a new session that is deleted afterwards. */
    public String once(InMemoryRunner runner, String agent, String action, Trigger trigger, String ref, String text) {
        Session session = runner.sessionService().createSession(runner.appName(), agent).blockingGet();
        try {
            return turn(runner, agent, session.id(), agent, action, trigger, ref, text);
        } finally {
            runner.sessionService().deleteSession(runner.appName(), agent, session.id()).blockingAwait();
        }
    }

    /** One turn in an existing session, such as a chat that keeps its history. */
    public String turn(InMemoryRunner runner, String userId, String sessionId, String agent, String action,
                       Trigger trigger, String ref, String text) {
        checkDailyLimit();
        StringBuilder answer = new StringBuilder();
        long[] used = new long[3];
        boolean ok = false;
        try {
            runner.runAsync(userId, sessionId, Content.fromParts(Part.fromText(text)), RunConfig.builder().maxLlmCalls(MAX_CALLS_PER_TURN).build())
                    .blockingForEach(event -> {
                        event.usageMetadata().ifPresent(usage -> {
                            used[0]++;
                            used[1] += usage.promptTokenCount().orElse(0);
                            used[2] += usage.candidatesTokenCount().orElse(0);
                        });
                        if (event.finalResponse()) {
                            answer.append(event.stringifyContent());
                        }
                    });
            ok = true;
            return answer.toString();
        } finally {
            record(agent, action, trigger, ref, new Usage((int) used[0], used[1], used[2]), ok);
        }
    }

    /** Model calls nft-agent has made since midnight UTC. */
    public int callsToday() {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             PreparedStatement query = connection.prepareStatement("""
                     SELECT coalesce(sum(model_calls), 0) FROM ai_usage
                     WHERE service = ? AND at >= date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'""")) {
            query.setString(1, SERVICE);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        } catch (SQLException e) {
            System.err.println("Could not read today's AI usage: " + e.getMessage());
            return 0;
        }
    }

    private void checkDailyLimit() {
        int today = callsToday();
        if (today >= MAX_CALLS_PER_DAY) {
            throw new IllegalStateException("Guardrail: the daily AI limit of " + MAX_CALLS_PER_DAY
                    + " model calls is reached (" + today + " today). It resets at midnight UTC.");
        }
    }

    private static int intEnv(String name, int fallback) {
        try {
            return Integer.parseInt(System.getenv().getOrDefault(name, String.valueOf(fallback)).strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void record(String agent, String action, Trigger trigger, String ref, Usage usage, boolean ok) {
        if (usage.modelCalls() == 0) {
            return;
        }
        try (Connection connection = DriverManager.getConnection(url, user, password);
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO ai_usage (service, agent, action, trigger, ref, model, model_calls,
                                           input_tokens, output_tokens, ok)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            insert.setString(1, SERVICE);
            insert.setString(2, agent);
            insert.setString(3, action);
            insert.setString(4, trigger.name().toLowerCase());
            insert.setString(5, ref);
            insert.setString(6, model);
            insert.setInt(7, usage.modelCalls());
            insert.setLong(8, usage.inputTokens());
            insert.setLong(9, usage.outputTokens());
            insert.setBoolean(10, ok);
            insert.executeUpdate();
        } catch (SQLException e) {
            System.err.println("Could not record AI usage: " + e.getMessage());
        }
    }

    /** Shared with payment-service, which records the trace and topology agents' calls. */
    static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS ai_usage (
                id            BIGSERIAL PRIMARY KEY,
                at            TIMESTAMPTZ NOT NULL DEFAULT now(),
                service       TEXT NOT NULL,
                agent         TEXT NOT NULL,
                action        TEXT NOT NULL,
                trigger       TEXT NOT NULL,
                ref           TEXT,
                model         TEXT NOT NULL,
                model_calls   INT NOT NULL,
                input_tokens  BIGINT NOT NULL,
                output_tokens BIGINT NOT NULL,
                ok            BOOLEAN NOT NULL
            );
            CREATE INDEX IF NOT EXISTS ai_usage_at ON ai_usage (at);
            """;
}
