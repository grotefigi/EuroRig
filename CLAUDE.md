# EuroRig v2 — All-Europe Offline Truck Navigation

- **Active Roadmap:** [ROADMAP.md](ROADMAP.md) (replaces legacy RO-MD roadmap; old state preserved at git tag `v1-legacy-baseline`).
- **Live Progress:** `PROGRESS.json` — inspect with `python tools/orchestrator/progress.py status`.
- **Local Worker Harness:** `python tools/orchestrator/run_worker.py --spec tasks/<spec>.md --verify "<cmd>"` (and `run_batch.py` for multi-task autonomous batches on `qwen4-creejee` via Hermes).
- **Codebase AST Graph:** `graphify-out/GRAPH_REPORT.md` (generated locally by `graphify`).
- **Core Stack (v2):** Embedded Valhalla Mobile (`0.6.3`) on a shared multi-country `tile_dir`, Planetiler `.pmtiles` + MapLibre Android (`11.7+` native `pmtiles://` + GPU truck restriction layers), Rust `tools/eurorig-pack/` for continental PBF/FTS5/slicing, and Ferrostar Rust core for Phase 4 navigation.
- **Safety Invariants:** Never weaken physical restrictions (`min(existing, override)`), never silently fall back to car routing, never clamp weights >100 t.
