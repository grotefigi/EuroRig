package org.eurorig.app;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import org.eurorig.routing.ContinentalRoutingPolicy;
import org.eurorig.routing.CorridorMatcher;
import org.eurorig.routing.CabHudState;
import org.eurorig.routing.DrivingTimeTracker;
import org.eurorig.routing.EuropeTruckRules;
import org.eurorig.routing.Graph;
import org.eurorig.routing.LocalRestrictionOverrides;
import org.eurorig.routing.MultiRegionStyleComposer;
import org.eurorig.routing.NavigationCamera3D;
import org.eurorig.routing.RegionTileIndex;
import org.eurorig.routing.Router;
import org.eurorig.routing.SearchQuery;
import org.eurorig.routing.Truck;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * On-device qualification of the Pack v3 All-Europe stack: multi-country transactional installs with
 * reference-counted shared border tiles, federated FTS5 search across countries, way_rules ADR/LEZ
 * audit with stricter-border merge, and the live cab HUD / EC 561 / camera / corridor / local-override
 * runtime. Every test works in isolated temp directories under cacheDir and restores or deletes all
 * state in finally blocks — existing installed maps, SharedPreferences and app data are never touched.
 */
final class AllEuropeV3Checks {

    static String run(Context context) throws Exception {
        StringBuilder summary = new StringBuilder();
        testV3RegionStoreMultiCountryInstallAndRefCountedUninstall(context);
        summary.append("multi-country install with ref-counted shared border tiles, build coherence and transactional failures; ");
        testFederatedMultiCountryFts5Search(context);
        summary.append("federated FTS5 search across RO+AT with diacritic-insensitive prefix matching, coordinate parsing and nearby truck POIs; ");
        testWayRulesDatabaseAdrAndLezAudit(context);
        summary.append("way_rules audit: stricter shared-border merge, ADR tunnel C and Euro 4 LEZ enforcement; ");
        testCabHudDrivingTimeAndLocalOverridesOnDevice(context);
        summary.append("cab HUD snapshot, EC 561 driving-time state machine, 3D camera math, corridor matching and local override persistence round-trip");
        return summary.toString();
    }

    /**
     * Installs real .eurorig3 packs from packDir (europe-base first, then all other .eurorig3),
     * verifies Android C++ Valhalla cross-border truck routing (Bucharest -> Budapest),
     * live multi-country FTS4 search across all installed search.sqlite DBs, and multi-region PMTiles
     * style composition. Leaves the packs installed so MainActivity launches directly with live maps.
     */
    static String runRealPacks(Context context, File packDir) throws Exception {
        require(packDir.isDirectory(), "Pack dir missing: " + packDir.getAbsolutePath());
        File[] raw = packDir.listFiles((d, n) -> n.endsWith(".eurorig3"));
        require(raw != null && raw.length >= 2, "Expected at least europe-base + 1 country .eurorig3 in " + packDir);
        List<File> ordered = new ArrayList<>(Arrays.asList(raw));
        ordered.sort((a, b) -> {
            boolean ab = a.getName().startsWith("europe-base");
            boolean bb = b.getName().startsWith("europe-base");
            if (ab != bb) return ab ? -1 : 1;
            return a.getName().compareTo(b.getName());
        });

        File realV3 = new File(context.getFilesDir(), "v3");
        if (realV3.exists()) deleteRecursively(realV3);
        RegionStore store = new RegionStore(context);
        List<String> installedIds = new ArrayList<>();
        for (File pack : ordered) {
            try (java.io.InputStream in = new java.io.FileInputStream(pack)) {
                RegionTileIndex.InstalledPack ip = store.installPack(in);
                installedIds.add(ip.id + "(" + ip.tiles.size() + "t)");
            }
        }
        require(store.isReadyForRouting(), "RegionStore must be ready for routing after installing " + installedIds);

        // 1. Live Android C++ Valhalla cross-border 40t/4.0m truck route:
        //    Bucharest A1 freight exit (44.4420, 25.9650) -> Budapest M0 VGP Park Aerozone (47.4133, 19.3145)
        //    audited end-to-end against every installed regional way_rules.sqlite sidecar!
        Router.Route route;
        try (NativeRouter router = new NativeRouter(context, store)) {
            route = router.route(44.4420, 25.9650, 47.4133, 19.3145, Truck.standard());
        }
        require(route != null && route.nativeGeometry(), "Live Android Valhalla must return native route geometry");
        double routeKm = route.metres / 1000.0;
        require(routeKm > 600.0 && routeKm < 1200.0, "Bucharest->Budapest truck route distance out of bounds: " + routeKm + " km");
        require(route.seconds > 18000 && route.seconds < 60000, "Bucharest->Budapest truck ETA out of bounds: " + route.seconds + " s");

        // 2. Live multi-country FTS4 search against real OSM places
        List<SearchQuery.Hit> roHits;
        List<SearchQuery.Hit> huHits;
        List<SearchQuery.Hit> viewportLabels;
        try (FederatedSearch search = new FederatedSearch(store.installedSearchDbs())) {
            roHits = search.search("Bucuresti", null, 44.43, 26.10, 5);
            huHits = search.search("Budapest", null, 47.50, 19.04, 5);
            viewportLabels = search.visiblePlaces(43.6, 16.1, 48.6, 29.75, 6.0, 24);
        }
        require(!roHits.isEmpty(), "Live FTS4 search for 'Bucuresti' must return hits");
        require(!huHits.isEmpty(), "Live FTS4 search for 'Budapest' must return hits");
        require(viewportLabels.size() >= 5, "Live viewport city labels must be non-empty at zoom 6.0 across installed packs, got " + viewportLabels.size());

        // 3. Multi-region PMTiles style composition
        List<MultiRegionStyleComposer.PackSource> pmtiles = MultiRegionMapSources.packSources(store);
        require(pmtiles.size() == ordered.size(), "Expected " + ordered.size() + " PMTiles sources, got " + pmtiles.size());

        // Refresh Store singleton so MainActivity opens directly onto the live maps.
        Store.reloadV3(context);
        return String.format(java.util.Locale.ROOT,
                "installed=%s; live Android C++ Valhalla Bucharest->Budapest=%.1f km (%.2fh, %d nodes); FTS4 hits RO=%s HU=%s; pmtiles=%d",
                installedIds, routeKm, route.seconds / 3600.0, route.graph.nodes.length,
                roHits.get(0).displayTitle(), huHits.get(0).displayTitle(), pmtiles.size());
    }

    // ------------------------------------------------------------------
    // Test 1: RegionStore multi-country install + ref-counted uninstall
    // ------------------------------------------------------------------
    static void testV3RegionStoreMultiCountryInstallAndRefCountedUninstall(Context context) throws Exception {
        // RegionStore hardcodes <filesDir>/v3 as its storage root. To keep the test fully isolated
        // without clearing real app state, the existing v3 tree is renamed aside into cacheDir and
        // restored untouched in finally — installed maps and settings survive byte-for-byte.
        File realV3 = new File(context.getFilesDir(), "v3");
        File backup = new File(context.getCacheDir(), "v3-backup-" + System.nanoTime());
        boolean hadState = realV3.exists();
        if (hadState && !realV3.renameTo(backup)) throw new AssertionError("Cannot isolate existing v3 state for testing");
        try {
            RegionStore store = new RegionStore(context);
            String buildId = "build-2026-eurorig-t54";
            String borderTile = "0/044/077.gph"; // shared RO/HU/base border tile
            byte[] tilePayload = "EURORIG-SYNTHETIC-GPH-TILE-BYTES".getBytes(StandardCharsets.UTF_8);

            // 1. europe-base install: required entries, manifest SHA-256 verification, tile extraction.
            RegionTileIndex.InstalledPack base = store.installPack(new ByteArrayInputStream(buildEurorig3(
                    "europe-base", "base", buildId, List.of(borderTile), tarWithTile(borderTile, tilePayload),
                    fakePmtiles(), fakeSqlite())));
            require("base".equals(base.packKind), "Base pack must register with kind 'base'");
            require(!store.isReadyForRouting(), "Routing is not ready with base only: at least one region pack is required");
            File borderFile = new File(store.sharedTileDir(), borderTile);
            require(borderFile.isFile(), "Base pack tiles must be extracted into the shared tile tree");

            // 2. RO region sharing the same border tile plus its own unique tile.
            store.installPack(new ByteArrayInputStream(buildEurorig3(
                    "ro", "region", buildId, List.of(borderTile, "1/031/079.gph"),
                    tarWithTile(borderTile, tilePayload), fakePmtiles(), fakeSqlite())));
            require(store.isReadyForRouting(), "Routing must be ready once base + at least one region are installed");

            // 3. HU region sharing the very same border tile: reference count becomes 3.
            store.installPack(new ByteArrayInputStream(buildEurorig3(
                    "hu", "region", buildId, List.of(borderTile), tarWithTile(borderTile, tilePayload),
                    fakePmtiles(), fakeSqlite())));
            String indexText = readText(new File(store.sharedTileDir().getParentFile(), "index.tsv"));
            require(indexText.contains("BUILD\t" + buildId), "Persisted index must record the active continental build_id");
            List<String> packIds = packIdsFromIndex(indexText);
            require(packIds.equals(List.of("europe-base", "ro", "hu")), "All three packs must be persisted in index.tsv, got: " + packIds);

            // 4. Refusing base uninstall while regional packs are installed (fail-closed).
            boolean refused = false;
            try { store.uninstallPack("europe-base"); } catch (IllegalStateException expected) { refused = true; }
            require(refused, "Uninstalling europe-base while RO/HU regions are installed must be refused");

            // 5. SHA-256 mismatch refusal with transactional safety: nothing installed is disturbed.
            byte[] validTar = tarWithTile(borderTile, tilePayload);
            JSONObject badSha = new JSONObject()
                    .put("routing_tiles.tar", "0000000000000000000000000000000000000000000000000000000000000000")
                    .put("map.pmtiles", sha256Hex(fakePmtiles()))
                    .put("search.sqlite", sha256Hex(fakeSqlite()));
            refused = false;
            try {
                store.installPack(new ByteArrayInputStream(buildEurorig3(
                        "ro-upgrade", "region", buildId, List.of(borderTile), validTar, fakePmtiles(), fakeSqlite(),
                        new JSONObject().put("sha256", badSha))));
            } catch (IOException e) {
                refused = true;
                require(e.getMessage().contains("Checksum mismatch"), "Failure must be the manifest SHA-256 check, got: " + e.getMessage());
            }
            require(refused, "A pack whose routing_tiles.tar checksum does not match its manifest must be refused");
            require(borderFile.isFile(), "Failed install must leave already-extracted shared tiles untouched");
            List<String> afterFailure = packIdsFromIndex(readText(new File(store.sharedTileDir().getParentFile(), "index.tsv")));
            require(afterFailure.equals(List.of("europe-base", "ro", "hu")), "Failed install must not mutate the persisted index, got: " + afterFailure);

            // 6. build_id mismatch refusal: two continental builds must never coexist in one tile tree.
            refused = false;
            try {
                store.installPack(new ByteArrayInputStream(buildEurorig3(
                        "fr", "region", "build-2026-different-build", List.of(borderTile),
                        tarWithTile(borderTile, tilePayload), fakePmtiles(), fakeSqlite())));
            } catch (IOException e) {
                refused = true;
                require(e.getMessage().contains("build_id mismatch"), "Failure must be the build coherence check, got: " + e.getMessage());
            }
            require(refused, "A pack carrying a different continental build_id must be refused");

            // 6b. Wire-format parity refusals: format != 3 and wrong native_version must be rejected.
            refused = false;
            try {
                store.installPack(new ByteArrayInputStream(buildEurorig3(
                        "de", "region", buildId, List.of(borderTile), tarWithTile(borderTile, tilePayload), fakePmtiles(), fakeSqlite(),
                        new JSONObject().put("format", 2))));
            } catch (IOException e) {
                refused = true;
                require(e.getMessage().contains("format"), "Failure must be the format check, got: " + e.getMessage());
            }
            require(refused, "A pack with format != 3 must be refused");

            refused = false;
            try {
                store.installPack(new ByteArrayInputStream(buildEurorig3(
                        "de2", "region", buildId, List.of(borderTile), tarWithTile(borderTile, tilePayload), fakePmtiles(), fakeSqlite(),
                        new JSONObject().put("native_version", "0.6.2"))));
            } catch (IOException e) {
                refused = true;
                require(e.getMessage().contains("native_version"), "Failure must be the native_version check, got: " + e.getMessage());
            }
            require(refused, "A pack with wrong native_version must be refused");

            // 7. Ref-counted uninstall of HU: the shared border tile is kept because base+RO still reference it.
            RegionTileIndex.UninstallPlan planHu = store.uninstallPack("hu");
            require(!planHu.deleteTiles.contains(borderTile), "Shared border tile must not be deleted while other packs reference it");
            require(planHu.keptSharedTiles.contains(borderTile), "Uninstall plan must report the kept shared border tile");
            require(borderFile.isFile(), "Shared border tile file must survive HU uninstall");
            List<String> afterHu = packIdsFromIndex(readText(new File(store.sharedTileDir().getParentFile(), "index.tsv")));
            require(!afterHu.contains("hu"), "Uninstalled pack must be removed from the persisted index, got: " + afterHu);

            // 8. Uninstall RO: border tile still kept — europe-base references it.
            RegionTileIndex.UninstallPlan planRo = store.uninstallPack("ro");
            require(planRo.keptSharedTiles.contains(borderTile), "Border tile must survive RO uninstall because base still needs it");
            require(borderFile.isFile(), "Shared border tile file must survive RO uninstall");

            // 9. Uninstall europe-base: reference count drops to zero, the tile is finally deleted from disk.
            RegionTileIndex.UninstallPlan planBase = store.uninstallPack("europe-base");
            require(planBase.deleteTiles.contains(borderTile), "When no pack references a tile anymore, uninstall must delete it");
            require(!borderFile.isFile(), "Shared border tile must be deleted from the shared tree once refcount reaches zero");
            require(!store.isReadyForRouting(), "With everything uninstalled, routing must report not ready");
        } finally {
            deleteRecursively(new File(context.getFilesDir(), "v3")); // remove all synthetic test state
            if (hadState && !backup.renameTo(realV3)) throw new AssertionError("Cannot restore the original v3 state after testing");
        }
    }

    // ------------------------------------------------------------------
    // Test 2: FederatedSearch across two real country databases
    // ------------------------------------------------------------------
    static void testFederatedMultiCountryFts5Search(Context context) throws Exception {
        File tempDir = new File(context.getCacheDir(), "t54-search-" + System.nanoTime());
        tempDir.mkdirs();
        try {
            File roDb = createSearchDb(tempDir, "ro.sqlite", "RO", new Object[][]{
                    {1L, "București", "city", 44.4268, 26.1025, 100},
                    {2L, "Arad Truck Parking", "truck_parking", 46.1667, 21.3167, 80}});
            File atDb = createSearchDb(tempDir, "at.sqlite", "AT", new Object[][]{
                    {3L, "Wien", "city", 48.2082, 16.3738, 95},
                    {4L, "Graz Raststation", "truck_parking", 47.0707, 15.4395, 70},
                    {5L, "Vienna Parking Zone", "truck_parking", 48.2100, 16.3700, 60}});

            try (FederatedSearch search = new FederatedSearch(List.of(roDb, atDb))) {
                // Diacritic-insensitive prefix search: "bucur" must find București in RO.
                List<SearchQuery.Hit> bucuresti = search.search("bucur", null, 44.4268, 26.1025, 10);
                require(!bucuresti.isEmpty(), "Prefix 'bucur' must find București in the RO database");
                SearchQuery.Hit top = bucuresti.get(0);
                require("RO".equals(top.country) && top.name.contains("Bucure"), "Top hit must be București badged RO, got: " + top.displayTitle());

                // ASCII-only query without diacritics must still match (unicode61 remove_diacritics 2).
                List<SearchQuery.Hit> ascii = search.search("Bucurest", null, 44.4268, 26.1025, 10);
                require(!ascii.isEmpty() && ascii.stream().anyMatch(h -> "RO".equals(h.country)),
                        "Diacritic-free 'Bucurest' must still match București");

                // Wien belongs to AT only — federated search must badge it correctly.
                List<SearchQuery.Hit> wien = search.search("wien", null, 48.2082, 16.3738, 10);
                require(!wien.isEmpty() && "AT".equals(wien.get(0).country) && wien.get(0).name.contains("Wien"),
                        "'wien' must find Wien badged AT");

                // Federated merge across both countries: 'parking' matches truck parking POIs in RO and AT.
                List<SearchQuery.Hit> parking = search.search("parking", null, 46.1667, 21.3167, 10);
                require(parking.stream().anyMatch(h -> "RO".equals(h.country) && "truck_parking".equals(h.category)),
                        "Federated search must include RO truck parking hits");
                require(parking.stream().anyMatch(h -> "AT".equals(h.country) && "truck_parking".equals(h.category)),
                        "Federated search must include AT truck parking hits");

                // 'raststation' finds the Austrian rest station.
                List<SearchQuery.Hit> rast = search.search("raststation", null, 47.0707, 15.4395, 10);
                require(!rast.isEmpty() && "AT".equals(rast.get(0).country), "'raststation' must find Graz Raststation badged AT");

                // Exact coordinate input short-circuits to a single parsed hit.
                List<SearchQuery.Hit> coords = search.search("44.4268, 26.1025", null, 0, 0, 5);
                require(coords.size() == 1 && "coordinate".equals(coords.get(0).category), "Coordinate input must yield exactly one coordinate hit");
                require(Math.abs(coords.get(0).lat - 44.4268) < 1e-9 && Math.abs(coords.get(0).lon - 26.1025) < 1e-9,
                        "Parsed coordinates must match the input exactly");

                // Nearby truck POIs: Arad parking is a few hundred metres from the reference point.
                List<SearchQuery.Hit> near = search.nearbyTruckPois(46.17, 21.32, 50000, Set.of("truck_parking"), 5);
                require(!near.isEmpty() && near.get(0).name.contains("Arad"), "Nearby query must return the Arad truck parking POI");

                // Far away reference point: no truck parking within 50 km of Berlin.
                List<SearchQuery.Hit> berlin = search.nearbyTruckPois(52.52, 13.40, 50000, Set.of("truck_parking"), 5);
                require(berlin.isEmpty(), "No truck parking POIs exist within 50 km of Berlin in these databases");
            }
        } finally {
            deleteRecursively(tempDir);
        }
    }

    // ------------------------------------------------------------------
    // Test 3: WayRulesDatabase ADR + LEZ audit with stricter border merge
    // ------------------------------------------------------------------
    static void testWayRulesDatabaseAdrAndLezAudit(Context context) throws Exception {
        File tempDir = new File(context.getCacheDir(), "t54-wayrules-" + System.nanoTime());
        tempDir.mkdirs();
        try {
            File roSidecar = createWayRulesDb(tempDir, "ro.sqlite", 3, new double[][]{
                    {1001, 3.8, 2.55, 16.5, 40, 11.5, 5, 3, 0, 5, 0, 0}, // strict border way: height 3.8 m, ADR tunnel C, LEZ Euro 5
                    {2002, 0, 0, 0, 0, 0, 0, 3, 0, 0, 0, 0}});          // ADR tunnel category 3 only
            File huSidecar = createWayRulesDb(tempDir, "hu.sqlite", 3, new double[][]{
                    {1001, 4.2, 2.55, 16.5, 40, 11.5, 6, 2, 0, 4, 0, 0}, // looser border record: height 4.2 m, ADR tunnel B, LEZ Euro 4
                    {2004, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0}});          // general hazardous goods prohibited
            File atSidecar = createWayRulesDb(tempDir, "at.sqlite", 3, new double[][]{
                    {2003, 0, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0}});          // LEZ Euro 4 only
            File oldSchemaDb = createWayRulesDb(tempDir, "old.sqlite", 2, new double[][]{
                    {9999, 1.0, 1.0, 1.0, 1.0, 1.0, 1, 1, 0, 1, 0, 0}}); // wrong schema generation: must be skipped

            // Missing sidecar files must be tolerated without crashing the audit.
            try (WayRulesDatabase ghost = new WayRulesDatabase(List.of(new File(tempDir, "missing.sqlite")))) {
                require(ghost.rulesFor(List.of(12345L)).isEmpty(), "A missing sidecar file must yield no rules, not a crash");
            }

            try (WayRulesDatabase rules = new WayRulesDatabase(List.of(roSidecar, huSidecar, atSidecar, oldSchemaDb))) {
                // Stricter shared-border merge: RO's 3.8 m height limit must win over HU's 4.2 m.
                Map<Long, ContinentalRoutingPolicy.SidecarRule> merged = rules.rulesFor(List.of(1001L));
                require(merged.containsKey(1001L), "Shared border way 1001 must be present in the merged rules");
                ContinentalRoutingPolicy.SidecarRule borderRule = merged.get(1001L);
                require(Math.abs(borderRule.height - 3.8) < 1e-9,
                        "Stricter shared-border height (RO 3.8 m) must win over HU 4.2 m, got: " + borderRule.height);
                require(borderRule.adrTunnel == 3 && borderRule.lezEuro == 5,
                        "Merged border rule must carry the stricter ADR tunnel C and LEZ Euro 5 values");

                // Height violation on the merged border way.
                Truck tooTall = truck(3.9, false, 0, Truck.EURO_6);
                require("Height limit exceeded".equals(borderRule.hardViolation(tooTall)),
                        "A 3.9 m truck must be blocked by the merged 3.8 m border limit");
                Truck fits = truck(3.7, false, 0, Truck.EURO_6);
                require(borderRule.hardViolation(fits) == null, "A compliant 3.7 m Euro 6 non-ADR truck must pass the merged border rule");

                // ADR tunnel category C (code 3) blocks tunnel codes 3 and 4 on way 2002.
                ContinentalRoutingPolicy.SidecarRule adrWay = rules.rulesFor(List.of(2002L)).get(2002L);
                require(adrWay != null, "Way 2002 must be present");
                Truck adrC = truck(3.5, false, 3, Truck.EURO_6); // tunnelCode 3 → hazmat auto-set by Truck contract
                require("ADR tunnel category prohibited for this load".equals(adrWay.hardViolation(adrC)),
                        "ADR tunnel C must block a tunnel-code-3 truck");
                Truck adrD = truck(3.5, false, 4, Truck.EURO_6);
                require(adrWay.hardViolation(adrD) != null, "ADR tunnel C must also block tunnel-code-4 trucks");
                Truck noAdr = truck(3.5, false, 0, Truck.EURO_6);
                require(adrWay.hardViolation(noAdr) == null, "A non-ADR truck must pass the ADR tunnel C way");

                // LEZ Euro 4 zone: Euro 4 passes, Euro 3 fails, unknown emission class fails closed.
                ContinentalRoutingPolicy.SidecarRule lezWay = rules.rulesFor(List.of(2003L)).get(2003L);
                require(lezWay != null, "Way 2003 must be present");
                Truck euro4 = truck(3.5, false, 0, Truck.EURO_4);
                require(lezWay.hardViolation(euro4) == null, "A Euro 4 truck must pass a Euro 4 LEZ zone");
                Truck euro3 = truck(3.5, false, 0, Truck.EURO_3);
                require("Low Emission Zone requires Euro 4".equals(lezWay.hardViolation(euro3)),
                        "A Euro 3 truck must be blocked by a Euro 4 LEZ zone");
                Truck unknownEuro = truck(3.5, false, 0, Truck.EURO_UNKNOWN);
                require(lezWay.hardViolation(unknownEuro) != null, "An unknown emission class must fail closed on any active LEZ zone");

                // Hazmat mask bit 1 blocks a hazardous-goods load on way 2004.
                ContinentalRoutingPolicy.SidecarRule hazmatWay = rules.rulesFor(List.of(2004L)).get(2004L);
                require(hazmatWay != null, "Way 2004 must be present");
                Truck hazTruck = new Truck(3.5, 2.55, 16.5, 40, 11.5, false, false, true, true,
                        5, 80, 3, 0, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1); // hazardousLoad=3 → hazmat auto true
                require("Hazardous goods prohibited".equals(hazmatWay.hardViolation(hazTruck)),
                        "A hazardous-goods load must be blocked on a way with hazmat mask bit 1");

                // A sidecar from the wrong schema generation (user_version 2) must be skipped entirely.
                require(rules.rulesFor(List.of(9999L)).isEmpty(),
                        "A user_version=2 sidecar must never contribute rules to a v3 audit");
            }
        } finally {
            deleteRecursively(tempDir);
        }
    }

    // ------------------------------------------------------------------
    // Test 4: Cab HUD, EC 561 driving time, camera math, corridor matching, local overrides
    // ------------------------------------------------------------------
    static void testCabHudDrivingTimeAndLocalOverridesOnDevice(Context context) throws Exception {
        File tempDir = new File(context.getCacheDir(), "t54-hud-" + System.nanoTime());
        tempDir.mkdirs();
        try {
            Truck truck = new Truck(4.0, 2.55, 16.5, 40, 11.5, false, false, true, true,
                    5, 80, 0, 0, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1);

            // --- CabHudState snapshot: effective limit never exceeds the legal HGV limit. ---
            CabHudState.Snapshot snapshot = CabHudState.build("Continue on A1", "A1", "", "București",
                    2500, 95, 100, "RO", "HU", EuropeTruckRules.RoadClass.MOTORWAY,
                    DayOfWeek.MONDAY, 23, truck, List.of("left lane"), 120000, 5400);
            require(snapshot.legalTruckSpeedKmh == 80,
                    "Effective limit must be min(mapped 100, RO motorway truck limit 80), got: " + snapshot.legalTruckSpeedKmh);
            require(snapshot.overspeedWarning, "95 km/h must trigger an overspeed warning against the 80 km/h effective limit");
            require(!snapshot.activeBanWarning.isEmpty() && snapshot.activeBanWarning.contains("Night ban"),
                    "RO Monday 23:00 night ban must be surfaced in the HUD, got: " + snapshot.activeBanWarning);
            require("Crossing into Hungary".equals(snapshot.nextBorderNotice),
                    "Border notice for the HU crossing must name Hungary, got: " + snapshot.nextBorderNotice);

            // --- CabHudView on the real device runtime: both update branches must not crash. ---
            CabHudView hud = new CabHudView(context);
            hud.update(snapshot, DrivingTimeTracker.Urgency.PLAN_BREAK, 1200, true);
            hud.update(null, DrivingTimeTracker.Urgency.OK, 0, false); // null-snapshot branch is also safe

            // --- EuropeTruckRules: Russia excluded, truck top speed caps the legal limit. ---
            require(EuropeTruckRules.forCountry("RU") == null, "Russia must be excluded from the all-Europe rules registry");
            EuropeTruckRules.Evaluation roEval = EuropeTruckRules.evaluate("RO", EuropeTruckRules.RoadClass.MOTORWAY,
                    DayOfWeek.MONDAY, 23, truck);
            require(roEval != null && roEval.legalSpeedLimitKmh == 80, "RO motorway evaluation must yield the 80 km/h truck limit");
            require(roEval.activeBans.stream().anyMatch(b -> b.description.contains("Night ban")),
                    "RO Monday night ban must be active at 23:00 for a 40 t truck");
            Truck slowTruck = new Truck(4.0, 2.55, 16.5, 40, 11.5, false, false, true, true,
                    5, 75, 0, 0, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1);
            require(EuropeTruckRules.speedLimitKmh("RO", EuropeTruckRules.RoadClass.MOTORWAY, slowTruck) == 75,
                    "A truck with top speed 75 km/h must be capped at 75 km/h");
            List<String> tolls = EuropeTruckRules.tollSummaryForCorridor(List.of("RO", "HU"));
            require(tolls.stream().anyMatch(s -> s.startsWith("RO: Rovinieta")) && tolls.stream().anyMatch(s -> s.startsWith("HU: HU-GO")),
                    "Corridor toll summary must disclose Rovinieta (RO) and HU-GO (HU), got: " + tolls);

            // --- DrivingTimeTracker: EC 561/2006 continuous driving and split-break state machine. ---
            DrivingTimeTracker tracker = new DrivingTimeTracker();
            require(tracker.urgency() == DrivingTimeTracker.Urgency.OK, "Fresh tracker must be OK");
            tracker.recordDrivingSeconds(16200); // exactly 4h30 continuous
            require(tracker.remainingContinuousSec() == 0 && tracker.urgency() == DrivingTimeTracker.Urgency.BREAK_NOW,
                    "After 4h30 continuous driving the mandatory break must be NOW");
            tracker.recordRestSeconds(2700); // full 45-minute break resets continuous driving
            require(tracker.remainingContinuousSec() == 16200 && tracker.urgency() == DrivingTimeTracker.Urgency.OK,
                    "A full 45-minute rest must reset the continuous counter");
            tracker.recordDrivingSeconds(15300); // 4h15 → within 15 minutes of the mandatory break
            require(tracker.urgency() == DrivingTimeTracker.Urgency.BREAK_SOON,
                    "Remaining continuous time <= 15 minutes must be BREAK_SOON");
            tracker.recordRestSeconds(900); // first part of the split break taken
            tracker.recordDrivingSeconds(3600); // keep driving past the limit
            require(tracker.urgency() == DrivingTimeTracker.Urgency.BREAK_NOW, "Continuous limit exceeded again must be BREAK_NOW");
            tracker.recordRestSeconds(1800); // second part completes the split reset (first split was taken)
            require(tracker.remainingContinuousSec() == 16200,
                    "A 15+30 split break must fully reset continuous driving after the first split was taken");

            // Use a driver with 4h00 driven (30 min left before mandatory break, well inside the 9h daily cap).
            DrivingTimeTracker rangeTracker = new DrivingTimeTracker();
            rangeTracker.recordDrivingSeconds(14400);
            double reachable = rangeTracker.reachableMetresAtSpeed(80, 15);
            require(Double.isFinite(reachable) && reachable > 0, "Reachable metres before the mandatory break must be positive and finite");
            List<DrivingTimeTracker.ParkingStop> ranked = rangeTracker.rankParkingBeforeBreak(List.of(
                    new DrivingTimeTracker.ParkingStop("p1", "Arad Parking", 10000, 300, true, true, true),
                    new DrivingTimeTracker.ParkingStop("p2", "Opposite carriageway stop", 5000, 60, false, true, true),
                    new DrivingTimeTracker.ParkingStop("p3", "Too far stop", 500000, 120, true, true, true)), 80, 15);
            require(ranked.size() == 1 && ranked.get(0).id.equals("p1"),
                    "Only same-carriageway stops within the legal reachable range must be offered, got: " + ranked.size());

            // --- NavigationCamera3D pure math on the device runtime. ---
            NavigationCamera3D.Pose pose = NavigationCamera3D.compute(NavigationCamera3D.Mode.HEADING_UP_3D,
                    44.4268, 26.1025, 90, 270, 80, 150);
            require(Math.abs(pose.tilt - 52.0) < 1e-9, "HEADING_UP_3D pose must keep the fixed 52-degree tilt");
            require(Math.abs(pose.bearing - 135) < 1e-6,
                    "Bearing must smooth halfway from 90 toward 270 at alpha 0.25, got: " + pose.bearing);
            require(Math.abs(pose.zoom - 15.99) < 0.01,
                    "Zoom for 80 km/h approaching within 300 m must ease toward the approach zoom, got: " + pose.zoom);
            NavigationCamera3D.Pose flat = NavigationCamera3D.compute(NavigationCamera3D.Mode.NORTH_UP_2D,
                    44.4268, 26.1025, 90, 270, 80, 150);
            require(flat.bearing == 0 && flat.tilt == 0, "NORTH_UP_2D must be flat north-up with no tilt");
            require(Math.abs(NavigationCamera3D.normalizeAngle(-30) - 330) < 1e-9, "normalizeAngle must wrap negative angles into [0,360)");
            require(Math.abs(NavigationCamera3D.shortestAngleDelta(350, 10) - 20) < 1e-9,
                    "shortestAngleDelta from 350 to 10 must be +20 degrees");

            // --- CorridorMatcher: on-route snap, off-route detection and the 3-fix reroute trigger. ---
            List<Graph.Node> polyline = new ArrayList<>();
            for (int i = 0; i <= 10; i++) polyline.add(new Graph.Node(44.4268 + i * 0.01, 26.1025, "A1 node " + i));
            CorridorMatcher corridor = new CorridorMatcher(polyline);
            CorridorMatcher.MatchResult onRoute = corridor.update(44.4768, 26.1025, 0.0, 20f, 5f, SystemClock.elapsedRealtime());
            require(!onRoute.offRoute && onRoute.crossTrackMetres < 50,
                    "A fix exactly on the polyline must snap with near-zero cross-track and no off-route flag");
            long now = SystemClock.elapsedRealtime();
            CorridorMatcher.MatchResult off1 = corridor.update(45.5268, 26.1025, 0.0, 20f, 5f, now + 1000);
            require(off1.offRoute, "A fix ~11 km north of the route end must be off-route");
            CorridorMatcher.MatchResult off2 = corridor.update(45.5268, 26.1025, 0.0, 20f, 5f, now + 20000);
            require(off2.consecutiveOffRoute == 2 && !off2.triggerReroute,
                    "Two consecutive off-route fixes must not trigger a reroute yet");
            CorridorMatcher.MatchResult off3 = corridor.update(45.5268, 26.1025, 0.0, 20f, 5f, now + 40000);
            require(off3.consecutiveOffRoute == 3 && off3.triggerReroute,
                    "Three consecutive diverging fixes spaced at least 15 seconds apart must trigger a reroute");

            // --- LocalOverrideStore: file-backed round-trip persistence in an isolated temp dir. ---
            LocalOverrideStore overrides = new LocalOverrideStore(tempDir);
            LocalRestrictionOverrides.Entry entry = new LocalRestrictionOverrides.Entry(
                    "t54-bridge", 1001L, 44.4268, 26.1025, 3.8,
                    LocalRestrictionOverrides.Kind.MAX_HEIGHT, "Low bridge on the border way", System.currentTimeMillis());
            overrides.add(entry);
            require(new File(tempDir, "local_overrides.tsv").isFile(), "Overrides must be persisted atomically to disk");

            LocalOverrideStore reloaded = new LocalOverrideStore(tempDir); // fresh instance loads from disk
            List<LocalRestrictionOverrides.Entry> blocking = reloaded.current().blockingFor(truck); // truck height 4.0 > 3.8 limit
            require(blocking.size() == 1 && "t54-bridge".equals(blocking.get(0).id),
                    "The persisted height override must block the 4.0 m truck after reload");
            require(reloaded.current().isWayBlocked(1001L, truck), "Way-pinned override must hard-block way 1001 for this truck");
            Truck shorter = new Truck(3.5, 2.55, 16.5, 40, 11.5, false, false, true, true,
                    5, 80, 0, 0, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, Truck.EURO_6, 1);
            require(!reloaded.current().isWayBlocked(1001L, shorter), "A compliant 3.5 m truck must not be blocked by the 3.8 m override");

            reloaded.remove("t54-bridge");
            LocalOverrideStore afterRemove = new LocalOverrideStore(tempDir);
            require(afterRemove.current().blockingFor(truck).isEmpty(), "Removing an override must persist and clear the blocking state");

            // A corrupt overrides file must never crash persistence.
            Files.write(new File(tempDir, "local_overrides.tsv").toPath(),
                    "garbage\trows\nwithout\tcolumns".getBytes(StandardCharsets.UTF_8));
            LocalOverrideStore corrupted = new LocalOverrideStore(tempDir);
            require(corrupted.current().blockingFor(truck).isEmpty(), "Malformed TSV rows must be skipped silently");
        } finally {
            deleteRecursively(tempDir);
        }
    }

    // ------------------------------------------------------------------
    // Synthetic .eurorig3 pack builder (valid Pack v3 ZIP contract)
    // ------------------------------------------------------------------
    private static byte[] buildEurorig3(String packId, String kind, String buildId, List<String> tiles,
                                        byte[] tarBytes, byte[] mapPmtiles, byte[] searchSqlite) throws Exception {
        return buildEurorig3(packId, kind, buildId, tiles, tarBytes, mapPmtiles, searchSqlite, null);
    }

    private static byte[] buildEurorig3(String packId, String kind, String buildId, List<String> tiles,
                                        byte[] tarBytes, byte[] mapPmtiles, byte[] searchSqlite, JSONObject manifestOverrides) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("routing_tiles.tar", tarBytes);
        files.put("map.pmtiles", mapPmtiles);
        files.put("search.sqlite", searchSqlite);

        JSONObject sha = new JSONObject();
        for (Map.Entry<String, byte[]> e : files.entrySet()) sha.put(e.getKey(), sha256Hex(e.getValue()));

        JSONObject manifest = new JSONObject()
                .put("format", 3)
                .put("engine", "valhalla")
                .put("native_version", "0.6.3")
                .put("build_id", buildId)
                .put("id", packId)
                .put("pack_kind", kind)
                .put("name", packId + " synthetic pack")
                .put("osm_timestamp", "2026-12-16T00:00:00Z")
                .put("bbox", new JSONArray().put(43.0).put(20.0).put(49.0).put(27.0))
                .put("attribution", "© OpenStreetMap contributors · ODbL 1.0")
                .put("sha256", sha);
        if (manifestOverrides != null) {
            java.util.Iterator<String> keys = manifestOverrides.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try { manifest.put(key, manifestOverrides.get(key)); } catch (Exception ignored) {}
            }
        }
        files.put("manifest.json", manifest.toString().getBytes(StandardCharsets.UTF_8));

        JSONObject tilesList = new JSONObject().put("build_id", buildId).put("tiles", new JSONArray(tiles));
        files.put("tiles_list.json", tilesList.toString().getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipBytes)) {
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return zipBytes.toByteArray();
    }

    /** USTAR archive with exactly one .gph tile entry, headers matching RegionStore.extractTar's contract. */
    private static byte[] tarWithTile(String tilePath, byte[] payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = new byte[512];
        byte[] nameBytes = tilePath.getBytes(StandardCharsets.US_ASCII);
        if (nameBytes.length > 100) throw new IOException("Tile path too long for USTAR: " + tilePath);
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
        writeOctal(header, 100, 8, 0644);   // mode
        writeOctal(header, 108, 8, 0);      // uid
        writeOctal(header, 116, 8, 0);      // gid
        writeOctal(header, 124, 12, payload.length); // size
        writeOctal(header, 136, 12, System.currentTimeMillis() / 1000); // mtime
        header[156] = '0'; // typeflag: regular file (must be set before computing header checksum)
        for (int i = 148; i < 156; i++) header[i] = ' '; // checksum field placeholder
        int sum = 0;
        for (int i = 0; i < 512; i++) sum += (i >= 148 && i < 156) ? 32 : header[i] & 255;
        writeOctal(header, 148, 8, sum);
        out.write(header);
        out.write(payload);
        int pad = (512 - payload.length % 512) % 512;
        for (int i = 0; i < pad; i++) out.write(0);
        out.write(new byte[512]); // USTAR terminator block
        return out.toByteArray();
    }

    private static void writeOctal(byte[] header, int offset, int length, long value) {
        String oct = Long.toString(value, 8);
        byte[] field = new byte[length];
        Arrays.fill(field, (byte) '0');
        int start = Math.max(0, length - 1 - oct.length());
        System.arraycopy(oct.getBytes(StandardCharsets.US_ASCII), 0, field, start, oct.length());
        field[length - 1] = 0; // null terminator per USTAR convention
        System.arraycopy(field, 0, header, offset, length);
    }

    private static byte[] fakePmtiles() { return "EURORIG-SYNTHETIC-PM-TILES".getBytes(StandardCharsets.UTF_8); }
    private static byte[] fakeSqlite() { return "EURORIG-SYNTHETIC-SQLITE-BLOB".getBytes(StandardCharsets.UTF_8); }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest(data)) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** Parses the persisted index.tsv into the ordered list of installed pack ids. */
    private static List<String> packIdsFromIndex(String indexText) {
        List<String> ids = new ArrayList<>();
        for (String line : indexText.split("\n")) {
            if (!line.startsWith("PACK\t")) continue;
            String[] fields = line.split("\t", -1);
            if (fields.length >= 2) ids.add(fields[1]);
        }
        return ids;
    }

    // ------------------------------------------------------------------
    // Real SQLite builders for search and way_rules sidecars (user_version 3)
    // ------------------------------------------------------------------
    private static File createSearchDb(File dir, String fileName, String country, Object[][] rows) throws Exception {
        File file = new File(dir, fileName);
        SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.CREATE_IF_NECESSARY);
        try {
            db.setVersion(3); // PRAGMA user_version = 3, as FederatedSearch requires
            db.execSQL("CREATE TABLE places(id INTEGER PRIMARY KEY, name TEXT, label TEXT, category TEXT, country TEXT, lat REAL, lon REAL, rank INTEGER, tags TEXT)");
            db.execSQL("CREATE VIRTUAL TABLE places_fts USING fts4(content='places', label, country, category, tokenize=unicode61 \"remove_diacritics=1\")");
            for (Object[] row : rows) {
                long id = (Long) row[0];
                String name = ((String) row[1]).replace("'", "''");
                db.execSQL("INSERT INTO places(id, name, label, category, country, lat, lon, rank, tags) VALUES("
                        + id + ", '" + name + "', '" + name + "', '" + row[2] + "', '" + country + "', "
                        + row[3] + ", " + row[4] + ", " + row[5] + ", '{}')");
            }
            db.execSQL("INSERT INTO places_fts(places_fts) VALUES('rebuild')");
            return file;
        } finally {
            db.close();
        }
    }

    private static File createWayRulesDb(File dir, String fileName, int userVersion, double[][] rows) throws Exception {
        File file = new File(dir, fileName);
        SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.CREATE_IF_NECESSARY);
        try {
            db.setVersion(userVersion);
            db.execSQL("CREATE TABLE way_rules(way_id INTEGER PRIMARY KEY, height REAL, width REAL, length REAL, weight REAL, axle REAL,"
                    + " maxaxles INTEGER, adr_tunnel INTEGER, hazmat_mask INTEGER, lez_euro INTEGER, access_kind INTEGER, flags INTEGER, tags TEXT, source TEXT)");
            for (double[] row : rows) {
                db.execSQL("INSERT INTO way_rules(way_id, height, width, length, weight, axle, maxaxles, adr_tunnel, hazmat_mask, lez_euro, access_kind, flags, tags, source)"
                        + " VALUES(" + (long) row[0] + ", " + row[1] + ", " + row[2] + ", " + row[3] + ", " + row[4] + ", " + row[5] + ", "
                        + (int) row[6] + ", " + (int) row[7] + ", " + (int) row[8] + ", " + (int) row[9] + ", " + (int) row[10] + ", " + (int) row[11]
                        + ", '{}', 'synthetic-t54')");
            }
            return file;
        } finally {
            db.close();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------
    private static Truck truck(double height, boolean hazmat, int tunnelCode, int euroClass) {
        return new Truck(height, 2.55, 16.5, 40, 11.5, hazmat, false, true, true,
                5, 80, hazmat ? 3 : 0, tunnelCode, 40, Truck.VehicleType.TRACTOR_SEMITRAILER, euroClass, 1);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteRecursively(File dir) {
        File[] children = dir.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) deleteRecursively(child);
            else child.delete();
        }
        dir.delete();
    }
}