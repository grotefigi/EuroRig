package org.eurorig.routing;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class TunnelDeadReckoningTest {
    private static Graph.Node node(double lat, double lon) { return new Graph.Node(lat, lon, ""); }

    @Test public void inactiveWhenNotInTunnelStaleFixIsFreshOrSpeedTooLow(){
        List<Graph.Node> shape=List.of(node(45.0,25.0),node(45.1,25.1));
        assertTrue(TunnelDeadReckoning.project(shape,100,5,3000,true,5000).active);           // stale fix + moving in tunnel -> active
        assertFalse(TunnelDeadReckoning.project(shape,100,5,2499,true,5000).active);         // just under 2500 ms -> inactive
        assertFalse(TunnelDeadReckoning.project(shape,100,0.5,3000,true,5000).active);       // speed <= 1 m/s
        assertFalse(TunnelDeadReckoning.project(shape,100,5,3000,false,5000).active);        // not in a tunnel
        assertFalse(TunnelDeadReckoning.project(List.of(),100,5,3000,true,5000).active);     // shape too short
        assertFalse(TunnelDeadReckoning.project(null,100,5,3000,true,5000).active);          // null shape
    }
    @Test public void activeProjectionInterpolatesAlongTheRouteShape(){
        List<Graph.Node> shape=List.of(node(45.0,25.0),node(45.1,25.1),node(46.0,26.0));
        TunnelDeadReckoning.Estimate e=TunnelDeadReckoning.project(shape,0,10,3000,true,100000);
        assertTrue(e.active);
        assertFalse(e.reachedTunnelExit);
        assertEquals(30,e.routeMetres,1e-6); // 10 m/s * 3 s
        assertTrue(e.lat>45.0&&e.lat<45.1);  // between the first two nodes
        assertTrue(Double.isFinite(e.bearing));
    }
    @Test public void projectionIsCappedAtTheTunnelExitAndMarksItReached(){
        List<Graph.Node> shape=List.of(node(45.0,25.0),node(45.1,25.1));
        TunnelDeadReckoning.Estimate e=TunnelDeadReckoning.project(shape,0,10,3000,true,25);
        assertTrue(e.active);
        assertTrue(e.reachedTunnelExit);
        assertEquals(25,e.routeMetres,1e-6); // capped at tunnelEndMetres, never beyond
    }
    @Test public void projectionDurationIsCappedAtTenMinutes(){
        List<Graph.Node> shape=List.of(node(45.0,25.0),node(46.0,26.0));
        TunnelDeadReckoning.Estimate capped=TunnelDeadReckoning.project(shape,0,10,999999,true,1e9);
        TunnelDeadReckoning.Estimate tenMinutes=TunnelDeadReckoning.project(shape,0,10,600000,true,1e9);
        assertEquals(tenMinutes.lat,capped.lat,1e-9);
        assertEquals(tenMinutes.lon,capped.lon,1e-9);
        assertEquals(6000,capped.routeMetres,1e-6); // 10 m/s * 600 s cap
    }
    @Test public void projectionClampsToTheEndOfTheShapeWhenItIsShorterThanTheTunnel(){
        List<Graph.Node> shape=List.of(node(45.0,25.0),node(45.1,25.1));
        TunnelDeadReckoning.Estimate e=TunnelDeadReckoning.project(shape,20000,10,3000,true,1e9);
        assertTrue(e.active);
        assertTrue(e.reachedTunnelExit); // route geometry ran out: no fabrication beyond the shape
        assertEquals(45.1,e.lat,1e-9);
        assertEquals(25.1,e.lon,1e-9);
    }
}