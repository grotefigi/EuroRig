package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;

public class ContinentalRoutingPolicyTest {
    private static final double BUCHAREST_LAT = 44.4268, BUCHAREST_LON = 26.1025;
    private static final double VIENNA_LAT = 48.2082, VIENNA_LON = 16.3738;

    @Test public void localShortestRoutesDisablePruning() {
        // ~29.9 km north of Bucharest: below the cutoff, SHORTEST must disable pruning.
        double localLat = BUCHAREST_LAT + 0.2689;
        assertTrue(Geo.distance(BUCHAREST_LAT, BUCHAREST_LON, localLat, BUCHAREST_LON) <= ContinentalRoutingPolicy.LOCAL_PRUNING_CUTOFF_METRES);
        assertTrue(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, localLat, BUCHAREST_LON, RoutingMode.SHORTEST, false));
    }

    @Test public void deliveryDisablesPruningOnlyOnLocalRoutes() {
        double localLat = BUCHAREST_LAT + 0.2; // ~22 km
        assertTrue(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, localLat, BUCHAREST_LON, RoutingMode.EASIEST, true));
        assertFalse(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, VIENNA_LAT, VIENNA_LON, RoutingMode.EASIEST, true));
    }

    @Test public void nonShortestModesNeverDisablePruningLocally() {
        double localLat = BUCHAREST_LAT + 0.1; // ~11 km
        assertFalse(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, localLat, BUCHAREST_LON, RoutingMode.FASTEST, false));
        assertFalse(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, localLat, BUCHAREST_LON, RoutingMode.ECONOMICAL, false));
    }

    @Test public void continentalRoutesKeepHierarchyPruningOn() {
        // Bucharest -> Vienna is ~500 km: pruning must stay ON to avoid mobile OOM.
        assertTrue(Geo.distance(BUCHAREST_LAT, BUCHAREST_LON, VIENNA_LAT, VIENNA_LON) > ContinentalRoutingPolicy.LOCAL_PRUNING_CUTOFF_METRES);
        assertFalse(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, VIENNA_LAT, VIENNA_LON, RoutingMode.SHORTEST, false));
        assertFalse(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, VIENNA_LAT, VIENNA_LON, RoutingMode.SHORTEST, true));
    }

    @Test public void cutoffBoundaryIsInclusive() {
        // ~30.1 km: just above the cutoff, pruning stays on even for SHORTEST.
        double beyondLat = BUCHAREST_LAT + 0.2743;
        assertTrue(Geo.distance(BUCHAREST_LAT, BUCHAREST_LON, beyondLat, BUCHAREST_LON) > ContinentalRoutingPolicy.LOCAL_PRUNING_CUTOFF_METRES);
        assertFalse(ContinentalRoutingPolicy.shouldDisableHierarchyPruning(BUCHAREST_LAT, BUCHAREST_LON, beyondLat, BUCHAREST_LON, RoutingMode.SHORTEST, false));
    }

    @Test public void auditRetriesAreBounded() {
        assertEquals(12, ContinentalRoutingPolicy.maxAuditRetries(0));
        assertEquals(12, ContinentalRoutingPolicy.maxAuditRetries(50_000));
        assertEquals(12, ContinentalRoutingPolicy.maxAuditRetries(100_000));
        assertEquals(20, ContinentalRoutingPolicy.maxAuditRetries(100_001));
        assertEquals(20, ContinentalRoutingPolicy.maxAuditRetries(500_000));
    }

    @Test public void sidecarFlagsPhysicalLimits() {
        ContinentalRoutingPolicy.SidecarRule rule = new ContinentalRoutingPolicy.SidecarRule(
                1L, 4.0, 2.55, 18.0, 40.0, 11.5, 6, 0, 0, 0, 0, 0, "{}", "osm");
        Truck tall = new Truck(4.2, 2.55, 16.5, 40, 11.5, false, false, true, true);
        assertEquals("Height limit exceeded", rule.hardViolation(tall));
        Truck heavy = new Truck(3.9, 2.55, 16.5, 41, 11.5, false, false, true, true);
        assertEquals("Weight limit exceeded", rule.hardViolation(heavy));
        Truck sixAxles = new Truck(3.9, 2.55, 16.5, 40, 11.5, false, false, true, true, 7, 80, 0, 0);
        assertEquals("Axle count limit exceeded", rule.hardViolation(sixAxles));
    }

    @Test public void sidecarFlagsHazmatClasses() {
        ContinentalRoutingPolicy.SidecarRule noHazmat = new ContinentalRoutingPolicy.SidecarRule(
                2L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 0, 1, 0, 0, 0, "{}", "osm");
        Truck hazmatTruck = new Truck(4.0, 2.55, 16.5, 40, 11.5, true, false, true, true);
        assertEquals("Hazardous goods prohibited", noHazmat.hardViolation(hazmatTruck));

        ContinentalRoutingPolicy.SidecarRule waterOnly = new ContinentalRoutingPolicy.SidecarRule(
                3L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 0, 2, 0, 0, 0, "{}", "osm");
        Truck waterLoad = new Truck(4.0, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 2, 0);
        assertEquals("Water-polluting load prohibited", waterOnly.hardViolation(waterLoad));

        ContinentalRoutingPolicy.SidecarRule explosives = new ContinentalRoutingPolicy.SidecarRule(
                4L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 0, 4, 0, 0, 0, "{}", "osm");
        Truck explosiveLoad = new Truck(4.0, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 4, 0);
        assertEquals("Explosive load prohibited", explosives.hardViolation(explosiveLoad));
    }

    @Test public void sidecarFlagsAdrTunnelBlocks() {
        ContinentalRoutingPolicy.SidecarRule tunnelB = new ContinentalRoutingPolicy.SidecarRule(
                5L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 2, 0, 0, 0, 0, "{}", "osm");
        Truck adr3 = new Truck(4.0, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, 3);
        assertEquals("ADR tunnel category prohibited for this load", tunnelB.hardViolation(adr3));

        ContinentalRoutingPolicy.SidecarRule unknownTunnel = new ContinentalRoutingPolicy.SidecarRule(
                6L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 9, 0, 0, 0, 0, "{}", "osm");
        assertEquals("ADR tunnel category is not mapped for this load", unknownTunnel.hardViolation(adr3));

        // No ADR restriction recorded: lawful even for an ADR load.
        ContinentalRoutingPolicy.SidecarRule openTunnel = new ContinentalRoutingPolicy.SidecarRule(
                7L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 0, 0, 0, 0, 0, "{}", "osm");
        assertNull(openTunnel.hardViolation(adr3));
    }

    @Test public void lawfulTruckPassesAllChecks() {
        ContinentalRoutingPolicy.SidecarRule generous = new ContinentalRoutingPolicy.SidecarRule(
                8L, 5.0, 3.2, 25.0, 44.0, 12.0, 10, 0, 0, 0, 0, 0, "{}", "osm");
        assertNull(generous.hardViolation(Truck.standard()));
    }
}