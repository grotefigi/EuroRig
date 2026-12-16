"""Pack v3 specification and strict validators for EuroRig continental packs.

EuroRig v2 moves from single-country packages to a modular continental format:
one `europe-base` pack (Level-0 highway tiles + Europe basemap + search DB)
plus ~42 regional packs sliced from ONE coherent Valhalla build. Every pack
carries the same `build_id` so Android can ref-count shared tiles correctly.
"""
import json
import re
import sqlite3
from pathlib import Path

FORMAT_V3 = 3
ENGINE = "valhalla"
NATIVE_VERSION = "0.6.3"
MAX_ASSET_BYTES = 2 * 1024 * 1024 * 1024 - 1
BASE_REQUIRED_ENTRIES = frozenset({"manifest.json", "tiles_list.json", "routing_tiles.tar", "map.pmtiles", "search.sqlite"})
REGION_REQUIRED_ENTRIES = frozenset({"manifest.json", "tiles_list.json", "routing_tiles.tar", "map.pmtiles", "search.sqlite", "way_rules.sqlite"})
TILE_PATH_RE = re.compile(r"^[012]/(?:\d{3}/)*\d{3}\.gph$")

SLUG_RE = re.compile(r"^[a-z0-9-]+$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def _check_bbox(bbox):
    _require(isinstance(bbox, (list, tuple)) and len(bbox) == 4,
             "bbox must be a list of 4 numbers [south, west, north, east]")
    south, west, north, east = bbox
    for value in (south, west, north, east):
        _require(isinstance(value, (int, float)) and not isinstance(value, bool),
                 f"bbox entries must be numeric: {value!r}")
    _require(-90 <= south < north <= 90, f"invalid bbox latitude range: {bbox}")
    _require(-180 <= west < east <= 180, f"invalid bbox longitude range: {bbox}")


def validate_regions_config(config):
    """Validate the regions.json catalog structure and every region entry."""
    _require(isinstance(config, dict), "regions config must be a JSON object")
    _require(config.get("version") == FORMAT_V3, f"regions config version must be {FORMAT_V3}")
    _require(config.get("coverage") == "europe-excluding-russia",
             "regions coverage must be 'europe-excluding-russia'")
    regions = config.get("regions")
    _require(isinstance(regions, list) and regions, "regions config must contain a non-empty 'regions' list")

    ids = set()
    for region in regions:
        _require(isinstance(region, dict), f"region entry must be an object: {region!r}")
        rid = region.get("id")
        _require(isinstance(rid, str) and SLUG_RE.fullmatch(rid),
                 f"region id must match ^[a-z0-9-]+$: {rid!r}")
        if rid.lower() in ("ru", "russia"):
            raise ValueError(f"Russia is excluded from EuroRig coverage: region id '{rid}'")
        _require(rid not in ids, f"duplicate region id: {rid}")
        ids.add(rid)

        name = region.get("name")
        _require(isinstance(name, str) and name.strip(), f"region '{rid}' must have a non-empty name")
        country_code = region.get("country_code")
        _require(isinstance(country_code, str) and len(country_code) == 2 and country_code.isupper(),
                 f"region '{rid}' country_code must be a 2-letter uppercase code: {country_code!r}")
        _check_bbox(region.get("bbox"))

        neighbors = region.get("neighbors")
        _require(isinstance(neighbors, list), f"region '{rid}' neighbors must be a list")
        for neighbor in neighbors:
            _require(isinstance(neighbor, str), f"region '{rid}' has a non-string neighbor: {neighbor!r}")

    for region in regions:
        rid = region["id"]
        for neighbor in region["neighbors"]:
            _require(neighbor in ids, f"region '{rid}' references unknown neighbor id '{neighbor}'")
            _require(neighbor != rid, f"region '{rid}' lists itself as a neighbor")


def load_regions(path=None):
    """Load tools/europe/regions.json (default: next to this module) and validate it."""
    if path is None:
        path = Path(__file__).with_name("regions.json")
    with open(path, encoding="utf-8") as stream:
        config = json.load(stream)
    validate_regions_config(config)
    return config


def validate_manifest_v3(manifest):
    """Validate a pack manifest.json against the Pack v3 specification."""
    _require(isinstance(manifest, dict), "manifest must be a JSON object")
    _require(manifest.get("format") == FORMAT_V3, f"manifest format must be {FORMAT_V3}")
    _require(manifest.get("engine") == ENGINE, f"manifest engine must be '{ENGINE}'")
    _require(manifest.get("native_version") == NATIVE_VERSION,
             f"manifest native_version must be '{NATIVE_VERSION}'")

    pack_kind = manifest.get("pack_kind")
    _require(pack_kind in ("base", "region"), f"manifest pack_kind must be 'base' or 'region': {pack_kind!r}")

    pack_id = manifest.get("id")
    _require(isinstance(pack_id, str) and SLUG_RE.fullmatch(pack_id),
             f"manifest id must match ^[a-z0-9-]+$: {pack_id!r}")
    name = manifest.get("name")
    _require(isinstance(name, str) and name.strip(), "manifest name must be a non-empty string")
    build_id = manifest.get("build_id")
    _require(isinstance(build_id, str) and build_id.strip(),
             "manifest build_id must be a non-empty string and identical across all packs from one continental Valhalla build")
    osm_timestamp = manifest.get("osm_timestamp")
    _require(isinstance(osm_timestamp, str) and osm_timestamp.strip(),
             "manifest osm_timestamp must be a non-empty string")
    attribution = manifest.get("attribution")
    _require(isinstance(attribution, str) and "OpenStreetMap" in attribution,
             "manifest attribution must mention OpenStreetMap")
    _check_bbox(manifest.get("bbox"))

    sha256 = manifest.get("sha256")
    _require(isinstance(sha256, dict), "manifest sha256 must be a dict of entry_name -> 64-char lowercase hex digest")
    required = BASE_REQUIRED_ENTRIES if pack_kind == "base" else REGION_REQUIRED_ENTRIES
    for entry in sorted(required - {"manifest.json"}):
        digest = sha256.get(entry)
        _require(isinstance(digest, str) and HEX64_RE.fullmatch(digest),
                 f"manifest sha256 is missing or invalid for required entry '{entry}'")


def validate_tiles_list(tiles_list, pack_kind):
    """Validate tiles_list.json: declared levels must match the pack kind and tile paths."""
    _require(isinstance(tiles_list, dict), "tiles_list must be a JSON object")
    build_id = tiles_list.get("build_id")
    _require(isinstance(build_id, str) and build_id.strip(), "tiles_list build_id must be a non-empty string")
    pack_id = tiles_list.get("pack_id")
    _require(isinstance(pack_id, str) and pack_id.strip(), "tiles_list pack_id must be a non-empty string")

    levels = tiles_list.get("levels")
    _require(isinstance(levels, list) and levels and all(isinstance(level, int) and not isinstance(level, bool) for level in levels),
             f"tiles_list levels must be a non-empty list of integers: {levels!r}")
    if pack_kind == "base":
        _require(levels == [0], f"base pack levels must be exactly [0]: {levels}")
    elif pack_kind == "region":
        _require(set(levels) <= {1, 2}, f"region pack levels must be a subset of [1, 2]: {levels}")
    else:
        raise ValueError(f"unknown pack_kind for tiles_list validation: {pack_kind!r}")

    tiles = tiles_list.get("tiles")
    _require(isinstance(tiles, list), "tiles_list tiles must be a list")
    seen = set()
    allowed_levels = set(levels)
    for tile in tiles:
        _require(isinstance(tile, str) and TILE_PATH_RE.fullmatch(tile),
                 f"tile path is invalid or contains traversal: {tile!r}")
        level = int(tile.split("/", 1)[0])
        _require(level in allowed_levels, f"tile '{tile}' has level {level} which is not declared in levels {levels}")
        _require(tile not in seen, f"duplicate tile in tiles_list: {tile}")
        seen.add(tile)
    _require(tiles == sorted(tiles), "tiles_list tiles must be sorted")


def validate_catalog_v3(catalog):
    """Validate the published catalog.json that Android downloads."""
    _require(isinstance(catalog, dict), "catalog must be a JSON object")
    _require(catalog.get("format") == FORMAT_V3, f"catalog format must be {FORMAT_V3}")
    _require(catalog.get("native_version") == NATIVE_VERSION,
             f"catalog native_version must be '{NATIVE_VERSION}'")
    build_id = catalog.get("build_id")
    _require(isinstance(build_id, str) and build_id.strip(), "catalog build_id must be a non-empty string")
    _require(catalog.get("coverage") == "europe-excluding-russia",
             "catalog coverage must be 'europe-excluding-russia'")

    base_pack = catalog.get("base_pack")
    regions = catalog.get("regions")
    _require(isinstance(base_pack, dict), "catalog base_pack must be an object")
    _require(isinstance(regions, list) and regions, "catalog regions must be a non-empty list")

    seen_ids = set()

    def check_entry(entry, require_country_code):
        _require(isinstance(entry, dict), f"catalog entry must be an object: {entry!r}")
        entry_id = entry.get("id")
        _require(isinstance(entry_id, str) and SLUG_RE.fullmatch(entry_id),
                 f"catalog entry id must match ^[a-z0-9-]+$: {entry_id!r}")
        if entry_id.lower() in ("ru", "russia"):
            raise ValueError(f"Russia is excluded from EuroRig coverage: catalog entry id '{entry_id}'")
        _require(entry_id not in seen_ids, f"duplicate catalog entry id: {entry_id}")
        seen_ids.add(entry_id)

        name = entry.get("name")
        _require(isinstance(name, str) and name.strip(), f"catalog entry '{entry_id}' must have a non-empty name")
        if require_country_code:
            country_code = entry.get("country_code")
            _require(isinstance(country_code, str) and len(country_code) == 2 and country_code.isupper(),
                     f"catalog entry '{entry_id}' country_code must be a 2-letter uppercase code: {country_code!r}")

        url = entry.get("url")
        _require(isinstance(url, str) and url.startswith("https://"),
                 f"catalog entry '{entry_id}' url must start with https://: {url!r}")
        size = entry.get("bytes")
        _require(isinstance(size, int) and not isinstance(size, bool) and 0 < size <= MAX_ASSET_BYTES,
                 f"catalog entry '{entry_id}' bytes must be in (0, {MAX_ASSET_BYTES}]: {size!r}")
        digest = entry.get("sha256")
        _require(isinstance(digest, str) and HEX64_RE.fullmatch(digest),
                 f"catalog entry '{entry_id}' sha256 must be 64 lowercase hex characters: {digest!r}")
        osm_timestamp = entry.get("osm_timestamp")
        _require(isinstance(osm_timestamp, str) and osm_timestamp.strip(),
                 f"catalog entry '{entry_id}' osm_timestamp must be a non-empty string")
        _check_bbox(entry.get("bbox"))
        _require(entry.get("build_id") == build_id,
                 f"catalog entry '{entry_id}' build_id must match the catalog build_id '{build_id}'")

    check_entry(base_pack, require_country_code=False)
    for region in regions:
        check_entry(region, require_country_code=True)


SEARCH_DB_DDL = """
PRAGMA user_version = 3;
CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS places (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    label TEXT NOT NULL,
    category TEXT NOT NULL,
    country TEXT NOT NULL,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    rank INTEGER NOT NULL,
    tags TEXT NOT NULL
);
CREATE VIRTUAL TABLE IF NOT EXISTS places_fts USING fts5(
    label, country, category,
    content='places', content_rowid='id',
    tokenize='unicode61 remove_diacritics 2'
);
CREATE INDEX IF NOT EXISTS places_cat_loc ON places(category, lat, lon);
"""

WAY_RULES_DB_DDL = """
PRAGMA user_version = 3;
CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS way_rules (
    way_id INTEGER PRIMARY KEY,
    height REAL NOT NULL,
    width REAL NOT NULL,
    length REAL NOT NULL,
    weight REAL NOT NULL,
    axle REAL NOT NULL,
    maxaxles INTEGER NOT NULL,
    adr_tunnel INTEGER NOT NULL,
    hazmat_mask INTEGER NOT NULL,
    lez_euro INTEGER NOT NULL,
    access_kind INTEGER NOT NULL,
    flags INTEGER NOT NULL,
    tags TEXT NOT NULL,
    source TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS turn_rules (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    from_way INTEGER NOT NULL,
    to_way INTEGER NOT NULL,
    via_ways TEXT NOT NULL,
    via_node INTEGER,
    kind TEXT NOT NULL,
    conditions TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS turn_rules_from ON turn_rules(from_way);
"""


def init_search_db(conn):
    """Create the canonical search.sqlite schema (FTS5 geocoder, user_version 3)."""
    conn.executescript(SEARCH_DB_DDL)
    conn.commit()


def init_way_rules_db(conn):
    """Create the canonical way_rules.sqlite sidecar schema (ADR/LEZ/delivery, user_version 3)."""
    conn.executescript(WAY_RULES_DB_DDL)
    conn.commit()