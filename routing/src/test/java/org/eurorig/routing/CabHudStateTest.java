package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;
import java.time.DayOfWeek;
import java.util.List;

/** Contract tests for the cab HUD presentation engine. */
public class CabHudStateTest {

    private Truck truck(double topSpeed, double weight) {
        double axle = Math.min(11.5, weight * 0.4);
        return new Truck(4, 2.55, 16.5, weight, axle, false, false, true, true, 5, topSpeed, 0, 0);
    }

    @Test public void formatDistanceIsCabReadable() {
        assertEquals("250 m", CabHudState.formatDistance(250));
        assertEquals("999 m", CabHudState.formatDistance(999.4));
        assertEquals("1.4 km", CabHudState.formatDistance(1400));
        assertEquals("42 km", CabHudState.formatDistance(42000));
        assertEquals("0 m", CabHudState.formatDistance(-5));
    }

    @Test public void effectiveSpeedLimitNeverExceedsLegalTruckLimit() {
        // DE motorway car limit mapped at 130 km/h, truck legal limit is 80 (top speed capped).
        CabHudState.Snapshot s = CabHudState.build("Turn right onto A2", "A2", "47", "Berlin",
                850, 82, 130, "DE", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of("right"), 120000, 5400);
        assertEquals(80, s.legalTruckSpeedKmh);
        assertFalse(s.overspeedWarning); // 82 <= 80 + 3
    }

    @Test public void overspeedAlertFiresOnlyAboveLegalPlusThree() {
        CabHudState.Snapshot over = CabHudState.build("Continue", "A2", "", "Munich",
                500, 95, 130, "DE", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 90000, 4000);
        assertTrue("95 km/h over an 80 km/h truck limit must alert", over.overspeedWarning);

        CabHudState.Snapshot edge = CabHudState.build("Continue", "A2", "", "Munich",
                500, 83, 130, "DE", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 90000, 4000);
        assertFalse("83 km/h is within the +3 tolerance", edge.overspeedWarning);
    }

    @Test public void unknownCountryFallsBackToMappedSpeedWithoutBan() {
        CabHudState.Snapshot s = CabHudState.build("Continue", "", "", "",
                100, 140, 130, "ZZ", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 50000, 2000);
        assertEquals(130, s.legalTruckSpeedKmh);
        assertTrue(s.overspeedWarning); // 140 > 133
        assertEquals("", s.activeBanWarning);
        assertEquals("", s.tollSystem);
    }

    @Test public void activeSundayBanIsSurfacedForHeavyTrucks() {
        CabHudState.Snapshot sunday = CabHudState.build("Continue", "A1", "", "Frankfurt",
                300, 78, 80, "DE", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.SUNDAY, 14, truck(80.0, 40.0), List.of(), 250000, 11000);
        assertTrue("DE Sunday ban must be active for 40t at 14:00", sunday.activeBanWarning.contains("Sunday truck ban"));

        CabHudState.Snapshot wednesday = CabHudState.build("Continue", "A1", "", "Frankfurt",
                300, 78, 80, "DE", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 250000, 11000);
        assertEquals("", wednesday.activeBanWarning);
    }

    @Test public void borderCrossingNoticeNamesTheNextCountry() {
        CabHudState.Snapshot deToAt = CabHudState.build("Continue", "A8", "", "Salzburg",
                200, 79, 80, "DE", "AT", EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 300000, 13500);
        assertTrue(deToAt.nextBorderNotice.contains("Austria"));

        CabHudState.Snapshot sameCountry = CabHudState.build("Continue", "A8", "", "Munich",
                200, 79, 80, "DE", "DE", EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 300000, 13500);
        assertEquals("", sameCountry.nextBorderNotice);

        CabHudState.Snapshot unknownNext = CabHudState.build("Continue", "", "", "",
                200, 79, 80, "DE", "ZZ", EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of(), 300000, 13500);
        assertEquals("Border crossing ahead", unknownNext.nextBorderNotice);
    }

    @Test public void tollSystemAndLaneHintsPassThrough() {
        CabHudState.Snapshot s = CabHudState.build("Take exit 12", "A9", "12", "Leipzig",
                400, 75, 80, "DE", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), List.of("left", "through:active", "right"), 180000, 8100);
        assertEquals("Toll Collect (LKW-Maut)", s.tollSystem);
        assertEquals(List.of("left", "through:active", "right"), s.laneHints);
        assertEquals("Take exit 12", s.primaryManeuver);
        assertEquals(400.0, s.distanceToManeuverMetres, 0.001);
        assertEquals(180000.0, s.remainingMetres, 0.001);
        assertEquals(8100.0, s.remainingSeconds, 0.001);
    }

    @Test public void truckSummaryFormatsWeightHeightAndEuroClass() {
        Truck standard = new Truck(4.0, 2.55, 16.5, 40, 11.5, false, false, true, true,
                5, 80, 0, 0, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1);
        assertEquals("40t · 4.0m · Euro 6", CabHudState.truckSummary(standard));

        Truck fractional = new Truck(3.85, 2.55, 16.5, 39.5, 11.5, false, false, true, true,
                5, 80, 0, 0, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_UNKNOWN, 1);
        assertEquals("39.5t · 3.9m · Euro ?", CabHudState.truckSummary(fractional));

        assertEquals("", CabHudState.truckSummary(null));
    }

    @Test public void nullLaneHintsBecomeEmptyList() {
        CabHudState.Snapshot s = CabHudState.build("Continue", "", "", "",
                100, 70, 80, "FR", null, EuropeTruckRules.RoadClass.MOTORWAY,
                DayOfWeek.WEDNESDAY, 10, truck(80.0, 40.0), null, 50000, 2200);
        assertTrue(s.laneHints.isEmpty());
    }
}