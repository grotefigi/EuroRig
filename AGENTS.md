# EuroRig v2 — Agent Instructions

- **Active Roadmap:** `ROADMAP.md` (All-Europe excluding Russia). Legacy RO-MD roadmap is retired at git tag `v1-legacy-baseline`.
- **Progress Tracker:** `PROGRESS.json` via `python tools/orchestrator/progress.py`. **NEVER edit `docs/planning/progress/codex.json`** (archived legacy ledger).
- **Local Worker Harness:** `tools/orchestrator/run_worker.py` and `tools/orchestrator/run_batch.py`.
- **Architecture:**
  - `tools/eurorig-pack/`: Rust CLI (`osmpbf`, `rayon`, `rusqlite` FTS5, `tar`, `zip`, `sha2`) for parallel PBF restriction scanning, compact FTS5 search DBs, continental Valhalla tile slicing, `.eurorig3` packaging, and `catalog_v3.json`.
  - `tools/europe/`: Python orchestration glue (`regions.json`, `schema.py`, `build_europe.py`).
  - `:routing`: Pure Java 17 library (stdlib only, no Android deps) for truck rules, access policy, tile ref-counting, search parsing, and routing models.
  - `:app`: Android app using Valhalla Mobile (`0.6.3`) on shared `tile_dir`, MapLibre Native (`11.8.0+` native `pmtiles://`), and multi-region FTS5 search.
- **Safety Rules:** Never weaken physical limits (`min(existing, override)`), never silently fall back to car routing, never clamp weights above 100 t.
- **Worker Rules:** Stay strictly inside the task spec's file list. Never run `git commit` or `git push`. Always run the spec's exact verification command before finishing.
