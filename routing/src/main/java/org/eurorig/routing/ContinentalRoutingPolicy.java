package org.eurorig.routing;

/**
 * Continental routing policy for Pack v3 multi-country trips.
 *
 * <p>Hierarchy pruning is the difference between a 2,000 km European corridor finishing in
 * seconds and a mobile OOM: it must stay ON for anything longer than a local approach, and only
 * short routes may disable it to squeeze out every last metre. Audit retries are bounded so a
 * fail-closed loop can never run forever.</p>
 */
public final class ContinentalRoutingPolicy {
    private ContinentalRoutingPolicy() {}

    /** Routes at or below this distance may disable hierarchy pruning; longer routes never do. */
    public static final double LOCAL_PRUNING_CUTOFF_METRES = 30_000.0;

    /**
     * True only for local shortest/delivery requests: {@code (SHORTEST || delivery)} AND
     * haversine distance <= {@link #LOCAL_PRUNING_CUTOFF_METRES}. Continental routes (e.g.
     * Bucharest -> Vienna, ~500 km) always keep Valhalla's hierarchy pruning on.
     */
    public static boolean shouldDisableHierarchyPruning(double startLat, double startLon,
                                                        double endLat, double endLon,
                                                        RoutingMode mode, boolean delivery) {
        return (mode == RoutingMode.SHORTEST || delivery)
                && Geo.distance(startLat, startLon, endLat, endLon) <= LOCAL_PRUNING_CUTOFF_METRES;
    }

    /** Bounded audit retries: 12 for local routes, 20 for long continental corridors. Never unbounded. */
    public static int maxAuditRetries(double directMetres) {
        return directMetres <= 100_000 ? 12 : 20;
    }

    /** One hard-limit record from a regional {@code way_rules.sqlite} sidecar (user_version 3). */
    public static final class SidecarRule {
        public final long wayId;
        public final double height, width, length, weight, axle;
        public final int maxAxles, adrTunnel, hazmatMask, lezEuro, accessKind, flags;
        public final String tagsJson, source;

        public SidecarRule(long wayId, double height, double width, double length, double weight, double axle,
                           int maxAxles, int adrTunnel, int hazmatMask, int lezEuro, int accessKind, int flags,
                           String tagsJson, String source) {
            this.wayId = wayId;
            this.height = height; this.width = width; this.length = length; this.weight = weight; this.axle = axle;
            this.maxAxles = maxAxles; this.adrTunnel = adrTunnel; this.hazmatMask = hazmatMask;
            this.lezEuro = lezEuro; this.accessKind = accessKind; this.flags = flags;
            this.tagsJson = tagsJson == null ? "" : tagsJson;
            this.source = source == null ? "" : source;
        }

        /**
         * The first physical/ADR limit this truck cannot satisfy, or null when lawful. Zero means
         * "no limit recorded"; every stated limit must be met exactly, never relaxed.
         */
        public String hardViolation(Truck truck) {
            if (height > 0 && truck.height > height) return "Height limit exceeded";
            if (width > 0 && truck.width > width) return "Width limit exceeded";
            if (length > 0 && truck.length > length) return "Length limit exceeded";
            if (weight > 0 && truck.weight > weight) return "Weight limit exceeded";
            if (axle > 0 && truck.axleWeight > axle) return "Axle load limit exceeded";
            if (maxAxles > 0 && truck.axles > maxAxles) return "Axle count limit exceeded";
            // hazmat mask: bit 1 = general hazardous goods, bit 2 = water-polluting, bit 4 = explosives.
            if (truck.hazmat && (hazmatMask & 1) != 0) return "Hazardous goods prohibited";
            if ((truck.hazardousLoad & 2) != 0 && (hazmatMask & 2) != 0) return "Water-polluting load prohibited";
            if ((truck.hazardousLoad & 4) != 0 && (hazmatMask & 4) != 0) return "Explosive load prohibited";
            // ADR tunnel categories: a truck at code >= 2 is blocked wherever the way forbids its
            // category or lower, and an unmapped (9 = unknown) category blocks any ADR load.
            if (truck.tunnelCode >= 2) {
                if (adrTunnel == 9) return "ADR tunnel category is not mapped for this load";
                if (adrTunnel >= 2 && adrTunnel <= truck.tunnelCode) return "ADR tunnel category prohibited for this load";
            }
            // Low Emission Zones: an unknown emission class fails any active zone, fail-closed.
            if (lezEuro > 0 && !truck.meetsEmissionZone(lezEuro)) return "Low Emission Zone requires Euro " + lezEuro;
            return null;
        }
    }
}