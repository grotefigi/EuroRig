package org.eurorig.routing;

/**
 * Pure-math 3D heading-up cab camera policy. No device IO, no Android dependencies: every value is
 * derived from the inputs so unit tests can pin the exact behaviour.
 */
public final class NavigationCamera3D {
    public enum Mode { HEADING_UP_3D, NORTH_UP_2D }

    /** Camera pose ready for MapLibre's CameraPosition.Builder. */
    public static final class Pose {
        public final double lat, lon, zoom, bearing, tilt;
        Pose(double lat, double lon, double zoom, double bearing, double tilt) {
            this.lat = lat; this.lon = lon; this.zoom = zoom; this.bearing = bearing; this.tilt = tilt;
        }
    }

    private static final double DEADBAND_DEGREES = 2.5;
    private static final double MIN_ALPHA = 0.05, MAX_ALPHA = 1.0;
    private static final double APPROACH_ZOOM = 17.2, APPROACH_METRES = 300;
    private static final double TILT_3D = 52.0;

    /** Normalise any angle into [0, 360). */
    public static double normalizeAngle(double deg) {
        if (!Double.isFinite(deg)) return 0;
        double r = deg % 360;
        return r < 0 ? r + 360 : r;
    }

    /** Signed shortest rotation from {@code fromDeg} to {@code toDeg}, in [-180, 180]. */
    public static double shortestAngleDelta(double fromDeg, double toDeg) {
        double delta = normalizeAngle(toDeg) - normalizeAngle(fromDeg);
        while (delta > 180) delta -= 360;
        while (delta < -180) delta += 360;
        return delta;
    }

    /**
     * Smooth the compass bearing toward {@code targetBearing} along the shortest arc. A stationary
     * truck holds its last heading (no GPS compass spin), tiny changes stay inside a deadband, and
     * alpha is clamped to [0.05, 1.0].
     */
    public static double smoothBearing(double prevBearing, double targetBearing, double speedKmh, double alpha) {
        if (!Double.isFinite(prevBearing)) prevBearing = 0;
        if (speedKmh < 4.0 || !Double.isFinite(targetBearing)) return normalizeAngle(prevBearing);
        double delta = shortestAngleDelta(prevBearing, targetBearing);
        if (Math.abs(delta) < DEADBAND_DEGREES) return normalizeAngle(prevBearing);
        double a = Math.max(MIN_ALPHA, Math.min(MAX_ALPHA, alpha));
        return normalizeAngle(prevBearing + delta * a);
    }

    /**
     * Speed-dependent zoom. Urban (<=30 km/h) 16.6, rural (60 km/h) 15.5, motorway (>=85 km/h) 14.6,
     * linearly interpolated between the anchors; approaching a manoeuvre within 300 m eases toward
     * 17.2 so the driver sees the junction clearly.
     */
    public static double zoomForSpeed(double speedKmh, double metresToNextManeuver) {
        double speed = Double.isFinite(speedKmh) ? Math.max(0, speedKmh) : 0;
        double base;
        if (speed <= 30) base = 16.6;
        else if (speed >= 85) base = 14.6;
        else if (speed < 60) base = 16.6 + (15.5 - 16.6) * (speed - 30) / 30.0;
        else base = 15.5 + (14.6 - 15.5) * (speed - 60) / 25.0;
        if (Double.isFinite(metresToNextManeuver) && metresToNextManeuver >= 0 && metresToNextManeuver <= APPROACH_METRES) {
            double proximity = 1 - metresToNextManeuver / APPROACH_METRES;
            return base + (APPROACH_ZOOM - base) * proximity;
        }
        return base;
    }

    /**
     * Build the camera pose for one frame. HEADING_UP_3D keeps a smoothed bearing at a fixed 52-degree
     * tilt and offsets the target forward along the heading so the truck sits in the lower third of
     * the cab display; NORTH_UP_2D is flat north-up with no tilt.
     */
    public static Pose compute(Mode mode, double lat, double lon, double prevBearing, double rawBearing,
                               double speedKmh, double metresToNextManeuver) {
        double zoom = zoomForSpeed(speedKmh, metresToNextManeuver);
        if (mode == Mode.NORTH_UP_2D) return new Pose(lat, lon, zoom, 0.0, 0.0);
        double bearing = smoothBearing(prevBearing, rawBearing, speedKmh, 0.25);
        // Look-ahead grows with speed: ~35 m parked to ~90 m at motorway pace, along the heading.
        double offset = 35 + Math.min(120, Double.isFinite(speedKmh) ? Math.max(0, speedKmh) : 0) / 120.0 * 55;
        double rad = Math.toRadians(bearing);
        double dLat = offset / 111320.0 * Math.cos(rad);
        double dLon = offset / (111320.0 * Math.max(0.01, Math.cos(Math.toRadians(lat)))) * Math.sin(rad);
        double newLat = Math.max(-85, Math.min(85, lat + dLat));
        double newLon = ((lon + dLon + 180) % 360 + 360) % 360 - 180;
        return new Pose(newLat, newLon, zoom, bearing, TILT_3D);
    }

    private NavigationCamera3D() {}
}