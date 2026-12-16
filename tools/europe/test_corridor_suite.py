"""Unit tests for the EuroRig v2 corridor regression suite (tools/europe/corridor_suite.py)."""
import json
import subprocess
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from corridor_suite import (
    CORRIDORS_PATH,
    REGIONS_PATH,
    check_impossible_speed,
    corridor_straight_km,
    load_json,
    map_waypoint_regions,
    validate_corridor,
    validate_physical_sanity,
    validate_truck_profile,
)


class TestCorpusStructure(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = load_json(CORRIDORS_PATH)
        cls.regions_cfg = load_json(REGIONS_PATH)
        cls.regions_by_id = {r["id"]: r for r in cls.regions_cfg["regions"]}
        cls.corridors = cls.doc["corridors"]

    def test_at_least_100_unique_corridors(self):
        self.assertGreaterEqual(len(self.corridors), 100)
        ids = [c["id"] for c in self.corridors]
        self.assertEqual(len(ids), len(set(ids)), "corridor ids must be unique")

    def test_ro_hu_at_has_at_least_20_corridors(self):
        rohu = [c for c in self.corridors if c["group"] == "ro-hu-at"]
        self.assertGreaterEqual(len(rohu), 20)

    def test_all_five_groups_present(self):
        groups = {c["group"] for c in self.corridors}
        expected = {"ro-hu-at", "alpine-adr-tunnels", "western-central-freight",
                    "northern-balkans-eastern-eu", "hard-restriction-adr-edge"}
        self.assertEqual(groups, expected)

    def test_no_russia_references(self):
        for c in self.corridors:
            low = (c["id"] + " " + c["name"]).lower()
            self.assertNotIn("russia", low)
            self.assertFalse(low.endswith("ru"))
        # every waypoint must map to a region that is not Russia
        ru_ids = {rid for rid, r in self.regions_by_id.items() if r["country_code"] == "RU"}
        self.assertEqual(ru_ids, set(), "regions.json must not contain Russia")

    def test_every_corridor_maps_cleanly_to_regions(self):
        for c in self.corridors:
            mapped = []
            for w in c["waypoints"]:
                mapped.append(map_waypoint_regions(self.regions_by_id, w["lat"], w["lon"]))
            computed = sorted(set().union(*mapped))
            self.assertEqual(sorted(c["regions"]), computed,
                             f"corridor {c['id']} regions do not match coordinate-derived mapping")

    def test_major_european_subregions_covered(self):
        used_regions = set()
        for c in self.corridors:
            used_regions.update(c["regions"])
        # critical freight corridors must be present
        critical = {"ro", "hu", "at", "de-south", "fr-north", "it-north",
                    "pl-west", "cz", "sk", "ch", "nl", "be", "es-north", "gr", "bg"}
        missing = critical - used_regions
        self.assertEqual(missing, set(), f"critical regions not covered by any corridor: {sorted(missing)}")
        # overall breadth: at least 30 distinct regions referenced
        self.assertGreaterEqual(len(used_regions), 30)


class TestSchemaOnlyExit(unittest.TestCase):
    def test_schema_only_exits_zero(self):
        result = subprocess.run(
            [sys.executable, str(HERE / "corridor_suite.py"), "--schema-only"],
            capture_output=True, text=True, timeout=120,
        )
        self.assertEqual(result.returncode, 0,
                         f"schema-only failed with exit {result.returncode}:\n{result.stdout}\n{result.stderr}")
        self.assertIn("PASS", result.stdout)


class TestPhysicalSanityValidator(unittest.TestCase):
    def test_catches_impossible_high_speed(self):
        # 200 km in 1 hour = 200 km/h -> must raise
        with self.assertRaises(ValueError) as ctx:
            check_impossible_speed(200.0, 1.0)
        self.assertIn("impossible", str(ctx.exception).lower())

    def test_catches_impossible_low_speed(self):
        # 10 km in 4 hours = 2.5 km/h -> must raise
        with self.assertRaises(ValueError) as ctx:
            check_impossible_speed(10.0, 4.0)
        self.assertIn("impossible", str(ctx.exception).lower())

    def test_accepts_plausible_speed(self):
        speed = check_impossible_speed(300.0, 4.0)  # 75 km/h
        self.assertAlmostEqual(speed, 75.0, places=1)

    def test_catches_zero_time(self):
        with self.assertRaises(ValueError):
            check_impossible_speed(100.0, 0.0)

    def test_missing_route_geometry_detected(self):
        # a corridor with a single waypoint cannot produce a route -> validate_corridor must fail
        bad = {"id": "bad-01", "name": "Degenerate", "group": "ro-hu-at",
               "waypoints": [{"name": "Bucharest", "lat": 44.4268, "lon": 26.1027}],
               "truck": {"height_m": 4.0, "width_m": 2.55, "length_m": 16.5, "weight_t": 40.0,
                         "axle_weight_t": 11.5, "euro_class": 6, "tunnel_code": 0, "hazmat": False},
               "regions": ["ro"]}
        with self.assertRaises(ValueError):
            validate_corridor(bad, {r["id"]: r for r in load_json(REGIONS_PATH)["regions"]}, set())

    def test_straight_distance_out_of_bounds_detected(self):
        # two points ~8000 km apart -> straight distance exceeds MAX_STRAIGHT_KM (6000)
        far = {"id": "far-01", "name": "Far", "group": "ro-hu-at",
               "waypoints": [{"name": "A", "lat": 44.4, "lon": 26.1},
                             {"name": "B", "lat": 44.4, "lon": 126.1}],  # 100 deg lon apart at lat 44 -> ~8000 km
               "truck": {"height_m": 4.0, "width_m": 2.55, "length_m": 16.5, "weight_t": 40.0,
                         "axle_weight_t": 11.5, "euro_class": 6, "tunnel_code": 0, "hazmat": False},
               "regions": ["ro"]}
        with self.assertRaises(ValueError) as ctx:
            validate_physical_sanity(far)
        self.assertIn("straight-line distance", str(ctx.exception).lower())


class TestTruckProfileValidation(unittest.TestCase):
    def test_rejects_axle_above_gross_weight(self):
        truck = {"height_m": 4.0, "width_m": 2.55, "length_m": 16.5, "weight_t": 30.0,
                 "axle_weight_t": 40.0, "euro_class": 6, "tunnel_code": 0, "hazmat": False}
        with self.assertRaises(ValueError):
            validate_truck_profile(truck)

    def test_rejects_euro_class_out_of_range(self):
        truck = {"height_m": 4.0, "width_m": 2.55, "length_m": 16.5, "weight_t": 40.0,
                 "axle_weight_t": 11.5, "euro_class": 9, "tunnel_code": 0, "hazmat": False}
        with self.assertRaises(ValueError):
            validate_truck_profile(truck)

    def test_rejects_tunnel_code_out_of_range(self):
        truck = {"height_m": 4.0, "width_m": 2.55, "length_m": 16.5, "weight_t": 40.0,
                 "axle_weight_t": 11.5, "euro_class": 6, "tunnel_code": 7, "hazmat": False}
        with self.assertRaises(ValueError):
            validate_truck_profile(truck)


if __name__ == "__main__":
    unittest.main()