package org.eurorig.app;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.eurorig.routing.MultiRegionStyleComposer;
import org.eurorig.routing.Truck;
import org.eurorig.routing.TruckRestrictionFilter;
import org.maplibre.android.style.expressions.Expression;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.PropertyFactory;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.android.maps.Style;

/**
 * Attaches every installed Pack v3 `.pmtiles` archive to the map as a native `pmtiles://file://`
 * source, and renders truck restrictions on the GPU from the `truck_restrictions` vector layer.
 * The base pack (europe-base) is mounted first under the composed "omt" source id; each installed
 * region follows with its own "omt-<id>" source so borders render seamlessly without any loopback
 * server. Truck POIs (parking, fuel, rest, weighbridges, border crossings) are drawn as color-coded
 * circles bound to the `truck_poi` vector layer of the same pack.
 */
final class MultiRegionMapSources {

    /** Vector layer names inside every regional map.pmtiles archive. */
    static final String SOURCE_LAYER_RESTRICTIONS = "truck_restrictions";
    static final String SOURCE_LAYER_TRUCK_POI = "truck_poi";

    private static final String BLOCKED_PREFIX = TruckRestrictionFilter.LAYER_RESTRICTIONS_BLOCKED + "-";
    private static final String UNCERTAIN_PREFIX = TruckRestrictionFilter.LAYER_RESTRICTIONS_UNCERTAIN + "-";
    private static final String POI_PREFIX = TruckRestrictionFilter.LAYER_TRUCK_POI + "-";

    private MultiRegionMapSources() {}

    /** Native pmtiles URIs for every installed pack, base first. */
    static List<String> sourceUrls(RegionStore store) {
        return store.installedPmtilesFiles().stream()
                .map(file -> TruckRestrictionFilter.pmtilesUri(file.getAbsolutePath()))
                .collect(java.util.stream.Collectors.toList());
    }

    /** The first installed pmtiles URI (europe-base preferred), or null when nothing is installed. */
    static String basePmtilesUrl(RegionStore store) {
        List<String> urls = sourceUrls(store);
        return urls.isEmpty() ? null : urls.get(0);
    }

    /** Pack id + native pmtiles URI for every installed pack, base first — the input to MultiRegionStyleComposer. */
    static List<MultiRegionStyleComposer.PackSource> packSources(RegionStore store) {
        List<MultiRegionStyleComposer.PackSource> sources = new ArrayList<>();
        for (File file : store.installedPmtilesFiles())
            sources.add(new MultiRegionStyleComposer.PackSource(packId(file), TruckRestrictionFilter.pmtilesUri(file.getAbsolutePath())));
        return sources;
    }

    /** Mounts every installed pack on its composed source id and adds GPU truck-restriction and truck-POI layers per pack. */
    static void applyRegionalSources(Style style, RegionStore store, Truck truck, boolean night) {
        List<File> files = store.installedPmtilesFiles();
        for (int i = 0; i < files.size(); i++) {
            File file = files.get(i);
            String id = packId(file);
            String sourceId = MultiRegionStyleComposer.sourceIdForIndex(i, id);
            if (style.getSourceAs(sourceId) == null)
                style.addSource(new VectorSource(sourceId, TruckRestrictionFilter.pmtilesUri(file.getAbsolutePath())));
            addRestrictionLayers(style, id, sourceId, truck, night);
            addTruckPoiLayer(style, id, sourceId);
        }
    }

    /** Rebinds the blocked-road filter to a new truck profile without rebuilding the whole style. */
    static void updateTruckFilter(Style style, Truck truck) {
        for (org.maplibre.android.style.layers.Layer layer : style.getLayers()) {
            if (layer instanceof LineLayer && layer.getId().startsWith(BLOCKED_PREFIX))
                ((LineLayer) layer).setFilter(Expression.raw(TruckRestrictionFilter.blockedFilterJson(truck)));
        }
    }

    /** Shows or hides every installed pack's truck_poi circles without touching the style sources. */
    static void setTruckPoiVisible(Style style, boolean visible) {
        String state = visible ? org.maplibre.android.style.layers.Property.VISIBLE : org.maplibre.android.style.layers.Property.NONE;
        for (org.maplibre.android.style.layers.Layer layer : style.getLayers())
            if (layer.getId().startsWith(POI_PREFIX))
                layer.setProperties(PropertyFactory.visibility(state));
    }

    private static void addRestrictionLayers(Style style, String id, String sourceId, Truck truck, boolean night) {
        if (style.getLayer(BLOCKED_PREFIX + id) == null)
            style.addLayer(new LineLayer(BLOCKED_PREFIX + id, sourceId)
                    .withSourceLayer(SOURCE_LAYER_RESTRICTIONS)
                    .withProperties(PropertyFactory.lineColor("#D32F2F"), PropertyFactory.lineWidth(4f))
                    .withFilter(Expression.raw(TruckRestrictionFilter.blockedFilterJson(truck))));
        if (style.getLayer(UNCERTAIN_PREFIX + id) == null)
            style.addLayer(new LineLayer(UNCERTAIN_PREFIX + id, sourceId)
                    .withSourceLayer(SOURCE_LAYER_RESTRICTIONS)
                    .withProperties(PropertyFactory.lineColor("#F57C00"), PropertyFactory.lineWidth(3f))
                    .withFilter(Expression.raw(TruckRestrictionFilter.uncertainFilterJson())));
    }

    /** GPU-rendered truck POI circles, color-coded per category by a MapLibre match expression. */
    private static void addTruckPoiLayer(Style style, String id, String sourceId) {
        if (style.getLayer(POI_PREFIX + id) != null) return;
        style.addLayer(new CircleLayer(POI_PREFIX + id, sourceId)
                .withSourceLayer(SOURCE_LAYER_TRUCK_POI)
                .withProperties(
                        PropertyFactory.circleColor(Expression.match(
                                Expression.get("category"),
                                Expression.literal("parking"), Expression.literal(TruckRestrictionFilter.COLOR_PARKING),
                                Expression.literal("fuel"), Expression.literal(TruckRestrictionFilter.COLOR_FUEL),
                                Expression.literal("rest"), Expression.literal(TruckRestrictionFilter.COLOR_REST),
                                Expression.literal("weighbridge"), Expression.literal(TruckRestrictionFilter.COLOR_WEIGH),
                                Expression.literal("border"), Expression.literal(TruckRestrictionFilter.COLOR_BORDER),
                                Expression.literal("#757575"))),
                        PropertyFactory.circleRadius(6f)));
    }

    private static String packId(File pmtilesFile) {
        File parent = pmtilesFile.getParentFile();
        return parent != null ? parent.getName() : "unknown";
    }
}