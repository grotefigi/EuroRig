package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.*;

public class CorridorMatcherTest {
    private static List<Graph.Node> polyline(double[] lats, double[] lons) {
        List<Graph.Node> nodes = new ArrayList<>();
        for (int i = 0; i < lats.length; i++) nodes.add(new Graph.Node(lats[i], lons[i], "test"));
        return nodes;
    }

    @Test public void parallelFrontageRoadAndOppositeCarriagewayRejectedByHeading() {
        // Eastbound motorway plus a parallel westbound frontage road 110 m north of it.
        List<Graph.Node> route = polyline(
                new double[]{45.0, 45.0, 45.0, 45.001, 45.001},
                new double[]{25.0, 25.05, 25.10, 25.10, 25.0});
        CorridorMatcher matcher = new CorridorMatcher(route);
        CorridorMatcher.MatchResult result = matcher.update(45.0002, 25.06, 90.0, 25.0, 12f, 1_000_000L);
        assertEquals(1, result.segmentIndex); // the eastbound motorway leg, not the westbound frontage
        assertFalse(result.offRoute);
        assertFalse(result.triggerReroute);
        assertTrue(result.headingDiffDeg < 30.0);
        assertTrue(result.crossTrackMetres < 45.0);
    }

    @Test public void gpsJitterWithinAccuracyDoesNotTriggerFalseReroute() {
        List<Graph.Node> route = polyline(new double[]{45.0, 45.0}, new double[]{25.0, 25.1});
        CorridorMatcher matcher = new CorridorMatcher(route);
        Random jitter = new Random(7);
        double previousAlong = -1;
        for (int i = 1; i <= 8; i++) {
            double lat = 45.0 + (jitter.nextDouble() * 36.0 - 18.0) / 111_320.0; // +/-18 m lateral jitter
            CorridorMatcher.MatchResult result = matcher.update(lat, 25.0 + i * 0.0012, 90.0, 20.0, 15f, 1_000_000L + i * 6000L);
            assertFalse("fix " + i + " must stay on-route", result.triggerReroute);
            assertTrue(result.alongRouteMetres > previousAlong); // forward continuity preserved
            previousAlong = result.alongRouteMetres;
        }
    }

    @Test public void genuineMissedTurnTriggersRerouteAfterThreeDivergingFixesWithCooldown() {
        List<Graph.Node> route = polyline(new double[]{45.0, 45.0}, new double[]{25.0, 25.05});
        CorridorMatcher matcher = new CorridorMatcher(route);
        // Truck missed the exit and is now 1.1 km north of the route, heading due north.
        for (int i = 0; i < 3; i++) {
            long now = 1_000_000L + i * 4000L;
            CorridorMatcher.MatchResult result = matcher.update(45.01, 25.02, 0.0, 20.0, 10f, now);
            assertTrue(result.offRoute);
            assertEquals(i >= 2, result.triggerReroute); // reroute triggers on the third diverging fix onward
        }
        matcher.markRerouteTriggered(1_008_000L);
        for (int i = 3; i < 6; i++) {
            long now = 1_008_000L + (i - 2) * 4000L; // within the 15 s cooldown window
            CorridorMatcher.MatchResult result = matcher.update(45.01, 25.02, 0.0, 20.0, 10f, now);
            assertTrue(result.offRoute);
            assertFalse("duplicate reroute suppressed during cooldown", result.triggerReroute);
        }
    }

    @Test public void flyoverCrossingOverRoutePreservesForwardProgress() {
        // Route: east leg, north turn at lon 25.1, west return leg. A perpendicular crossing road
        // runs through the middle of the east leg; the matcher must not jump to the wrong leg.
        List<Graph.Node> route = polyline(
                new double[]{45.0, 45.0, 45.05, 45.05},
                new double[]{25.0, 25.1, 25.1, 25.0});
        CorridorMatcher matcher = new CorridorMatcher(route);
        CorridorMatcher.MatchResult first = matcher.update(45.0002, 25.04, 90.0, 20.0, 10f, 1_000_000L);
        CorridorMatcher.MatchResult second = matcher.update(45.0003, 25.06, 90.0, 20.0, 10f, 1_005_000L);
        assertEquals(0, first.segmentIndex); // stays on the east leg
        assertEquals(0, second.segmentIndex);
        assertFalse(first.offRoute);
        assertFalse(second.offRoute);
        assertFalse(first.triggerReroute);
        assertFalse(second.triggerReroute);
        assertTrue(second.alongRouteMetres > first.alongRouteMetres); // forward progress preserved
        assertTrue(second.headingDiffDeg < 15.0);
    }
}