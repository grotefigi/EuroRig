package org.eurorig.routing;

import java.util.List;

/**
 * Tunnel-only dead reckoning. When GPS goes stale inside a tunnel, the truck's position is projected
 * forward along the audited route geometry at its last known speed, never past the tunnel exit and
 * never outside a tunnel. Pure math, no device IO.
 */
public final class TunnelDeadReckoning {
    /** Projected estimate for one frame; active=false means nothing was fabricated. */
    public static final class Estimate {
        public final double lat, lon, bearing, routeMetres;
        public final boolean active, reachedTunnelExit;
        Estimate(double lat, double lon, double bearing, double routeMetres, boolean active, boolean reachedTunnelExit) {
            this.lat = lat; this.lon = lon; this.bearing = bearing; this.routeMetres = routeMetres;
            this.active = active; this.reachedTunnelExit = reachedTunnelExit;
        }
    }

    private static final long STALE_FIX_MS = 2500, MAX_PROJECT_MS = 600_000;
    private static final double MIN_SPEED_MPS = 1.0;

    public static Estimate project(List<Graph.Node> routeShape, double lastMatchedMetres, double lastSpeedMps,
                                   long elapsedSinceFixMs, boolean inTunnel, double tunnelEndMetres) {
        if (!inTunnel || elapsedSinceFixMs < STALE_FIX_MS || lastSpeedMps <= MIN_SPEED_MPS
                || routeShape == null || routeShape.size() < 2)
            return new Estimate(Double.NaN, Double.NaN, Double.NaN, Double.NaN, false, false);

        long effectiveMs = Math.min(elapsedSinceFixMs, MAX_PROJECT_MS);
        double projected = lastMatchedMetres + lastSpeedMps * (effectiveMs / 1000.0);
        boolean reachedExit = Double.isFinite(tunnelEndMetres) && projected >= tunnelEndMetres;
        if (reachedExit) projected = tunnelEndMetres;
        if (!Double.isFinite(projected) || projected < 0) projected = 0;

        // Cumulative distances along the shape.
        double[] cumulative = new double[routeShape.size()];
        for (int i = 1; i < routeShape.size(); i++) {
            Graph.Node a = routeShape.get(i - 1), b = routeShape.get(i);
            cumulative[i] = cumulative[i - 1] + Geo.distance(a.lat, a.lon, b.lat, b.lon);
        }
        double total = cumulative[cumulative.length - 1];
        if (total <= 0) {
            Graph.Node first = routeShape.get(0);
            return new Estimate(first.lat, first.lon, 0, projected, true, reachedExit || projected >= total);
        }
        double target = Math.min(projected, total);
        int seg = -1;
        for (int i = 1; i < routeShape.size(); i++) {
            if (target <= cumulative[i]) { seg = i - 1; break; }
        }
        if (seg < 0) seg = routeShape.size() - 2; // target beyond the last node: clamp to end.
        Graph.Node a = routeShape.get(seg), b = routeShape.get(seg + 1);
        double segLength = cumulative[seg + 1] - cumulative[seg];
        double f = segLength <= 0 ? 1 : (target - cumulative[seg]) / segLength;
        f = Math.max(0, Math.min(1, f));
        double lat = a.lat + (b.lat - a.lat) * f;
        double lon = a.lon + (b.lon - a.lon) * f;
        double bearing = Geo.bearing(a, b);
        return new Estimate(lat, lon, bearing, target, true, reachedExit || target >= total);
    }

    private TunnelDeadReckoning() {}
}