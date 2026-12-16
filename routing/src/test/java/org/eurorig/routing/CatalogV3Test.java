package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import org.junit.Test;

/**
 * The catalog is the contract between Rust `eurorig-pack make-catalog` and the Android downloader.
 * These tests guard the wire schema (format 3, https URLs, exact 64-hex SHA-256, positive sizes),
 * the Russia exclusion, and the install-plan logic that keeps europe-base coherent across countries.
 */
public class CatalogV3Test {
    private static final String BUILD = "2026-12-16";

    private static String validCatalog() {
        return "{\"format\":3,\"build_id\":\"" + BUILD + "\",\"base_url\":\"https://github.com/grotefigi/EuroRig/releases/download/maps-v3-" + BUILD + "/\",\"generated_at\":\"2026-12-16T00:00:00Z\","
                + "\"base_pack\":{\"id\":\"europe-base\",\"name\":\"Europe Base\",\"url\":\"https://github.com/grotefigi/EuroRig/releases/download/maps-v3-" + BUILD + "/europe-base.eurorig3\",\"sha256\":\"" + repeat('a', 64) + "\",\"size_bytes\":12345678},"
                + "\"regions\":[{\"id\":\"ro\",\"name\":\"Romania\",\"url\":\"https://github.com/grotefigi/EuroRig/releases/download/maps-v3-" + BUILD + "/ro.eurorig3\",\"sha256\":\"" + repeat('b', 64) + "\",\"size_bytes\":23456789},"
                + "{\"id\":\"hu\",\"name\":\"Hungary\",\"url\":\"https://github.com/grotefigi/EuroRig/releases/download/maps-v3-" + BUILD + "/hu.eurorig3\",\"sha256\":\"" + repeat('c', 64) + "\",\"size_bytes\":19876543},"
                + "{\"id\":\"at\",\"name\":\"Austria\",\"url\":\"https://github.com/grotefigi/EuroRig/releases/download/maps-v3-" + BUILD + "/at.eurorig3\",\"sha256\":\"" + repeat('d', 64) + "\",\"size_bytes\":15000000}]}";
    }

    private static String repeat(char c, int times) {
        StringBuilder out = new StringBuilder(times);
        for (int i = 0; i < times; i++) out.append(c);
        return out.toString();
    }

    @Test public void parsesRustEmittedCatalogWithBaseAndRegions() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        assertEquals(3, catalog.format);
        assertEquals(BUILD, catalog.buildId);
        assertEquals("europe-base", catalog.basePack.id);
        assertTrue(catalog.basePack.isBase);
        assertEquals(3, catalog.regions.size());
        assertEquals(List.of("ro", "hu", "at"), catalog.regions.stream().map(region -> region.id).toList());
    }

    @Test public void parsesRustMakeCatalogGoldenFixtureExactKeys() {
        // Golden fixture in the exact shape emitted by Rust `eurorig-pack make-catalog`.
        String golden = "{\"format\":3,\"build_id\":\"2026-12-16\",\"base_url\":\"https://packs.eurorig.example.com/maps-v3\","
                + "\"generated_at\":\"2024-01-01T00:00:00Z\","
                + "\"base_pack\":{\"id\":\"europe-base\",\"name\":\"Europe Base\",\"url\":\"https://packs.eurorig.example.com/maps-v3/europe-base.eurorig3\",\"sha256\":\"" + repeat('a', 64) + "\",\"size_bytes\":1048576},"
                + "\"regions\":[{\"id\":\"ro\",\"name\":\"Romania\",\"url\":\"https://packs.eurorig.example.com/maps-v3/ro.eurorig3\",\"sha256\":\"" + repeat('b', 64) + "\",\"size_bytes\":524288}]}";
        CatalogV3 catalog = CatalogV3.parse(golden);
        assertEquals(3, catalog.format);
        assertEquals("2026-12-16", catalog.buildId);
        assertEquals("https://packs.eurorig.example.com/maps-v3", catalog.baseUrl);
        assertEquals("2024-01-01T00:00:00Z", catalog.generatedAt);
        assertEquals("europe-base", catalog.basePack.id);
        assertEquals("Europe Base", catalog.basePack.name);
        assertTrue(catalog.basePack.url.startsWith("https://"));
        assertEquals(repeat('a', 64), catalog.basePack.sha256);
        assertEquals(1048576L, catalog.basePack.sizeBytes);
        assertTrue(catalog.basePack.isBase);
        // regions: exactly one entry, no europe-base duplicate, no Russia.
        assertEquals(List.of("ro"), catalog.regions.stream().map(region -> region.id).toList());
        CatalogV3.PackEntry ro = catalog.regions.get(0);
        assertEquals("Romania", ro.name);
        assertEquals("https://packs.eurorig.example.com/maps-v3/ro.eurorig3", ro.url);
        assertEquals(repeat('b', 64), ro.sha256);
        assertEquals(524288L, ro.sizeBytes);
    }

    @Test public void rejectsWrongFormat() {
        try {
            CatalogV3.parse(validCatalog().replace("\"format\":3", "\"format\":2"));
            fail("A catalog with format != 3 must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("format"));
        }
    }

    @Test public void rejectsHttpUrls() {
        try {
            CatalogV3.parse(validCatalog().replace("https://github.com/grotefigi/EuroRig/releases/download/maps-v3-" + BUILD + "/ro.eurorig3", "http://mirror.example.com/ro.eurorig3"));
            fail("A region with an http:// URL must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("https"));
        }
    }

    @Test public void rejectsInvalidSha256() {
        try {
            CatalogV3.parse(validCatalog().replace(repeat('b', 64), repeat('z', 64)));
            fail("A region with a non-hex SHA-256 must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("SHA-256"));
        }
    }

    @Test public void rejectsRussiaById() {
        try {
            CatalogV3.parse(validCatalog().replace("\"id\":\"at\"", "\"id\":\"ru\""));
            fail("A region with id 'ru' must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("russia"));
        }
    }

    @Test public void rejectsRussiaByName() {
        try {
            CatalogV3.parse(validCatalog().replace("\"name\":\"Austria\"", "\"name\":\"russia\""));
            fail("A region named 'russia' must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("russia"));
        }
    }

    @Test public void installPlanForRoOnEmptyIndexIncludesBaseFirst() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        List<CatalogV3.PackEntry> plan = catalog.installPlan("ro", new RegionTileIndex());
        assertEquals(2, plan.size());
        assertEquals("europe-base", plan.get(0).id);
        assertTrue(plan.get(0).isBase);
        assertEquals("ro", plan.get(1).id);
    }

    @Test public void installPlanForHuOnIndexWithBaseAndRoOnlyReturnsHu() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        RegionTileIndex index = indexWith(BUILD, "europe-base", "ro");
        List<CatalogV3.PackEntry> plan = catalog.installPlan("hu", index);
        assertEquals(1, plan.size());
        assertEquals("hu", plan.get(0).id);
    }

    @Test public void installPlanForRoAlreadyInstalledReturnsEmpty() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        RegionTileIndex index = indexWith(BUILD, "europe-base", "ro");
        assertTrue(catalog.installPlan("ro", index).isEmpty());
    }

    @Test public void installPlanForEuropeBaseAlreadyInstalledReturnsEmpty() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        RegionTileIndex index = indexWith(BUILD, "europe-base");
        assertTrue(catalog.installPlan("europe-base", index).isEmpty());
    }

    @Test public void installPlanForUnknownRegionThrows() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        try {
            catalog.installPlan("zz", new RegionTileIndex());
            fail("An unknown region id must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("zz"));
        }
    }

    @Test public void requiresBuildMigrationWhenInstalledBuildDiffers() {
        CatalogV3 catalog = CatalogV3.parse(validCatalog());
        RegionTileIndex stale = indexWith("2026-11-30", "europe-base", "ro");
        assertTrue(catalog.requiresBuildMigration(stale));
        assertFalse(catalog.requiresBuildMigration(indexWith(BUILD, "europe-base")));
    }

    private static RegionTileIndex indexWith(String buildId, String... packIds) {
        RegionTileIndex index = new RegionTileIndex();
        for (String id : packIds) {
            boolean base = "europe-base".equals(id);
            index.registerPack(new RegionTileIndex.InstalledPack(id, base ? "Europe Base" : id.toUpperCase(),
                    base ? "base" : "region", buildId, "2026-12-16T00:00:00Z",
                    43.0, 20.0, 49.0, 27.0, List.of("0/000/000.gph")));
        }
        return index;
    }
}