"""Unit tests for the EuroRig continental build pipeline (tools/europe/build_europe.py)
and the Planetiler truck vector profile (tools/europe/planetiler_truck.yml).

Covers: Geofabrik -latest.osm.pbf URL resolution + shared-parent deduplication,
real Valhalla config generation from app defaults, real region bbox/country_code
propagation into eurorig-pack steps, the europe-base packing step, Russia rejection,
and the valhalla Actor cross-border route request shape.
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import yaml

EUROPE_DIR = Path(__file__).resolve().parent
BUILD_EUROPE = EUROPE_DIR / "build_europe.py"
PLANETILER_YML = EUROPE_DIR / "planetiler_truck.yml"
REPO_ROOT = EUROPE_DIR.parent.parent
VALHALLA_DEFAULT_CONFIG = REPO_ROOT / "app" / "src" / "main" / "assets" / "valhalla-default.json"

sys.path.insert(0, str(EUROPE_DIR))


class TestPlanetilerProfile(unittest.TestCase):
    def test_profile_parses_and_declares_truck_layers(self):
        with open(PLANETILER_YML, encoding="utf-8") as f:
            profile = yaml.safe_load(f)
        self.assertIsInstance(profile, dict)
        layers = profile.get("layers", {})
        self.assertIn("truck_restrictions", layers, "planetiler_truck.yml must declare truck_restrictions layer")
        self.assertIn("truck_poi", layers, "planetiler_truck.yml must declare truck_poi layer")

        restr = layers["truck_restrictions"]
        for field in ("maxheight", "maxwidth", "maxlength", "maxweight", "maxaxleload", "hgv", "adr_tunnel", "hazmat", "uncertain"):
            self.assertIn(field, restr.get("fields", {}), f"truck_restrictions must declare field '{field}'")

        poi = layers["truck_poi"]
        cats = set(poi.get("fields", {}).get("category", {}).get("enum", []))
        for cat in ("truck_parking", "rest_area", "truck_fuel", "weighbridge", "border_crossing", "ferry_terminal"):
            self.assertIn(cat, cats, f"truck_poi must include category '{cat}'")


class TestGeofabrikUrlResolution(unittest.TestCase):
    def test_default_base_is_geofabrik_latest_urls(self):
        from build_europe import resolve_geofabrik_url
        self.assertEqual(resolve_geofabrik_url("ro"),
                         "https://download.geofabrik.de/europe/romania-latest.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("hu"),
                         "https://download.geofabrik.de/europe/hungary-latest.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("at"),
                         "https://download.geofabrik.de/europe/austria-latest.osm.pbf")

    def test_custom_base_keeps_latest_suffix(self):
        from build_europe import resolve_geofabrik_url
        self.assertEqual(resolve_geofabrik_url("ro", geofabrik_base="https://mirror.example.com/geofabrik"),
                         "https://mirror.example.com/geofabrik/europe/romania-latest.osm.pbf")

    def test_subregions_share_parent_country_latest_pbf(self):
        from build_europe import resolve_geofabrik_url
        self.assertEqual(resolve_geofabrik_url("de-north"), resolve_geofabrik_url("de-south"))
        self.assertEqual(resolve_geofabrik_url("de-north"),
                         "https://download.geofabrik.de/europe/germany-latest.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("fr-north"), resolve_geofabrik_url("fr-south"))

    def test_russia_rejected(self):
        from build_europe import resolve_geofabrik_url
        with self.assertRaises(ValueError):
            resolve_geofabrik_url("ru")
        with self.assertRaises(ValueError):
            resolve_geofabrik_url("russia")

    def test_unknown_region_raises(self):
        from build_europe import resolve_geofabrik_url
        with self.assertRaises(ValueError):
            resolve_geofabrik_url("zz-unknown")


class TestValhallaConfigGeneration(unittest.TestCase):
    def test_config_targets_work_dir_and_jobs(self):
        from build_europe import generate_valhalla_config
        with tempfile.TemporaryDirectory() as tmp:
            config_path = generate_valhalla_config(tmp, jobs=8)
            self.assertEqual(Path(config_path), Path(tmp) / "valhalla_config.json")
            config = json.loads(Path(config_path).read_text(encoding="utf-8"))
            mj = config["mjolnir"]
            self.assertEqual(mj["tile_dir"], str(Path(tmp) / "valhalla_tiles"))
            self.assertTrue(mj["admin"].endswith("admins.sqlite"))
            self.assertTrue(mj["timezone"].endswith("timezones.sqlite"))
            self.assertEqual(mj["concurrency"], 8)
            for key in ("tile_extract", "tile_url", "traffic_extract"):
                self.assertNotIn(key, mj, f"mjolnir.{key} must be removed from the generated config")

    def test_config_preserves_app_defaults(self):
        from build_europe import generate_valhalla_config
        with tempfile.TemporaryDirectory() as tmp:
            config = json.loads(Path(generate_valhalla_config(tmp, jobs=4)).read_text(encoding="utf-8"))
            # Proves the config is loaded from app/src/main/assets/valhalla-default.json, not synthesized.
            self.assertEqual(config["thor"]["source_to_target_algorithm"], "select_optimal")
            self.assertTrue(config["mjolnir"]["data_processing"]["apply_country_overrides"])


class TestLocators(unittest.TestCase):
    def test_locate_eurorig_pack_prefers_release_binary(self):
        from build_europe import locate_eurorig_pack, EURIG_PACK_RELEASE_DIR
        exe_name = "eurorig-pack.exe" if os.name == "nt" else "eurorig-pack"
        release_exe = EURIG_PACK_RELEASE_DIR / exe_name
        try:
            path = locate_eurorig_pack()
        except FileNotFoundError as exc:
            self.skipTest(str(exc))
        self.assertTrue(Path(path).is_file(), f"located eurorig-pack must exist: {path}")
        if release_exe.is_file():
            self.assertEqual(str(release_exe), path, "compiled Rust binary in target/release must be preferred")

    def test_locate_valhalla_binaries_resolves_package_bin_dir(self):
        import importlib.util
        if importlib.util.find_spec("valhalla") is None:
            self.skipTest("pyvalhalla not installed")
        from build_europe import locate_valhalla_binaries
        admins, tiles = locate_valhalla_binaries()
        self.assertTrue(Path(admins).is_file())
        self.assertTrue(Path(tiles).is_file())
        self.assertIn("bin", str(admins))
        if os.name == "nt":
            self.assertTrue(admins.endswith(".exe"))

    def test_valhalla_env_prepends_pyvalhalla_libs(self):
        import importlib.util
        if importlib.util.find_spec("valhalla") is None:
            self.skipTest("pyvalhalla not installed")
        from build_europe import valhalla_env
        import valhalla
        libs_dir = Path(valhalla.__file__).parent.parent / "pyvalhalla.libs"
        env = valhalla_env()
        self.assertTrue(env["PATH"].startswith(str(libs_dir) + os.pathsep),
                        "pyvalhalla.libs DLL dir must be prepended to PATH")
        self.assertIn(os.environ.get("PATH", ""), env["PATH"], "original PATH must be preserved after the prepended entry")

    def test_locate_java_finds_toolchain_jdk21(self):
        from build_europe import locate_java
        java = locate_java()
        self.assertTrue(Path(java).is_file(), f"JDK 21 java.exe must exist: {java}")
        self.assertTrue(java.endswith("java.exe") or java.endswith("java"))


class TestDryRunPlan(unittest.TestCase):
    def _dry_run(self, extra_args):
        with tempfile.TemporaryDirectory() as tmp:
            cmd = [sys.executable, str(BUILD_EUROPE), "--work", tmp,
                   "--base-url", "https://packs.example.com"] + extra_args + ["--dry-run"]
            result = subprocess.run(cmd, capture_output=True, text=True)
            return result, tmp

    def test_dry_run_ro_hu_at_full_plan(self):
        result, tmp = self._dry_run(["--regions", "ro,hu,at"])
        self.assertEqual(result.returncode, 0, f"dry-run failed:\n{result.stderr}")
        plan = json.loads(result.stdout)
        self.assertEqual(plan["regions"], ["ro", "hu", "at"])
        steps = plan["steps"]
        names = [s["name"] for s in steps]

        # Rust eurorig-pack build step present.
        cargo_step = next(s for s in steps if s["name"] == "build-eurorig-pack")
        self.assertIn("cargo build --release", cargo_step["command"])

        # Real Valhalla config generation step + ONE coherent admin/tiles build across all unique PBFs.
        self.assertIn("generate-valhalla-config", names)
        tiles_step = next(s for s in steps if s["name"] == "valhalla-build-tiles")
        for pbf in ("romania-latest.osm.pbf", "hungary-latest.osm.pbf", "austria-latest.osm.pbf"):
            self.assertIn(pbf, tiles_step["command"])
        admins_step = next(s for s in steps if s["name"] == "valhalla-build-admins")
        self.assertIn("romania-latest.osm.pbf", admins_step["command"])

        # slice-tiles with --only for the selected regions (not --all-europe).
        slice_step = next(s for s in steps if s["name"] == "slice-tiles")
        self.assertIn("--only ro,hu,at", slice_step["command"])

        # Real region bbox + country_code propagation into build-search and pack.
        search_ro = next(s for s in steps if s["name"] == "build-search[ro]")
        self.assertIn("--country RO", search_ro["command"])
        self.assertIn("--bbox 43.6,20.2,48.3,29.75", search_ro["command"])
        pack_ro = next(s for s in steps if s["name"] == "pack[ro]")
        self.assertIn("--bbox 43.6,20.2,48.3,29.75", pack_ro["command"])
        self.assertIn("--name Romania", pack_ro["command"])

        # europe-base: base-only search per PBF, merge step, and base pack with real union bbox.
        base_search_steps = [s for s in steps if s["name"].startswith("build-search-base[")]
        self.assertTrue(base_search_steps, "europe-base build-search --base-only steps must exist")
        for s in base_search_steps:
            self.assertIn("--base-only", s["command"])
            self.assertIn("--bbox -90,-180,90,180", s["command"],
                          "europe-base search must use the global bbox [-90,-180,90,180]")
        self.assertIn("merge-base-search", names)
        pack_base = next(s for s in steps if s["name"] == "pack[europe-base]")
        self.assertIn("--kind base", pack_base["command"])
        self.assertIn("--id europe-base", pack_base["command"])
        self.assertIn("--bbox 43.6,9.5,49.05,29.75", pack_base["command"])

        # make-catalog uses the publication --base-url and never leaks Geofabrik source URLs.
        catalog_step = next(s for s in steps if s["name"] == "make-catalog")
        self.assertIn("--base-url https://packs.example.com", catalog_step["command"])
        self.assertNotIn("download.geofabrik.de", catalog_step["command"])

        # Dry-run must not download anything: no pbf files in work dir.
        pbf_files = list(Path(tmp).rglob("*.osm.pbf"))
        self.assertEqual(pbf_files, [], "dry-run must not download PBFs")

    def test_dry_run_all_europe_has_no_only_flag(self):
        result, tmp = self._dry_run(["--all-europe"])
        self.assertEqual(result.returncode, 0, f"dry-run failed:\n{result.stderr}")
        plan = json.loads(result.stdout)
        regions_cfg = json.loads((REPO_ROOT / "tools" / "europe" / "regions.json").read_text(encoding="utf-8"))
        self.assertEqual(len(plan["regions"]), len(regions_cfg["regions"]))
        slice_step = next(s for s in plan["steps"] if s["name"] == "slice-tiles")
        self.assertNotIn("--only", slice_step["command"], "--all-europe must not pass --only to slice-tiles")

    def test_dry_run_rejects_russia(self):
        result, tmp = self._dry_run(["--regions", "ro,ru"])
        self.assertNotEqual(result.returncode, 0, "Russia region must be rejected at slug resolution")
        self.assertIn("Russia", result.stderr + result.stdout)

    def test_dry_run_deduplicates_shared_parent_pbf(self):
        result, tmp = self._dry_run(["--regions", "de-north,de-south"])
        self.assertEqual(result.returncode, 0, f"dry-run failed:\n{result.stderr}")
        plan = json.loads(result.stdout)
        download_steps = [s for s in plan["steps"] if s["name"].startswith("download-pbf[")]
        self.assertEqual(len(download_steps), 1, "de-north + de-south must share exactly one germany PBF download")
        self.assertEqual(download_steps[0]["url"], "https://download.geofabrik.de/europe/germany-latest.osm.pbf")
        tiles_step = next(s for s in plan["steps"] if s["name"] == "valhalla-build-tiles")
        self.assertEqual(tiles_step["command"].count("germany-latest.osm.pbf"), 1,
                         "shared parent PBF must appear exactly once in the coherent Valhalla build")


class TestVerifyCrossBorderRoute(unittest.TestCase):
    def test_request_shape_and_actor_call(self):
        import types
        from build_europe import verify_cross_border_route
        truck = {"max_weight": 40}
        fake_valhalla = types.ModuleType("valhalla")
        MockActor = mock.MagicMock()
        fake_valhalla.Actor = MockActor
        with mock.patch.dict(sys.modules, {"valhalla": fake_valhalla}):
            instance = MockActor.return_value
            instance.route.return_value = {"status": "ok"}
            result = verify_cross_border_route("/tmp/valhalla_config.json", (44.43, 26.10), (47.50, 19.04), truck)
            MockActor.assert_called_once_with("/tmp/valhalla_config.json")
            self.assertEqual(instance.route.call_args[0][0], {
                "locations": [{"lat": 44.43, "lon": 26.10}, {"lat": 47.50, "lon": 19.04}],
                "costing": "truck",
                "costing_options": {"truck": truck},
                "units": "kilometers",
            })
            self.assertEqual(result, {"status": "ok"})


class TestUnionBbox(unittest.TestCase):
    def test_union_bbox_of_ro_hu_at(self):
        from build_europe import load_regions, union_bbox
        cfg = load_regions()
        self.assertEqual(union_bbox(cfg, ["ro", "hu", "at"]), [43.6, 9.5, 49.05, 29.75])


class TestLiveExecutionBugFixes(unittest.TestCase):
    def test_valhalla_config_tile_dir_is_valhalla_tiles(self):
        from build_europe import generate_valhalla_config
        with tempfile.TemporaryDirectory() as tmp:
            config = json.loads(Path(generate_valhalla_config(tmp, jobs=4)).read_text(encoding="utf-8"))
            self.assertEqual(config["mjolnir"]["tile_dir"], str(Path(tmp) / "valhalla_tiles"),
                             "Valhalla tile_dir must match main()/plan_build() tiledir = work/valhalla_tiles")

    def test_europe_base_bbox_is_global_minus90(self):
        from build_europe import plan_build
        steps = plan_build(["ro", "hu", "at"], "/tmp/w", "2026-12-16",
                            "https://packs.example.com", 4, False, False)
        base_steps = [s for s in steps if s["name"].startswith("build-search-base[")]
        self.assertTrue(base_steps, "europe-base build-search steps must exist")
        for s in base_steps:
            self.assertIn("--bbox -90,-180,90,180", s["command"])

    def test_geofabrik_slugs_exact(self):
        from build_europe import resolve_geofabrik_url
        self.assertEqual(resolve_geofabrik_url("cz"),
                         "https://download.geofabrik.de/europe/czech-republic-latest.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("ba"),
                         "https://download.geofabrik.de/europe/bosnia-herzegovina-latest.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("mk"),
                         "https://download.geofabrik.de/europe/macedonia-latest.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("ie"),
                         "https://download.geofabrik.de/europe/ireland-and-northern-ireland-latest.osm.pbf")

    def test_flat_pbf_cache_reuse_before_nested_fallback(self):
        from build_europe import resolve_pbf_dest
        with tempfile.TemporaryDirectory() as cache:
            flat = Path(cache) / "romania-latest.osm.pbf"
            flat.write_bytes(b"x")
            self.assertEqual(resolve_pbf_dest("ro", "/tmp/work", pbf_cache=cache), str(flat),
                             "flat cache file must be reused directly")
        with tempfile.TemporaryDirectory() as cache:
            self.assertEqual(resolve_pbf_dest("ro", "/tmp/work", pbf_cache=cache),
                             str(Path(cache) / "europe" / "romania-latest.osm.pbf"),
                             "missing flat file must fall back to nested Geofabrik layout")

    def test_merge_base_search_dbs_user_version_and_all_rows(self):
        import sqlite3
        from build_europe import merge_base_search_dbs
        schema = """
CREATE TABLE places (name TEXT, label TEXT, category TEXT, country TEXT, lat REAL, lon REAL, rank INTEGER, tags TEXT);
CREATE VIRTUAL TABLE places_fts USING fts5(name, content='places', content_rowid='rowid');
CREATE TABLE metadata (key TEXT, value TEXT);
"""
        with tempfile.TemporaryDirectory() as tmp:
            db0 = Path(tmp) / "db0.sqlite"
            db1 = Path(tmp) / "db1.sqlite"
            out = Path(tmp) / "merged.sqlite"
            for db, rows in ((db0, [("Bucharest", "Bucuresti", "city", "RO", 44.43, 26.10, 1, "{}")]),
                             (db1, [("Budapest", "Budapest", "city", "HU", 47.50, 19.04, 1, "{}")])):
                conn = sqlite3.connect(str(db))
                try:
                    conn.executescript(schema)
                    conn.executemany(
                        "INSERT INTO places (name,label,category,country,lat,lon,rank,tags) VALUES (?,?,?,?,?,?,?,?)", rows)
                    conn.execute("INSERT INTO metadata (key,value) VALUES ('build_id','2026-12-16')")
                    conn.commit()
                finally:
                    conn.close()
            merge_base_search_dbs([str(db0), str(db1)], out)
            conn = sqlite3.connect(str(out))
            try:
                self.assertEqual(conn.execute("PRAGMA user_version").fetchone()[0], 3,
                                 "merged DB must be at user_version 3 for Android FederatedSearch")
                names = {r[0] for r in conn.execute("SELECT name FROM places").fetchall()}
                self.assertIn("Bucharest", names, "places rows from db_paths[0] must be preserved")
                self.assertIn("Budapest", names, "places rows from db_paths[1] must be preserved")
                self.assertEqual(conn.execute("SELECT key,value FROM metadata").fetchall(),
                                 [("build_id", "2026-12-16")],
                                 "metadata from db_paths[0] must be copied")
            finally:
                conn.close()

    def test_planetiler_build_offline_flags(self):
        from build_europe import planetiler_build
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "sources"
            src.mkdir()
            (src / "water_polygons.parquet").write_bytes(b"x")
            with mock.patch("build_europe.locate_java", return_value="java"), \
                 mock.patch("build_europe.run_cmd") as run:
                planetiler_build("/tmp/a.osm.pbf", "/tmp/a.pmtiles", "/tmp/planetiler.jar",
                                 sources_dir=str(src))
            cmd = " ".join(run.call_args[0][0])
            self.assertIn("--maxzoom=14", cmd)
            self.assertIn("--nodemap-type=sortedtable", cmd)
            self.assertIn(f"--download-dir={src}", cmd)
            self.assertIn(str(src / "water_polygons.parquet"), cmd,
                          "existing static parquet source files must be passed via their specific planetiler flags")

    def test_planetiler_build_maxzoom_param(self):
        from build_europe import planetiler_build
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch("build_europe.locate_java", return_value="java"), \
                 mock.patch("build_europe.run_cmd") as run:
                planetiler_build("/tmp/a.osm.pbf", "/tmp/a.pmtiles", "/tmp/planetiler.jar", maxzoom=6)
            cmd = " ".join(run.call_args[0][0])
            self.assertIn("--maxzoom=6", cmd, "planetiler_build must emit the passed maxzoom value")
            self.assertIn("--nodemap-type=sortedtable", cmd,
                          "planetiler node map must use sortedtable (array zero-fills 100GB node.db on Windows NTFS)")

    def test_dry_run_single_pbf_used_for_valhalla(self):
        with tempfile.TemporaryDirectory() as tmp:
            cmd = [sys.executable, str(BUILD_EUROPE), "--work", tmp,
                   "--base-url", "https://packs.example.com",
                   "--regions", "ro,hu",
                   "--single-pbf", "/tmp/merged-europe.osm.pbf",
                   "--dry-run"]
            result = subprocess.run(cmd, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, f"dry-run failed:\n{result.stderr}")
            plan = json.loads(result.stdout)
            tiles_step = next(s for s in plan["steps"] if s["name"] == "valhalla-build-tiles")
            admins_step = next(s for s in plan["steps"] if s["name"] == "valhalla-build-admins")
            self.assertIn("/tmp/merged-europe.osm.pbf", tiles_step["command"],
                          "--single-pbf must be passed to valhalla-build-tiles (avoids duplicate border OSM IDs, Valhalla #3925)")
            self.assertIn("/tmp/merged-europe.osm.pbf", admins_step["command"],
                          "--single-pbf must be passed to valhalla-build-admins")


if __name__ == "__main__":
    unittest.main()