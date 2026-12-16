package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;

public class NavigationCamera3DTest {
    @Test public void normalizeAngleWrapsIntoZeroToThreeSixty(){
        assertEquals(0,NavigationCamera3D.normalizeAngle(360),1e-9);
        assertEquals(0,NavigationCamera3D.normalizeAngle(-720),1e-9);
        assertEquals(1,NavigationCamera3D.normalizeAngle(361),1e-9);
        assertEquals(359.5,NavigationCamera3D.normalizeAngle(-0.5),1e-9);
        assertEquals(270,NavigationCamera3D.normalizeAngle(-90),1e-9);
        assertEquals(0,NavigationCamera3D.normalizeAngle(Double.NaN),0);
    }
    @Test public void shortestAngleDeltaTakesTheShortArc(){
        assertEquals(20,NavigationCamera3D.shortestAngleDelta(350,10),1e-9);
        assertEquals(-20,NavigationCamera3D.shortestAngleDelta(10,350),1e-9);
        assertEquals(90,NavigationCamera3D.shortestAngleDelta(0,90),1e-9);
        assertEquals(180,Math.abs(NavigationCamera3D.shortestAngleDelta(0,180)),1e-9);
    }
    @Test public void smoothBearingHoldsWhenStationaryOrTargetInvalid(){
        assertEquals(100,NavigationCamera3D.smoothBearing(100,270,2,0.5),1e-9);
        assertEquals(100,NavigationCamera3D.smoothBearing(100,Double.NaN,50,0.5),1e-9);
    }
    @Test public void smoothBearingKeepsTinyChangesInsideTheDeadband(){
        assertEquals(0,NavigationCamera3D.smoothBearing(0,1,50,0.5),1e-9);
        assertEquals(270,NavigationCamera3D.smoothBearing(270,271,50,0.5),1e-9);
    }
    @Test public void smoothBearingInterpolatesAlongTheShortestArcAndClampsAlpha(){
        assertEquals(45,NavigationCamera3D.smoothBearing(0,90,50,0.5),1e-9);
        assertEquals(0,NavigationCamera3D.smoothBearing(350,10,50,0.5),1e-9); // 350 + 20*0.5 = 360 -> 0
        assertEquals(4.5,NavigationCamera3D.smoothBearing(0,90,50,0.01),1e-9); // alpha clamped to 0.05
        assertEquals(90,NavigationCamera3D.smoothBearing(0,90,50,2),1e-9);     // alpha clamped to 1.0
        assertEquals(90,NavigationCamera3D.smoothBearing(0,180,50,0.5),1e-9);
    }
    @Test public void zoomForSpeedAnchorsAndLinearInterpolation(){
        assertEquals(16.6,NavigationCamera3D.zoomForSpeed(0,-1),1e-9);
        assertEquals(16.6,NavigationCamera3D.zoomForSpeed(30,-1),1e-9);
        assertEquals(16.05,NavigationCamera3D.zoomForSpeed(45,-1),1e-9);
        assertEquals(15.5,NavigationCamera3D.zoomForSpeed(60,-1),1e-9);
        assertEquals(15.05,NavigationCamera3D.zoomForSpeed(72.5,-1),1e-9);
        assertEquals(14.6,NavigationCamera3D.zoomForSpeed(85,-1),1e-9);
        assertEquals(14.6,NavigationCamera3D.zoomForSpeed(120,-1),1e-9);
        assertEquals(16.6,NavigationCamera3D.zoomForSpeed(Double.NaN,-1),1e-9); // invalid speed -> urban anchor
    }
    @Test public void zoomForSpeedEasesTowardSeventeenPointTwoWhenApproachingAManeuvre(){
        assertEquals(17.2,NavigationCamera3D.zoomForSpeed(90,0),1e-9);
        assertEquals(15.9,NavigationCamera3D.zoomForSpeed(90,150),1e-9);
        assertEquals(14.6,NavigationCamera3D.zoomForSpeed(90,300),1e-9);
        assertEquals(14.6,NavigationCamera3D.zoomForSpeed(90,-5),1e-9);   // negative distance: no approach zoom
        assertEquals(14.6,NavigationCamera3D.zoomForSpeed(90,500),1e-9);  // beyond 300 m: base zoom only
    }
    @Test public void computeHeadingUp3DKeeperSmoothingTiltAndForwardLookAhead(){
        NavigationCamera3D.Pose pose=NavigationCamera3D.compute(NavigationCamera3D.Mode.HEADING_UP_3D,45.0,25.0,90.0,91.0,60.0,-1);
        assertEquals(90.0,pose.bearing,1e-9);   // 1-degree change is inside the deadband: prev held
        assertEquals(52.0,pose.tilt,1e-9);
        assertEquals(15.5,pose.zoom,1e-9);      // zoomForSpeed(60,-1)
        assertEquals(45.0,pose.lat,1e-6);       // bearing 90 is due east: no latitude shift
        assertTrue(pose.lon>25.0);              // look-ahead offset pushed the target east along the heading
    }
    @Test public void computeNorthUp2DIsFlatAndUnshifted(){
        NavigationCamera3D.Pose pose=NavigationCamera3D.compute(NavigationCamera3D.Mode.NORTH_UP_2D,45.0,25.0,90.0,91.0,60.0,-1);
        assertEquals(0.0,pose.bearing,0);
        assertEquals(0.0,pose.tilt,0);
        assertEquals(45.0,pose.lat,0);
        assertEquals(25.0,pose.lon,0);
        assertEquals(15.5,pose.zoom,1e-9);
    }
}