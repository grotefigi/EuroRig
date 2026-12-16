"""EuroRig v2 continental build pipeline runner (tools/europe/build_europe.py).

Orchestrates a coherent multi-country EuroRig Pack v3 build:
  Geofabrik PBF fetch -> ONE coherent Valhalla build across all selected PBFs
  -> Rust eurorig-pack slice/search/scan/pack -> Planetiler .pmtiles -> catalog_v3.json.

Usage examples:
  python tools/europe/build_europe.py --regions ro,hu,at --work /tmp/eurobuild --dry-run
  python tools/europe/build_europe.py --all-europe --work D:\\eurobuild --base-url https://packs.example.com
"""
import argparse
import json
import shutil
import subprocess
import sys
import urllib.request
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
EURIG_PACK_MANIFEST = REPO_ROOT / "tools" / "eurorig-pack" / "Cargo.toml"
REGIONS_JSON = REPO_ROOT / "tools" / "europe" / "regions.json"
PLANETILER_PROFILE = REPO_ROOT / "tools" / "europe" / "planetiler_truck.yml"
JDK21_HOME = REPO_ROOT / ".toolchain" / "jdk21"

# Geofabrik extract slugs for European countries (Russia excluded by design).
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
    "cz": "europe/czechia",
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
    "ie": "europe/ireland",
    "gr": "europe/greece",
    "hr": "europe/croatia",
    "si": "europe/slovenia",
    "rs": "europe/serbia",
    "ba": "europe/bosnia-and-herzegovina",
    "me": "europe/montenegro",
    "mk": "europe/north-macedonia",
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


def load_regions():
    with open(REGIONS_JSON, encoding="utf-8") as f:
        return json.load(f)


def resolve_geofabrik_url(region_id, base_url):
    """Map a EuroRig region id to its Geofabrik PBF download URL.

    Subregions (de-north, de-south, fr-north, ...) resolve to their parent
    country extract so ONE coherent Valhalla build can consume them together.
    Russia is rejected outright.
    """
    rid = region_id.strip().lower()
    if rid in RUSSIA_SLUGS:
        raise ValueError(f"Russia is excluded from EuroRig coverage: region id '{region_id}'")
    slug = GEOFRIABK_SLUGS.get(rid)
    if slug is None:
        available = ", ".join(sorted(GEOFRIABK_SLUGS))
        raise ValueError(f"unknown region id '{region_id}' (available Geofabrik slugs: {available})")
    return f"{base_url.rstrip('/')}/{slug}.osm.pbf"


def plan_build(regions, work_dir, build_id, base_url, jobs, skip_planetiler, test_stub_pmtiles):
    """Return the exact ordered step list for this build (no execution)."""
    steps = []
    steps.append({
        "name": "build-eurorig-pack",
        "command": f"cargo build --release --manifest-path {EURIG_PACK_MANIFEST}",
    })
    pbf_paths = []
    for rid in regions:
        url = resolve_geofabrik_url(rid, base_url)
        dest = Path(work_dir) / "pbf" / f"{rid}.osm.pbf"
        steps.append({"name": f"download-pbf[{rid}]", "url": url, "dest": str(dest)})
        pbf_paths.append(str(dest))

    steps.append({
        "name": "valhalla-build-admins",
        "command": f"valhalla_build_admins --config valhalla_admins.json {' '.join(pbf_paths)}",
        "note": "ONE coherent admin build across all selected PBFs simultaneously (pyvalhalla 3.6.3)",
    })
    steps.append({
        "name": "valhalla-build-tiles",
        "command": f"valhalla_build_tiles --config valhalla_tiles.json {' '.join(pbf_paths)} --output {Path(work_dir) / 'valhalla_tiles'}",
        "note": "ONE coherent tile build across all selected PBFs simultaneously (pyvalhalla 3.6.3)",
    })
    steps.append({
        "name": "slice-tiles",
        "command": f"eurorig-pack slice-tiles --tile-dir {Path(work_dir) / 'valhalla_tiles'} --regions {REGIONS_JSON} --out-dir {Path(work_dir) / 'sliced'} --build-id {build_id} --buffer-deg 0.25",
    })

    region_ids = regions
    for rid in region_ids:
        pbf = Path(work_dir) / "pbf" / f"{rid}.osm.pbf"
        steps.append({"name": f"build-search[{rid}]", "command": f"eurorig-pack build-search --in {pbf} --out {Path(work_dir) / 'sliced' / rid / 'search.sqlite'} --country {rid.upper()} --build-id {build_id}"})
        steps.append({"name": f"scan-rules[{rid}]", "command": f"eurorig-pack scan-rules --in {pbf} --out {Path(work_dir) / 'sliced' / rid / 'way_rules.sqlite'} --build-id {build_id}"})
        if skip_planetiler and test_stub_pmtiles:
            steps.append({"name": f"planetiler-stub[{rid}]", "command": f"write minimal valid pmtiles stub to {Path(work_dir) / 'sliced' / rid / 'map.pmtiles'}"})
        else:
            java = JDK21_HOME / "bin" / "java.exe"
            steps.append({"name": f"planetiler[{rid}]", "command": f"{java} -jar planetiler.jar --config {PLANETILER_PROFILE} --input {pbf} --output {Path(work_dir) / 'sliced' / rid / 'map.pmtiles'}"})
        steps.append({"name": f"pack[{rid}]", "command": f"eurorig-pack pack --kind region --id {rid} --name {rid.upper()} --build-id {build_id} --osm-timestamp {date.today().isoformat()} --bbox 0,0,0,0 --routing-tar {Path(work_dir) / 'sliced' / rid / 'routing_tiles.tar'} --tiles-list {Path(work_dir) / 'sliced' / rid / 'tiles_list.json'} --map-pmtiles {Path(work_dir) / 'sliced' / rid / 'map.pmtiles'} --search-db {Path(work_dir) / 'sliced' / rid / 'search.sqlite'} --way-rules {Path(work_dir) / 'sliced' / rid / 'way_rules.sqlite'} --out {Path(work_dir) / 'dist' / f'{rid}.eurorig3'}"})

    steps.append({
        "name": "make-catalog",
        "command": f"eurorig-pack make-catalog --build-id {build_id} --base-url {base_url} --base {Path(work_dir) / 'dist' / 'europe-base.eurorig3'} --regions-dir {Path(work_dir) / 'dist'} --regions-config {REGIONS_JSON} --out {Path(work_dir) / 'dist' / 'catalog_v3.json'}",
    })
    return steps


def run_cmd(cmd, cwd=None):
    print(f"[run] {' '.join(cmd)}")
    result = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True)
    if result.returncode != 0:
        print(result.stdout)
        print(result.stderr, file=sys.stderr)
        raise RuntimeError(f"command failed with exit code {result.returncode}: {' '.join(cmd)}")
    return result.stdout


def download_pbf(url, dest):
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_suffix(dest.suffix + ".part")
    print(f"[download] {url} -> {dest}")
    with urllib.request.urlopen(url) as resp, open(part, "wb") as f:
        shutil.copyfileobj(resp, f)
    part.rename(dest)


def build_eurorig_pack():
    run_cmd(["cargo", "build", "--release", "--manifest-path", str(EURIG_PACK_MANIFEST)])


def locate_pyvalhalla_binaries():
    import pyvalhalla  # noqa: F401 - ensures the package is installed
    pkg_dir = Path(pyvalhalla.__file__).parent
    bin_dir = pkg_dir / "bin"
    admins = bin_dir / "valhalla_build_admins.exe"
    tiles = bin_dir / "valhalla_build_tiles.exe"
    if not admins.exists() or not tiles.exists():
        raise RuntimeError(f"pyvalhalla binaries not found under {bin_dir}")
    return str(admins), str(tiles)


def valhalla_build(pbf_paths, tiles_dir):
    admins_bin, tiles_bin = locate_pyvalhalla_binaries()
    tiles_dir.mkdir(parents=True, exist_ok=True)
    run_cmd([admins_bin, "--config", "valhalla_admins.json"] + pbf_paths)
    run_cmd([tiles_bin, "--config", "valhalla_tiles.json"] + pbf_paths + ["--output", str(tiles_dir)])


def slice_tiles(tile_dir, out_dir, build_id):
    run_cmd(["eurorig-pack", "slice-tiles", "--tile-dir", str(tile_dir),
             "--regions", str(REGIONS_JSON), "--out-dir", str(out_dir),
             "--build-id", build_id, "--buffer-deg", "0.25"])


def build_search(pbf, out_db, country, build_id):
    run_cmd(["eurorig-pack", "build-search", "--in", str(pbf), "--out", str(out_db),
             "--country", country, "--build-id", build_id])


def scan_rules(pbf, out_db, build_id):
    run_cmd(["eurorig-pack", "scan-rules", "--in", str(pbf), "--out", str(out_db),
             "--build-id", build_id])


def planetiler_build(pbf, out_pmtiles):
    java = JDK21_HOME / "bin" / "java.exe"
    run_cmd([str(java), "-jar", "planetiler.jar", "--config", str(PLANETILER_PROFILE),
             "--input", str(pbf), "--output", str(out_pmtiles)])


def write_stub_pmtiles(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    # Minimal valid PMTiles header: magic bytes + zero-filled root directory stub.
    with open(path, "wb") as f:
        f.write(b"PMTiles")
        f.write(b"\x00" * 64)


def pack_region(rid, sliced_dir, dist_dir, build_id):
    region_dir = sliced_dir / rid
    out = dist_dir / f"{rid}.eurorig3"
    run_cmd(["eurorig-pack", "pack", "--kind", "region", "--id", rid,
             "--name", rid.upper(), "--build-id", build_id,
             "--osm-timestamp", date.today().isoformat(),
             "--bbox", "0,0,0,0",
             "--routing-tar", str(region_dir / "routing_tiles.tar"),
             "--tiles-list", str(region_dir / "tiles_list.json"),
             "--map-pmtiles", str(region_dir / "map.pmtiles"),
             "--search-db", str(region_dir / "search.sqlite"),
             "--way-rules", str(region_dir / "way_rules.sqlite"),
             "--out", str(out)])


def make_catalog(dist_dir, build_id, base_url):
    run_cmd(["eurorig-pack", "make-catalog", "--build-id", build_id,
             "--base-url", base_url,
             "--base", str(dist_dir / "europe-base.eurorig3"),
             "--regions-dir", str(dist_dir),
             "--regions-config", str(REGIONS_JSON),
             "--out", str(dist_dir / "catalog_v3.json")])


def verify_cross_border_route(tile_dir, start, end, truck):
    """Run a cross-border Valhalla route via pyvalhalla Actor and return the result dict."""
    from pyvalhalla.actor import Actor  # noqa: F401
    actor = Actor(str(tile_dir))
    request = {
        "locations": [{"lat": start[0], "lon": start[1]}, {"lat": end[0], "lon": end[1]}],
        "costing": "truck",
        "truck": truck,
    }
    return actor.route(request)


def main():
    parser = argparse.ArgumentParser(description="EuroRig v2 continental build pipeline")
    parser.add_argument("--regions", help="comma-separated region ids (default corridor: ro,hu,at)")
    parser.add_argument("--all-europe", action="store_true", help="build every region in regions.json")
    parser.add_argument("--work", required=True, help="working directory for this build")
    parser.add_argument("--pbf-cache", default=None, help="directory to cache downloaded Geofabrik PBFs")
    parser.add_argument("--build-id", default=date.today().isoformat(), help="build id (YYYY-MM-DD)")
    parser.add_argument("--base-url", required=True, help="HTTPS base URL for catalog publication")
    parser.add_argument("--jobs", type=int, default=4, help="parallel jobs for Rust/Valhalla steps")
    parser.add_argument("--skip-planetiler", action="store_true", help="skip Planetiler JAR execution")
    parser.add_argument("--test-stub-pmtiles", action="store_true", help="write minimal stub .pmtiles (offline CI only)")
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
    for rid in regions:
        resolve_geofabrik_url(rid, args.base_url)

    steps = plan_build(regions, args.work, args.build_id, args.base_url,
                        args.jobs, args.skip_planetiler, args.test_stub_pmtiles)

    if args.dry_run:
        print(json.dumps({"build_id": args.build_id, "regions": regions, "steps": steps}, indent=2))
        return 0

    work = Path(args.work)
    work.mkdir(parents=True, exist_ok=True)
    dist = work / "dist"
    dist.mkdir(parents=True, exist_ok=True)
    sliced = work / "sliced"
    tiledir = work / "valhalla_tiles"

    build_eurorig_pack()

    pbf_paths = []
    for rid in regions:
        url = resolve_geofabrik_url(rid, args.base_url)
        dest = Path(args.pbf_cache) / f"{rid}.osm.pbf" if args.pbf_cache else work / "pbf" / f"{rid}.osm.pbf"
        download_pbf(url, dest)
        pbf_paths.append(str(dest))

    valhalla_build(pbf_paths, tiledir)
    slice_tiles(tiledir, sliced, args.build_id)

    for rid in regions:
        pbf = Path(args.pbf_cache) / f"{rid}.osm.pbf" if args.pbf_cache else work / "pbf" / f"{rid}.osm.pbf"
        region_dir = sliced / rid
        build_search(pbf, region_dir / "search.sqlite", rid.upper(), args.build_id)
        scan_rules(pbf, region_dir / "way_rules.sqlite", args.build_id)
        if args.skip_planetiler:
            if not args.test_stub_pmtiles:
                raise RuntimeError("--skip-planetiler requires --test-stub-pmtiles for offline stub builds")
            write_stub_pmtiles(region_dir / "map.pmtiles")
        else:
            planetiler_build(pbf, region_dir / "map.pmtiles")
        pack_region(rid, sliced, dist, args.build_id)

    make_catalog(dist, args.build_id, args.base_url)
    print(f"Build complete. Catalog: {dist / 'catalog_v3.json'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())