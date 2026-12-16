package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

public class LiveOverlayTest {

    private static LiveOverlay.Closure closure(String id, double lat, double lon, long expires) {
        return new LiveOverlay.Closure(id, "A9", "Bridge work", lat, lon, 250.0, false, expires);
    }

    @Test public void closureIsFreshOnlyStrictlyBeforeExpiry() {
        LiveOverlay.Closure c = closure("c1", 48.135, 11.582, 1797420000L);
        assertTrue(c.isFresh(1797419999L));
        assertFalse("expiry instant itself is not fresh", c.isFresh(1797420000L));
        assertFalse(c.isFresh(1797430000L));
    }

    @Test public void activeClosuresNearFiltersExpiredAndFarAway() {
        List<LiveOverlay.Closure> all = List.of(
                closure("near-fresh", 48.135, 11.582, 1797420000L),   // ~0 m away, fresh
                closure("near-expired", 48.136, 11.583, 1797400000L), // expired
                closure("far-fresh", 47.500, 19.000, 1797420000L));   // fresh but ~600 km away
        List<LiveOverlay.Closure> active = LiveOverlay.activeClosuresNear(
                all, 48.135, 11.582, 5000.0, 1797415200L);
        assertEquals(1, active.size());
        assertEquals("near-fresh", active.get(0).id);
    }

    @Test public void freshParkingRejectsStaleCorruptAndFutureCounts() {
        long now = 1797415200L;
        List<LiveOverlay.ParkingStatus> all = List.of(
                new LiveOverlay.ParkingStatus("p-ok", "Holledau", 48.59, 11.57, 12, 45, now - 60),
                new LiveOverlay.ParkingStatus("p-stale", "Old", 48.59, 11.57, 3, 45, now - 100000),
                new LiveOverlay.ParkingStatus("p-negative", "Bad", 48.59, 11.57, -2, 45, now - 60),
                new LiveOverlay.ParkingStatus("p-zero-total", "Empty lot", 48.59, 11.57, 0, 0, now - 60),
                new LiveOverlay.ParkingStatus("p-overfull", "Impossible", 48.59, 11.57, 50, 45, now - 60),
                new LiveOverlay.ParkingStatus("p-future", "Time machine", 48.59, 11.57, 5, 45, now + 3600));
        List<LiveOverlay.ParkingStatus> fresh = LiveOverlay.freshParking(all, now, 3600);
        assertEquals(1, fresh.size());
        assertEquals("p-ok", fresh.get(0).id);
    }

    @Test public void parkingFreshnessUsesMaxAgeWindow() {
        long now = 1797415200L;
        LiveOverlay.ParkingStatus p = new LiveOverlay.ParkingStatus("p", "X", 48.0, 11.0, 1, 10, now - 5000);
        assertTrue(p.isFresh(now, 7200));
        assertFalse(p.isFresh(now, 3600));
    }

    @Test public void tsvParserAcceptsValidRowAndRejectsGarbage() {
        LiveOverlay.Closure c = LiveOverlay.parseClosureLine(
                "c1\tA9\tBridge work\t48.135\t11.582\t250\t0\t1797420000");
        assertNotNull(c);
        assertEquals("c1", c.id);
        assertEquals(48.135, c.lat, 1e-6);
        assertNull(LiveOverlay.parseClosureLine("garbage without tabs"));
        assertNull(LiveOverlay.parseClosureLine("c1\tA9\tx\tNaN\t11.5\t250\t0\t1797420000"));
    }

    @Test public void bboxFilterKeepsOnlyInsideBox() {
        List<LiveOverlay.Closure> all = List.of(
                closure("in", 48.1, 11.6, 1797420000L),
                closure("out", 52.5, 13.4, 1797420000L));
        List<LiveOverlay.Closure> kept = LiveOverlay.inBbox(all, 10.0, 47.0, 12.0, 49.0);
        assertEquals(1, kept.size());
        assertEquals("in", kept.get(0).id);
    }

    @Test public void haversineMatchesKnownShortDistance() {
        // ~111 km per degree of latitude at this scale.
        double d = LiveOverlay.distanceMetres(48.0, 11.0, 49.0, 11.0);
        assertEquals(111195, d, 2000);
    }
}