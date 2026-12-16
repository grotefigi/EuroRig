package org.eurorig.routing;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java model + freshness rules for optional EU live overlays (road closures,
 * truck parking occupancy). Nothing here touches the network: the Android client
 * fetches bytes, this class decides what is fresh enough to show.
 *
 * Safety rule mirrored from routing policy: unknown availability is NEVER turned
 * into a fake "0 free" or a fake vacancy — corrupt counts are rejected outright.
 */
public final class LiveOverlay {

    private LiveOverlay() {}

    /** A road closure with an absolute expiry timestamp (epoch seconds). */
    public static final class Closure {
        public final String id;
        public final String road;
        public final String reason;
        public final double lat;
        public final double lon;
        public final double radiusMetres;
        public final boolean hgvOnly;
        public final long expiresEpochSec;

        public Closure(String id, String road, String reason, double lat, double lon,
                        double radiusMetres, boolean hgvOnly, long expiresEpochSec) {
            this.id = id;
            this.road = road;
            this.reason = reason;
            this.lat = lat;
            this.lon = lon;
            this.radiusMetres = radiusMetres;
            this.hgvOnly = hgvOnly;
            this.expiresEpochSec = expiresEpochSec;
        }

        public boolean isFresh(long nowEpochSec) {
            return expiresEpochSec > nowEpochSec;
        }
    }

    /** Truck-parking occupancy snapshot with a measurement timestamp. */
    public static final class ParkingStatus {
        public final String id;
        public final String name;
        public final double lat;
        public final double lon;
        public final int freeSpaces;
        public final int totalSpaces;
        public final long measuredEpochSec;

        public ParkingStatus(String id, String name, double lat, double lon,
                             int freeSpaces, int totalSpaces, long measuredEpochSec) {
            this.id = id;
            this.name = name;
            this.lat = lat;
            this.lon = lon;
            this.freeSpaces = freeSpaces;
            this.totalSpaces = totalSpaces;
            this.measuredEpochSec = measuredEpochSec;
        }

        public boolean isFresh(long nowEpochSec, long maxAgeSec) {
            return freeSpaces >= 0
                    && totalSpaces > 0
                    && freeSpaces <= totalSpaces
                    && (nowEpochSec - measuredEpochSec) <= maxAgeSec
                    && measuredEpochSec <= nowEpochSec + 300;
        }
    }

    /** Haversine distance in metres between two WGS84 points. */
    public static double distanceMetres(double lat1, double lon1, double lat2, double lon2) {
        final double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /** Fresh closures within maxDistanceMetres of (lat, lon). Expired ones never show. */
    public static List<Closure> activeClosuresNear(List<Closure> all, double lat, double lon,
                                                  double maxDistanceMetres, long nowEpochSec) {
        List<Closure> out = new ArrayList<>();
        if (all == null) return out;
        for (Closure c : all) {
            if (!c.isFresh(nowEpochSec)) continue;
            if (distanceMetres(lat, lon, c.lat, c.lon) <= maxDistanceMetres + c.radiusMetres) {
                out.add(c);
            }
        }
        return out;
    }

    /** Parking snapshots that pass every freshness/count sanity rule. */
    public static List<ParkingStatus> freshParking(List<ParkingStatus> all, long nowEpochSec,
                                                  long maxAgeSec) {
        List<ParkingStatus> out = new ArrayList<>();
        if (all == null) return out;
        for (ParkingStatus p : all) {
            if (p.isFresh(nowEpochSec, maxAgeSec)) out.add(p);
        }
        return out;
    }

    /**
     * Compact line parser for tab-separated closure rows:
     * id \t road \t reason \t lat \t lon \t radius_m \t hgv_only(0|1) \t expires_epoch
     * Malformed rows are skipped, never guessed.
     */
    public static Closure parseClosureLine(String line) {
        if (line == null || line.isBlank()) return null;
        String[] parts = line.split("\t");
        if (parts.length != 8) return null;
        try {
            double lat = Double.parseDouble(parts[3].trim());
            double lon = Double.parseDouble(parts[4].trim());
            double radius = Double.parseDouble(parts[5].trim());
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || !Double.isFinite(radius)) {
                return null; // NaN/Inf coordinates are garbage, never guessed
            }
            boolean hgvOnly = "1".equals(parts[6].trim());
            long expires = Long.parseLong(parts[7].trim());
            return new Closure(parts[0].trim(), parts[1].trim(), parts[2].trim(),
                    lat, lon, radius, hgvOnly, expires);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Keep only closures inside a bounding box (lon_min, lat_min, lon_max, lat_max). */
    public static List<Closure> inBbox(List<Closure> all, double lonMin, double latMin,
                                       double lonMax, double latMax) {
        List<Closure> out = new ArrayList<>();
        if (all == null) return out;
        for (Closure c : all) {
            if (c.lon >= lonMin && c.lon <= lonMax && c.lat >= latMin && c.lat <= latMax) {
                out.add(c);
            }
        }
        return out;
    }
}