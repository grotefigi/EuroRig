"""Unit tests for the EuroRig continental build pipeline (tools/europe/build_europe.py)
and the Planetiler truck vector profile (tools/europe/planetiler_truck.yml)."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import yaml

EUROPE_DIR = Path(__file__).resolve().parent
BUILD_EUROPE = EUROPE_DIR / "build_europe.py"
PLANETILER_YML = EUROPE_DIR / "planetiler_truck.yml"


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


class TestBuildEuropeDryRun(unittest.TestCase):
    def test_dry_run_plans_coherent_single_valhalla_and_rust_steps(self):
        with tempfile.TemporaryDirectory() as tmp:
            cmd = [sys.executable, str(BUILD_EUROPE), "--regions", "ro,hu,at",
                   "--work", tmp, "--base-url", "https://packs.example.com", "--dry-run"]
            result = subprocess.run(cmd, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, f"dry-run failed:\n{result.stderr}")

            plan = json.loads(result.stdout)
            self.assertEqual(plan["regions"], ["ro", "hu", "at"])
            steps = plan["steps"]
            names = [s["name"] for s in steps]

            # Rust eurorig-pack build step present.
            self.assertIn("build-eurorig-pack", names)
            cargo_step = next(s for s in steps if s["name"] == "build-eurorig-pack")
            self.assertIn("cargo build --release", cargo_step["command"])

            # ONE coherent Valhalla build across all three PBFs simultaneously.
            tiles_step = next(s for s in steps if s["name"] == "valhalla-build-tiles")
            self.assertIn("ro.osm.pbf", tiles_step["command"])
            self.assertIn("hu.osm.pbf", tiles_step["command"])
            self.assertIn("at.osm.pbf", tiles_step["command"])
            admins_step = next(s for s in steps if s["name"] == "valhalla-build-admins")
            self.assertIn("ro.osm.pbf", admins_step["command"])

            # Rust eurorig-pack slice/search/scan/pack/catalog steps present per region.
            for rid in ("ro", "hu", "at"):
                self.assertIn(f"build-search[{rid}]", names)
                self.assertIn(f"scan-rules[{rid}]", names)
                self.assertIn(f"pack[{rid}]", names)
            self.assertIn("slice-tiles", names)
            self.assertIn("make-catalog", names)

            # Dry-run must not download anything: no pbf files in work dir.
            work = Path(tmp)
            pbf_files = list(work.rglob("*.osm.pbf"))
            self.assertEqual(pbf_files, [], "dry-run must not download PBFs")


class TestGeofabrikSlugMapping(unittest.TestCase):
    def test_country_slugs(self):
        from build_europe import resolve_geofabrik_url
        self.assertEqual(resolve_geofabrik_url("ro", "https://download.geofabrik.de"),
                         "https://download.geofabrik.de/europe/romania.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("hu", "https://download.geofabrik.de"),
                         "https://download.geofabrik.de/europe/hungary.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("at", "https://download.geofabrik.de"),
                         "https://download.geofabrik.de/europe/austria.osm.pbf")

    def test_russia_rejected(self):
        from build_europe import resolve_geofabrik_url
        with self.assertRaises(ValueError):
            resolve_geofabrik_url("ru", "https://download.geofabrik.de")
        with self.assertRaises(ValueError):
            resolve_geofabrik_url("russia", "https://download.geofabrik.de")

    def test_subregions_map_to_parent_country(self):
        from build_europe import resolve_geofabrik_url
        self.assertEqual(resolve_geofabrik_url("de-north", "https://download.geofabrik.de"),
                         "https://download.geofabrik.de/europe/germany.osm.pbf")
        self.assertEqual(resolve_geofabrik_url("de-south", "https://download.geofabrik.de"),
                         "https://download.geofabrik.de/europe/germany.osm.pbf")


if __name__ == "__main__":
    unittest.main()