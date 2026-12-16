package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

/** Contract tests for bounded whole-trip multi-stop alternatives. */
public class MultiStopAlternativesTest {

    private static MultiStopAlternatives.LegCandidate leg(int index, long[] wayIds, double metres,
                                                           double seconds, boolean safe) {
        List<Long> ways = new ArrayList<>();
        for (long w : wayIds) ways.add(w);
        return new MultiStopAlternatives.LegCandidate(index, metres, seconds, 0, ways, List.of(), safe, "");
    }

    @Test public void singleLawfulRouteReturnsOnlyPrimary() {
        List<List<MultiStopAlternatives.LegCandidate>> options = List.of(
                List.of(leg(0, new long[]{101L}, 50000, 1800, true)),
                List.of(leg(1, new long[]{202L}, 70000, 2400, true)),
                List.of(leg(2, new long[]{303L}, 60000, 2100, true)));
        List<MultiStopAlternatives.TripCandidate> result = MultiStopAlternatives.selectAlternatives(options);
        assertEquals("No fabricated alternatives when only one lawful route exists", 1, result.size());
        assertEquals(3, result.get(0).legs.size());
        assertEquals(List.of(101L), result.get(0).legs.get(0).wayIds);
        assertEquals(List.of(202L), result.get(0).legs.get(1).wayIds);
        assertEquals(List.of(303L), result.get(0).legs.get(2).wayIds);
    }

    @Test public void tenStopTripGeneratesBoundedAlternativesWithoutExponentialBlowup() {
        List<List<MultiStopAlternatives.LegCandidate>> options = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            options.add(List.of(
                    leg(i, new long[]{100L + i * 10}, 50000 + i * 1000, 1800 + i * 60, true),
                    leg(i, new long[]{900L + i * 7}, 45000 + i * 800, 2000 + i * 90, true)));
        }
        // Warm up class loading so the measured call reflects algorithmic cost only.
        MultiStopAlternatives.selectAlternatives(List.of(List.of(leg(0, new long[]{1L}, 1000, 60, true))));

        long start = System.nanoTime();
        List<MultiStopAlternatives.TripCandidate> result = MultiStopAlternatives.selectAlternatives(options);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue("11-leg bounded selection must finish in < 5 ms, took " + elapsedMs + " ms", elapsedMs < 5);

        assertTrue("At most MAX_TRIP_ALTERNATIVES trips returned, got " + result.size(),
                result.size() <= MultiStopAlternatives.MAX_TRIP_ALTERNATIVES);
        for (MultiStopAlternatives.TripCandidate trip : result) {
            assertEquals("All 11 stops preserved in exact order", 11, trip.legs.size());
            for (int i = 0; i < 11; i++) {
                assertEquals("Leg order broken at index " + i, i, trip.legs.get(i).legIndex);
                List<Long> chosen = trip.legs.get(i).wayIds;
                boolean matchesOption = false;
                for (MultiStopAlternatives.LegCandidate option : options.get(i)) {
                    if (option.wayIds.equals(chosen)) { matchesOption = true; break; }
                }
                assertTrue("Leg " + i + " uses a way sequence not in its candidate set", matchesOption);
            }
        }
    }

    @Test public void unsafeLegCandidateAlwaysExcludedAndEmptyLawfulLegFailsClosed() {
        // Leg 0 offers an unsafe candidate first; only the safe one may ever appear.
        List<List<MultiStopAlternatives.LegCandidate>> options = List.of(
                List.of(leg(0, new long[]{11L}, 30000, 1200, false),
                        leg(0, new long[]{12L}, 35000, 1300, true)),
                List.of(leg(1, new long[]{21L}, 40000, 1500, true)));
        List<MultiStopAlternatives.TripCandidate> result = MultiStopAlternatives.selectAlternatives(options);
        for (MultiStopAlternatives.TripCandidate trip : result) {
            for (MultiStopAlternatives.LegCandidate l : trip.legs) {
                assertTrue("Unsafe candidate leaked into trip leg " + l.legIndex, l.auditedSafe);
                assertFalse("Unsafe way 11 must never be used", l.wayIds.contains(11L));
            }
        }

        // Leg 2 has no lawful candidate at all -> fail closed, never drop the stop.
        List<List<MultiStopAlternatives.LegCandidate>> broken = List.of(
                List.of(leg(0, new long[]{31L}, 20000, 900, true)),
                List.of(leg(1, new long[]{41L}, 25000, 1000, true)),
                List.of(leg(2, new long[]{51L}, 30000, 1100, false)));
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> MultiStopAlternatives.selectAlternatives(broken));
        assertEquals("No lawful route for leg 2", ex.getMessage());
    }

    @Test public void deduplicatesIdenticalWaySequencesAndIncludesEuropeTollDisclosures() {
        // RO -> HU -> AT corridor; both options per leg are the same way sequence.
        List<List<MultiStopAlternatives.LegCandidate>> roHuAt = List.of(
                List.of(new MultiStopAlternatives.LegCandidate(0, 120000, 4200, 0,
                            List.of(701L, 702L), List.of("RO"), true, ""),
                        new MultiStopAlternatives.LegCandidate(0, 125000, 4300, 0,
                            List.of(701L, 702L), List.of("RO"), true, "")),
                List.of(new MultiStopAlternatives.LegCandidate(1, 90000, 3300, 0,
                            List.of(801L, 802L), List.of("HU"), true, ""),
                        new MultiStopAlternatives.LegCandidate(1, 95000, 3400, 0,
                            List.of(801L, 802L), List.of("HU"), true, "")),
                List.of(new MultiStopAlternatives.LegCandidate(2, 60000, 2100, 0,
                            List.of(901L, 902L), List.of("AT"), true, ""),
                        new MultiStopAlternatives.LegCandidate(2, 65000, 2200, 0,
                            List.of(901L, 902L), List.of("AT"), true, "")));
        List<MultiStopAlternatives.TripCandidate> result = MultiStopAlternatives.selectAlternatives(roHuAt);
        assertEquals("Identical way sequences must collapse to the primary trip only", 1, result.size());

        List<String> tolls = result.get(0).tollDisclosures;
        assertTrue("Missing RO Rovinieta disclosure: " + tolls, tolls.contains("RO: Rovinieta"));
        assertTrue("Missing HU-GO disclosure: " + tolls, tolls.contains("HU: HU-GO"));
        assertTrue("Missing ASFINAG disclosure: " + tolls, tolls.contains("AT: ASFINAG GO-Box"));

        // Delta helpers against the primary trip.
        assertEquals(0.0, result.get(0).deltaSecondsVs(result.get(0)), 1e-9);
        assertEquals(0.0, result.get(0).deltaMetresVs(result.get(0)), 1e-9);
    }
}