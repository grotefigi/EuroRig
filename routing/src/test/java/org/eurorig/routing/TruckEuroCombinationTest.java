package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;

/** Euro emission classes, European combination types and trailer counts layered onto the legacy truck model. */
public class TruckEuroCombinationTest {

    private Truck truck(Truck.VehicleType type, int euro, int trailers) {
        return new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, 0, 40, type, euro, trailers);
    }

    @Test public void legacyConstructorsKeepWorkingWithDocumentedDefaults() {
        Truck nine = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true);
        assertEquals(Truck.VehicleType.TRACTOR_SEMITRAILER, nine.vehicleType);
        assertEquals(Truck.EURO_6, nine.euroClass);
        assertEquals(1, nine.trailers);

        Truck fourteen = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, 0);
        assertEquals(Truck.VehicleType.TRACTOR_SEMITRAILER, fourteen.vehicleType);
        assertEquals(Truck.EURO_6, fourteen.euroClass);
        assertEquals(1, fourteen.trailers);

        Truck fifteen = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, 0, 40);
        assertEquals(Truck.VehicleType.TRACTOR_SEMITRAILER, fifteen.vehicleType);
        assertEquals(Truck.EURO_6, fifteen.euroClass);
        assertEquals(1, fifteen.trailers);
    }

    @Test public void euroClassBoundariesAreExplicit() {
        assertNotNull(truck(Truck.VehicleType.RIGID, Truck.EURO_UNKNOWN, 0));
        assertNotNull(truck(Truck.VehicleType.DRAWBAR, Truck.EURO_ZERO_EMISSION, 2));
        for (int invalid : new int[]{-1, 8})
            assertThrows(IllegalArgumentException.class, () -> truck(Truck.VehicleType.RIGID, invalid, 1));
    }

    @Test public void trailersBoundariesAreExplicit() {
        assertNotNull(truck(Truck.VehicleType.RIGID, Truck.EURO_6, 0));
        assertNotNull(truck(Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 2));
        for (int invalid : new int[]{-1, 3})
            assertThrows(IllegalArgumentException.class, () -> truck(Truck.VehicleType.RIGID, Truck.EURO_6, invalid));
    }

    @Test public void vehicleTypeCannotBeNull() {
        assertThrows(IllegalArgumentException.class, () -> truck(null, Truck.EURO_6, 1));
    }

    @Test public void emissionZoneComplianceFollowsClassOrder() {
        Truck euro6 = truck(Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1);
        assertTrue(euro6.meetsEmissionZone(5));
        assertTrue(euro6.meetsEmissionZone(6));
        assertFalse("Euro 6 cannot enter a zero-emission-only zone", euro6.meetsEmissionZone(Truck.EURO_ZERO_EMISSION));

        Truck euro4 = truck(Truck.VehicleType.RIGID, Truck.EURO_4, 0);
        assertFalse(euro4.meetsEmissionZone(5));
        assertTrue(euro4.meetsEmissionZone(4));
    }

    @Test public void unknownEmissionClassFailsAnyActiveZoneFailClosed() {
        Truck unknown = truck(Truck.VehicleType.DRAWBAR, Truck.EURO_UNKNOWN, 1);
        assertTrue("No zone recorded is always lawful", unknown.meetsEmissionZone(0));
        for (int required : new int[]{1, 2, 3, 4, 5, 6, Truck.EURO_ZERO_EMISSION})
            assertFalse("Fail-closed on Euro " + required, unknown.meetsEmissionZone(required));
    }

    @Test public void zeroEmissionTruckPassesEveryEuroZone() {
        Truck zero = truck(Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_ZERO_EMISSION, 1);
        for (int required : new int[]{1, 2, 3, 4, 5, 6, Truck.EURO_ZERO_EMISSION})
            assertTrue(zero.meetsEmissionZone(required));
    }

    @Test public void sidecarLezBlocksLowerEuroClasses() {
        ContinentalRoutingPolicy.SidecarRule lez6 = new ContinentalRoutingPolicy.SidecarRule(
                10L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 0, 0, 6, 0, 0, "{}", "osm");
        assertEquals("Low Emission Zone requires Euro 6",
                lez6.hardViolation(truck(Truck.VehicleType.RIGID, Truck.EURO_4, 0)));
        assertNull(lez6.hardViolation(truck(Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1)));
        assertNull(lez6.hardViolation(truck(Truck.VehicleType.DRAWBAR, Truck.EURO_ZERO_EMISSION, 2)));
    }

    @Test public void sidecarWithoutLezDoesNotBlock() {
        ContinentalRoutingPolicy.SidecarRule open = new ContinentalRoutingPolicy.SidecarRule(
                11L, 4.5, 3.0, 20.0, 44.0, 12.0, 8, 0, 0, 0, 0, 0, "{}", "osm");
        assertNull(open.hardViolation(truck(Truck.VehicleType.RIGID, Truck.EURO_UNKNOWN, 0)));
    }
}