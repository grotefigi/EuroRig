"""Generate tools/europe/regions.json: All-Europe catalog excluding Russia."""
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from schema import validate_regions_config

REGIONS = [
    ("de-north", "Germany North", "DE", [53.50, 6.80, 55.05, 14.80], ["dk", "pl-west", "nl", "be", "de-south"]),
    ("de-south", "Germany South", "DE", [47.25, 5.85, 53.50, 15.05], ["de-north", "nl", "be", "lu", "ch", "at", "cz", "pl-west"]),
    ("fr-north", "France North", "FR", [47.45, -4.80, 51.10, 8.25], ["be", "lu", "de-south", "ch", "fr-south"]),
    ("fr-south", "France South", "FR", [42.30, -1.80, 47.45, 7.70], ["fr-north", "ch", "it-north", "ad", "mc", "es-north"]),
    ("it-north", "Italy North", "IT", [44.05, 6.60, 47.10, 13.85], ["fr-south", "ch", "at", "si", "it-south"]),
    ("it-south", "Italy South", "IT", [36.65, 11.80, 44.05, 18.55], ["it-north"]),
    ("es-north", "Spain North", "ES", [41.65, -9.30, 43.80, 3.35], ["pt", "fr-south", "ad", "es-south"]),
    ("es-south", "Spain South", "ES", [36.00, -7.40, 41.65, -0.50], ["es-north", "pt"]),
    ("pl-west", "Poland West", "PL", [49.00, 14.10, 54.85, 19.30], ["de-north", "cz", "sk", "pl-east", "by"]),
    ("pl-east", "Poland East", "PL", [49.00, 19.30, 54.85, 24.15], ["pl-west", "lt", "by", "ua", "sk"]),
    ("uk-north", "United Kingdom North", "GB", [53.40, -7.60, 58.70, -1.50], ["uk-south", "ie"]),
    ("uk-south", "United Kingdom South", "GB", [49.85, -6.40, 53.40, 1.75], ["uk-north", "ie"]),
    ("ro", "Romania", "RO", [43.60, 20.20, 48.30, 29.75], ["hu", "bg", "rs", "ua", "md"]),
    ("hu", "Hungary", "HU", [45.75, 16.10, 48.60, 22.95], ["at", "sk", "ua", "ro", "rs", "si", "hr"]),
    ("at", "Austria", "AT", [46.35, 9.50, 49.05, 17.05], ["de-south", "cz", "sk", "hu", "si", "it-north", "ch", "li"]),
    ("md", "Moldova", "MD", [45.45, 26.60, 48.50, 30.10], ["ro", "ua"]),
    ("bg", "Bulgaria", "BG", [41.25, 22.35, 44.25, 28.60], ["ro", "gr", "rs", "mk", "tr-west"]),
    ("cz", "Czechia", "CZ", [48.55, 12.05, 51.05, 18.90], ["de-south", "pl-west", "sk", "at"]),
    ("sk", "Slovakia", "SK", [47.70, 16.80, 49.65, 22.60], ["cz", "pl-east", "ua", "hu", "at"]),
    ("nl", "Netherlands", "NL", [50.75, 3.30, 53.55, 7.25], ["de-north", "be"]),
    ("be", "Belgium", "BE", [49.45, 2.50, 51.55, 6.40], ["nl", "lu", "de-south", "fr-north"]),
    ("lu", "Luxembourg", "LU", [49.45, 5.70, 50.20, 6.55], ["be", "fr-north", "de-south"]),
    ("ch", "Switzerland", "CH", [45.80, 5.95, 47.85, 10.50], ["fr-south", "it-north", "at", "de-south", "li"]),
    ("li", "Liechtenstein", "LI", [47.05, 9.45, 47.30, 9.65], ["at", "ch"]),
    ("dk", "Denmark", "DK", [54.55, 8.05, 57.75, 12.65], ["de-north"]),
    ("se", "Sweden", "SE", [55.30, 11.10, 69.10, 23.60], ["no", "fi"]),
    ("no", "Norway", "NO", [57.95, 4.65, 71.00, 31.20], ["se", "fi"]),
    ("fi", "Finland", "FI", [59.75, 20.95, 70.10, 31.60], ["no", "se"]),
    ("pt", "Portugal", "PT", [36.95, -9.50, 42.20, -6.15], ["es-north", "es-south"]),
    ("ie", "Ireland", "IE", [51.40, -10.50, 55.40, -6.00], ["uk-north"]),
    ("gr", "Greece", "GR", [34.80, 19.35, 41.75, 28.25], ["bg", "mk", "al", "tr-west"]),
    ("hr", "Croatia", "HR", [42.40, 13.45, 46.55, 19.45], ["si", "hu", "rs", "ba", "me"]),
    ("si", "Slovenia", "SI", [45.40, 13.35, 46.90, 16.65], ["it-north", "at", "hu", "hr"]),
    ("rs", "Serbia", "RS", [42.20, 18.80, 46.20, 23.05], ["hu", "ro", "bg", "mk", "me", "ba", "hr"]),
    ("ba", "Bosnia and Herzegovina", "BA", [42.55, 15.70, 45.30, 19.65], ["hr", "rs", "me"]),
    ("me", "Montenegro", "ME", [41.85, 18.45, 43.65, 20.40], ["rs", "ba", "al", "xk"]),
    ("mk", "North Macedonia", "MK", [40.85, 20.45, 42.40, 23.05], ["gr", "rs", "bg", "al", "xk"]),
    ("al", "Albania", "AL", [39.65, 19.25, 42.70, 21.10], ["gr", "me", "mk", "xk"]),
    ("xk", "Kosovo", "XK", [41.85, 19.95, 42.70, 21.80], ["rs", "me", "mk", "al"]),
    ("lt", "Lithuania", "LT", [53.85, 20.95, 56.45, 26.85], ["lv", "by", "pl-east"]),
    ("lv", "Latvia", "LV", [55.65, 20.95, 58.10, 28.25], ["lt", "ee", "by"]),
    ("ee", "Estonia", "EE", [57.50, 23.40, 59.65, 28.20], ["lv", "fi"]),
    ("ua", "Ukraine", "UA", [44.35, 22.10, 52.40, 40.25], ["pl-east", "by", "ro", "md", "hu", "sk"]),
    ("by", "Belarus", "BY", [51.25, 23.15, 56.20, 32.75], ["pl-west", "pl-east", "lt", "lv", "ua"]),
    ("cy", "Cyprus", "CY", [34.50, 32.25, 35.70, 34.60], []),
    ("mt", "Malta", "MT", [35.80, 14.20, 36.10, 14.60], []),
    ("is", "Iceland", "IS", [63.30, -24.60, 66.60, -13.40], []),
    ("ad", "Andorra", "AD", [42.45, 1.40, 42.70, 1.80], ["fr-south", "es-north"]),
    ("mc", "Monaco", "MC", [43.72, 7.40, 43.79, 7.46], ["fr-south"]),
    ("tr-west", "Turkey West (Thrace)", "TR", [40.00, 25.90, 42.40, 29.95], ["gr", "bg"]),
]

by_id = {rid: {"id": rid, "name": name, "country_code": cc, "bbox": bbox, "neighbors": list(neighbors)}
         for rid, name, cc, bbox, neighbors in REGIONS}

# Symmetrize neighbor links so every border is mutual.
for rid, region in by_id.items():
    for neighbor in region["neighbors"]:
        if neighbor in by_id and rid not in by_id[neighbor]["neighbors"]:
            by_id[neighbor]["neighbors"].append(rid)

config = {
    "version": 3,
    "coverage": "europe-excluding-russia",
    "base_pack_id": "europe-base",
    "regions": [by_id[rid] for rid, _, _, _, _ in REGIONS],
}

validate_regions_config(config)

out = Path(__file__).parent / "regions.json"
out.write_text(json.dumps(config, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
print(f"Wrote {out} with {len(config['regions'])} regions; validation passed.")