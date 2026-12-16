"""Unit tests for services/eu-live/aggregator.py — EuroRig live-feed normalizer."""
import unittest
from datetime import datetime, timezone
from zoneinfo import ZoneInfo

from aggregator import (
    build_country_bundle,
    parse_autobahn_closures,
    parse_datex2_parking,
)

BERLIN = ZoneInfo("Europe/Berlin")


def epoch_of(year, month, day, hour=12, minute=0):
    return int(datetime(year, month, day, hour, minute, tzinfo=BERLIN).timestamp())


NOW_FUTURE = epoch_of(2025, 6, 15)          # "31.12.2025" is future, "01.01.2024" is past
NOW_PARKING = int(datetime(2026, 12, 16, 10, 0, tzinfo=timezone.utc).timestamp())


class AutobahnClosureTests(unittest.TestCase):
    def test_normalizes_valid_closure_and_filters_expired(self):
        payload = {"closure": [
            {
                "identifier": "c-de-1",
                "coordinate": {"lat": "48.135000", "long": "11.582000"},
                "extent": "11.57,48.13,11.59,48.14",
                "title": "A9 | AK München-West - AS Giesing",
                "description": [
                    "Beginn: 01.06.2025 08:00",
                    "Ende: 31.12.2025 23:59",
                    "",
                    "A9 München - Salzburg",
                    "Brückenbauarbeiten, gesperrt für LKW über 3,5 t",
                ],
                "display_type": "WEIGHT_LIMIT_35",
            },
            {
                "identifier": "c-de-expired",
                "coordinate": {"lat": "52.520000", "long": "13.405000"},
                "title": "A10 | Ring Berlin",
                "description": ["Beginn: 01.01.2024 00:00", "Ende: 01.01.2024 12:00", "Sperrung"],
                "display_type": "CLOSURE",
            },
        ]}
        result = parse_autobahn_closures(payload, NOW_FUTURE)
        self.assertEqual(len(result), 1)
        closure = result[0]
        self.assertEqual(closure["id"], "c-de-1")
        self.assertAlmostEqual(closure["lat"], 48.135, places=3)
        self.assertAlmostEqual(closure["lon"], 11.582, places=3)
        self.assertTrue(closure["hgv_only"])
        self.assertEqual(closure["road"], "A9")
        self.assertIn("Brückenbauarbeiten", closure["reason"])
        self.assertGreater(closure["expires_epoch"], NOW_FUTURE)

    def test_handles_missing_coordinate_and_empty_payload(self):
        self.assertEqual(parse_autobahn_closures({}, NOW_FUTURE), [])
        self.assertEqual(parse_autobahn_closures({"closure": [{"title": "x"}]}, NOW_FUTURE), [])

    def test_open_ended_closure_gets_bounded_expiry(self):
        payload = {"closure": [{
            "identifier": "open-1",
            "coordinate": {"lat": "47.0", "long": "15.0"},
            "title": "A2 | Kärnten",
            "description": ["Beginn: 01.06.2025 00:00", "Unbekanntes Ende"],
        }]}
        result = parse_autobahn_closures(payload, NOW_FUTURE)
        self.assertEqual(len(result), 1)
        self.assertEqual(result[0]["expires_epoch"], NOW_FUTURE + 30 * 86400)


class Datex2ParkingTests(unittest.TestCase):
    REAL_V3_XML = """<?xml version="1.0" encoding="UTF-8"?>
<d2:payload xmlns:d2="http://datex2.eu/schema/3/d2Payload" xmlns:com="http://datex2.eu/schema/3/common" xmlns:par="http://datex2.eu/schema/3/parking" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <com:publicationTime>2026-12-16T09:58:00Z</com:publicationTime>
  <par:parkingRecordStatus xsi:type="par:ParkingSiteStatus">
    <par:parkingRecordReference id="nl-site-1"/>
    <par:parkingStatusOriginTime>2026-12-16T09:55:00Z</par:parkingStatusOriginTime>
    <par:parkingOccupancy>
      <par:parkingNumberOfVacantSpaces>12</par:parkingNumberOfVacantSpaces>
      <par:parkingNumberOfOccupiedSpaces>33</par:parkingNumberOfOccupiedSpaces>
    </par:parkingOccupancy>
  </par:parkingRecordStatus>
  <par:parkingRecordStatus xsi:type="par:ParkingSiteStatus">
    <par:parkingRecordReference id="nl-site-stale"/>
    <par:parkingStatusOriginTime>2026-12-16T02:00:00Z</par:parkingStatusOriginTime>
    <par:parkingOccupancy>
      <par:parkingNumberOfVacantSpaces>5</par:parkingNumberOfVacantSpaces>
      <par:parkingNumberOfOccupiedSpaces>40</par:parkingNumberOfOccupiedSpaces>
    </par:parkingOccupancy>
  </par:parkingRecordStatus>
  <par:parkingRecordStatus xsi:type="par:ParkingSiteStatus">
    <par:parkingRecordReference id="nl-site-negative"/>
    <par:parkingStatusOriginTime>2026-12-16T09:55:00Z</par:parkingStatusOriginTime>
    <par:parkingOccupancy>
      <par:parkingNumberOfVacantSpaces>-3</par:parkingNumberOfVacantSpaces>
      <par:parkingNumberOfOccupiedSpaces>10</par:parkingNumberOfOccupiedSpaces>
    </par:parkingOccupancy>
  </par:parkingRecordStatus>
</d2:payload>"""

    def test_parses_fresh_and_rejects_stale_and_negative(self):
        result = parse_datex2_parking(self.REAL_V3_XML, NOW_PARKING)
        ids = {entry["id"] for entry in result}
        self.assertIn("nl-site-1", ids)
        self.assertNotIn("nl-site-stale", ids)      # older than 7200s before now
        self.assertNotIn("nl-site-negative", ids)   # negative vacant count
        fresh = next(e for e in result if e["id"] == "nl-site-1")
        self.assertEqual(fresh["free_spaces"], 12)
        self.assertEqual(fresh["total_spaces"], 45)

    def test_rejects_future_timestamp(self):
        xml = """<?xml version="1.0"?>
<d2:payload xmlns:d2="http://datex2.eu/schema/3/d2Payload" xmlns:par="http://datex2.eu/schema/3/parking">
  <par:parkingRecordStatus>
    <par:parkingRecordReference id="future-1"/>
    <par:parkingStatusOriginTime>2027-01-01T00:00:00Z</par:parkingStatusOriginTime>
    <par:parkingOccupancy>
      <par:parkingNumberOfVacantSpaces>4</par:parkingNumberOfVacantSpaces>
      <par:parkingNumberOfOccupiedSpaces>6</par:parkingNumberOfOccupiedSpaces>
    </par:parkingOccupancy>
  </par:parkingRecordStatus>
</d2:payload>"""
        self.assertEqual(parse_datex2_parking(xml, NOW_PARKING), [])

    def test_malformed_xml_returns_empty(self):
        self.assertEqual(parse_datex2_parking("<not-xml", NOW_PARKING), [])


class BundleTests(unittest.TestCase):
    def test_builds_exact_spec_shape(self):
        closures = [{"id": "c1", "lat": 48.135, "lon": 11.582, "radius_m": 250,
                     "road": "A9", "reason": "Bridge work", "hgv_only": False,
                     "expires_epoch": NOW_FUTURE + 3600}]
        parking = [{"id": "p1", "name": "Rastanlage Holledau", "lat": 48.59, "lon": 11.57,
                    "free_spaces": 12, "total_spaces": 45, "measured_epoch": NOW_FUTURE - 60}]
        bundle = build_country_bundle("DE", "autobahn-api", closures, parking, NOW_FUTURE)
        self.assertEqual(bundle["format"], 1)
        self.assertEqual(bundle["country"], "DE")
        self.assertEqual(bundle["generated_at_epoch"], NOW_FUTURE)
        self.assertEqual(bundle["ttl_seconds"], 1800)
        self.assertEqual(bundle["source"], "autobahn-api")
        self.assertEqual(bundle["closures"], closures)
        self.assertEqual(bundle["parking"], parking)

    def test_rejects_bad_country_and_ttl(self):
        with self.assertRaises(ValueError):
            build_country_bundle("de", "src", [], [], NOW_FUTURE)
        with self.assertRaises(ValueError):
            build_country_bundle("DE", "src", [], [], NOW_FUTURE, ttl_seconds=0)


if __name__ == "__main__":
    unittest.main()