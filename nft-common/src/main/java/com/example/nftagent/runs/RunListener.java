package com.example.nftagent.runs;

import java.util.Map;

/**
 * Told when a run's k6 Job is created and when the run ends, so what ran can be kept as evidence.
 * Listeners must not throw: a failure here never stops or fails a test.
 */
public interface RunListener {
    /** The Job was created; job is the exact Kubernetes Job spec, with the plan in its env. */
    default void started(RunStore.Run run, Map<String, Object> job) {
    }

    /** The run ended. k6Log is k6's own output, or null when its pod was already gone. */
    default void finished(RunStore.Run run, String k6Log) {
    }
}
