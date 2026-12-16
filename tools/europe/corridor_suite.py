"""EuroRig v2 corridor regression suite runner.

Two modes:
  --schema-only   Validate the full corridors_europe.json corpus offline
                   (unique IDs, European coordinates, no Russia, truck profile
                   bounds, physical distance/ETA sanity, regions.json mapping).
  --tile-dir PATH Execute corridors live through pyvalhalla's Actor against a
                   local Valhalla tile directory, checking physical ETA bounds,
                   route distance coherence and non-empty geometry, then write a
                   JSON pass/fail report.
"""
import argparse
import json
import math
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
CORRIDORS_PATH = HERE / "corridors_europe.json"
REGIONS_PATH = HERE / "regions.json"

SLUG_RE = __import__("re").compile(r"^[a-z0-9-]+$")
TOLERANCE_DEG = 0.3          # nearest-region fallback tolerance for gap cities
TRUCK_AVG_KMH = 75.0         # assumed average truck speed for schema ETA sanity
ROUTE_FACTOR = 1.3           # road distance / straight-line distance factor
MIN_STRAIGHT_KM = 50.0
MAX_STRAIGHT_KM = 6000.0
MIN_ETA_H = 0.5
MAX_ETA_H = 96.0
LIVE_MIN_AVG_KMH = 30.0
LIVE_MAX_AVG_KMH = 95.0


def load_json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def point_in_bbox(lat, lon, bbox):
    s, w, n, e = bbox
    return s <= lat <= n and w <= lon <= e


def bbox_distance(lat, lon, bbox):
    s, w, n, e = bbox
    dx = max(w - lon, lon - e, 0.0)
    dy = max(s - lat, lat - n, 0.0)
    return math.hypot(dx, dy)


def map_waypoint_regions(regions_by_id, lat, lon):
    """Return sorted region ids whose bbox contains the point; if none contain it,
    fall back to the nearest region within TOLERANCE_DEG degrees."""
    containing = sorted(rid for rid, r in regions_by_id.items()
                         if point_in_bbox(lat, lon, r["bbox"]))
    if containing:
        return containing
    nearest = min(regions_by_id.values(), key=lambda r: bbox_distance(lat, lon, r["bbox"]))
    if bbox_distance(lat, lon, nearest["bbox"]) > TOLERANCE_DEG:
        raise ValueError(f"waypoint ({lat}, {lon}) maps to no region within {TOLERANCE_DEG} deg")
    return [nearest["id"]]


def great_circle_km(lat1, lon1, lat2, lon2):
    r = 6371.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(a))


def corridor_straight_km(corridor):
    wps = corridor["waypoints"]
    return sum(great_circle_km(wps[i]["lat"], wps[i]["lon"], wps[i + 1]["lat"], wps[i + 1]["lon"])
               for i in range(len(wps) - 1))


def validate_truck_profile(truck):
    if not isinstance(truck, dict):
        raise ValueError("truck profile must be an object")
    checks = [
        ("height_m", 0.1, 10.0),
        ("width_m", 0.1, 10.0),
        ("length_m", 1.0, 50.0),
        ("weight_t", 0.1, 200.0),
        ("axle_weight_t", 0.1, 40.0),
    ]
    for key, lo, hi in checks:
        v = truck.get(key)
        if not isinstance(v, (int, float)) or isinstance(v, bool):
            raise ValueError(f"truck.{key} must be numeric, got {v!r}")
        if not (lo <= v <= hi):
            raise ValueError(f"truck.{key}={v} outside [{lo}, {hi}]")
    if truck["axle_weight_t"] > truck["weight_t"]:
        raise ValueError("truck axle weight cannot exceed gross weight")
    ec = truck.get("euro_class", 0)
    if not isinstance(ec, int) or not (0 <= ec <= 7):
        raise ValueError(f"truck.euro_class must be integer in [0,7], got {ec!r}")
    tc = truck.get("tunnel_code", 0)
    if not isinstance(tc, int) or not (0 <= tc <= 5):
        raise ValueError(f"truck.tunnel_code must be integer in [0,5], got {tc!r}")
    return True


def check_impossible_speed(distance_km, time_hours):
    """Raise on physically impossible truck speeds (>120 km/h or <5 km/h)."""
    if time_hours <= 0:
        raise ValueError("route time must be positive")
    speed = distance_km / time_hours
    if speed > 120.0:
        raise ValueError(f"impossible average speed {speed:.1f} km/h (> 120)")
    if speed < 5.0:
        raise ValueError(f"impossible average speed {speed:.1f} km/h (< 5)")
    return speed


def validate_physical_sanity(corridor):
    """Schema-level distance/ETA sanity for one corridor."""
    straight = corridor_straight_km(corridor)
    if not (MIN_STRAIGHT_KM <= straight <= MAX_STRAIGHT_KM):
        raise ValueError(f"straight-line distance {straight:.0f} km outside [{MIN_STRAIGHT_KM}, {MAX_STRAIGHT_KM}]")
    route_km = straight * ROUTE_FACTOR
    eta_h = route_km / TRUCK_AVG_KMH
    if not (MIN_ETA_H <= eta_h <= MAX_ETA_H):
        raise ValueError(f"estimated ETA {eta_h:.1f} h outside [{MIN_ETA_H}, {MAX_ETA_H}]")
    return {"straight_km": straight, "route_km": route_km, "eta_h": eta_h}


def validate_corridor(corridor, regions_by_id, seen_ids):
    cid = corridor.get("id")
    if not isinstance(cid, str) or not SLUG_RE.fullmatch(cid):
        raise ValueError(f"corridor id must match ^[a-z0-9-]+$: {cid!r}")
    if cid in seen_ids:
        raise ValueError(f"duplicate corridor id: {cid}")
    seen_ids.add(cid)

    name = corridor.get("name")
    if not isinstance(name, str) or not name.strip():
        raise ValueError(f"corridor '{cid}' must have a non-empty name")
    low = (cid + " " + name).lower()
    if "russia" in low or " ru-" in low or low.endswith("ru"):
        raise ValueError(f"corridor '{cid}' references Russia, which is excluded from EuroRig coverage")

    wps = corridor.get("waypoints")
    if not isinstance(wps, list) or len(wps) < 2:
        raise ValueError(f"corridor '{cid}' must have at least 2 waypoints")
    mapped_sets = []
    for w in wps:
        lat, lon = w.get("lat"), w.get("lon")
        if not isinstance(lat, (int, float)) or not isinstance(lon, (int, float)):
            raise ValueError(f"corridor '{cid}' waypoint {w.get('name')!r} has non-numeric coordinates")
        if not (-90 <= lat <= 90) or not (-180 <= lon <= 180):
            raise ValueError(f"corridor '{cid}' waypoint {w.get('name')!r} coordinates out of range: ({lat}, {lon})")
        mapped_sets.append(map_waypoint_regions(regions_by_id, lat, lon))

    declared = corridor.get("regions")
    if not isinstance(declared, list) or not declared:
        raise ValueError(f"corridor '{cid}' must declare a non-empty regions list")
    computed = sorted(set().union(*mapped_sets))
    if sorted(declared) != computed:
        raise ValueError(f"corridor '{cid}' declared regions {sorted(declared)} do not match coordinate-derived mapping {computed}")

    validate_truck_profile(corridor.get("truck"))
    validate_physical_sanity(corridor)
    return True


def run_schema_only():
    corridors_doc = load_json(CORRIDORS_PATH)
    regions_cfg = load_json(REGIONS_PATH)
    regions_by_id = {r["id"]: r for r in regions_cfg["regions"]}

    corridors = corridors_doc.get("corridors")
    if not isinstance(corridors, list):
        print("FAIL: corridors_europe.json has no 'corridors' list")
        return 1
    if len(corridors) < 100:
        print(f"FAIL: only {len(corridors)} corridors, need >= 100")
        return 1

    seen_ids = set()
    errors = []
    for c in corridors:
        try:
            validate_corridor(c, regions_by_id, seen_ids)
        except ValueError as e:
            errors.append(str(e))
    if errors:
        for e in errors:
            print(f"FAIL: {e}")
        return 1

    groups = {}
    for c in corridors:
        groups.setdefault(c["group"], []).append(c)
    required_groups = {"ro-hu-at", "alpine-adr-tunnels", "western-central-freight",
                       "northern-balkans-eastern-eu", "hard-restriction-adr-edge"}
    missing = required_groups - set(groups.keys())
    if missing:
        print(f"FAIL: missing corridor groups: {sorted(missing)}")
        return 1
    if len(groups["ro-hu-at"]) < 20:
        print(f"FAIL: ro-hu-at has only {len(groups['ro-hu-at'])} corridors, need >= 20")
        return 1

    print(f"PASS: {len(corridors)} corridors validated; groups: " +
          ", ".join(f"{g}={len(v)}" for g, v in sorted(groups.items())))
    return 0


def region_has_tiles(tile_dir, region_id, available_regions=None):
    if available_regions is not None:
        return region_id in available_regions
    td = Path(tile_dir)
    for base in (td, td.parent / "sliced"):
        rd = base / region_id
        if (rd / "manifest.json").is_file() or (rd / "tiles_list.json").is_file():
            return True
    return False


def build_valhalla_actor_config(tile_dir):
    default_cfg = HERE.parent.parent / "app" / "src" / "main" / "assets" / "valhalla-default.json"
    if default_cfg.is_file():
        cfg = json.loads(default_cfg.read_text(encoding="utf-8"))
    else:
        import valhalla
        cfg = valhalla.get_config(tile_dir=str(Path(tile_dir).resolve()))
    mj = cfg.setdefault("mjolnir", {})
    mj["tile_dir"] = str(Path(tile_dir).resolve())
    for key in ("tile_extract", "tile_url", "traffic_extract", "admin", "timezone"):
        mj.pop(key, None)
    return cfg


def run_tile_mode(tile_dir, group_filter, report_path, regions_filter=None):
    try:
        try:
            from valhalla import Actor
        except ImportError:
            import pyvalhalla
            Actor = pyvalhalla.Actor
    except ImportError as e:
        print(f"FAIL: pyvalhalla/valhalla is not installed in this environment ({e})")
        return 1

    corridors_doc = load_json(CORRIDORS_PATH)
    regions_cfg = load_json(REGIONS_PATH)
    regions_by_id = {r["id"]: r for r in regions_cfg["regions"]}

    corridors = corridors_doc["corridors"]
    if group_filter:
        corridors = [c for c in corridors if c["group"] == group_filter]
        if not corridors:
            print(f"FAIL: no corridors found for group '{group_filter}'")
            return 1

    available_regions = None
    if regions_filter:
        available_regions = {r.strip().lower() for r in regions_filter.split(",") if r.strip()}

    config = build_valhalla_actor_config(tile_dir)
    try:
        actor = Actor(config)
    except Exception as e:
        print(f"FAIL: cannot initialize Valhalla Actor from {tile_dir}: {e}")
        return 1

    report = {"tile_dir": str(tile_dir), "group_filter": group_filter, "results": []}
    n_pass = n_fail = n_skip = 0
    for c in corridors:
        entry = {"id": c["id"], "name": c["name"], "status": None, "details": {}}
        try:
            missing_wp = False
            for w in c["waypoints"]:
                wp_rids = map_waypoint_regions(regions_by_id, w["lat"], w["lon"])
                if not any(region_has_tiles(tile_dir, rid, available_regions) for rid in wp_rids):
                    missing_wp = True
                    break
            if missing_wp:
                entry["status"] = "skipped"
                entry["details"]["reason"] = f"required regions missing tiles in {tile_dir}: {c['regions']}"
                n_skip += 1
            else:
                truck = c["truck"]
                locations = [{"lat": w["lat"], "lon": w["lon"]} for w in c["waypoints"]]
                req = {
                    "locations": locations,
                    "costing": "truck",
                    "costing_options": {
                        "truck": {
                            "height": truck["height_m"],
                            "width": truck["width_m"],
                            "length": truck["length_m"],
                            "weight": truck["weight_t"],
                            "axle_load": truck["axle_weight_t"],
                            "hazmat": bool(truck.get("hazmat", False)),
                            "use_tracks": 0.0,
                        }
                    },
                    "units": "kilometers",
                }
                resp = actor.route(req)
                trip = resp.get("trip") if isinstance(resp, dict) else None
                legs = (trip or {}).get("legs") or []
                if not legs:
                    raise ValueError("Valhalla returned no route legs")
                summary = (trip or {}).get("summary") or legs[0].get("summary") or {}
                route_km = summary.get("length")
                time_s = summary.get("time")
                if not isinstance(route_km, (int, float)) or not isinstance(time_s, (int, float)):
                    raise ValueError(f"Valhalla summary missing length/time: {summary!r}")
                eta_h = time_s / 3600.0
                avg_kmh = check_impossible_speed(route_km, eta_h)
                if not (LIVE_MIN_AVG_KMH <= avg_kmh <= LIVE_MAX_AVG_KMH):
                    raise ValueError(f"average speed {avg_kmh:.1f} km/h outside [{LIVE_MIN_AVG_KMH}, {LIVE_MAX_AVG_KMH}]")
                straight = corridor_straight_km(c)
                if not (straight * 1.05 <= route_km <= straight * 2.5):
                    raise ValueError(f"route distance {route_km:.0f} km incoherent with straight-line {straight:.0f} km")
                has_geometry = all(bool(leg.get("shape") or leg.get("geometry")) for leg in legs)
                if not has_geometry:
                    raise ValueError("route geometry is empty")
                entry["status"] = "pass"
                entry["details"] = {"route_km": round(route_km, 1), "eta_h": round(eta_h, 2),
                                    "avg_kmh": round(avg_kmh, 1)}
                n_pass += 1
        except Exception as e:
            entry["status"] = "fail"
            entry["details"]["error"] = str(e)
            n_fail += 1
        report["results"].append(entry)

    report["summary"] = {"pass": n_pass, "fail": n_fail, "skipped": n_skip, "total": len(corridors)}
    Path(report_path).parent.mkdir(parents=True, exist_ok=True)
    with open(report_path, "w", encoding="utf-8") as f:
        json.dump(report, f, indent=2, ensure_ascii=False)
    print(f"Corridor suite report written to {report_path}: pass={n_pass} fail={n_fail} skipped={n_skip}")
    return 0 if n_fail == 0 else 1


def main(argv=None):
    p = argparse.ArgumentParser(description="EuroRig corridor regression suite")
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument("--schema-only", action="store_true", help="validate the corridor corpus offline")
    mode.add_argument("--tile-dir", metavar="PATH", help="run corridors live against a Valhalla tile directory")
    p.add_argument("--group", metavar="NAME", help="restrict live runs to one corridor group")
    p.add_argument("--regions", metavar="IDS", help="comma-separated built region ids available in --tile-dir")
    p.add_argument("--report", metavar="PATH", default=str(HERE / "corridor_report.json"),
                   help="JSON report output path for live mode")
    args = p.parse_args(argv)

    if args.schema_only:
        return run_schema_only()
    return run_tile_mode(args.tile_dir, args.group, args.report, regions_filter=args.regions)


if __name__ == "__main__":
    sys.exit(main())