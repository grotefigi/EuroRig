"""EuroRig v2 continental build pipeline runner (tools/europe/build_europe.py).

Orchestrates a coherent multi-country EuroRig Pack v3 build:
  Geofabrik PBF fetch (deduplicated per parent country) -> ONE coherent Valhalla
  build across all unique parent-country PBFs -> Rust eurorig-pack slice/search/scan/pack
  (europe-base + regions, real bboxes and country codes) -> Planetiler .pmtiles -> catalog_v3.json.

Usage examples:
  python tools/europe/build_europe.py --regions ro,hu,at --work /tmp/eurobuild --dry-run
  python tools/europe/build_europe.py --all-europe --work D:\\eurobuild --base-url https://packs.example.com --planetiler-jar D:\\tools\\planetiler.jar
"""
import argparse
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import urllib.request
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
EURIG_PACK_MANIFEST = REPO_ROOT / "tools" / "eurorig-pack" / "Cargo.toml"
EURIG_PACK_RELEASE_DIR = REPO_ROOT / "tools" / "eurorig-pack" / "target" / "release"
REGIONS_JSON = REPO_ROOT / "tools" / "europe" / "regions.json"
VALHALLA_DEFAULT_CONFIG = REPO_ROOT / "app" / "src" / "main" / "assets" / "valhalla-default.json"
JDK21_HOME = REPO_ROOT / ".toolchain" / "jdk21"

# Geofabrik extract slugs for European countries (Russia excluded by design).
# Subregions map to their parent country extract so ONE coherent Valhalla build
# can consume them together and the shared PBF is downloaded exactly once.
GEOFRIABK_SLUGS = {
    "ro": "europe/romania",
    "hu": "europe/hungary",
    "at": "europe/austria",
    "de-north": "europe/germany",
    "de-south": "europe/germany",
    "fr-north": "europe/france",
    "fr-south": "europe/france",
    "it-north": "europe/italy",
    "it-south": "europe/italy",
    "es-north": "europe/spain",
    "es-south": "europe/spain",
    "pl-west": "europe/poland",
    "pl-east": "europe/poland",
    "uk-north": "europe/united-kingdom",
    "uk-south": "europe/united-kingdom",
    "md": "europe/moldova",
    "bg": "europe/bulgaria",
    "cz": "europe/czech-republic",
    "sk": "europe/slovakia",
    "nl": "europe/netherlands",
    "be": "europe/belgium",
    "lu": "europe/luxembourg",
    "ch": "europe/switzerland",
    "li": "europe/liechtenstein",
    "dk": "europe/denmark",
    "se": "europe/sweden",
    "no": "europe/norway",
    "fi": "europe/finland",
    "pt": "europe/portugal",
    "ie": "europe/ireland-and-northern-ireland",
    "gr": "europe/greece",
    "hr": "europe/croatia",
    "si": "europe/slovenia",
    "rs": "europe/serbia",
    "ba": "europe/bosnia-herzegovina",
    "me": "europe/montenegro",
    "mk": "europe/macedonia",
    "al": "europe/albania",
    "xk": "europe/kosovo",
    "lt": "europe/lithuania",
    "lv": "europe/latvia",
    "ee": "europe/estonia",
    "ua": "europe/ukraine",
    "by": "europe/belarus",
    "cy": "europe/cyprus",
    "mt": "europe/malta",
    "is": "europe/iceland",
    "ad": "europe/andorra",
    "mc": "europe/monaco",
    "tr-west": "europe/turkey",
}

RUSSIA_SLUGS = {"ru", "russia"}

# Strictly separate from --base-url (catalog publication URLs only).
GEOFRIABK_BASE_URL = "https://download.geofabrik.de"


def load_regions():
    with open(REGIONS_JSON, encoding="utf-8") as f:
        return json.load(f)


def region_def(regions_cfg, rid):
    for r in regions_cfg["regions"]:
        if r["id"].lower() == rid.strip().lower():
            return r
    available = ", ".join(r["id"] for r in regions_cfg["regions"])
    raise ValueError(f"unknown region id '{rid}' (available in regions.json: {available})")


def resolve_geofabrik_url(region_id, geofabrik_base=GEOFRIABK_BASE_URL):
    """Map a EuroRig region id to its Geofabrik PBF download URL.

    Emits the live `-latest.osm.pbf` extract (e.g. europe/romania-latest.osm.pbf).
    Subregions (de-north, de-south, fr-north, ...) resolve to their parent country
    extract so ONE coherent Valhalla build can consume them together and the shared
    PBF is downloaded once. Russia is rejected outright.
    """
    rid = region_id.strip().lower()
    if rid in RUSSIA_SLUGS:
        raise ValueError(f"Russia is excluded from EuroRig coverage: region id '{region_id}'")
    slug = GEOFRIABK_SLUGS.get(rid)
    if slug is None:
        available = ", ".join(sorted(GEOFRIABK_SLUGS))
        raise ValueError(f"unknown region id '{region_id}' (available Geofabrik slugs: {available})")
    return f"{geofabrik_base.rstrip('/')}/{slug}-latest.osm.pbf"


def resolve_pbf_dest(rid, work_dir, pbf_cache=None):
    """Local PBF path for a region id.

    With --pbf-cache, reuse an already-downloaded FLAT file
    (<cache>/<slug-basename>-latest.osm.pbf) before falling back to the nested
    Geofabrik layout (<cache>/europe/<slug>-latest.osm.pbf). Without a cache,
    downloads land under <work_dir>/pbf/.
    """
    slug = GEOFRIABK_SLUGS[rid.strip().lower()]
    if pbf_cache:
        flat = Path(pbf_cache) / f"{slug.split('/')[-1]}-latest.osm.pbf"
        if flat.exists():
            return str(flat)
        return str(Path(pbf_cache) / f"{slug}-latest.osm.pbf")
    return str(Path(work_dir) / "pbf" / f"{slug}-latest.osm.pbf")


def union_bbox(regions_cfg, region_ids):
    """Real union bbox [south, west, north, east] of the selected regions."""
    bboxes = [region_def(regions_cfg, rid)["bbox"] for rid in region_ids]
    return [
        min(b[0] for b in bboxes),
        min(b[1] for b in bboxes),
        max(b[2] for b in bboxes),
        max(b[3] for b in bboxes),
    ]


def generate_valhalla_config(work_dir, jobs):
    """Load app/src/main/assets/valhalla-default.json and retarget it to this build.

    Sets mjolnir.tile_dir/admin/timezone to the work dir, concurrency=jobs, and
    removes tile_extract/tile_url/traffic_extract (no tar pre-extracts).
    Returns the path of the written <work>/valhalla_config.json.
    """
    config = json.loads(VALHALLA_DEFAULT_CONFIG.read_text(encoding="utf-8"))
    mj = config["mjolnir"]
    mj["tile_dir"] = str(Path(work_dir) / "valhalla_tiles")
    mj["admin"] = str(Path(work_dir) / "admins.sqlite")
    mj["timezone"] = str(Path(work_dir) / "timezones.sqlite")
    mj["concurrency"] = jobs
    for key in ("tile_extract", "tile_url", "traffic_extract"):
        mj.pop(key, None)
    config_path = Path(work_dir) / "valhalla_config.json"
    config_path.parent.mkdir(parents=True, exist_ok=True)
    config_path.write_text(json.dumps(config), encoding="utf-8")
    return str(config_path)


def locate_valhalla_binaries():
    """Import the package as `valhalla` (pyvalhalla installs it under that name)."""
    import valhalla  # noqa: F401 - ensures the package is installed
    pkg_dir = Path(valhalla.__file__).parent
    bin_dir = pkg_dir / "bin"
    suffix = ".exe" if os.name == "nt" else ""
    admins = bin_dir / f"valhalla_build_admins{suffix}"
    tiles = bin_dir / f"valhalla_build_tiles{suffix}"
    if not admins.is_file() or not tiles.is_file():
        raise FileNotFoundError(f"valhalla native build tools missing under {bin_dir}")
    return str(admins), str(tiles)


def valhalla_env():
    """Prepend the pyvalhalla.libs DLL directory to PATH (Windows wheels bundle dependent DLLs)."""
    import valhalla
    libs_dir = Path(valhalla.__file__).parent.parent / "pyvalhalla.libs"
    env = os.environ.copy()
    env["PATH"] = str(libs_dir) + os.pathsep + env.get("PATH", "")
    return env


def locate_eurorig_pack():
    """Prefer the compiled Rust binary in target/release; fall back to PATH."""
    exe_name = "eurorig-pack.exe" if os.name == "nt" else "eurorig-pack"
    release_exe = EURIG_PACK_RELEASE_DIR / exe_name
    if release_exe.is_file():
        return str(release_exe)
    which = shutil.which("eurorig-pack")
    if which:
        return which
    raise FileNotFoundError(
        f"eurorig-pack binary not found at {release_exe} and not on PATH; run cargo build --release first")


def locate_java(explicit_java=None):
    """Prefer explicit --planetiler-java / PLANETILER_JAVA / JAVA25_HOME / local jdk25
    (Planetiler 0.10+ requires Java 25+), falling back to .toolchain/jdk21 and PATH."""
    if explicit_java:
        p = Path(explicit_java)
        if p.is_file():
            return str(p)
        raise FileNotFoundError(f"explicit --planetiler-java not found: {explicit_java}")
    for env_var in ("PLANETILER_JAVA", "JAVA25_HOME"):
        val = os.environ.get(env_var)
        if val:
            vp = Path(val)
            if vp.is_file():
                return str(vp)
            for cand in sorted(vp.glob("**/bin/java.exe")) + sorted(vp.glob("**/bin/java")):
                return str(cand)
    for jdk25_root in (REPO_ROOT / ".toolchain" / "jdk25", Path(r"C:\AI\eurorig-maps\jdk25")):
        if jdk25_root.is_dir():
            cands = sorted(jdk25_root.glob("**/bin/java.exe")) + sorted(jdk25_root.glob("**/bin/java"))
            if cands:
                return str(cands[0])
    candidates = sorted(JDK21_HOME.glob("**/bin/java.exe")) if JDK21_HOME.is_dir() else []
    if candidates:
        return str(candidates[0])
    which = shutil.which("java")
    if which:
        return which
    raise FileNotFoundError(f"Java runtime not found (checked JDK 25, {JDK21_HOME}, and PATH)")


def find_planetiler_jar():
    for candidate in (REPO_ROOT / "tools" / "europe" / "planetiler.jar", REPO_ROOT / "planetiler.jar"):
        if candidate.is_file():
            return str(candidate)
    raise FileNotFoundError(
        "planetiler.jar not found in the repo; pass --planetiler-jar <path> to the build")


def run_cmd(cmd, env=None):
    print(f"[run] {' '.join(cmd)}", flush=True)
    result = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if result.returncode != 0:
        print(result.stdout)
        print(result.stderr, file=sys.stderr)
        raise RuntimeError(f"command failed with exit code {result.returncode}: {' '.join(cmd)}")
    return result.stdout


def download_pbf(url, dest):
    dest = Path(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists():
        print(f"[skip] {dest} already downloaded", flush=True)
        return
    part = dest.with_suffix(dest.suffix + ".part")
    print(f"[download] {url} -> {dest}")
    request = urllib.request.Request(url, headers={"User-Agent": "EuroRig map builder/0.3"})
    with urllib.request.urlopen(request, timeout=180) as resp, open(part, "wb") as f:
        shutil.copyfileobj(resp, f)
    part.rename(dest)


def build_eurorig_pack():
    run_cmd(["cargo", "build", "--release", "--manifest-path", str(EURIG_PACK_MANIFEST)])


def valhalla_build(pbf_paths, work_dir, jobs):
    admins_bin, tiles_bin = locate_valhalla_binaries()
    config_path = generate_valhalla_config(work_dir, jobs)
    env = valhalla_env()
    run_cmd([admins_bin, "-c", config_path] + pbf_paths, env=env)
    run_cmd([tiles_bin, "-c", config_path, "-j", str(jobs)] + pbf_paths, env=env)


def slice_tiles(tile_dir, out_dir, build_id, regions=None):
    cmd = [locate_eurorig_pack(), "slice-tiles", "--tile-dir", str(tile_dir),
           "--regions", str(REGIONS_JSON), "--out-dir", str(out_dir),
           "--build-id", build_id, "--buffer-deg", "0.25"]
    if regions:
        cmd += ["--only", ",".join(regions)]
    run_cmd(cmd)


def build_search(pbf, out_db, country_code, bbox, build_id, base_only=False):
    out_db = Path(out_db)
    out_db.parent.mkdir(parents=True, exist_ok=True)
    out_db.unlink(missing_ok=True)
    cmd = [locate_eurorig_pack(), "build-search", "--in", str(pbf), "--out", str(out_db),
           "--country", country_code,
           f"--bbox={bbox[0]},{bbox[1]},{bbox[2]},{bbox[3]}",
           "--build-id", build_id]
    if base_only:
        cmd.append("--base-only")
    run_cmd(cmd)


def merge_base_search_dbs(db_paths, out_db):
    """Merge per-country base-only search DBs into one sqlite file (identical schema)."""
    out_db.parent.mkdir(parents=True, exist_ok=True)
    if out_db.exists():
        out_db.unlink()
    conn = sqlite3.connect(str(out_db))
    try:
        src = sqlite3.connect(f"file:{db_paths[0]}?mode=ro", uri=True)
        # Recreate tables + indexes from db_paths[0]; exclude FTS5 shadow tables
        # (places_fts_*) and internal sqlite_* objects so CREATE VIRTUAL TABLE
        # stays clean.
        for (sql,) in src.execute(
                "SELECT sql FROM sqlite_master WHERE type IN ('table','index') AND sql IS NOT NULL "
                "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'places_fts_%'").fetchall():
            conn.execute(sql)
        conn.commit()
        src.close()
        # Copy places rows from ALL db_paths, including index 0.
        for db in db_paths:
            att = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
            rows = att.execute(
                "SELECT name, label, category, country, lat, lon, rank, tags FROM places").fetchall()
            conn.executemany(
                "INSERT OR IGNORE INTO places (name, label, category, country, lat, lon, rank, tags) VALUES (?,?,?,?,?,?,?,?)",
                rows)
            att.close()
        # Copy metadata from db_paths[0] (schema-identical across countries).
        meta_src = sqlite3.connect(f"file:{db_paths[0]}?mode=ro", uri=True)
        try:
            has_meta = meta_src.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='metadata'").fetchone()
            if has_meta:
                cols = [d[0] for d in meta_src.execute("SELECT * FROM metadata LIMIT 0").description]
                rows = meta_src.execute(f"SELECT {', '.join(cols)} FROM metadata").fetchall()
                placeholders = ",".join("?" for _ in cols)
                conn.executemany(
                    f"INSERT OR IGNORE INTO metadata ({', '.join(cols)}) VALUES ({placeholders})", rows)
        finally:
            meta_src.close()
        conn.execute("INSERT INTO places_fts(places_fts) VALUES('rebuild')")
        # Android FederatedSearch only accepts merged search DBs at user_version 3.
        conn.execute("PRAGMA user_version = 3;")
        conn.commit()
    finally:
        conn.close()


def scan_rules(pbf, out_db, build_id):
    out_db = Path(out_db)
    out_db.parent.mkdir(parents=True, exist_ok=True)
    out_db.unlink(missing_ok=True)
    run_cmd([locate_eurorig_pack(), "scan-rules", "--in", str(pbf), "--out", str(out_db),
             "--build-id", build_id])


def planetiler_build(pbf, out_pmtiles, jar_path, sources_dir=None, java_path=None, maxzoom=14):
    java = locate_java(java_path)
    out_p = Path(out_pmtiles)
    tmpdir = out_p.parent / "tmp"
    tmpdir.mkdir(parents=True, exist_ok=True)
    cmd = [java, "-Xmx8g", "-jar", str(jar_path),
           f"--osm-path={pbf}", f"--output={out_pmtiles}", f"--tmpdir={tmpdir}", "--force",
           f"--maxzoom={maxzoom}", "--nodemap-type=sortedtable"]
    if sources_dir:
        sd = Path(sources_dir)
        cmd.append(f"--download-dir={sd}")
        water_pq = sd / "water_polygons.parquet"
        lake_pq = sd / "lake_centerline.parquet"
        ne_dir = sd / "natural_earth"
        ne_dir.mkdir(parents=True, exist_ok=True)
        cmd.append(f"--natural_earth_path={ne_dir}")
        if water_pq.is_file():
            cmd.append(f"--water_polygons_path={water_pq}")
        if lake_pq.is_file():
            cmd.append(f"--lake_centerlines_path={lake_pq}")
        # Planetiler 0.11+ streams/caches GeoParquet + Natural Earth shapefiles into --download-dir.
        # Pass --download whenever any local cache file is not yet present.
        if not (ne_dir / "ne_10m_admin_0_countries.shp").is_file() or not water_pq.is_file() or not lake_pq.is_file():
            cmd.append("--download")
    run_cmd(cmd)


def write_stub_pmtiles(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    # Minimal valid PMTiles header: magic bytes + zero-filled root directory stub.
    with open(path, "wb") as f:
        f.write(b"PMTiles")
        f.write(b"\x00" * 64)


def pack_region(rid, rdef, sliced_dir, dist_dir, build_id, pmtiles_path):
    region_dir = sliced_dir / rid
    out = dist_dir / f"{rid}.eurorig3"
    bbox_str = ",".join(str(x) for x in rdef["bbox"])  # south,west,north,east
    run_cmd([locate_eurorig_pack(), "pack", "--kind", "region", "--id", rid,
             "--name", rdef["name"], "--build-id", build_id,
             "--osm-timestamp", date.today().isoformat(),
             f"--bbox={bbox_str}",
             "--routing-tar", str(region_dir / "routing_tiles.tar"),
             "--tiles-list", str(region_dir / "tiles_list.json"),
             "--map-pmtiles", str(pmtiles_path),
             "--search-db", str(region_dir / "search.sqlite"),
             "--way-rules", str(region_dir / "way_rules.sqlite"),
             "--out", str(out)])


def pack_europe_base(sliced_dir, dist_dir, build_id, union_bbox_values, pmtiles_path, search_db):
    base_dir = sliced_dir / "europe-base"
    out = dist_dir / "europe-base.eurorig3"
    bbox_str = ",".join(str(x) for x in union_bbox_values)
    run_cmd([locate_eurorig_pack(), "pack", "--kind", "base", "--id", "europe-base",
             "--name", "Europe Base", "--build-id", build_id,
             "--osm-timestamp", date.today().isoformat(),
             f"--bbox={bbox_str}",
             "--routing-tar", str(base_dir / "routing_tiles.tar"),
             "--tiles-list", str(base_dir / "tiles_list.json"),
             "--map-pmtiles", str(pmtiles_path),
             "--search-db", str(search_db),
             "--out", str(out)])


def make_catalog(dist_dir, build_id, base_url):
    run_cmd([locate_eurorig_pack(), "make-catalog", "--build-id", build_id,
             "--base-url", base_url,
             "--base", str(dist_dir / "europe-base.eurorig3"),
             "--regions-dir", str(dist_dir),
             "--regions-config", str(REGIONS_JSON),
             "--out", str(dist_dir / "catalog_v3.json")])


def verify_cross_border_route(config_file, start, end, truck):
    """Run a cross-border Valhalla route via the valhalla Actor and return the result dict."""
    import valhalla
    actor = valhalla.Actor(str(config_file))
    request = {
        "locations": [{"lat": start[0], "lon": start[1]}, {"lat": end[0], "lon": end[1]}],
        "costing": "truck",
        "costing_options": {"truck": truck},
        "units": "kilometers",
    }
    return actor.route(request)


def plan_build(regions, work_dir, build_id, base_url, jobs, skip_planetiler, test_stub_pmtiles, all_europe=False, pbf_cache=None, sources_dir=None, single_pbf=None):
    """Return the exact ordered step list for this build (no execution)."""
    steps = []
    steps.append({
        "name": "build-eurorig-pack",
        "command": f"cargo build --release --manifest-path {EURIG_PACK_MANIFEST}",
    })

    regions_cfg = load_regions()

    # Deduplicate shared parent-country PBFs: de-north + de-south download
    # europe/germany-latest.osm.pbf exactly once.
    url_by_region = {}
    dest_by_url = {}
    for rid in regions:
        url = resolve_geofabrik_url(rid)
        url_by_region[rid] = url
        if url not in dest_by_url:
            dest_by_url[url] = resolve_pbf_dest(rid, work_dir, pbf_cache)

    for url, dest in dest_by_url.items():
        steps.append({"name": f"download-pbf[{Path(dest).stem}]", "url": url, "dest": dest})

    config_path = Path(work_dir) / "valhalla_config.json"
    steps.append({
        "name": "generate-valhalla-config",
        "command": f"load app/src/main/assets/valhalla-default.json -> {config_path} (tile_dir/admin/timezone retargeted to work dir, concurrency={jobs}, tile_extract/tile_url/traffic_extract removed)",
    })
    valh_pbf_paths = [single_pbf] if single_pbf else list(dest_by_url.values())
    steps.append({
        "name": "valhalla-build-admins",
        "command": f"valhalla_build_admins -c {config_path} {' '.join(valh_pbf_paths)}",
        "note": "ONE coherent admin build across all unique parent-country PBFs simultaneously (pyvalhalla 3.6.3)",
    })
    steps.append({
        "name": "valhalla-build-tiles",
        "command": f"valhalla_build_tiles -c {config_path} -j {jobs} {' '.join(valh_pbf_paths)}",
        "note": "ONE coherent tile build across all unique parent-country PBFs simultaneously (pyvalhalla 3.6.3)",
    })

    slice_cmd = (f"eurorig-pack slice-tiles --tile-dir {Path(work_dir) / 'valhalla_tiles'} "
                 f"--regions {REGIONS_JSON} --out-dir {Path(work_dir) / 'sliced'} "
                 f"--build-id {build_id} --buffer-deg 0.25")
    if not all_europe:
        slice_cmd += f" --only {','.join(regions)}"
    steps.append({"name": "slice-tiles", "command": slice_cmd})

    # europe-base search: base-only scan per unique parent-country PBF, then merged.
    base_search_dir = Path(work_dir) / "base_search"
    for url, dest in dest_by_url.items():
        steps.append({
            "name": f"build-search-base[{Path(dest).stem}]",
            "command": f"eurorig-pack build-search --in {dest} --out {base_search_dir / (Path(dest).stem + '.sqlite')} --country EU --bbox -90,-180,90,180 --base-only --build-id {build_id}",
        })
    steps.append({
        "name": "merge-base-search",
        "command": f"merge per-country base search DBs into {Path(work_dir) / 'sliced' / 'europe-base' / 'search.sqlite'} (schema-identical sqlite merge + FTS rebuild)",
    })

    # Planetiler map.pmtiles: one run per unique parent-country PBF (deduplicated).
    pmtiles_by_url = {}
    for url, dest in dest_by_url.items():
        out = Path(work_dir) / "pmtiles" / f"{Path(dest).stem}.pmtiles"
        pmtiles_by_url[url] = str(out)
        if skip_planetiler and test_stub_pmtiles:
            steps.append({"name": f"planetiler-stub[{Path(dest).stem}]", "command": f"write minimal valid pmtiles stub to {out}"})
        else:
            try:
                java = locate_java()
                jar = find_planetiler_jar()
                cmd = f"{java} -Xmx8g -jar {jar} --osm-path={dest} --output={out} --force --maxzoom=14 --nodemap-type=sortedtable"
                if sources_dir:
                    cmd += f" --download-dir={sources_dir}"
                    water_pq = Path(sources_dir) / "water_polygons.parquet"
                    if water_pq.exists():
                        cmd += f" --water_polygons_path={water_pq}"
                    lake_pq = Path(sources_dir) / "lake_centerline.parquet"
                    if lake_pq.exists():
                        cmd += f" --lake_centerlines_path={lake_pq}"
                    cmd += f" --natural_earth_path={Path(sources_dir) / 'natural_earth'}"
            except FileNotFoundError as exc:
                cmd = f"<java-from-.toolchain/jdk21> -Xmx8g -jar <planetiler.jar — pass --planetiler-jar> --osm-path={dest} --output={out} --force --maxzoom=14 --nodemap-type=sortedtable ({exc})"
            steps.append({"name": f"planetiler[{Path(dest).stem}]", "command": cmd})

    # europe-base overview PMTiles: tiny zoom 0-6 build (no full-zoom country map duplication).
    base_z6_out = Path(work_dir) / "pmtiles" / "europe-base-z6.pmtiles"
    base_pbf_for_z6 = single_pbf if single_pbf else list(dest_by_url.values())[0]
    if skip_planetiler and test_stub_pmtiles:
        steps.append({"name": "planetiler-europe-base-z6", "command": f"write minimal valid pmtiles stub to {base_z6_out}"})
    else:
        try:
            java = locate_java()
            jar = find_planetiler_jar()
            cmd = f"{java} -Xmx8g -jar {jar} --osm-path={base_pbf_for_z6} --output={base_z6_out} --force --maxzoom=6 --nodemap-type=sortedtable"
            steps.append({"name": "planetiler-europe-base-z6", "command": cmd})
        except FileNotFoundError as exc:
            steps.append({"name": "planetiler-europe-base-z6", "command": f"<java> -jar <planetiler.jar — pass --planetiler-jar> --osm-path={base_pbf_for_z6} --output={base_z6_out} --force --maxzoom=6 --nodemap-type=sortedtable ({exc})"})

    for rid in regions:
        rdef = region_def(regions_cfg, rid)
        pbf = dest_by_url[url_by_region[rid]]
        region_dir = Path(work_dir) / "sliced" / rid
        bbox_str = ",".join(str(x) for x in rdef["bbox"])  # south,west,north,east
        steps.append({"name": f"build-search[{rid}]", "command": f"eurorig-pack build-search --in {pbf} --out {region_dir / 'search.sqlite'} --country {rdef['country_code']} --bbox {bbox_str} --build-id {build_id}"})
        steps.append({"name": f"scan-rules[{rid}]", "command": f"eurorig-pack scan-rules --in {pbf} --out {region_dir / 'way_rules.sqlite'} --build-id {build_id}"})
        steps.append({"name": f"pack[{rid}]", "command": f"eurorig-pack pack --kind region --id {rid} --name {rdef['name']} --build-id {build_id} --osm-timestamp {date.today().isoformat()} --bbox {bbox_str} --routing-tar {region_dir / 'routing_tiles.tar'} --tiles-list {region_dir / 'tiles_list.json'} --map-pmtiles {pmtiles_by_url[url_by_region[rid]]} --search-db {region_dir / 'search.sqlite'} --way-rules {region_dir / 'way_rules.sqlite'} --out {Path(work_dir) / 'dist' / f'{rid}.eurorig3'}"})

    union_bbox_values = union_bbox(regions_cfg, regions)
    base_dir = Path(work_dir) / "sliced" / "europe-base"
    steps.append({
        "name": "pack[europe-base]",
        "command": f"eurorig-pack pack --kind base --id europe-base --name Europe Base --build-id {build_id} --osm-timestamp {date.today().isoformat()} --bbox {','.join(str(x) for x in union_bbox_values)} --routing-tar {base_dir / 'routing_tiles.tar'} --tiles-list {base_dir / 'tiles_list.json'} --map-pmtiles {base_z6_out} --search-db {base_dir / 'search.sqlite'} --out {Path(work_dir) / 'dist' / 'europe-base.eurorig3'}",
    })

    steps.append({
        "name": "make-catalog",
        "command": f"eurorig-pack make-catalog --build-id {build_id} --base-url {base_url} --base {Path(work_dir) / 'dist' / 'europe-base.eurorig3'} --regions-dir {Path(work_dir) / 'dist'} --regions-config {REGIONS_JSON} --out {Path(work_dir) / 'dist' / 'catalog_v3.json'}",
    })
    return steps


def main():
    parser = argparse.ArgumentParser(description="EuroRig v2 continental build pipeline")
    parser.add_argument("--regions", help="comma-separated region ids (default corridor: ro,hu,at)")
    parser.add_argument("--all-europe", action="store_true", help="build every region in regions.json")
    parser.add_argument("--work", required=True, help="working directory for this build")
    parser.add_argument("--pbf-cache", default=None, help="directory to cache downloaded Geofabrik PBFs")
    parser.add_argument("--build-id", default=date.today().isoformat(), help="build id (YYYY-MM-DD)")
    parser.add_argument("--base-url", required=True, help="HTTPS base URL for catalog publication (NOT the Geofabrik source)")
    parser.add_argument("--jobs", type=int, default=4, help="parallel jobs for Rust/Valhalla steps")
    parser.add_argument("--planetiler-jar", default=None, help="path to planetiler.jar (required unless --skip-planetiler)")
    parser.add_argument("--planetiler-java", default=None, help="path to Java 25+ executable for Planetiler")
    parser.add_argument("--planetiler-sources-dir", default=None, help="directory with pre-downloaded Planetiler static sources for fully offline builds")
    parser.add_argument("--reuse-valhalla", action="store_true", help="skip Valhalla tile build if work/valhalla_tiles already contains tiles")
    parser.add_argument("--skip-planetiler", action="store_true", help="skip Planetiler JAR execution")
    parser.add_argument("--test-stub-pmtiles", action="store_true", help="write minimal stub .pmtiles (offline CI only)")
    parser.add_argument("--single-pbf", default=None, help="optional pre-merged continental PBF for Valhalla tile build to avoid duplicate border OSM IDs (Valhalla #3925)")
    parser.add_argument("--dry-run", action="store_true", help="print the exact step plan without executing")
    args = parser.parse_args()

    regions_cfg = load_regions()
    all_ids = [r["id"] for r in regions_cfg["regions"]]

    if args.all_europe:
        regions = all_ids
    elif args.regions:
        regions = [x.strip() for x in args.regions.split(",") if x.strip()]
    else:
        regions = ["ro", "hu", "at"]

    # Resolve and validate slugs up front (rejects Russia, maps subregions to parent country).
    url_by_region = {rid: resolve_geofabrik_url(rid) for rid in regions}

    steps = plan_build(regions, args.work, args.build_id, args.base_url,
                        args.jobs, args.skip_planetiler, args.test_stub_pmtiles,
                        all_europe=args.all_europe, pbf_cache=args.pbf_cache,
                        sources_dir=args.planetiler_sources_dir, single_pbf=args.single_pbf)

    if args.dry_run:
        print(json.dumps({"build_id": args.build_id, "regions": regions, "steps": steps}, indent=2))
        return 0

    work = Path(args.work)
    work.mkdir(parents=True, exist_ok=True)
    dist = work / "dist"
    dist.mkdir(parents=True, exist_ok=True)
    sliced = work / "sliced"
    tiledir = work / "valhalla_tiles"
    pmtiles_dir = work / "pmtiles"

    build_eurorig_pack()

    # Deduplicated downloads: exactly one file per unique parent-country Geofabrik extract.
    dest_by_url = {}
    for rid in regions:
        url = url_by_region[rid]
        if url not in dest_by_url:
            dest_by_url[url] = Path(resolve_pbf_dest(rid, work, args.pbf_cache))
    for url, dest in dest_by_url.items():
        download_pbf(url, dest)
    unique_pbf_paths = [str(d) for d in dest_by_url.values()]
    valh_pbf_paths = [args.single_pbf] if args.single_pbf else unique_pbf_paths

    if args.reuse_valhalla and tiledir.is_dir() and any(tiledir.rglob("*.gph")):
        print(f"[skip] reusing existing Valhalla tiles in {tiledir}", flush=True)
    else:
        valhalla_build(valh_pbf_paths, work, args.jobs)
    slice_tiles(tiledir, sliced, args.build_id, regions=None if args.all_europe else regions)

    # europe-base search: base-only scan per unique PBF, merged into one DB.
    base_search_dir = work / "base_search"
    base_dbs = []
    for url, dest in dest_by_url.items():
        db = base_search_dir / f"{dest.stem}.sqlite"
        build_search(dest, db, "EU", [-90.0, -180.0, 90.0, 180.0], args.build_id, base_only=True)
        base_dbs.append(str(db))
    merged_base_db = sliced / "europe-base" / "search.sqlite"
    merge_base_search_dbs(base_dbs, merged_base_db)

    # Planetiler map.pmtiles: one run per unique parent-country PBF (deduplicated).
    pmtiles_by_url = {}
    for url, dest in dest_by_url.items():
        out = pmtiles_dir / f"{dest.stem}.pmtiles"
        if args.skip_planetiler:
            if not args.test_stub_pmtiles:
                raise RuntimeError("--skip-planetiler requires --test-stub-pmtiles for offline stub builds")
            write_stub_pmtiles(out)
        else:
            jar = Path(args.planetiler_jar) if args.planetiler_jar else Path(find_planetiler_jar())
            planetiler_build(str(dest), str(out), str(jar), sources_dir=args.planetiler_sources_dir, java_path=args.planetiler_java)
        pmtiles_by_url[url] = out

    for rid in regions:
        rdef = region_def(regions_cfg, rid)
        pbf = dest_by_url[url_by_region[rid]]
        region_dir = sliced / rid
        build_search(pbf, region_dir / "search.sqlite", rdef["country_code"], rdef["bbox"], args.build_id)
        scan_rules(pbf, region_dir / "way_rules.sqlite", args.build_id)
        pack_region(rid, rdef, sliced, dist, args.build_id, pmtiles_by_url[url_by_region[rid]])

    union_bbox_values = union_bbox(regions_cfg, regions)
    if not args.skip_planetiler:
        base_pbf_for_z6 = args.single_pbf if args.single_pbf else str(dest_by_url[url_by_region[regions[0]]])
        base_z6_out = pmtiles_dir / "europe-base-z6.pmtiles"
        jar = Path(args.planetiler_jar) if args.planetiler_jar else Path(find_planetiler_jar())
        planetiler_build(base_pbf_for_z6, str(base_z6_out), str(jar), sources_dir=args.planetiler_sources_dir, java_path=args.planetiler_java, maxzoom=6)
        primary_pmtiles = base_z6_out
    else:
        primary_pmtiles = pmtiles_by_url[url_by_region[regions[0]]]
    pack_europe_base(sliced, dist, args.build_id, union_bbox_values, primary_pmtiles, merged_base_db)

    make_catalog(dist, args.build_id, args.base_url)
    print(f"Build complete. Catalog: {dist / 'catalog_v3.json'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())