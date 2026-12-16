"""End-to-end cross-language golden contract test for EuroRig Pack v3 (T7.2).

Drives the REAL Rust eurorig-pack binary through `pack` + `make-catalog` on minimal
synthetic inputs, then asserts every wire-format invariant that the three consumers
depend on:
  * Python tools/europe/schema.py manifest + tiles-list validators,
  * Android AOSP SQLite FTS4 search layer (user_version 3, places_fts = fts4, no fts5),
  * Java org.eurorig.routing.CatalogV3 parser (exact catalog_v3.json key set).

Runs fully offline in well under 5 seconds and removes its temp directory afterwards.
"""
import hashlib
import io
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from datetime import date
from pathlib import Path

_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

import build_europe  # noqa: E402
import schema        # noqa: E402

BUILD_ID = date.today().isoformat()
BASE_URL = "https://packs.eurorig.example.com/maps-v3"
FIXTURE_PBF = build_europe.REPO_ROOT / "tools" / "fixtures" / "warehouse" / "warehouse.osm.pbf"
REGIONS_JSON = build_europe.REGIONS_JSON

# Mirrors Rust tools/eurorig-pack/src/schema.rs init_search_db exactly (FTS4 for AOSP).
FALLBACK_SEARCH_DDL = """
PRAGMA user_version = 3;
CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS places (
    id INTEGER PRIMARY KEY, name TEXT NOT NULL, label TEXT NOT NULL, category TEXT NOT NULL,
    country TEXT NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL, rank INTEGER NOT NULL, tags TEXT NOT NULL
);
CREATE VIRTUAL TABLE IF NOT EXISTS places_fts USING fts4(
    content='places', label, country, category, tokenize=unicode61 "remove_diacritics=1"
);
"""


def make_ustar_tar(entries):
    """Build a valid USTAR tar archive from [(path, bytes)] with correct checksums.

    Per POSIX ustar: typeflag at byte 156 must be '0' (regular file) BEFORE the
    checksum is computed over all 512 header bytes with the checksum field itself
    treated as eight spaces. Stored as right-justified octal + NUL.
    """
    out = bytearray()
    for path, data in entries:
        header = bytearray(512)

        def put(off, text):
            b = text.encode("ascii")
            header[off:off + len(b)] = b

        put(0, path[:100])                      # name
        put(100, "0000644 ")                    # mode
        put(108, "0000000 ")                    # uid
        put(116, "0000000 ")                    # gid
        put(124, "%011o " % len(data))          # size (octal)
        put(136, "%011o " % 0)                  # mtime
        header[148:156] = b" " * 8              # checksum placeholder
        header[156] = ord("0")                  # typeflag '0' set BEFORE checksum
        put(257, "ustar\x00")                   # magic
        put(263, "00")                          # version
        put(265, "root")                        # uname
        put(297, "root")                        # gname
        checksum = sum(header[:148]) + sum(header[156:]) + 8 * ord(" ")
        header[148:156] = ("%07o\0" % checksum).encode("ascii")
        out += header
        out += data + b"\x00" * ((512 - len(data) % 512) % 512)
    out += b"\x00" * 1024                       # two zero blocks = end of archive
    return bytes(out)


def run(cmd):
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"command failed ({result.returncode}): {' '.join(cmd)}\n{result.stderr}")
    return result.stdout


class CrossLanguageContractTest(unittest.TestCase):
    """One pipeline run in setUpClass; each invariant gets its own test method."""

    @classmethod
    def setUpClass(cls):
        try:
            cls.exe = build_europe.locate_eurorig_pack()
        except FileNotFoundError as exc:
            raise unittest.SkipTest(str(exc))
        cls.tmp = Path(tempfile.mkdtemp(prefix="eurocontract_"))
        cls.regions_cfg = schema.load_regions()
        ro = next(r for r in cls.regions_cfg["regions"] if r["id"] == "ro")
        cls.ro_bbox_str = ",".join(str(x) for x in ro["bbox"])

        inputs = cls.tmp / "inputs"
        base_dir, ro_dir = inputs / "base", inputs / "ro"
        base_dir.mkdir(parents=True), ro_dir.mkdir(parents=True)

        # USTAR routing tiles with proper checksums.
        base_tar = make_ustar_tar([("0/001/002.gph", b"GPH-SYNTHETIC-BASE-001")])
        ro_tar = make_ustar_tar([("1/031/079.gph", b"GPH-SYNTHETIC-RO-079")])
        (base_dir / "routing_tiles.tar").write_bytes(base_tar)
        (ro_dir / "routing_tiles.tar").write_bytes(ro_tar)

        # tiles_list.json per pack kind.
        base_tiles = {"build_id": BUILD_ID, "pack_id": "europe-base", "levels": [0], "tiles": ["0/001/002.gph"]}
        ro_tiles = {"build_id": BUILD_ID, "pack_id": "ro", "levels": [1], "tiles": ["1/031/079.gph"]}
        (base_dir / "tiles_list.json").write_text(json.dumps(base_tiles), encoding="utf-8")
        (ro_dir / "tiles_list.json").write_text(json.dumps(ro_tiles), encoding="utf-8")

        # Minimal valid PMTiles stub (exact parity with the real pipeline).
        base_pmtiles = inputs / "base" / "map.pmtiles"
        ro_pmtiles = inputs / "ro" / "map.pmtiles"
        build_europe.write_stub_pmtiles(base_pmtiles)
        build_europe.write_stub_pmtiles(ro_pmtiles)

        # Real search.sqlite from the repo fixture via Rust build-search.
        cls.search_db_src = inputs / "search.sqlite"
        if FIXTURE_PBF.is_file():
            run([cls.exe, "build-search", "--in", str(FIXTURE_PBF), "--out", str(cls.search_db_src),
                 "--country", "RO", f"--bbox={cls.ro_bbox_str}", "--build-id", BUILD_ID])
            cls.fixture_used = True
        else:
            conn = sqlite3.connect(str(cls.search_db_src))
            try:
                conn.executescript(FALLBACK_SEARCH_DDL)
                conn.execute("INSERT INTO places (name, label, category, country, lat, lon, rank, tags) "
                             "VALUES ('Synthetic Place', 'Synthetic Place', 'city', 'RO', 45.0, 25.0, 100, '{}')")
                conn.execute("INSERT INTO places_fts(places_fts) VALUES('rebuild')")
                conn.commit()
            finally:
                conn.close()
            cls.fixture_used = False

        # Real way_rules.sqlite with user_version=3 and way_rules table.
        cls.way_rules_src = inputs / "way_rules.sqlite"
        conn = sqlite3.connect(str(cls.way_rules_src))
        try:
            schema.init_way_rules_db(conn)
            conn.execute("INSERT INTO way_rules (way_id, height, width, length, weight, axle, maxaxles, "
                         "adr_tunnel, hazmat_mask, lez_euro, access_kind, flags, tags, source) "
                         "VALUES (2002, 3.5, 7.0, 111.0, 18.0, 2.5, 2, 0, 0, 0, 0, 0, '{}', 'osm-fixture')")
            conn.commit()
        finally:
            conn.close()

        # Rust pack for both kinds.
        cls.dist = cls.tmp / "dist"
        cls.dist.mkdir(parents=True)
        base_out = cls.dist / "europe-base.eurorig3"
        ro_out = cls.dist / "ro.eurorig3"
        run([cls.exe, "pack", "--kind", "base", "--id", "europe-base", "--name", "Europe Base",
             "--build-id", BUILD_ID, "--osm-timestamp", BUILD_ID, f"--bbox={cls.ro_bbox_str}",
             "--routing-tar", str(base_dir / "routing_tiles.tar"),
             "--tiles-list", str(base_dir / "tiles_list.json"),
             "--map-pmtiles", str(base_pmtiles),
             "--search-db", str(cls.search_db_src),
             "--out", str(base_out)])
        run([cls.exe, "pack", "--kind", "region", "--id", "ro", "--name", ro["name"],
             "--build-id", BUILD_ID, "--osm-timestamp", BUILD_ID, f"--bbox={cls.ro_bbox_str}",
             "--routing-tar", str(ro_dir / "routing_tiles.tar"),
             "--tiles-list", str(ro_dir / "tiles_list.json"),
             "--map-pmtiles", str(ro_pmtiles),
             "--search-db", str(cls.search_db_src),
             "--way-rules", str(cls.way_rules_src),
             "--out", str(ro_out)])

        # make-catalog with --base AND --regions-dir pointing at the SAME dist dir:
        # exercises the permanent europe-base duplicate-skip fix.
        cls.catalog_path = cls.dist / "catalog_v3.json"
        run([cls.exe, "make-catalog", "--build-id", BUILD_ID, "--base-url", BASE_URL,
             "--base", str(base_out), "--regions-dir", str(cls.dist),
             "--regions-config", str(REGIONS_JSON), "--out", str(cls.catalog_path)])

        cls.catalog = json.loads(cls.catalog_path.read_text(encoding="utf-8"))
        cls.packs = {}
        cls.archives = {}
        for out in (base_out, ro_out):
            with zipfile.ZipFile(out) as zf:
                cls.packs[out.stem] = {name: zf.read(name) for name in zf.namelist()}
            cls.archives[out.stem] = out.read_bytes()

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    # ---- Contract 1: Python schema.py manifest + tiles-list validation ----
    def test_python_schema_manifest_contract(self):
        for pack_id, kind in (("europe-base", "base"), ("ro", "region")):
            manifest = json.loads(self.packs[pack_id]["manifest.json"].decode("utf-8"))
            schema.validate_manifest_v3(manifest)  # raises on any drift
            self.assertEqual(manifest["format"], schema.FORMAT_V3)
            self.assertEqual(manifest["engine"], schema.ENGINE)
            self.assertEqual(manifest["native_version"], schema.NATIVE_VERSION)
            self.assertEqual(manifest["pack_kind"], kind)
            self.assertEqual(manifest["build_id"], BUILD_ID)
            # Rust sha256_file must equal Python hashlib on the packed bytes.
            for entry, declared in manifest["sha256"].items():
                actual = hashlib.sha256(self.packs[pack_id][entry]).hexdigest()
                self.assertEqual(actual, declared, f"sha256 mismatch for {pack_id}/{entry}")
            tiles_list = json.loads(self.packs[pack_id]["tiles_list.json"].decode("utf-8"))
            schema.validate_tiles_list(tiles_list, kind)

    # ---- Contract 2: Android AOSP SQLite FTS4 search layer ----
    def test_android_fts4_search_contract(self):
        db_path = self.tmp / "search_check.sqlite"
        db_path.write_bytes(self.packs["ro"]["search.sqlite"])
        conn = sqlite3.connect(str(db_path))
        try:
            version = conn.execute("PRAGMA user_version").fetchone()[0]
            self.assertEqual(version, 3, "search.sqlite must carry PRAGMA user_version = 3 for FederatedSearch")
            rows = conn.execute("SELECT name, sql FROM sqlite_master WHERE sql IS NOT NULL").fetchall()
            fts_rows = [sql for name, sql in rows if name == "places_fts"]
            self.assertTrue(fts_rows, "search.sqlite must contain a places_fts virtual table")
            self.assertIn("fts4", fts_rows[0].lower(), "places_fts must use SQLite FTS4 (AOSP compatibility)")
            for name, sql in rows:
                self.assertNotIn("fts5", sql.lower(), f"no fts5 allowed anywhere in search.sqlite ({name})")
        finally:
            conn.close()

    # ---- Contract 3: Rust make-catalog <-> Java CatalogV3 exact JSON keys ----
    def test_catalog_v3_exact_key_contract(self):
        catalog = self.catalog
        self.assertEqual(set(catalog.keys()), {"format", "build_id", "base_url", "generated_at", "base_pack", "regions"})
        self.assertEqual(catalog["format"], 3)
        self.assertEqual(catalog["build_id"], BUILD_ID)
        self.assertTrue(catalog["base_url"].startswith("https://"))
        self.assertIsInstance(catalog["generated_at"], str)
        self.assertTrue(catalog["generated_at"].strip())

        base = catalog["base_pack"]
        self.assertEqual(set(base.keys()), {"id", "name", "url", "sha256", "size_bytes"})
        self.assertEqual(base["id"], "europe-base")
        self.assertTrue(re.fullmatch(r"[0-9a-f]{64}", base["sha256"]))
        self.assertGreater(base["size_bytes"], 0)
        self.assertTrue(base["url"].startswith("https://"))
        # Catalog digest/size must match the real packed artifact byte-for-byte.
        self.assertEqual(hashlib.sha256(self.archives["europe-base"]).hexdigest(), base["sha256"])
        self.assertEqual(os.path.getsize(self.dist / "europe-base.eurorig3"), base["size_bytes"])

        regions = catalog["regions"]
        self.assertIsInstance(regions, list)
        ids = [r["id"] for r in regions]
        self.assertIn("ro", ids)
        self.assertNotIn("europe-base", ids, "europe-base must not duplicate into regions (skip fix)")
        for rid in ids:
            self.assertNotIn(rid.lower(), ("ru", "russia"), "Russia excluded from catalog")

        ro_entry = next(r for r in regions if r["id"] == "ro")
        self.assertEqual(set(ro_entry.keys()), {"id", "name", "url", "sha256", "size_bytes"})
        self.assertTrue(re.fullmatch(r"[0-9a-f]{64}", ro_entry["sha256"]))
        self.assertGreater(ro_entry["size_bytes"], 0)
        self.assertTrue(ro_entry["url"].startswith("https://"))
        self.assertEqual(hashlib.sha256(self.archives["ro"]).hexdigest(), ro_entry["sha256"])
        self.assertEqual(os.path.getsize(self.dist / "ro.eurorig3"), ro_entry["size_bytes"])

    # ---- Contract 4: Rust query-search on the real fixture DB ----
    def test_rust_query_search_fixture_hits(self):
        if not self.fixture_used:
            self.skipTest("warehouse PBF fixture missing; query-search not exercised")
        out = run([self.exe, "query-search", "--db", str(self.search_db_src), "--q", "main"])
        self.assertIn("Results for 'main'", out)
        self.assertIn("[street]", out)

    # ---- USTAR tar structural validity (checksum + typeflag) ----
    def test_ustar_routing_tar_checksum_and_typeflag(self):
        raw = self.packs["ro"]["routing_tiles.tar"]
        tf = tarfile.open(fileobj=io.BytesIO(raw))
        members = tf.getmembers()
        self.assertEqual([m.name for m in members], ["1/031/079.gph"])
        hdr = raw[:512]
        self.assertEqual(hdr[156:157], b"0", "USTAR typeflag must be '0' (regular file)")
        stored = int(hdr[148:155].decode("ascii").strip(), 8)
        computed = sum(hdr[:148]) + sum(hdr[156:]) + 8 * ord(" ")
        self.assertEqual(stored, computed, "USTAR checksum must match header bytes")


if __name__ == "__main__":
    unittest.main(verbosity=2)
