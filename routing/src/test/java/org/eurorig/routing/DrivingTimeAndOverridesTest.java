package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.List;

/** Contract tests for EC 561/2006 driving-time tracking and local restriction overrides. */
public class DrivingTimeAndOverridesTest {

    private Truck truck(double height, double weight, double width, double axle) {
        return new Truck(height, width, 16.5, weight, axle, false, false, true, true, 5, 80, 0, 0);
    }

    @Test public void fullBreakResetsContinuousDriving() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        t.recordDrivingSeconds(16200); // hit the 4h30 limit exactly
        assertEquals(0, t.remainingContinuousSec());
        t.recordRestSeconds(2700); // full 45-minute break
        assertEquals(DrivingTimeTracker.MAX_CONTINUOUS_SEC, t.remainingContinuousSec());
    }

    @Test public void splitBreak15Plus30ResetsContinuousDriving() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        t.recordDrivingSeconds(14400); // 4h driven
        t.recordRestSeconds(900);      // first split: 15 minutes
        assertEquals(1800, t.remainingContinuousSec()); // still driving-bound, no reset yet
        t.recordRestSeconds(1800);     // second split: 30 minutes completes the legal break
        assertEquals(DrivingTimeTracker.MAX_CONTINUOUS_SEC, t.remainingContinuousSec());
    }

    @Test public void loneSplitDoesNotResetContinuousDriving() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        t.recordDrivingSeconds(10000);
        t.recordRestSeconds(900); // 15 minutes only: marks first split taken, no reset
        assertEquals(6200, t.remainingContinuousSec());
    }

    @Test public void effectiveRemainingIsMinOfContinuousAndDaily() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        t.recordDrivingSeconds(30000); // daily nearly exhausted (limit 32400), continuous long blown (limit 16200)
        assertEquals(2400, t.remainingDailySec());
        assertEquals(0, t.remainingEffectiveSec()); // continuous binds first: no legal driving left until a break
    }

    @Test public void reachableMetresSubtractsSafetyMargin() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        // fresh: effective remaining = min(16200, 32400) = 16200 s; margin 15 min = 900 s -> 15300 usable
        // at 80 km/h: 15300 * 80000 / 3600 = 340,000 m exactly
        assertEquals(340000.0, t.reachableMetresAtSpeed(80.0, 15.0), 1e-6);
    }

    @Test public void reachableMetresIsZeroWhenNoTimeLeft() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        t.recordDrivingSeconds(16200);
        assertEquals(0.0, t.reachableMetresAtSpeed(80.0, 15.0), 1e-9);
    }

    @Test public void urgencyThresholdsFollowSpec() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        assertEquals(DrivingTimeTracker.Urgency.OK, t.urgency()); // 16200 > 2700
        t.recordDrivingSeconds(14000); // remaining 2200: <= FULL_BREAK_SEC (2700) but > 900
        assertEquals(DrivingTimeTracker.Urgency.PLAN_BREAK, t.urgency());
        t.recordDrivingSeconds(1500);  // continuous 15500 -> remaining 700 <= SPLIT_BREAK_FIRST_SEC (900)
        assertEquals(DrivingTimeTracker.Urgency.BREAK_SOON, t.urgency());
        t.recordDrivingSeconds(700);   // continuous 16200 -> remaining 0
        assertEquals(DrivingTimeTracker.Urgency.BREAK_NOW, t.urgency());
    }

    @Test public void parkingRankingFiltersAndOrdersByDetourThenBand() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        // fresh tracker at 80 km/h with 15 min margin -> reachable range = 340,000 m
        List<DrivingTimeTracker.ParkingStop> candidates = List.of(
                new DrivingTimeTracker.ParkingStop("a", "Area A", 100000, 60, true, true, true),
                new DrivingTimeTracker.ParkingStop("b", "Off-carriageway stop", 50000, 30, false, true, true), // excluded: not same carriageway
                new DrivingTimeTracker.ParkingStop("c", "Too far away", 400000, 10, true, true, true),         // excluded: beyond reachable range
                new DrivingTimeTracker.ParkingStop("d", "In optimal band", 200000, 60, true, false, false));   // tie on detour, wins band preference

        List<DrivingTimeTracker.ParkingStop> ranked = t.rankParkingBeforeBreak(candidates, 80.0, 15.0);
        assertEquals(2, ranked.size());
        // optimal band is [204000, 323000]; 'd' at 200000 is inside it (deviation 0), 'a' at 100000 is below.
        assertEquals("d", ranked.get(0).id);
        assertEquals("a", ranked.get(1).id);
    }

    @Test public void parkingRankingPrefersLowerDetourFirst() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        List<DrivingTimeTracker.ParkingStop> candidates = List.of(
                new DrivingTimeTracker.ParkingStop("x", "X", 150000, 300, true, true, false),
                new DrivingTimeTracker.ParkingStop("y", "Y", 150000, 120, true, true, false));
        List<DrivingTimeTracker.ParkingStop> ranked = t.rankParkingBeforeBreak(candidates, 80.0, 15.0);
        assertEquals("y", ranked.get(0).id); // lower detour wins regardless of distance
    }

    @Test public void nullCandidateListYieldsEmptyRanking() {
        DrivingTimeTracker t = new DrivingTimeTracker();
        assertTrue(t.rankParkingBeforeBreak(null, 80.0, 15.0).isEmpty());
    }

    @Test public void overridesBlockTruckByExactLimits() {
        Truck tall = truck(4.2, 40, 2.55, 11.5);
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        store.add(new LocalRestrictionOverrides.Entry("h1", 999, 47.1, 8.4, 3.8,
                LocalRestrictionOverrides.Kind.MAX_HEIGHT, "Low bridge ahead", System.currentTimeMillis()));
        assertEquals(1, store.blockingFor(tall).size()); // 4.2 > 3.8 blocks

        Truck shortTruck = truck(3.5, 40, 2.55, 11.5);
        assertTrue(store.blockingFor(shortTruck).isEmpty()); // 3.5 <= 3.8 passes
    }

    @Test public void booleanBansBlockRegardlessOfDimensions() {
        Truck t = truck(4.0, 40, 2.55, 11.5);
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        store.add(new LocalRestrictionOverrides.Entry("ban", 0, 48.0, 16.0, 0,
                LocalRestrictionOverrides.Kind.HGV_NO, "Truck ban in old town", System.currentTimeMillis()));
        assertEquals(1, store.blockingFor(t).size()); // HGV_NO always blocks

        store.add(new LocalRestrictionOverrides.Entry("adr", 0, 48.0, 16.0, 0,
                LocalRestrictionOverrides.Kind.ADR_PROHIBITED, "ADR prohibited tunnel", System.currentTimeMillis()));
        // HGV_NO blocks unconditionally; ADR_PROHIBITED does not block this non-hazmat truck
        assertEquals(1, store.blockingFor(t).size());
    }

    @Test public void adrProhibitedBlocksHazmatTrucks() {
        Truck hazmatTruck = new Truck(4.0, 2.55, 16.5, 40, 11.5, true, false, true, true, 5, 80, 3, 2);
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        store.add(new LocalRestrictionOverrides.Entry("adr", 0, 48.0, 16.0, 0,
                LocalRestrictionOverrides.Kind.ADR_PROHIBITED, "ADR prohibited tunnel", System.currentTimeMillis()));
        assertEquals(1, store.blockingFor(hazmatTruck).size());
    }

    @Test public void osmNoteTextIsStructuredAndAnonymous() {
        LocalRestrictionOverrides.Entry e = new LocalRestrictionOverrides.Entry("uuid-secret-123", 555,
                47.123456, 8.654321, 4.2, LocalRestrictionOverrides.Kind.MAX_HEIGHT,
                "Metal low bridge, verify height", System.currentTimeMillis());
        String text = e.toOsmNoteText();
        assertTrue(text.contains("MAX HEIGHT"));
        assertTrue(text.contains("4.2 metres"));
        assertTrue(text.contains("47.123456"));
        assertTrue(text.contains("8.654321"));
        assertTrue(text.contains("Metal low bridge, verify height"));
        assertFalse("Note payload must not leak the internal entry id", text.contains("uuid-secret-123"));
    }

    @Test public void tsvRoundTripPreservesEntries() {
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        store.add(new LocalRestrictionOverrides.Entry("r1", 111, 46.0, 8.0, 3.5,
                LocalRestrictionOverrides.Kind.MAX_HEIGHT, "Bridge\twith tab and\nnewline", System.currentTimeMillis()));
        store.add(new LocalRestrictionOverrides.Entry("", 222, 45.0, 9.0, 40,
                LocalRestrictionOverrides.Kind.MAX_WEIGHT, "", System.currentTimeMillis()));

        String tsv = store.toTsv();
        LocalRestrictionOverrides restored = LocalRestrictionOverrides.fromTsv(tsv);
        // truck(4.0, 40, ...): r1 (MAX_HEIGHT 3.5) blocks; the MAX_WEIGHT 40 entry does not (40 > 40 is false)
        assertEquals(1, restored.blockingFor(truck(4.0, 40, 2.55, 11.5)).size());
        // exact field round-trip for the first entry (tab/newline flattened to spaces)
        LocalRestrictionOverrides.Entry r1 = restored.blockingFor(truck(4.0, 40, 2.55, 11.5)).stream()
                .filter(e -> "r1".equals(e.id)).findFirst().orElseThrow();
        assertEquals("Bridge with tab and newline", r1.note);
        assertEquals(3.5, r1.numericLimit, 1e-9);
        assertEquals(111L, r1.wayId);
    }

    @Test public void addGeneratesUuidForBlankIdAndRemoveWorks() {
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        store.add(new LocalRestrictionOverrides.Entry(null, 0, 47.0, 8.0, 3.0,
                LocalRestrictionOverrides.Kind.MAX_HEIGHT, "no id given", System.currentTimeMillis()));
        List<LocalRestrictionOverrides.Entry> all = store.blockingFor(truck(4.0, 40, 2.55, 11.5));
        assertEquals(1, all.size());
        assertFalse("blank id must be replaced by a generated UUID", all.get(0).id.isBlank());
        store.remove(all.get(0).id);
        assertTrue(store.blockingFor(truck(4.0, 40, 2.55, 11.5)).isEmpty());
    }

    @Test public void isWayBlockedMatchesOnlyWayPinnedEntries() {
        Truck t = truck(4.0, 40, 2.55, 11.5);
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        store.add(new LocalRestrictionOverrides.Entry("w1", 12345, 47.0, 8.0, 3.5,
                LocalRestrictionOverrides.Kind.MAX_HEIGHT, "Low bridge on way 12345", System.currentTimeMillis()));
        store.add(new LocalRestrictionOverrides.Entry("c1", 0, 47.0, 8.0, 3.5,
                LocalRestrictionOverrides.Kind.MAX_HEIGHT, "Coordinate-only pin", System.currentTimeMillis()));
        assertTrue(store.isWayBlocked(12345L, t));
        assertFalse("coordinate-only entries must not block arbitrary ways", store.isWayBlocked(99999L, t));
    }

    @Test public void fromTsvToleratesMalformedRowsAndHeaders() {
        String tsv = "id\twayId\tlat\tlon\tnumericLimit\tkind\tnote\tcreatedAtEpochMs\n"
                + "ok1\t7\t47.0\t8.0\t3.2\tMAX_HEIGHT\tfine\t1700000000000\n"
                + "broken-row-without-columns\n";
        LocalRestrictionOverrides store = LocalRestrictionOverrides.fromTsv(tsv);
        assertEquals(1, store.blockingFor(truck(4.0, 40, 2.55, 11.5)).size());
    }
}
