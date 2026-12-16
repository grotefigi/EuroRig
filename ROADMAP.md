# EuroRig All-Europe Roadmap (v2 — Clean Architecture + Local-Model Orchestration)

> [!IMPORTANT]
> This roadmap **completely replaces** the legacy 37-package Romania–Moldova `ROADMAP.md`. Instead of per-country isolated maps and manual municipal PDF certification, EuroRig v2 is designed from day one for **seamless, offline, cross-border truck navigation across all of Europe (excluding Russia)**, built via an **Orchestrator + Local Worker (`qwen4-creejee` via Hermes)** workflow.

---

## 1. Execution Model: Orchestrator + Local Coder (`qwen4-creejee`)

We discovered your local setup in MemPalace:
- **Worker Model:** `qwen4-creejee` (`Swift-Qwen4-35B-A3B` on Basalt-Ada v0.7.3-ada.5, D: NVMe, ~220 tok/s Python, 1M context, auto-loaded via `llama-swap` on `:8099`).
- **Worker Harness:** `hermes chat --query-file <spec.md> --oneshot -m qwen4-creejee --in <workspace> --yolo --max-turns 40`

### Division of Labor (Protecting Your Cloud Quota)

| Role | Antigravity (Orchestrator) | `qwen4-creejee` via Hermes (Worker) |
| :--- | :--- | :--- |
| **Architecture & Schemas** | Designs interfaces, file layouts, data contracts, risk checks | Implements exact specs |
| **Coding & Refactoring** | Zero bulk code writing (only tiny glue/fixes if truly trivial) | Writes all Java, Kotlin, Python, JSON, XML, Gradle & tests |
| **Build / Compile / Test Loops** | Never burns cloud turns fixing compiler/typo errors | Runs `gradlew`, `pytest`/`unittest`, fixes its own errors until green |
| **Code Review** | Inspects `git diff --stat`, key hunks, and test exit receipts | Re-runs surgical fixup specs if review flags a defect |
| **Git & Milestones** | Reviews, commits clean checkpoints, tracks roadmap state | Works strictly inside the assigned task scope |

### Guardrails for a Smaller Local Model
1. **Atomic Task Specs (1–4 files, ≤350 LOC per run):** Every task gets a markdown spec in `tasks/T<x>.<y>.md` with exact file paths, method signatures, data schemas, "DO NOT touch" boundaries, and an executable pass command.
2. **Compiler & Tests as Truth:** Every spec ends with a concrete check (`gradlew :routing:test`, `pytest`, etc.). `qwen4-creejee` must not stop until the check exits `0`.
3. **1-Second Rollback:** Every worker run starts on a clean Git checkpoint. If the local model hallucinates or drifts, we revert cleanly and tighten the spec instead of debugging tangled diffs.
4. **No Verification Gridlock:** Automated corridor/unit/soak tests gate releases; missing third-party municipal PDFs **never** block software shipping—they are surfaced transparently in the UI as amber/unverified.

---

## 2. Target All-Europe Architecture

```mermaid
flowchart TD
    OSM["Geofabrik Europe PBF (excl. Russia)"] --> PRE["PBF Pre-Processor\n(Inject verified EU NAP / authority tags)"]
    PRE --> VAL["Single Coherent Valhalla Build\n(valhalla_build_tiles + admins + timezones)"]
    PRE --> PLN["Planetiler EuroRig Profile\n(OpenMapTiles + truck_restrictions + truck_poi)"]
    PRE --> GEO["Compact FTS5 Geocoder + Tiny ADR/LEZ Sidecar"]

    VAL --> SLICE["Continental Slicer"]
    PLN --> SLICE
    GEO --> SLICE

    SLICE --> BASE["Europe Base Pack (~400 MB)\nAll Level-0 motorways + z0-z7 basemap"]
    SLICE --> REG["~42 Regional Packs (100 MB - 1.2 GB each)\nLevel 1+2 .gph + PMTiles + FTS5 + Sidecar"]

    BASE --> APP["EuroRig Android App\nShared Valhalla tile_dir + Multi-Archive MapLibre + Multi-DB Search"]
    REG --> APP
    NAP["Optional Free EU NAP / DATEX II Aggregator"] -.-> APP
```

### Key Architectural Upgrades Over v1
1. **Build Europe Once, Slice Into Regional Packs:** One continental Valhalla build produces coherent tile IDs across every border. The mandatory `Europe Base Pack` holds all Level-0 highway tiles; each country/sub-region pack holds Level-1/2 tiles. Installing multiple regions into one shared `tile_dir` enables **seamless 2,500+ km offline cross-border routing** while keeping every download under 1.5 GB.
2. **Eliminate `display.sqlite` Road Duplication:** Drop storing 1M+ road polylines in SQLite. Render both base maps and dynamic truck restriction icons/lines on the GPU via **Planetiler → PMTiles/MBTiles** + MapLibre style filters. Keep only a lean **FTS5 search DB** (~30–60 MB/country) and a **tiny ADR/LEZ/delivery `way_rules` sidecar** (<1 MB/country).
3. **Fix Continental Routing Scalability:** Keep Valhalla hierarchy pruning **ON** for routes >30 km (only disable on short local/delivery segments). Move physical restrictions into pre-build PBF tags so Valhalla C++ enforces them natively instead of running 12-iteration Java exclude retries.
4. **Cab-Ready Navigation UX:** 3D heading-up tilted camera, tunnel dead-reckoning, heading/corridor-aware map matching, motorway shields & lane guidance HUD, EC 561/2006 driving-hours break planner, carriageway-aware truck parking, and 1-tap driver restriction overrides + OSM Notes reporting.

---

## 3. Complete Roadmap (6 Phases · 25 Worker-Sized Tasks)

### Phase 0 — Workspace, Toolchain & Orchestration Harness
*Goal: Clean working repo, green baseline build, and a battle-tested `qwen4-creejee` runner script.*

| ID | Task | Worker Deliverable & Automated Pass Gate |
| :--- | :--- | :--- |
| **T0.1** | **Workspace & Toolchain Setup** | Clone `EuroRig` into working repo, run/fix JDK 21 + Android SDK 36 + Python 3.12 toolchain setup, verify baseline `:routing:test`, `:app:assembleDebug`, and `tools/run_tooling_tests.py` all pass `0` failures. |
| **T0.2** | **Local Worker Runner Harness** | Create `tools/orchestrator/run_worker.py` that invokes `hermes chat --query-file <spec> --oneshot -m qwen4-creejee --in <repo> --yolo`, records timing/exit code/git diff stat to JSON receipts, and enforces clean-tree preflight + optional auto-rollback on failure. Pass gate: dry-run + live smoke task on `qwen4-creejee`. |
| **T0.3** | **Retire Legacy Docs & Freeze v1 Baseline** | Tag `v1-legacy-baseline`, move old RO-MD planning clutter into `docs/archive/`, commit this new roadmap as `ROADMAP.md` and a lean `PROGRESS.json` tracker. |

---

### Phase 1 — Coherent All-Europe Map Pipeline
*Goal: A repeatable pipeline that builds ONE coherent multi-country Valhalla graph + Planetiler vector tiles + FTS5 search + tiny sidecar, and slices them into modular packs. Verified first on a fast 3-country test corridor (e.g., Romania + Hungary + Austria) before full Europe.*

| ID | Task | Worker Deliverable & Automated Pass Gate |
| :--- | :--- | :--- |
| **T1.1** | **Pack v3 Specification & Schema** | Define `manifest_v3.json`, `catalog_v3.json`, shared-tile manifest format, and SQLite FTS5 + `way_rules` schemas in `tools/europe/schema.py` with full unit tests (`pytest`). |
| **T1.2** | **OSM PBF Restriction Pre-Processor** | Build `tools/europe/inject_restrictions.py` (Osmium) that injects verified external/NAP restrictions (height, weight, axle, HGV bans) into OSM PBF tags *before* Valhalla builds tiles, plus emits the tiny ADR/LEZ/delivery `way_rules.sqlite` sidecar. Pass gate: unit tests on synthetic PBF proving tags propagate into Valhalla tiles and sidecar stays <1% of legacy size. |
| **T1.3** | **Planetiler EuroRig Vector Profile** | Build a custom Planetiler profile (`tools/europe/planetiler/`) extending OpenMapTiles with `truck_restrictions` (height/weight/width/length/axle/ADR/HGV-ban geometries & properties) and `truck_poi` (truck parking, fuel, rest areas, weighbridges). Outputs compact `.pmtiles` or `.mbtiles`. Pass gate: builds valid vector tiles for Andorra/test PBF with verified restriction layers. |
| **T1.4** | **Compact FTS5 Geocoder Builder** | Build `tools/europe/build_search.py` producing lightweight SQLite FTS5 + coordinate index (cities, streets, addresses, postcodes, industrial zones, truck POIs—zero road polylines). Pass gate: Andorra/Romania test build is >75% smaller than `display.sqlite` and passes prefix/accent-insensitive search tests. |
| **T1.5** | **Continental Slicer & 3-Country Proof** | Build `tools/europe/slice_europe.py` + `build_europe.py` that runs ONE `valhalla_build_tiles` (with admins + timezones), slices into `europe-base` (Level-0 + z0–z7 map) + per-region packs (Level-1/2 + regional vector tiles + FTS5 + sidecar) using country polygons, and generates `catalog_v3.json`. Pass gate: build a live 3-country slice (e.g. RO + HU + AT) and verify seamless cross-border Valhalla routing via `pyvalhalla`. |

---

### Phase 2 — Multi-Region Android Engine & Seamless Cross-Border Routing
*Goal: The Android app installs multiple countries at once, routes seamlessly across borders, renders GPU truck restrictions from vector tiles, and searches across all installed countries.*

| ID | Task | Worker Deliverable & Automated Pass Gate |
| :--- | :--- | :--- |
| **T2.1** | **Multi-Region Store & Tile Ref-Counter** | Replace single-region `RegionPackages.java` with `RegionStore`: supports `europe-base` + N simultaneously installed regions, extracts `.gph` tiles into one shared `tile_dir/{0,1,2}/`, tracks shared border tile ref-counts in SQLite for safe uninstall/update, and keeps transactional SHA-256 + pause/resume downloads. Pass gate: JVM + instrumentation tests for install/cross-border/uninstall/rollback. |
| **T2.2** | **Multi-Archive MapLibre Tile Server** | Replace hardcoded `romania.mbtiles` in `MapTiles.java` / `Cartography.java` / `RoadMapView.java` with a multi-archive local server supporting `europe-base` (z0–z7) + all installed regional `.pmtiles`/`.mbtiles` with LRU cache and graceful fallback. Pass gate: unit + UI test rendering tiles across a country border seamlessly. |
| **T2.3** | **GPU Truck Restriction & POI Map Layers** | Update `style-offline.json` (light + dark) and `RoadMapView` to render `truck_restrictions` (red blocked / amber uncertain + numeric limit badges) and `truck_poi` directly via MapLibre style expressions dynamically bound to the active `Truck` profile. Remove legacy SQLite road viewport queries. Pass gate: style validation + MapLibre filter tests. |
| **T2.4** | **Multi-Country FTS5 Search Engine** | Replace `DisplayDatabase.search` with a federated FTS5 searcher across all installed regional `search.sqlite` files (with country code tags, category filters for Truck Parking / Fuel / Logistics / Address, and exact coordinate parsing). Pass gate: JVM tests across 3 attached DBs with <50 ms query latency. |
| **T2.5** | **Scalable Continental `NativeRouter`** | Refactor `NativeRouter.java`: (1) point Valhalla at shared `tile_dir`, (2) keep hierarchy pruning ON for routes >30 km and only disable on short local/delivery routes, (3) audit only against the tiny `way_rules` sidecar (ADR B–E, LEZ, delivery/private), (4) detect missing transit regions and prompt which country pack to download. Pass gate: fast cross-border route tests (500–2,000 km) under 2.5 s without OOM. |

---

### Phase 3 — European Truck Rules, Profiles & Automated Corridor Suite
*Goal: Real European truck compliance rules, clean vehicle/ADR profiles, multi-stop alternatives, and a 100-corridor automated safety suite.*

| ID | Task | Worker Deliverable & Automated Pass Gate |
| :--- | :--- | :--- |
| **T3.1** | **Europe Country Truck Rules Engine** | Create data-driven `assets/europe_truck_rules.json` + evaluator covering all European countries: default HGV speed limits by road class, weekend/holiday/night HGV bans (DE, AT, FR, IT, PL, HU, CZ, SK, CH, etc.), and toll/vignette system disclosures (Toll Collect, ASFINAG, HU-GO, e-TOLL, Rovinieta, etc.). Pass gate: comprehensive JVM unit tests across country borders and weekend/holiday timestamps. |
| **T3.2** | **Full Truck, Trailer, Euro-Class & ADR Model** | Extend `Truck` + profile persistence to cleanly model vehicle type (rigid, tractor-semitrailer, drawbar), Euro emission class (Euro 0–6 / Zero-Emission), ADR tunnel code (B–E), water/explosive flags, loaded vs. permitted mass, and axle load/count—clearly displaying active vs. advisory rules. Pass gate: serialization + boundary test suite. |
| **T3.3** | **Multi-Stop (10+ Stops) & Audited Alternatives** | Complete ordered multi-stop alternatives (bounded leg candidates + whole-trip audit, deduplication, clear comparison cards with distance, ETA, toll systems, and restriction warnings). Pass gate: JVM + native tests for 0/1/5/10 stops and single-lawful-route cases. |
| **T3.4** | **100-Corridor European CI Regression Suite** | Build `tools/europe/corridor_suite.py` defining 100+ European truck corridors (Alps/Brenner/Gotthard/Mont Blanc ADR, Pyrenees, Rhine-Ruhr weight/LEZ, Bucharest–Vienna–Rotterdam, UK ferries, urban bans) asserting legality, physical ETA, and routing speed on every map build. Pass gate: automated suite executes cleanly and writes pass/fail report. |

---

### Phase 4 — Cab-Ready 3D Navigation UX & Trucker Essentials
*Goal: Transform the UI from a north-up technical prototype into a genuine daily-driver European truck cab navigator.*

| ID | Task | Worker Deliverable & Automated Pass Gate |
| :--- | :--- | :--- |
| **T4.1** | **Kotlin + Clean State Architecture** | Enable Kotlin in `:app`, replace global mutable `Store.java` statics with a lifecycle-safe `NavigationStateStore` (`StateFlow` / repository) shared cleanly between UI and `NavigationService`, preserving existing `:routing` Java module. Pass gate: all tests pass + zero race/lifecycle regressions. |
| **T4.2** | **3D Heading-Up Camera & Tunnel Dead-Reckoning** | Upgrade `RoadMapView` with tilted 3D navigation camera (45°–55° pitch), smooth bearing-up interpolation, speed-dependent auto-zoom, north-up toggle, and smooth dead-reckoning projection along tunnel geometry during GPS loss. Pass gate: replay tests with synthetic tunnel GPS dropouts. |
| **T4.3** | **Heading-Aware Map Matching & Calm Rerouting** | Upgrade `NavigationService` GPS matching to use heading + speed + edge connectivity (Valhalla Meili or corridor-weighted HMM) to eliminate false reroutes on parallel roads/ramps/flyovers, with cancellable bounded rerouting and confirmed process-death resume. Pass gate: noisy/parallel-road replay corpus passes. |
| **T4.4** | **Truck Cab HUD & European Localization** | Build high-contrast cab-readable HUD (tablet + phone, portrait + landscape, day/night): large maneuver banner with motorway shields & exit numbers (`sign`), dynamic lane-guidance arrows (`turn_lanes`), current speed vs. country HGV speed limit with overspeed alert, active ban warnings, and offline TTS + UI strings for **EN, RO, DE, FR, PL, ES, IT**. Pass gate: UI + localization + TTS tests pass. |
| **T4.5** | **EC 561/2006 Driving-Time, Parking & Driver Overrides** | Implement: (1) 4h30 / 9h driving-time tracker that surfaces reachable truck parking along the route *before* break time expires (ranked by real Valhalla detour time + carriageway direction), and (2) 1-tap "Report / Mark Local Restriction" saving immediate local personal avoidance + optional OSM Note export. Pass gate: unit + replay tests. |

---

### Phase 5 — Optional Free EU Live Layer, Full Europe Build & Release
*Goal: Ship all ~42 European packs, optional free live closures/parking, soak-tested APKs, and real-road validation.*

| ID | Task | Worker Deliverable & Automated Pass Gate |
| :--- | :--- | :--- |
| **T5.1** | **Optional Free EU NAP / DATEX II Aggregator** | Build a lightweight serverless normalizer (`services/eu-live/`, deployable to Cloudflare Workers or a €5/mo VPS) polling free EU national feeds (DE Autobahn/Mobilithek, NL NDW, AT ASFINAG, FR Bison Futé, etc.) into tiny per-country closure + parking occupancy JSON files; wire optional non-blocking client polling into `:app`. Pass gate: offline-first & stale-feed fallback tests. |
| **T5.2** | **Full 42-Country Europe Map Build & Hosting** | Run `build_europe.py` on full `europe-latest.osm.pbf` (excl. Russia), generate `europe-base` + ~42 regional packs (<1.5 GB each), publish to **Cloudflare R2** (free tier / \$0 egress) or GitHub Releases with signed `catalog_v3.json`, and run the 100-corridor suite against it. |
| **T5.3** | **European Map Manager UI & Storage Polish** | Build a clean multi-country download manager (search countries, show installed/update-available badges, storage meter, background pause/resume, "Download corridor countries" helper when planning a cross-border trip). Pass gate: real download/resume/update/uninstall tests. |
| **T5.4** | **Soak Testing, Release Signing & Road Validation** | Run 2-hour cross-border replay soak tests (memory, battery, thermal, 0 crashes/ANRs), set up release APK signing (GitHub Releases / F-Droid ready), and execute a structured real-road validation checklist alongside a backup commercial truck GPS. |

---

## 4. Expected Resource & Cost Footprint

- **Monthly Cloud Hosting:** **\$0/month** (GitHub Releases up to 2 GiB/asset with unlimited bandwidth, or Cloudflare R2 free tier; optional monthly Europe build takes ~2–4 hours on your 64 GB RAM i9 laptop or ~€3–€5 on a rented build box).
- **Phone Storage for a Typical European Driver:**
  - `Europe Base Pack`: ~400 MB
  - 5–6 Countries (e.g., RO + HU + AT + DE-South + IT-North): ~2.5–3.5 GB total (vs. ~6–10 GB+ under the old `display.sqlite` architecture).
  - Full Europe (all ~42 regions): ~18–24 GB total if someone wants the entire continent offline at once.
- **Orchestrator Cloud Token Cost:** Minimal—all heavy coding, debugging, test-writing, and build-fix loops run locally on `qwen4-creejee` at ~220 tok/s.
