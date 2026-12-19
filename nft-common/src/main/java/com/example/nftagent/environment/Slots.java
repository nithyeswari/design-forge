package com.example.nftagent.environment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Clash detection and free-slot search over the shared NFT environment's busy periods. */
public final class Slots {
    /** A time the environment is taken: a booking or a running test. */
    public record Busy(Instant start, Instant end, String label) {
        boolean overlaps(Instant from, Instant to) {
            return start.isBefore(to) && end.isAfter(from);
        }
    }

    public record Slot(Instant start, Instant end) {
    }

    /** Gap kept between bookings, for ramp-down, the summary and the test machine to settle. */
    public static final Duration GAP = Duration.ofMinutes(5);

    private Slots() {
    }

    /** Busy periods that a slot from start to end would clash with, allowing for the gap. */
    public static List<Busy> clashes(List<Busy> busy, Instant start, Instant end) {
        List<Busy> result = new ArrayList<>();
        for (Busy period : busy) {
            if (period.overlaps(start.minus(GAP), end.plus(GAP))) {
                result.add(period);
            }
        }
        return result;
    }

    /**
     * The first free slots of the given length from the earliest time, within the horizon. Each
     * starts on a 15-minute boundary so suggestions are easy to read.
     */
    public static List<Slot> free(List<Busy> busy, Instant earliest, Duration length, Duration horizon, int max) {
        List<Busy> sorted = new ArrayList<>(busy);
        sorted.sort(Comparator.comparing(Busy::start));
        List<Slot> slots = new ArrayList<>();
        Instant limit = earliest.plus(horizon);
        Instant candidate = roundUp(earliest);
        while (slots.size() < max && !candidate.plus(length).isAfter(limit)) {
            List<Busy> clash = clashes(sorted, candidate, candidate.plus(length));
            if (clash.isEmpty()) {
                slots.add(new Slot(candidate, candidate.plus(length)));
                // The next suggestion starts after this one, so they do not overlap each other.
                candidate = roundUp(candidate.plus(length).plus(GAP));
            } else {
                Instant latestEnd = clash.stream().map(Busy::end).max(Comparator.naturalOrder()).orElseThrow();
                candidate = roundUp(latestEnd.plus(GAP));
            }
        }
        return slots;
    }

    static Instant roundUp(Instant time) {
        long quarter = Duration.ofMinutes(15).toSeconds();
        long seconds = time.getEpochSecond();
        long rounded = (seconds + quarter - 1) / quarter * quarter;
        return Instant.ofEpochSecond(rounded);
    }
}
