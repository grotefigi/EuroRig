"""Unit tests for the Pack v3 specification module (tools/europe/schema.py)."""
import sqlite3
import unittest

from schema import (
    BASE_REQUIRED_ENTRIES,
    FORMAT_V3,
    MAX_ASSET_BYTES,
    NATIVE_VERSION,
    REGION_REQUIRED_ENTRIES,
    init_search_db,
    init_way_rules_db,
    load_regions,
    validate_catalog_v3,
    validate_manifest_v3,
    validate_regions_config,
    validate_tiles_list,
)


def base_manifest(**overrides):
    manifest = {
        "format": FORMAT_V3,
        "engine": "valhalla",
        "native_version": NATIVE_VERSION,
        "pack_kind": "base",
        "id": "europe-base",
        "name": "Europe Base Pack",
        "build_id": "euro-v3-build-001",
        "osm_timestamp": "2024-01-01T00:00:00Z",
        "attribution": "© OpenStreetMap contributors",
        "bbox": [43.6, 20.2, 48.3, 29.75],
        "sha256": {name: "a" * 64 for name in BASE_REQUIRED_ENTRIES if name != "manifest.json"},
    }
    manifest.update(overrides)
    return manifest


def region_manifest(**overrides):
    manifest = base_manifest(pack_kind="region", id="ro", name="Romania")
    manifest["sha256"] = {name: "b" * 64 for name in REGION_REQUIRED_ENTRIES if name != "manifest.json"}
    manifest.update(overrides)
    return manifest


def catalog_entry(entry_id, name, country_code=None, url="https://example.com/pack.zip", size=1000):
    entry = {
        "id": entry_id,
        "name": name,
        "url": url,
        "bytes": size,
        "sha256": "c" * 64,
        "osm_timestamp": "2024-01-01T00:00:00Z",
        "bbox": [43.6, 20.2, 48.3, 29.75],
        "build_id": "euro-v3-build-001",
    }
    if country_code is not None:
        entry["country_code"] = country_code
    return entry


def valid_catalog():
    return {
        "format": FORMAT_V3,
        "native_version": NATIVE_VERSION,
        "build_id": "euro-v3-build-001",
        "coverage": "europe-excluding-russia",
        "base_pack": catalog_entry("europe-base", "Europe Base Pack"),
        "regions": [catalog_entry("ro", "Romania", country_code="RO")],
    }


class RegionsConfigTests(unittest.TestCase):
    def test_regions_json_loads_and_is_valid(self):
        config = load_regions()
        self.assertEqual(config["version"], FORMAT_V3)
        self.assertEqual(config["coverage"], "europe-excluding-russia")
        ids = {region["id"] for region in config["regions"]}
        self.assertIn("ro", ids)
        self.assertIn("hu", ids)
        self.assertIn("at", ids)

    def test_proof_corridor_mutual_neighbors(self):
        config = load_regions()
        by_id = {region["id"]: region for region in config["regions"]}
        self.assertIn("hu", by_id["ro"]["neighbors"])
        self.assertIn("ro", by_id["hu"]["neighbors"])
        self.assertIn("at", by_id["hu"]["neighbors"])
        self.assertIn("hu", by_id["at"]["neighbors"])

    def test_russia_excluded(self):
        config = load_regions()
        ids = {region["id"] for region in config["regions"]}
        self.assertNotIn("ru", ids)
        self.assertNotIn("russia", ids)

    def test_all_bboxes_valid_and_neighbors_resolve(self):
        config = load_regions()
        validate_regions_config(config)
        ids = {region["id"] for region in config["regions"]}
        for region in config["regions"]:
            south, west, north, east = region["bbox"]
            self.assertLess(south, north)
            self.assertLess(west, east)
            for neighbor in region["neighbors"]:
                self.assertIn(neighbor, ids)


class ManifestTests(unittest.TestCase):
    def test_valid_base_manifest_accepted(self):
        validate_manifest_v3(base_manifest())

    def test_valid_region_manifest_accepted(self):
        validate_manifest_v3(region_manifest())

    def test_rejects_wrong_format(self):
        with self.assertRaises(ValueError):
            validate_manifest_v3(base_manifest(format=2))

    def test_rejects_wrong_engine(self):
        with self.assertRaises(ValueError):
            validate_manifest_v3(base_manifest(engine="osrm"))

    def test_rejects_missing_entry_hash(self):
        manifest = base_manifest()
        del manifest["sha256"]["map.pmtiles"]
        with self.assertRaises(ValueError):
            validate_manifest_v3(manifest)

    def test_rejects_invalid_hash_format(self):
        manifest = base_manifest()
        manifest["sha256"]["search.sqlite"] = "z" * 64
        with self.assertRaises(ValueError):
            validate_manifest_v3(manifest)

    def test_rejects_missing_attribution_keyword(self):
        with self.assertRaises(ValueError):
            validate_manifest_v3(base_manifest(attribution="© Acme Corp"))

    def test_rejects_invalid_bbox(self):
        with self.assertRaises(ValueError):
            validate_manifest_v3(base_manifest(bbox=[48.3, 20.2, 43.6, 29.75]))


class TilesListTests(unittest.TestCase):
    def test_base_levels_must_be_zero(self):
        validate_tiles_list({"build_id": "b1", "pack_id": "europe-base", "levels": [0],
                             "tiles": ["0/123.gph", "0/456/789.gph"]}, "base")
        with self.assertRaises(ValueError):
            validate_tiles_list({"build_id": "b1", "pack_id": "europe-base", "levels": [1],
                                 "tiles": ["1/234.gph"]}, "base")

    def test_region_levels_subset_of_1_2(self):
        validate_tiles_list({"build_id": "b1", "pack_id": "ro", "levels": [1, 2],
                             "tiles": ["1/123.gph", "2/456.gph"]}, "region")
        with self.assertRaises(ValueError):
            validate_tiles_list({"build_id": "b1", "pack_id": "ro", "levels": [0],
                                 "tiles": ["0/123.gph"]}, "region")

    def test_rejects_path_traversal(self):
        with self.assertRaises(ValueError):
            validate_tiles_list({"build_id": "b1", "pack_id": "europe-base", "levels": [0],
                                 "tiles": ["../0/123.gph"]}, "base")

    def test_rejects_duplicate_tiles(self):
        with self.assertRaises(ValueError):
            validate_tiles_list({"build_id": "b1", "pack_id": "europe-base", "levels": [0],
                                 "tiles": ["0/123.gph", "0/123.gph"]}, "base")

    def test_rejects_level_mismatch(self):
        with self.assertRaises(ValueError):
            validate_tiles_list({"build_id": "b1", "pack_id": "europe-base", "levels": [0],
                                 "tiles": ["1/456.gph"]}, "base")


class CatalogTests(unittest.TestCase):
    def test_valid_catalog_accepted(self):
        validate_catalog_v3(valid_catalog())

    def test_rejects_build_id_mismatch(self):
        catalog = valid_catalog()
        catalog["base_pack"]["build_id"] = "different-build"
        with self.assertRaises(ValueError):
            validate_catalog_v3(catalog)

    def test_rejects_http_url(self):
        catalog = valid_catalog()
        catalog["regions"][0]["url"] = "http://example.com/pack.zip"
        with self.assertRaises(ValueError):
            validate_catalog_v3(catalog)

    def test_rejects_asset_at_or_above_2gib(self):
        catalog = valid_catalog()
        catalog["base_pack"]["bytes"] = 2 * 1024 ** 3
        with self.assertRaises(ValueError):
            validate_catalog_v3(catalog)

    def test_accepts_asset_at_max_cap(self):
        catalog = valid_catalog()
        catalog["base_pack"]["bytes"] = MAX_ASSET_BYTES
        validate_catalog_v3(catalog)

    def test_rejects_russia_id(self):
        catalog = valid_catalog()
        catalog["regions"].append(catalog_entry("ru", "Russia", country_code="RU"))
        with self.assertRaises(ValueError):
            validate_catalog_v3(catalog)

    def test_rejects_duplicate_ids(self):
        catalog = valid_catalog()
        catalog["regions"].append(catalog_entry("ro", "Romania Duplicate", country_code="RO"))
        with self.assertRaises(ValueError):
            validate_catalog_v3(catalog)


class DatabaseTests(unittest.TestCase):
    def test_search_db_fts_diacritic_insensitive(self):
        conn = sqlite3.connect(":memory:")
        init_search_db(conn)
        self.assertEqual(conn.execute("PRAGMA user_version").fetchone()[0], 3)
        tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        self.assertIn("places", tables)
        self.assertIn("places_fts", tables)
        conn.execute(
            "INSERT INTO places (id, name, label, category, country, lat, lon, rank, tags) "
            "VALUES (1, 'București', 'București', 'city', 'RO', 44.43, 26.10, 1, '{}')"
        )
        conn.execute(
            "INSERT INTO places_fts (rowid, label, country, category) VALUES (1, 'București', 'RO', 'city')"
        )
        rows = conn.execute("SELECT rowid FROM places_fts WHERE places_fts MATCH 'bucuresti'").fetchall()
        self.assertEqual(rows, [(1,)])
        conn.close()

    def test_way_rules_db_schema(self):
        conn = sqlite3.connect(":memory:")
        init_way_rules_db(conn)
        self.assertEqual(conn.execute("PRAGMA user_version").fetchone()[0], 3)
        tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        self.assertIn("way_rules", tables)
        self.assertIn("turn_rules", tables)
        conn.execute(
            "INSERT INTO way_rules (way_id, height, width, length, weight, axle, maxaxles, adr_tunnel, "
            "hazmat_mask, lez_euro, access_kind, flags, tags, source) "
            "VALUES (100, 4.5, 7.5, 20.0, 40.0, 11.5, 5, 1, 3, 0, 0, 0, '{}', 'osm')"
        )
        conn.execute(
            "INSERT INTO turn_rules (from_way, to_way, via_ways, kind, conditions) "
            "VALUES (100, 200, '[]', 'no_left_turn', '{}')"
        )
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM way_rules").fetchone()[0], 1)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM turn_rules").fetchone()[0], 1)
        conn.close()


if __name__ == "__main__":
    unittest.main()