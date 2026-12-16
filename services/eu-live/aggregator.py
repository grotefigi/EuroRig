"""EU NAP / DATEX II live-feed normalizer for EuroRig v2.

Turns free national road-closure and truck-parking feeds into tiny, uniform
per-country JSON overlays with strict timestamps and TTL expiry. Pure functions,
no network access here: the Android client does the fetching; this module only
normalizes whatever bytes it receives.
"""
from __future__ import annotations

import re
from datetime import datetime, timezone
from typing import Any
from xml.etree import ElementTree as ET
from zoneinfo import ZoneInfo

BERLIN = ZoneInfo("Europe/Berlin")
EUROPE_BBOX = (-25.0, -35.0, 72.0, 45.0)  # lon_min, lat_min, lon_max, lat_max rough Europe frame


def _to_epoch_iso(text: str) -> int | None:
    """Parse an ISO-8601 timestamp (Z or offset aware) into epoch seconds."""
    if not text:
        return None
    cleaned = text.strip().replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(cleaned)
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return int(dt.timestamp())


def _parse_de_date(text: str) -> int | None:
    """Parse 'DD.MM.YYYY HH:MM' (German local, Europe/Berlin) into epoch seconds."""
    match = re.search(r"(\d{2})\.(\d{2})\.(\d{4})\s+(\d{2}):(\d{2})", text or "")
    if not match:
        return None
    day, month, year, hour, minute = (int(g) for g in match.groups())
    try:
        dt = datetime(year, month, day, hour, minute, tzinfo=BERLIN)
    except ValueError:
        return None
    return int(dt.timestamp())


def _extent_radius(extent: str) -> float:
    """Approximate a closure radius in metres from a 'minLon,minLat,maxLon,maxLat' extent."""
    parts = [p.strip() for p in (extent or "").split(",")]
    if len(parts) != 4:
        return 250.0
    try:
        lon_min, lat_min, lon_max, lat_max = (float(p) for p in parts)
    except ValueError:
        return 250.0
    # Diagonal of the bounding box in metres via a local equirectangular approximation.
    mid_lat = (lat_min + lat_max) / 2.0
    dx = (lon_max - lon_min) * 111320 * max(0.1, abs(__import__("math").cos(__import__("math").radians(mid_lat))))
    dy = (lat_max - lat_min) * 110540
    return max(50.0, min(2000.0, (__import__("math").hypot(dx, dy)) / 2.0))


def parse_autobahn_closures(payload: dict, now_epoch: int) -> list[dict]:
    """Normalize the official verkehr.autobahn.de closure JSON into EuroRig closures."""
    items = payload.get("closure") if isinstance(payload, dict) else payload
    if not isinstance(items, list):
        return []
    out: list[dict] = []
    for index, item in enumerate(items):
        if not isinstance(item, dict):
            continue
        coord = item.get("coordinate") or {}
        raw_lat, raw_lon = coord.get("lat"), coord.get("long")
        if raw_lat is None or raw_lon is None:
            continue
        try:
            lat = float(raw_lat)
            lon = float(raw_lon)
        except (TypeError, ValueError):
            continue
        if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
            continue

        title = str(item.get("title") or "")
        road = title.split("|")[0].strip() if title else ""
        description = item.get("description") or []
        reason_lines = [
            line.strip() for line in description
            if line.strip() and not line.strip().lower().startswith(("beginn:", "ende:"))
        ]
        reason = "; ".join(reason_lines)[:160] if reason_lines else title[:160]

        display_type = str(item.get("display_type") or "").upper()
        hgv_only = ("WEIGHT" in display_type) or ("LKW" in display_type) or any(
            "LKW" in line or "3,5 t" in line or "3.5t" in line for line in description
        )

        expires_epoch = None
        for line in description:
            if line.strip().lower().startswith("ende:"):
                expires_epoch = _parse_de_date(line)
                break
        if expires_epoch is None:
            # Open-ended closure: bound it so a stale feed never lingers forever.
            expires_epoch = now_epoch + 30 * 86400
        if expires_epoch <= now_epoch:
            continue  # already expired at generation time

        out.append({
            "id": str(item.get("identifier") or f"autobahn-{index}"),
            "lat": lat,
            "lon": lon,
            "radius_m": _extent_radius(str(item.get("extent") or "")),
            "road": road,
            "reason": reason,
            "hgv_only": bool(hgv_only),
            "expires_epoch": expires_epoch,
        })
    return out


def _local_name(tag: str) -> str:
    return tag.split("}", 1)[-1] if "}" in tag else tag


def _find_text(root: ET.Element, names: tuple[str, ...]) -> str | None:
    for element in root.iter():
        if _local_name(element.tag) in names and element.text:
            return element.text.strip()
    return None


def _find_int(root: ET.Element, names: tuple[str, ...]) -> int | None:
    text = _find_text(root, names)
    if text is None:
        return None
    try:
        return int(text)
    except ValueError:
        return None


def parse_datex2_parking(xml_text: str, now_epoch: int, max_age_seconds: int = 7200) -> list[dict]:
    """Normalize DATEX II truck-parking status XML (v2 and v3) into EuroRig parking entries.

    Rejects records with missing/negative counts, stale or future measurement timestamps.
    """
    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError:
        return []

    records: list[ET.Element] = []
    for element in root.iter():
        name = _local_name(element.tag)
        if name in ("parkingRecordStatus", "parkingRecord"):
            records.append(element)

    out: list[dict] = []
    seen_ids: set[str] = set()
    for record in records:
        ref_id = None
        for child in record.iter():
            if _local_name(child.tag) in ("parkingRecordReference", "parkingRecord"):
                ref_id = child.get("id") or ref_id
        if not ref_id:
            ref_id = f"datex2-{len(out)}"
        if ref_id in seen_ids:
            continue
        seen_ids.add(ref_id)

        name = ""
        for child in record.iter():
            if _local_name(child.tag) == "parkingName":
                for value in child.iter():
                    if _local_name(value.tag) == "value" and value.text:
                        lang = (value.get("lang") or "").lower()
                        if lang.startswith("en"):
                            name = value.text.strip()
                            break
                if not name:
                    for value in child.iter():
                        if _local_name(value.tag) == "value" and value.text:
                            name = value.text.strip()
                            break
            if name:
                break

        vacant = _find_int(record, ("parkingNumberOfVacantSpaces", "vacantSpaces"))
        occupied = _find_int(record, ("parkingNumberOfOccupiedSpaces", "occupiedSpaces"))
        total = _find_int(record, ("parkingNumberOfSpaces", "totalSpaces"))

        if vacant is None or vacant < 0:
            continue
        if occupied is None:
            occupied = 0
        if total is None:
            total = vacant + occupied
        if total <= 0 or vacant > total:
            continue

        measured_epoch = None
        for names in (("parkingStatusOriginTime",), ("publicationTime",), ("parkingRecordVersionTime",)):
            measured_epoch = _to_epoch_iso(_find_text(record, names) or "")
            if measured_epoch is not None:
                break
        if measured_epoch is None:
            continue
        if measured_epoch > now_epoch + 300:
            continue  # future timestamp, reject
        if now_epoch - measured_epoch > max_age_seconds:
            continue  # stale measurement, reject

        lat = lon = 0.0
        for child in record.iter():
            lname = _local_name(child.tag)
            if lname == "latitude" and child.text:
                try:
                    lat = float(child.text.strip())
                except (TypeError, ValueError):
                    pass
            elif lname == "longitude" and child.text:
                try:
                    lon = float(child.text.strip())
                except (TypeError, ValueError):
                    pass
        out.append({
            "id": ref_id,
            "name": name[:120],
            "lat": lat,
            "lon": lon,
            "free_spaces": vacant,
            "total_spaces": total,
            "measured_epoch": measured_epoch,
        })
    return out


def build_country_bundle(country: str, source: str, closures: list[dict], parking: list[dict],
                          now_epoch: int, ttl_seconds: int = 1800) -> dict:
    """Assemble the uniform per-country overlay JSON consumed by the Android client."""
    if not isinstance(country, str) or not re.fullmatch(r"[A-Z]{2}", country):
        raise ValueError("country must be a two-letter uppercase ISO code")
    if not isinstance(ttl_seconds, int) or ttl_seconds <= 0:
        raise ValueError("ttl_seconds must be a positive integer")
    return {
        "format": 1,
        "country": country,
        "generated_at_epoch": now_epoch,
        "ttl_seconds": ttl_seconds,
        "source": source,
        "closures": closures,
        "parking": parking,
    }