package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** MultiRegionStyleComposer: Pack v3 multi-source style composition, pure JVM. */
public class MultiRegionStyleComposerTest {

    private static final String TEMPLATE = "{\"version\":8,\"name\":\"t\",\"sources\":{\"omt\":{\"type\":\"vector\",\"tiles\":[\"__TILE_URL__\"],\"minzoom\":0,\"maxzoom\":14}},\"layers\":[{\"id\":\"bg\",\"type\":\"background\"},{\"id\":\"fields\",\"type\":\"fill\",\"source\":\"omt\"},{\"id\":\"water\",\"type\":\"fill\",\"source\":\"omt\"}]}";

    @Test
    public void singlePackCompositionReplacesTilesWithPmtilesUrl() {
        String composed = MultiRegionStyleComposer.compose(TEMPLATE,
                List.of(new MultiRegionStyleComposer.PackSource("base", "pmtiles://file:///packs/base/map.pmtiles")));
        Map<String, Object> style = object(MultiRegionStyleComposer.parseJson(composed));
        Map<String, Object> omt = object(object(style.get("sources")).get("omt"));
        assertEquals("pmtiles://file:///packs/base/map.pmtiles", omt.get("url"));
        assertFalse("tiles placeholder must be gone", omt.containsKey("tiles"));
        assertEquals("vector", omt.get("type"));
    }

    @Test
    public void multiPackCompositionClonesLayersPreservingZOrderAndSkipsBackground() {
        String template = "{\"version\":8,\"sources\":{\"omt\":{\"type\":\"vector\",\"tiles\":[\"__TILE_URL__\"]}},\"layers\":["
                + "{\"id\":\"bg\",\"type\":\"background\"},"
                + "{\"id\":\"fields\",\"type\":\"fill\",\"source\":\"omt\"},"
                + "{\"id\":\"water\",\"type\":\"fill\",\"source\":\"omt\"},"
                + "{\"id\":\"roads\",\"type\":\"line\",\"source\":\"omt\"}]}";
        String composed = MultiRegionStyleComposer.compose(template, List.of(
                new MultiRegionStyleComposer.PackSource("europe-base", "pmtiles://file:///base.pmtiles"),
                new MultiRegionStyleComposer.PackSource("ro", "pmtiles://file:///ro.pmtiles"),
                new MultiRegionStyleComposer.PackSource("hu", "pmtiles://file:///hu.pmtiles")));
        Map<String, Object> style = object(MultiRegionStyleComposer.parseJson(composed));
        Map<String, Object> sources = object(style.get("sources"));
        assertEquals("pmtiles://file:///base.pmtiles", object(sources.get("omt")).get("url"));
        assertEquals("pmtiles://file:///ro.pmtiles", object(sources.get("omt-ro")).get("url"));
        assertEquals("pmtiles://file:///hu.pmtiles", object(sources.get("omt-hu")).get("url"));

        List<Object> layers = (List<Object>) style.get("layers");
        List<String> ids = new ArrayList<>();
        for (Object item : layers) ids.add(String.valueOf(object(item).get("id")));
        // Background never duplicated; every omt layer cloned per extra pack immediately after the original.
        assertEquals(List.of("bg", "fields", "fields__ro", "fields__hu", "water", "water__ro", "water__hu",
                "roads", "roads__ro", "roads__hu"), ids);
        for (Object item : layers) {
            Map<String, Object> layer = object(item);
            String id = String.valueOf(layer.get("id"));
            if (id.endsWith("__ro")) assertEquals("omt-ro", layer.get("source"));
            if (id.endsWith("__hu")) assertEquals("omt-hu", layer.get("source"));
        }
    }

    @Test
    public void realStyleOfflineComposesCleanlyWithThreePacks() throws IOException {
        String template = Files.readString(Path.of("../app/src/main/assets/style-offline.json"));
        List<MultiRegionStyleComposer.PackSource> packs = List.of(
                new MultiRegionStyleComposer.PackSource("europe-base", "pmtiles://file:///data/europe-base/map.pmtiles"),
                new MultiRegionStyleComposer.PackSource("ro", "pmtiles://file:///data/ro/map.pmtiles"),
                new MultiRegionStyleComposer.PackSource("hu", "pmtiles://file:///data/hu/map.pmtiles"));
        String composed = MultiRegionStyleComposer.compose(template, packs);

        Map<String, Object> style = object(MultiRegionStyleComposer.parseJson(composed)); // valid JSON or the test fails here
        Map<String, Object> sources = object(style.get("sources"));
        assertEquals("pmtiles://file:///data/europe-base/map.pmtiles", object(sources.get("omt")).get("url"));
        assertEquals("pmtiles://file:///data/ro/map.pmtiles", object(sources.get("omt-ro")).get("url"));
        assertEquals("pmtiles://file:///data/hu/map.pmtiles", object(sources.get("omt-hu")).get("url"));

        List<Object> layers = (List<Object>) style.get("layers");
        int omtLayers = 0;
        for (Object item : layers) {
            Map<String, Object> layer = object(item);
            if ("omt".equals(layer.get("source"))) omtLayers++;
        }
        assertEquals(templateLayers(template).size() + 2 * omtLayers, layers.size());
        for (Object item : layers) {
            Map<String, Object> layer = object(item);
            String id = String.valueOf(layer.get("id"));
            if ("background".equals(layer.get("type"))) assertFalse("background duplicated: " + id, id.contains("__"));
            if (id.endsWith("__ro")) assertEquals("omt-ro", layer.get("source"));
            if (id.endsWith("__hu")) assertEquals("omt-hu", layer.get("source"));
        }
    }

    @Test
    public void emptySourcesReturnTemplateUnchanged() {
        assertEquals(TEMPLATE, MultiRegionStyleComposer.compose(TEMPLATE, List.of()));
        assertEquals(TEMPLATE, MultiRegionStyleComposer.compose(TEMPLATE, null));
    }

    @Test
    public void sourceIdForIndexMapsBaseAndRegions() {
        assertEquals("omt", MultiRegionStyleComposer.sourceIdForIndex(0, "europe-base"));
        assertEquals("omt-ro", MultiRegionStyleComposer.sourceIdForIndex(1, "ro"));
        assertEquals("omt-at", MultiRegionStyleComposer.sourceIdForIndex(2, "at"));
    }

    private static List<Object> templateLayers(String template) {
        return (List<Object>) object(MultiRegionStyleComposer.parseJson(template)).get("layers");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertTrue("expected a JSON object, got " + value, value instanceof Map);
        return (Map<String, Object>) value;
    }
}