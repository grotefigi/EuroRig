# EuroRig v2 — All-Europe offline truck navigation

Free, open-source truck navigation built by drivers for drivers. Offline-first: routing, search and map rendering run entirely on the device. No account, no billing SDK, no navigation server. Coverage target: all of Europe excluding Russia.

## Architecture (Pack v3 `.eurorig3`)

- **Routing:** Valhalla Mobile 0.6.3 native engine with memory-mapped local tiles. Truck costing receives dimensions, loaded weights, axle loads, hazmat and toll/ferry/unpaved exclusions. There is no car-route fallback; physical limits are never weakened (`min(existing, override)`).
- **Map rendering:** MapLibre Native 11.8.0 with native `pmtiles://` archives served straight from app storage. Multi-region PMTiles sources compose per installed country with GPU truck-restriction filters bound to the active profile.
- **Search:** Rust `eurorig-pack` builds compact FTS4/FTS5 `search.sqlite` databases per region (schema `user_version = 3`). The Android app federates queries across every installed country's database, merging and ranking by distance and rank, with diacritic-insensitive prefix matching.
- **Restriction sidecars:** each regional pack ships a tiny `way_rules.sqlite` carrying ADR tunnel categories, LEZ emission zones, height/weight limits and access flags. Shared-border ways merge to the stricter record; unknown rules fail closed.
- **Country rules:** 38+ European countries carry truck speed limits, night bans, toll systems (Rovinieta, HU-GO, etc.) and road-class evaluations in `assets/europe_truck_rules.json`.
- **Driver hours:** an EC 561/2006 continuous-driving tracker drives the cab HUD break countdown (OK / PLAN_BREAK / BREAK_SOON / BREAK_NOW) and ranks same-carriageway parking stops within the legal reachable range.
- **Cab HUD:** a glanceable landscape strip with live speed vs. effective legal limit, country badge + toll pill, EC 561 countdown, active ban warnings, truck profile chip and one-tap camera/restriction controls — rendered in 7 languages.

## Install and try Europe

1. Install the debug APK (`EuroRig-0.6.0-dev.apk`). EuroRig is not on the Play Store yet.
2. Open **Maps → Download all Europe**. The public GitHub catalogue needs no account; packs install transactionally with SHA-256 verification and reference-counted shared border tiles, so uninstalling one country never deletes a tile its neighbours still need.
3. Set actual loaded dimensions, gross weight and axle load under **Truck**. Choose endpoints with federated offline search, coordinates or a map tap. Plan a route — cross-border truck routes run on the native Valhalla engine against every installed regional `way_rules` sidecar.
4. For GPS testing enable precise location, choose **More → Start at GPS**, select a destination and replan. Guidance needs a fresh fix within 250 metres of the planned origin. Both endpoints are always chosen explicitly; no hidden sample trip is started.
5. Repeat planning/search/guidance in airplane mode after installing the packs. Spoken guidance needs an installed offline TTS voice; **More → Mute voice** provides visual guidance instead.

Manual import works through **Maps → Import country (.eurorig3)**. A single pack includes routing tiles, regional PMTiles and its search database; no other country is needed for that region. OSM snapshot: 2026-12-16T00:00:00Z.

**More → Appearance → Dark mode** switches both the map and controls immediately and survives restarting. Landscape uses a full-width cab HUD with collapsing empty slots; portrait uses map overlays with a scrollable sidebar. Search stays above the keyboard with clean breathing room below the HUD bar.

## Truck profiles, routing and restricted deliveries

Set height, width, length, actual loaded gross weight, maximum loaded axle weight, total axles and maximum speed. Hazardous loads distinguish general material, water pollution and explosives. Select the applicable ADR tunnel code B, C, D or E from the transport documents; mixed and quantity-dependent codes require human resolution. Mapped unknown tunnel categories are excluded for those loads.

**Shortest**, **Easiest** and **Economical** are local routing preferences. Shortest prioritizes distance, Easiest penalizes maneuvers, Economical strongly penalizes minor roads and favours highways. All modes retain dimensions, weight, axle load, access and turn checks, and never silently fall back to car costing.

**Delivery access** is a per-trip option for a driver with permission. It permits supported access exceptions only within 2 km of the destination, uses shortest routing, audits native route ways against local OSM evidence and marks restricted segments amber with their length. Physical limits, ADR, unknown restrictions, barriers and bridges are not waived. It can refuse a route. Departure from a private origin is allowed only along its initial restricted segment within 250 m; a blanket truck prohibition is not waived for departure.

Updated country packs paint mapped restrictions red for the profile, show numeric limit badges, and mark uncertain evidence amber. The data is incomplete: no limit is invented from a screenshot. Verified municipal rules and driver reports need an independent, source-backed update pipeline.

GPS controls include **Use GPS**, **Overview**, zoom and guidance **Recenter**. Starting guidance zooms to the driver arrow and follows fresh positions; dragging pauses following, Recenter resumes it. The map can run heading-up 3D or north-up flat; stale positions and speeds are marked unavailable. Route color disappears behind matched progress, including partial edges; arrival clears it.

Truck map detail hides ordinary pedestrian/cycle paths and minor tracks without explicit vehicle access evidence. Tagged truck or delivery approaches remain visible. This is a display filter: source geometry and restriction evidence remain on disk and routes are still audited.

## Country downloads

**Choose another country** lists published packs. **Downloaded countries** selects a saved pack; multiple regions can be installed simultaneously and federated search/routing spans all of them seamlessly across borders from one coherent continental build.

Downloads use HTTPS and verify SHA-256 before installation. Only map downloads use the network; routing has no tile URL or server fallback. Community mirrors can be configured under **Map download source**. Checksums detect corruption, not publisher identity. The version-controlled default catalogue is [`maps/catalog.json`](maps/catalog.json); binaries remain free GitHub release assets.

## Implementation and build

Minimum Android 8/API 26, compile API 36 and target API 37. Valhalla Mobile 0.6.3/core 3.6.3 memory-maps local routing tiles. SQLite roads and federated FTS4 search stay on disk; bounded queries render a viewport. GPS uses a foreground service and offline device voice. Favourites, profiles and GPX export are local. Failed transactional imports retain the active map state.

The local Orchestrator v2 pipeline (`tools/orchestrator/`) drives the whole build: Rust `eurorig-pack` does parallel PBF restriction scanning, continental Valhalla tile slicing with 0.25° border buffers, `.eurorig3` packaging and catalog building; Python glue orchestrates regions and schema; the Android app consumes the result. Worker tasks run through `tools/orchestrator/run_worker.py` and `run_batch.py`.

Use JDK 21, SDK platform 36/build-tools 36.0.0, Gradle 9.6.0 and AGP 9.4.0. Configure private `local.properties` with `sdk.dir`. Verification pins the official API 36 revision 2 platform JAR and checks build-tools 36.0.0. Use Python 3.12 in a dedicated environment for tooling tests; the Windows bootstrap installs its pinned test dependency in `.toolchain/qa-python`.

```powershell
if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = "$PWD/.toolchain/sdk" }
./tools/build.ps1 -Tasks ':routing:test',':app:assembleDebug',':app:assembleDebugAndroidTest',':app:lintDebug'
python -m pip install -r tools/test-requirements.txt
python tools/verify_android_sdk.py $env:ANDROID_HOME
python tools/run_tooling_tests.py
```

If Windows policy blocks PowerShell scripts, use `gradlew.bat :routing:test :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug` with JDK 21 configured. Use `bash gradlew` on other hosts. `-PmapCatalogUrl=https://your-host/catalog.json` overrides the mirror. For continental builds install `tools/map-requirements.txt` in a dedicated Python 3.12 environment, then run:

```text
python tools/build_europe.py work/europe --pbf europe.osm.pbf
python tools/make_catalog.py catalog.json europe-base=work/europe/europe-base.eurorig3 ro=work/europe/ro.eurorig3 hu=work/europe/hu.eurorig3
```

Choose a fresh directory. Building needs more RAM/storage than using a map. See [docs/NATIVE_REGIONS.md](docs/NATIVE_REGIONS.md) and [VERIFICATION.md](VERIFICATION.md).

## Development limits

This build has not passed road validation. Missing OSM restrictions cannot be detected. Country laws, time-dependent restrictions, complete ADR rules, emission zones, weekend/holiday bans, exemptions, trailer and emission rules and legal driver hours need work. ETA is approximate. Complex-junction matching, lane guidance, alternatives, multiple stops, complete geocoding and languages are unfinished. Guidance stops after process death. Spoken output, low-end physical devices, intermediate Android versions and 32-bit/16-KiB-page devices need runtime validation. This is not a finished Europe app.

## Research and licences

The supplied Eurowag APK was inspected with REA/Android tooling and its UI studied on an authorized Tab S9; see [analysis/REFERENCE.md](analysis/REFERENCE.md). No Eurowag/RoadLords/Sygic code, maps, artwork or voices are included.

Original code: MIT. OSM-derived data and original PBF: ODbL 1.0, © OpenStreetMap contributors. Fictional fixtures: CC0. Dependency licences are included. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [OpenStreetMap copyright](https://www.openstreetmap.org/copyright).