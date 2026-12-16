package org.eurorig.app;

import java.io.File;
import java.util.List;
import org.eurorig.routing.Truck;
import org.eurorig.routing.TruckRestrictionFilter;
import org.maplibre.android.style.expressions.Expression;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.PropertyFactory;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.android.maps.Style;

/**
 * Attaches every installed Pack v3 `.pmtiles` archive to the map as a native `pmtiles://file://`
 * source, and renders truck restrictions on the GPU from the `truck_restrictions` vector layer.
 * The base pack (europe-base) is mounted first; each installed region follows with its own source
 * id so borders render seamlessly without any loopback server.
 */
final class MultiRegionMapSources {

    private static final String SOURCE_PREFIX = "eurorig-pmtiles-";
    private static final String BLOCKED_PREFIX = "eurorig-truck-blocked-";
    private static final String UNCERTAIN_PREFIX = "eurorig-truck-uncertain-";
    private static final String RESTRICTION_LAYER = "truck_restrictions";

    private MultiRegionMapSources() {}

    /** Native pmtiles URIs for every installed pack, base first. */
    static List<String> sourceUrls(RegionStore store) {
        return store.installedPmtilesFiles().stream()
                .map(file -> TruckRestrictionFilter.pmtilesUri(file.getAbsolutePath()))
                .toList();
    }

    /** The first installed pmtiles URI (europe-base preferred), or null when nothing is installed. */
    static String basePmtilesUrl(RegionStore store) {
        List<String> urls = sourceUrls(store);
        return urls.isEmpty() ? null : urls.get(0);
    }

    /** Mounts every installed pack beyond the base and adds GPU truck-restriction layers per pack. */
    static void applyRegionalSources(Style style, RegionStore store, Truck truck, boolean night) {
        List<File> files = store.installedPmtilesFiles();
        for (int i = 1; i < files.size(); i++) {
            File file = files.get(i);
            String id = packId(file);
            if (style.getSourceAs(SOURCE_PREFIX + id) == null)
                style.addSource(new VectorSource(SOURCE_PREFIX + id, TruckRestrictionFilter.pmtilesUri(file.getAbsolutePath())));
            addRestrictionLayers(style, id, truck, night);
        }
    }

    /** Rebinds the blocked-road filter to a new truck profile without rebuilding the whole style. */
    static void updateTruckFilter(Style style, Truck truck) {
        for (org.maplibre.android.style.layers.Layer layer : style.getLayers()) {
            if (layer instanceof LineLayer && layer.getId().startsWith(BLOCKED_PREFIX))
                ((LineLayer) layer).setFilter(Expression.raw(TruckRestrictionFilter.blockedFilterJson(truck)));
        }
    }

    private static void addRestrictionLayers(Style style, String id, Truck truck, boolean night) {
        if (style.getLayer(BLOCKED_PREFIX + id) == null)
            style.addLayer(new LineLayer(BLOCKED_PREFIX + id, SOURCE_PREFIX + id)
                    .withProperties(PropertyFactory.lineColor("#D32F2F"), PropertyFactory.lineWidth(4f))
                    .withFilter(Expression.raw(TruckRestrictionFilter.blockedFilterJson(truck))));
        if (style.getLayer(UNCERTAIN_PREFIX + id) == null)
            style.addLayer(new LineLayer(UNCERTAIN_PREFIX + id, SOURCE_PREFIX + id)
                    .withProperties(PropertyFactory.lineColor("#F57C00"), PropertyFactory.lineWidth(3f))
                    .withFilter(Expression.raw(TruckRestrictionFilter.uncertainFilterJson())));
    }

    private static String packId(File pmtilesFile) {
        File parent = pmtilesFile.getParentFile();
        return parent != null ? parent.getName() : "unknown";
    }
}