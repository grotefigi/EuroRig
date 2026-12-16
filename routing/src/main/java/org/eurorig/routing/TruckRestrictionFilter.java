package org.eurorig.routing;

/**
 * Builds MapLibre GL style filter expressions for the `truck_restrictions` vector layer, so truck
 * restrictions are rendered by the GPU instead of being queried per pan. Every comparison binds to
 * the active {@link Truck}: a road is blocked exactly when the loaded truck cannot physically use it.
 */
public final class TruckRestrictionFilter {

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

    private static void appendNumericBlock(StringBuilder json, String property, double limit) {
        json.append(",[\"all\",[\">\",[\"coalesce\",[\"get\",\"").append(property).append("\"],0],0],")
                .append("[\"<\",[\"get\",\"").append(property).append("\"],")
                .append(Double.toString(limit)).append("]]");
    }
}