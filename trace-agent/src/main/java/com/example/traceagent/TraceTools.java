package com.example.traceagent;

import com.google.adk.tools.Annotations.Schema;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** ADK tools. Failures come back as an "error" entry so the model can report them. */
public class TraceTools {
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final int MAX_RECORDS = 100;

    private final DynatraceClient dynatrace;
    private final int lookbackHours;
    private final int emptyRetries;
    private final Duration retryDelay;

    public TraceTools(DynatraceClient dynatrace, int lookbackHours) {
        this(dynatrace, lookbackHours, 0, Duration.ZERO);
    }

    /** Telemetry takes up to about a minute to arrive, so an empty result is retried before it is believed. */
    public TraceTools(DynatraceClient dynatrace, int lookbackHours, int emptyRetries, Duration retryDelay) {
        this.dynatrace = dynatrace;
        this.lookbackHours = lookbackHours;
        this.emptyRetries = emptyRetries;
        this.retryDelay = retryDelay;
    }

    @Schema(description = "Get the distributed trace spans for a trace ID from Dynatrace, oldest first")
    public Map<String, Object> getTraceSpans(
            @Schema(name = "traceId", description = "32-character hexadecimal trace ID") String traceId) {
        return run(traceId, "spans", id -> """
                fetch spans, from:now()-%dh
                | filter trace.id == toUid("%s")
                | sort start_time asc
                | limit %d""".formatted(lookbackHours, id, MAX_RECORDS));
    }

    @Schema(description = "Get the application log records for a trace ID from Dynatrace, oldest first")
    public Map<String, Object> getTraceLogs(
            @Schema(name = "traceId", description = "32-character hexadecimal trace ID") String traceId) {
        return run(traceId, "logs", id -> """
                fetch logs, from:now()-%dh
                | filter trace_id == "%s"
                | sort timestamp asc
                | limit %d""".formatted(lookbackHours, id, MAX_RECORDS));
    }

    private Map<String, Object> run(String traceId, String key, java.util.function.UnaryOperator<String> dql) {
        // The ID comes from a model or a user. Only a validated ID may reach the query text.
        String id = traceId == null ? "" : traceId.strip().toLowerCase();
        if (!TRACE_ID.matcher(id).matches()) {
            return Map.of("error", "Invalid trace ID: expected 32 hexadecimal characters");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("traceId", id);
        try {
            List<Map<String, Object>> records = dynatrace.query(dql.apply(id));
            for (int attempt = 0; records.isEmpty() && attempt < emptyRetries; attempt++) {
                Thread.sleep(retryDelay.toMillis());
                records = dynatrace.query(dql.apply(id));
            }
            result.put("count", records.size());
            result.put("truncated", records.size() == MAX_RECORDS);
            result.put(key, records);
        } catch (IOException e) {
            result.put("error", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result.put("error", "Interrupted while querying Dynatrace");
        }
        return result;
    }
}
