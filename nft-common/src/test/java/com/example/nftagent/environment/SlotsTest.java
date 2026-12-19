package com.example.nftagent.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class SlotsTest {
    private static final Instant NOON = Instant.parse("2026-11-08T12:00:00Z");

    private static Slots.Busy busy(String from, String to) {
        return new Slots.Busy(Instant.parse("2026-11-08T" + from + ":00Z"), Instant.parse("2026-11-08T" + to + ":00Z"), "x");
    }

    @Test
    void clashIncludesTheGapBetweenBookings() {
        List<Slots.Busy> booked = List.of(busy("13:00", "14:00"));
        assertEquals(1, Slots.clashes(booked, Instant.parse("2026-11-08T12:00:00Z"), Instant.parse("2026-11-08T12:58:00Z")).size());
        assertTrue(Slots.clashes(booked, Instant.parse("2026-11-08T12:00:00Z"), Instant.parse("2026-11-08T12:55:00Z")).isEmpty());
        assertTrue(Slots.clashes(booked, Instant.parse("2026-11-08T14:05:00Z"), Instant.parse("2026-11-08T15:00:00Z")).isEmpty());
    }

    @Test
    void findsGapsAroundBookingsOnQuarterHours() {
        List<Slots.Busy> booked = List.of(busy("12:30", "13:30"), busy("14:00", "16:00"));
        List<Slots.Slot> slots = Slots.free(booked, NOON.plusSeconds(60), Duration.ofMinutes(60), Duration.ofHours(8), 3);
        // 12:15 is too short before 12:30; 13:45 would run into 14:00; the first fit is after 16:05.
        assertEquals(Instant.parse("2026-11-08T16:15:00Z"), slots.get(0).start());
        assertEquals(Instant.parse("2026-11-08T17:15:00Z"), slots.get(0).end());
        assertEquals(Instant.parse("2026-11-08T17:30:00Z"), slots.get(1).start());
    }

    @Test
    void shortTestFitsBetweenBookings() {
        List<Slots.Busy> booked = List.of(busy("12:30", "13:30"), busy("14:30", "16:00"));
        List<Slots.Slot> slots = Slots.free(booked, NOON, Duration.ofMinutes(30), Duration.ofHours(4), 1);
        assertEquals(Instant.parse("2026-11-08T13:45:00Z"), slots.get(0).start());
    }

    @Test
    void stopsAtTheHorizon() {
        List<Slots.Busy> booked = List.of(busy("12:00", "20:00"));
        assertTrue(Slots.free(booked, NOON, Duration.ofHours(1), Duration.ofHours(6), 3).isEmpty());
    }
}
