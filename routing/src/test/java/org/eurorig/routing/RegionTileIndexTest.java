package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import org.junit.Test;

/**
 * The shared tile tree is what lets several European countries be installed at once. These tests
 * guard the two rules that keep it safe: a border tile referenced by more than one pack must never
 * be deleted when only one of them is uninstalled, and all packs must share one continental
 * Valhalla build_id so graph data stays coherent across borders.
 */
public class RegionTileIndexTest {
    private static final String BUILD = "valhalla-eu-2026-11";

    private static RegionTileIndex.InstalledPack base(List<String> tiles) {
        return new RegionTileIndex.InstalledPack("europe-base", "Europe base map", "base", BUILD,
                "2026-11-30", 34.0, -25.0, 71.0, 45.0, tiles);
    }

    private static RegionTileIndex.InstalledPack region(String id, String name, List<String> tiles) {
        double[] bbox = switch (id) {
            case "ro" -> new double[]{43.6, 22.9, 48.2, 28.2};
            case "hu" -> new double[]{45.7, 16.1, 48.6, 22.9};
            case "at" -> new double[]{46.4, 9.5, 49.0, 17.2};
            default -> new double[]{40.0, 0.0, 50.0, 10.0};
        };
        return new RegionTileIndex.InstalledPack(id, name, "region", BUILD, "2026-11-30",
                bbox[0], bbox[1], bbox[2], bbox[3], tiles);
    }

    @Test public void sharedBorderTileSurvivesUninstallingOneNeighbor() {
        RegionTileIndex index = new RegionTileIndex();
        index.registerPack(base(List.of("0/000/000.gph", "2/000/500/100.gph")));
        index.registerPack(region("ro", "Romania", List.of("2/000/500/100.gph", "2/044/500/100.gph")));
        index.registerPack(region("hu", "Hungary", List.of("2/000/500/100.gph", "2/066/500/100.gph")));

        RegionTileIndex.UninstallPlan plan = index.planUninstall("hu");
        assertTrue("Hungary-only tile must be deleted", plan.deleteTiles.contains("2/066/500/100.gph"));
        assertTrue("border tile shared with Romania must be kept", plan.keptSharedTiles.contains("2/000/500/100.gph"));

        index.commitUninstall("hu");
        assertEquals(2, index.refCount("2/000/500/100.gph")); // base + Romania still reference it
        assertEquals(0, index.refCount("2/066/500/100.gph"));
    }

    @Test public void rejectsMismatchedBuildId() {
        RegionTileIndex index = new RegionTileIndex();
        index.registerPack(base(List.of("0/000/000.gph")));
        index.registerPack(region("ro", "Romania", List.of("2/044/500/100.gph")));

        try {
            index.registerPack(new RegionTileIndex.InstalledPack("hu", "Hungary", "region",
                    "valhalla-eu-2026-09", "2026-09-30", 45.7, 16.1, 48.6, 22.9, List.of("2/066/500/100.gph")));
            fail("A pack from a different continental build must be refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("build_id mismatch"));
        }
    }

    @Test public void cannotUninstallBaseWhileRegionsInstalled() {
        RegionTileIndex index = new RegionTileIndex();
        index.registerPack(base(List.of("0/000/000.gph")));
        index.registerPack(region("ro", "Romania", List.of("2/044/500/100.gph")));

        try {
            index.planUninstall("europe-base");
            fail("europe-base cannot be uninstalled while regional packs remain");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("europe-base"));
        }

        index.commitUninstall("ro");
        RegionTileIndex.UninstallPlan plan = index.planUninstall("europe-base"); // now allowed
        assertEquals(List.of("0/000/000.gph"), plan.deleteTiles);
        assertTrue(plan.keptSharedTiles.isEmpty());
        index.commitUninstall("europe-base");
        assertTrue(index.packs().isEmpty());
    }

    @Test public void rejectsPathTraversalTilePaths() {
        assertFalse(RegionTileIndex.isValidTilePath("../evil.gph"));
        assertFalse(RegionTileIndex.isValidTilePath("/0/000/001.gph"));
        assertFalse(RegionTileIndex.isValidTilePath("3/000/001.gph"));
        assertFalse(RegionTileIndex.isValidTilePath("2/00/500/100.gph"));       // two-digit directory is not a valid tile path
        assertFalse(RegionTileIndex.isValidTilePath("2/000/500/100.txt"));      // wrong suffix
        assertTrue(RegionTileIndex.isValidTilePath("2/000/500/100.gph"));
        assertTrue(RegionTileIndex.isValidTilePath("0/000/001.gph"));

        try {
            new RegionTileIndex.InstalledPack("ro", "Romania", "region", BUILD, "2026-11-30",
                    43.6, 22.9, 48.2, 28.2, List.of("../evil.gph"));
            fail("Invalid tile paths must be rejected at pack construction");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("../evil.gph"));
        }
    }

    @Test public void missingRegionsForPointsDetectsUninstalledTransitCountry() {
        RegionTileIndex index = new RegionTileIndex();
        index.registerPack(region("ro", "Romania", List.of("2/044/500/100.gph")));
        index.registerPack(region("at", "Austria", List.of("2/033/500/100.gph")));

        List<RegionTileIndex.RegionBbox> catalog = List.of(
                new RegionTileIndex.RegionBbox("ro", "Romania", 43.6, 22.9, 48.2, 28.2),
                new RegionTileIndex.RegionBbox("hu", "Hungary", 45.7, 16.1, 48.6, 22.9),
                new RegionTileIndex.RegionBbox("at", "Austria", 46.4, 9.5, 49.0, 17.2));

        List<double[]> route = List.of(
                new double[]{44.4, 26.1},   // Bucharest - covered by installed Romania
                new double[]{47.5, 19.0});  // Budapest - inside Hungary, which is not installed

        assertEquals(List.of("hu"), index.missingRegionsForPoints(route, catalog));
    }

    @Test public void roundTripTsvPersistence() {
        RegionTileIndex original = new RegionTileIndex();
        original.registerPack(base(List.of("0/000/000.gph", "2/000/500/100.gph")));
        original.registerPack(region("ro", "Romania", List.of("2/000/500/100.gph", "2/044/500/100.gph")));

        RegionTileIndex restored = RegionTileIndex.fromTsv(original.toTsv());

        assertEquals(original.activeBuildId(), restored.activeBuildId());
        List<RegionTileIndex.InstalledPack> before = original.packs();
        List<RegionTileIndex.InstalledPack> after = restored.packs();
        assertEquals(before.size(), after.size());
        for (int i = 0; i < before.size(); i++) {
            RegionTileIndex.InstalledPack a = before.get(i);
            RegionTileIndex.InstalledPack b = after.get(i);
            assertEquals(a.id, b.id);
            assertEquals(a.name, b.name);
            assertEquals(a.packKind, b.packKind);
            assertEquals(a.buildId, b.buildId);
            assertEquals(a.osmTimestamp, b.osmTimestamp);
            assertEquals(a.south, b.south, 1e-9);
            assertEquals(a.west, b.west, 1e-9);
            assertEquals(a.north, b.north, 1e-9);
            assertEquals(a.east, b.east, 1e-9);
            assertEquals(a.tiles, b.tiles);
        }
        for (String tile : List.of("0/000/000.gph", "2/000/500/100.gph", "2/044/500/100.gph")) {
            assertEquals(original.refCount(tile), restored.refCount(tile));
        }
    }
}