package com.example.nftagent.runs;

import java.util.UUID;

/**
 * Checks a test may start now: the Environment's bookings decide, so the runs package never
 * depends on the environment package.
 */
@FunctionalInterface
public interface StartGuard {
    /** Throws IllegalStateException when the run would clash with a booking or break its rules. */
    void checkStart(UUID bookingId, int minutes) throws Exception;
}
