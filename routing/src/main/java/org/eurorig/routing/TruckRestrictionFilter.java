package org.eurorig.routing;

import java.util.TreeSet;

/**
 * Builds MapLibre GL style filter expressions for the `truck_restrictions` vector layer, so truck
 * restrictions are rendered by the GPU instead of being queried per pan. Every comparison binds to
 * the active {@link Truck}: a road is blocked exactly when the loaded truck cannot physically use it.
 */
public final class TruckRestrictionFilter {

    /** Shared layer ids: every installed pack renders under these prefixes, so refresh hooks are pack-order independent. */
    public static final String LAYER_RESTRICTIONS_BLOCKED = "truck-restrictions-blocked";
    public static final String LAYER_RESTRICTIONS_UNCERTAIN = "truck-restrictions-uncertain";
    public static final String LAYER_TRUCK_POI = "truck-poi";

    /** GPU paint colors for the truck_poi categories. */
    public static final String COLOR_PARKING = "#2E7D32";
    public static final String COLOR_FUEL = "#1565C0";
    public static final String COLOR_REST = "#6A1B9A";
    public static final String COLOR_WEIGH = "#EF6C00";
    public static final String COLOR_BORDER = "#C62828";

    private TruckRestrictionFilter() {}

    /** MapLibre filter matching every feature this truck is forbidden on, or must be cautious about. */
    public static String blockedFilterJson(Truck truck) {
        StringBuilder json = new StringBuilder("[\"any\",");
        json.append("[\"==\",[\"get\",\"hgv\"],\"no\"]");
        appendNumericBlock(json, "maxheight", truck.height);
        appendNumericBlock(json, "maxwidth", truck.width);
        appendNumericBlock(json, "maxlength", truck.length);
        appendNumericBlock(json, "maxweight", truck.weight);
        appendNumericBlock(json, "maxaxleload", truck.axleWeight);
        if (truck.hazmat) json.append(",[\"==\",[\"get\",\"hazmat\"],\"no\"]");
        if (truck.tunnelCode >= 2)
            json.append(",[\"all\",[\">=\",[\"coalesce\",[\"get\",\"adr_tunnel\"],0],2],[\"<=\",[\"get\",\"adr_tunnel\"],")
                    .append(truck.tunnelCode).append("]]");
        return json.append("]").toString();
    }

    /** MapLibre filter matching features the audit itself could not verify for this truck. */
    public static String uncertainFilterJson() {
        return "[\"==\",[\"coalesce\",[\"get\",\"uncertain\"],false],true]";
    }

    /** Native `pmtiles://` URI MapLibre 11.8+ reads directly from disk, with no loopback server. */
    public static String pmtilesUri(String absolutePath) {
        String path = absolutePath.replace('\\', '/');
        return "pmtiles://file://" + (path.startsWith("/") ? path : "/" + path);
    }

    /**
     * MapLibre filter matching truck_poi features whose category is in the requested set. Categories
     * are sorted so the JSON is deterministic regardless of the caller's Set implementation; an empty
     * or null set matches nothing instead of producing an invalid empty `any` clause.
     */
    public static String truckPoiFilterJson(java.util.Set<String> categories) {
        TreeSet<String> sorted = new TreeSet<>();
        if (categories != null)
            for (String category : categories)
                if (category != null && !category.isEmpty()) sorted.add(category);
        if (sorted.isEmpty()) return "[\"==\",[\"get\",\"category\"],\"__none__\"]";
        StringBuilder json = new StringBuilder("[\"any\",");
        boolean first = true;
        for (String category : sorted) {
            if (!first) json.append(",");
            json.append("[\"==\",[\"get\",\"category\"],\"").append(escape(category)).append("\"]");
            first = false;
        }
        return json.append("]").toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void appendNumericBlock(StringBuilder json, String property, double limit) {
        json.append(",[\"all\",[\">\",[\"coalesce\",[\"get\",\"").append(property).append("\"],0],0],")
                .append("[\"<\",[\"get\",\"").append(property).append("\"],")
                .append(Double.toString(limit)).append("]]");
    }
}