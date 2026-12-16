package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The GPU filter is the only place truck restrictions are rendered, so its JSON must be exactly the
 * shape MapLibre expects and must bind every numeric comparison to the active truck's dimensions.
 */
public class TruckRestrictionFilterTest {

    @Test
    public void blockedFilterStartsWithAnyAndCoversHgv() {
        String json = TruckRestrictionFilter.blockedFilterJson(Truck.standard());
        assertTrue(json.startsWith("[\"any\","));
        assertTrue(json.endsWith("]"));
        assertTrue(json.contains("[\"==\",[\"get\",\"hgv\"],\"no\"]"));
    }

    @Test
    public void blockedFilterBindsNumericLimitsToTheTruck() {
        Truck truck = new Truck(4.2, 2.6, 17.0, 38.5, 12.0, false, false, true, true);
        String json = TruckRestrictionFilter.blockedFilterJson(truck);
        assertTrue(json.contains("[\"<\",[\"get\",\"maxheight\"],4.2]"));
        assertTrue(json.contains("[\"<\",[\"get\",\"maxwidth\"],2.6]"));
        assertTrue(json.contains("[\"<\",[\"get\",\"maxlength\"],17.0]"));
        assertTrue(json.contains("[\"<\",[\"get\",\"maxweight\"],38.5]"));
        assertTrue(json.contains("[\"<\",[\"get\",\"maxaxleload\"],12.0]"));
        assertTrue(json.contains("[\">\",[\"coalesce\",[\"get\",\"maxheight\"],0],0]"));
    }

    @Test
    public void hazmatTruckBlocksHazmatNoRoads() {
        Truck hazmat = new Truck(4, 2.55, 16.5, 40, 11.5, true, false, true, true);
        assertTrue(TruckRestrictionFilter.blockedFilterJson(hazmat)
                .contains("[\"==\",[\"get\",\"hazmat\"],\"no\"]"));
    }

    @Test
    public void tunnelCodeTwoAndAboveFiltersAdrTunnel() {
        Truck truck = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, 3);
        String json = TruckRestrictionFilter.blockedFilterJson(truck);
        assertTrue(json.contains("[\">=\",[\"coalesce\",[\"get\",\"adr_tunnel\"],0],2]"));
        assertTrue(json.contains("[\"<=\",[\"get\",\"adr_tunnel\"],3]"));
    }

    @Test
    public void tunnelCodeZeroAddsNoTunnelClause() {
        Truck truck = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, 0);
        assertFalse(TruckRestrictionFilter.blockedFilterJson(truck).contains("adr_tunnel"));
    }

    @Test
    public void uncertainFilterMatchesUncertainTrue() {
        assertEquals("[\"==\",[\"coalesce\",[\"get\",\"uncertain\"],false],true]",
                TruckRestrictionFilter.uncertainFilterJson());
    }

    @Test
    public void truckPoiFilterListsSortedCategories() {
        java.util.Set<String> categories = new java.util.LinkedHashSet<>(java.util.Arrays.asList("parking", "fuel"));
        assertEquals("[\"any\",[\"==\",[\"get\",\"category\"],\"fuel\"],[\"==\",[\"get\",\"category\"],\"parking\"]]",
                TruckRestrictionFilter.truckPoiFilterJson(categories));
    }

    @Test
    public void truckPoiFilterForEmptyOrNullSetMatchesNothing() {
        assertEquals("[\"==\",[\"get\",\"category\"],\"__none__\"]", TruckRestrictionFilter.truckPoiFilterJson(java.util.Collections.emptySet()));
        assertEquals("[\"==\",[\"get\",\"category\"],\"__none__\"]", TruckRestrictionFilter.truckPoiFilterJson(null));
    }

    @Test
    public void truckPoiFilterEscapesQuotesInCategories() {
        String json = TruckRestrictionFilter.truckPoiFilterJson(java.util.Set.of("we\"ird"));
        assertTrue(json.contains("[\"==\",[\"get\",\"category\"],\"we\\\"ird\"]"));
    }

    @Test
    public void tunnelCodesTwoThroughFiveAllBoundAdrTunnel() {
        for (int code = 2; code <= 5; code++) {
            Truck truck = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true, 5, 80, 0, code);
            String json = TruckRestrictionFilter.blockedFilterJson(truck);
            assertTrue(json.contains("[\">=\",[\"coalesce\",[\"get\",\"adr_tunnel\"],0],2]"));
            assertTrue(json.contains("[\"<=\",[\"get\",\"adr_tunnel\"]," + code + "]"));
        }
    }

    @Test
    public void hazmatOffTruckHasNoHazmatClause() {
        Truck plain = new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true);
        assertFalse(TruckRestrictionFilter.blockedFilterJson(plain).contains("hazmat"));
    }

    @Test
    public void numericLimitsUseStrictLessThanAtExactBoundary() {
        Truck truck = new Truck(4.2, 2.6, 17.0, 40.0, 12.0, false, false, true, true);
        String json = TruckRestrictionFilter.blockedFilterJson(truck);
        assertTrue(json.contains("[\"<\",[\"get\",\"maxweight\"],40.0]"));
        assertFalse(json.contains("[\"<=\",[\"get\",\"maxweight\"]"));
        assertTrue(json.contains("[\"<\",[\"get\",\"maxheight\"],4.2]"));
    }

    @Test
    public void pmtilesUriNormalizesSeparatorsAndLeadingSlash() {
        assertEquals("pmtiles://file:///data/user/0/org.eurorig.app/files/v3/packs/europe-base/map.pmtiles",
                TruckRestrictionFilter.pmtilesUri("/data/user/0/org.eurorig.app/files/v3/packs/europe-base/map.pmtiles"));
        assertEquals("pmtiles://file:///C:/Users/test/files/v3/packs/ro/map.pmtiles",
                TruckRestrictionFilter.pmtilesUri("C:\\Users\\test\\files\\v3\\packs\\ro\\map.pmtiles"));
    }
}