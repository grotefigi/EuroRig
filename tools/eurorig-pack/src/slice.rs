use anyhow::{bail, Result};
use rayon::prelude::*;
use std::fs::{self, File};
use std::path::{Path, PathBuf};

use crate::schema::{RegionDef, RegionsConfig, TilesList};

/// Parse a Valhalla tile relative path like `0/033/051.gph`, `1/134/206.gph`
/// or `2/537/824.gph` into (level, tile_id).
pub fn parse_tile_path(rel_path: &str) -> Result<(u8, u64)> {
    let cleaned = rel_path.trim_start_matches("./");
    let parts: Vec<&str> = cleaned.split('/').collect();
    if parts.len() < 2 {
        bail!("invalid tile path '{}': expected a level directory and numeric segments", rel_path);
    }

    let level: u8 = parts[0]
        .parse()
        .map_err(|_| anyhow::anyhow!("invalid tile level '{}' in '{}'", parts[0], rel_path))?;
    if !(0..=2).contains(&level) {
        bail!("tile level must be 0, 1 or 2 in '{}'", rel_path);
    }

    let mut digits = String::new();
    for (i, part) in parts.iter().enumerate().skip(1) {
        let seg = if i == parts.len() - 1 {
            part.strip_suffix(".gph").unwrap_or(part)
        } else {
            part
        };
        if seg.is_empty() || !seg.chars().all(|c| c.is_ascii_digit()) {
            bail!("non-numeric tile segment '{}' in '{}'", seg, rel_path);
        }
        digits.push_str(seg);
    }

    let tile_id: u64 = digits
        .parse()
        .map_err(|_| anyhow::anyhow!("tile id overflow in '{}'", rel_path))?;
    Ok((level, tile_id))
}

/// Exact Valhalla equirectangular grid bbox for a tile.
/// Returns [south, west, north, east].
pub fn tile_bbox(level: u8, tile_id: u64) -> Result<[f64; 4]> {
    let (size, ncols, _nrows) = match level {
        0 => (4.0f64, 90u64, 45u64),
        1 => (1.0, 360, 180),
        2 => (0.25, 1440, 720),
        other => bail!("unsupported tile level {}", other),
    };

    let row = tile_id / ncols;
    let col = tile_id % ncols;

    let south = -90.0 + (row as f64) * size;
    let north = south + size;
    let west = -180.0 + (col as f64) * size;
    let east = west + size;

    Ok([south, west, north, east])
}

/// True when two [south, west, north, east] bboxes overlap.
pub fn bboxes_intersect(a: [f64; 4], b: [f64; 4]) -> bool {
    a[0] <= b[2] && a[2] >= b[0] && a[1] <= b[3] && a[3] >= b[1]
}

/// Expand a bbox by `deg` degrees on every side, clamped to the globe.
pub fn expand_bbox(b: [f64; 4], deg: f64) -> [f64; 4] {
    [
        (b[0] - deg).clamp(-90.0, 90.0),
        (b[1] - deg).clamp(-180.0, 180.0),
        (b[2] + deg).clamp(-90.0, 90.0),
        (b[3] + deg).clamp(-180.0, 180.0),
    ]
}

fn relative_posix(path: &Path, base: &Path) -> Result<String> {
    let rel = path.strip_prefix(base).map_err(|_| {
        anyhow::anyhow!("path {} is not under {}", path.display(), base.display())
    })?;
    Ok(rel
        .components()
        .map(|c| c.as_os_str().to_string_lossy())
        .collect::<Vec<_>>()
        .join("/"))
}

fn collect_gph_files(dir: &Path) -> Result<Vec<PathBuf>> {
    let mut out = Vec::new();
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        if path.is_dir() {
            out.extend(collect_gph_files(&path)?);
        } else if path.extension().map(|e| e == "gph").unwrap_or(false) {
            out.push(path);
        }
    }
    Ok(out)
}

/// Write a deterministic USTAR tar: entries sorted by path, mtime=0, mode 0644, uid/gid 0.
fn write_deterministic_tar(out_path: &Path, entries: &[(String, Vec<u8>)]) -> Result<()> {
    let file = File::create(out_path)?;
    let mut builder = tar::Builder::new(file);
    for (name, bytes) in entries {
        let mut header = tar::Header::new_gnu();
        header.set_path(name)?;
        header.set_size(bytes.len() as u64);
        header.set_mtime(0);
        header.set_mode(0o644);
        header.set_uid(0);
        header.set_gid(0);
        builder.append_data(&mut header, name, bytes.as_slice())?;
    }
    builder.finish()?;
    Ok(())
}

pub struct RegionSliceResult {
    pub id: String,
    pub tile_count: usize,
}

pub struct SliceReport {
    pub base_tiles: usize,
    pub region_results: Vec<RegionSliceResult>,
    pub skipped_regions: Vec<String>,
}

/// Slice one coherent continental Valhalla tile directory into:
/// - `europe-base` (all Level-0 tiles), and
/// - per-region packs (Level-1/2 tiles intersecting the region bbox + buffer).
pub fn slice_valhalla_tiles(
    tile_dir: &Path,
    regions_cfg: &RegionsConfig,
    out_dir: &Path,
    build_id: &str,
    only: Option<&[String]>,
    buffer_deg: f64,
) -> Result<SliceReport> {
    if !tile_dir.is_dir() {
        bail!("tile directory not found: {}", tile_dir.display());
    }

    let files = collect_gph_files(tile_dir)?;

    // Parse every tile once.
    let mut parsed: Vec<(u8, u64, String)> = Vec::new();
    for f in &files {
        let rel = relative_posix(f, tile_dir)?;
        let (level, id) = parse_tile_path(&rel)?;
        parsed.push((level, id, rel));
    }

    // Level-0 tiles -> europe-base.
    let mut base_entries: Vec<(String, Vec<u8>)> = Vec::new();
    for (level, _id, rel) in &parsed {
        if *level == 0 {
            let bytes = fs::read(tile_dir.join(rel))?;
            base_entries.push((rel.clone(), bytes));
        }
    }
    base_entries.sort_by(|a, b| a.0.cmp(&b.0));

    let base_dir = out_dir.join("europe-base");
    fs::create_dir_all(&base_dir)?;
    write_deterministic_tar(&base_dir.join("routing_tiles.tar"), &base_entries)?;
    let base_list = TilesList {
        build_id: build_id.to_string(),
        pack_id: regions_cfg.base_pack_id.clone(),
        levels: vec![0],
        tiles: base_entries.iter().map(|e| e.0.clone()).collect(),
    };
    fs::write(base_dir.join("tiles_list.json"), serde_json::to_string_pretty(&base_list)?)?;

    // Select regions (honour --only).
    let selected: Vec<&RegionDef> = match only {
        Some(list) => {
            let mut sel = Vec::new();
            for id in list {
                let region = regions_cfg.regions.iter().find(|r| r.id.eq_ignore_ascii_case(id))
                    .ok_or_else(|| anyhow::anyhow!(
                        "unknown region id '{}' (available: {})",
                        id,
                        regions_cfg.regions.iter().map(|r| r.id.as_str()).collect::<Vec<_>>().join(", ")
                    ))?;
                sel.push(region);
            }
            sel
        },
        None => regions_cfg.regions.iter().collect(),
    };

    // Slice each region in parallel.
    let results: Vec<Result<(String, usize)>> = selected
        .par_iter()
        .map(|region| {
            let expanded = expand_bbox(region.bbox, buffer_deg);
            let mut region_entries: Vec<(String, Vec<u8>)> = Vec::new();
            for (level, id, rel) in &parsed {
                if *level == 0 {
                    continue;
                }
                let bbox = tile_bbox(*level, *id)?;
                if bboxes_intersect(bbox, expanded) {
                    let bytes = fs::read(tile_dir.join(rel))?;
                    region_entries.push((rel.clone(), bytes));
                }
            }

            if region_entries.is_empty() {
                return Ok((region.id.clone(), 0usize));
            }

            region_entries.sort_by(|a, b| a.0.cmp(&b.0));
            let region_dir = out_dir.join(&region.id);
            fs::create_dir_all(&region_dir)?;
            write_deterministic_tar(&region_dir.join("routing_tiles.tar"), &region_entries)?;
            let list = TilesList {
                build_id: build_id.to_string(),
                pack_id: region.id.clone(),
                levels: vec![1, 2],
                tiles: region_entries.iter().map(|e| e.0.clone()).collect(),
            };
            fs::write(region_dir.join("tiles_list.json"), serde_json::to_string_pretty(&list)?)?;

            Ok((region.id.clone(), region_entries.len()))
        })
        .collect();

    let mut region_results = Vec::new();
    let mut skipped_regions = Vec::new();
    for r in results {
        match r {
            Ok((id, count)) => {
                if count == 0 {
                    skipped_regions.push(id);
                } else {
                    region_results.push(RegionSliceResult { id, tile_count: count });
                }
            },
            Err(e) => bail!(e),
        }
    }

    Ok(SliceReport {
        base_tiles: base_entries.len(),
        region_results,
        skipped_regions,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use tar::Archive;

    #[test]
    fn test_valhalla_tile_bbox_known_bucharest() {
        // Spec examples: tile_id is the decimal concatenation of path segments.
        assert_eq!(parse_tile_path("0/002/345.gph").unwrap(), (0, 2345));
        assert_eq!(parse_tile_path("1/045/123.gph").unwrap(), (1, 45123));
        assert_eq!(parse_tile_path("2/000/512/345.gph").unwrap(), (2, 512345));

        // Bucharest (44.43, 26.10) grid position: row=33,col=51 at L0 -> tile_id 3021.
        let path_l0 = "0/003/021.gph"; // concat "003"+"021" = 3021
        let (lvl, id) = parse_tile_path(path_l0).unwrap();
        assert_eq!((lvl, id), (0, 3021));
        let bbox = tile_bbox(0, 3021).unwrap();
        assert!((bbox[0] - 42.0).abs() < 1e-9);
        assert!((bbox[1] - 24.0).abs() < 1e-9);
        assert!((bbox[2] - 46.0).abs() < 1e-9);
        assert!((bbox[3] - 28.0).abs() < 1e-9);
        assert!(bboxes_intersect([44.43, 26.10, 44.43, 26.10], bbox));

        // Level 1: row=134,col=206 -> tile_id 48446, path concat "048"+"446" = 48446
        let path_l1 = "1/048/446.gph";
        let (lvl1, id1) = parse_tile_path(path_l1).unwrap();
        assert_eq!((lvl1, id1), (1, 48446));
        let bbox1 = tile_bbox(1, 48446).unwrap();
        assert!((bbox1[0] - 44.0).abs() < 1e-9);
        assert!((bbox1[1] - 26.0).abs() < 1e-9);
        assert!((bbox1[2] - 45.0).abs() < 1e-9);
        assert!((bbox1[3] - 27.0).abs() < 1e-9);
        assert!(bboxes_intersect([44.43, 26.10, 44.43, 26.10], bbox1));

        // Level 2: row=537,col=824 -> tile_id 774104, path concat "774"+"104" = 774104
        let path_l2 = "2/774/104.gph";
        let (lvl2, id2) = parse_tile_path(path_l2).unwrap();
        assert_eq!((lvl2, id2), (2, 774104));
        let bbox2 = tile_bbox(2, 774104).unwrap();
        assert!((bbox2[0] - 44.25).abs() < 1e-9);
        assert!((bbox2[1] - 26.0).abs() < 1e-9);
        assert!((bbox2[2] - 44.5).abs() < 1e-9);
        assert!((bbox2[3] - 26.25).abs() < 1e-9);
        assert!(bboxes_intersect([44.43, 26.10, 44.43, 26.10], bbox2));

        // Round-trip: parse constructed path -> id -> bbox contains the point.
        let (lvl_rt, id_rt) = parse_tile_path(path_l2).unwrap();
        let bbox_rt = tile_bbox(lvl_rt, id_rt).unwrap();
        assert!(bboxes_intersect([44.43, 26.10, 44.43, 26.10], bbox_rt));
    }

    #[test]
    fn test_slice_tiles_shared_border_overlap() {
        let tmp = tempfile::tempdir().unwrap();
        let tile_dir = tmp.path().join("tiles");
        fs::create_dir_all(&tile_dir).unwrap();

        // Helper: build a tile path whose decimal concatenation equals row*ncols+col,
        // so parse_tile_path + tile_bbox round-trip to the intended grid cell.
        fn make_path(level: u8, row: u64, col: u64) -> String {
            let ncols = match level { 0 => 90u64, 1 => 360, 2 => 1440, _ => unreachable!() };
            let tid = row * ncols + col;
            format!("{}/{:06}.gph", level, tid)
        }

        // Synthetic tiles across the Romania-Hungary border (Arad 46.17/21.31, Szeged 46.25/20.14).
        let p_l0 = make_path(0, 34, 50);   // bbox [46,20,50,24] -> europe-base
        let p_l1a = make_path(1, 136, 201); // bbox [46,21,47,22]
        let p_l1b = make_path(1, 136, 200); // bbox [46,20,47,21]
        let p_l2 = make_path(2, 544, 804);  // bbox [46,21,46.25,21.25]
        let p_far = make_path(1, 136, 100); // bbox [46,-80,47,-79], no overlap

        let files_to_write: Vec<(&str, &[u8])> = vec![
            (p_l0.as_str(), b"level0-europe"),
            (p_l1a.as_str(), b"border-l1-a"),
            (p_l1b.as_str(), b"border-l1-b"),
            (p_l2.as_str(), b"border-l2"),
            (p_far.as_str(), b"far-west"),
        ];
        for (rel, content) in files_to_write {
            let full = tile_dir.join(rel);
            fs::create_dir_all(full.parent().unwrap()).unwrap();
            fs::write(&full, content).unwrap();
        }

        let regions_cfg = RegionsConfig {
            version: 3,
            coverage: "europe-excluding-russia".to_string(),
            base_pack_id: "europe-base".to_string(),
            regions: vec![
                RegionDef {
                    id: "ro".to_string(),
                    name: "Romania".to_string(),
                    country_code: "RO".to_string(),
                    bbox: [43.6, 20.2, 48.3, 29.75],
                    neighbors: vec![],
                },
                RegionDef {
                    id: "hu".to_string(),
                    name: "Hungary".to_string(),
                    country_code: "HU".to_string(),
                    bbox: [45.75, 16.1, 48.6, 22.95],
                    neighbors: vec![],
                },
            ],
        };

        let out_dir = tmp.path().join("out");
        let report = slice_valhalla_tiles(&tile_dir, &regions_cfg, &out_dir, "test-build", Some(&["ro".to_string(), "hu".to_string()]), 0.25).unwrap();
        assert_eq!(report.base_tiles, 1);

        // europe-base must contain exactly the Level-0 tile.
        let base_tar = out_dir.join("europe-base/routing_tiles.tar");
        assert!(base_tar.exists());
        let mut base_names: Vec<String> = Archive::new(File::open(&base_tar).unwrap())
            .entries().unwrap()
            .map(|e| e.unwrap().path().unwrap().to_string_lossy().to_string())
            .collect();
        base_names.sort();
        assert_eq!(base_names, vec![p_l0.clone()]);

        // Both regions must get overlapping border tiles.
        let ro_list: TilesList = serde_json::from_str(
            &fs::read_to_string(out_dir.join("ro/tiles_list.json")).unwrap()).unwrap();
        let hu_list: TilesList = serde_json::from_str(
            &fs::read_to_string(out_dir.join("hu/tiles_list.json")).unwrap()).unwrap();

        assert_eq!(ro_list.levels, vec![1, 2]);
        assert_eq!(hu_list.levels, vec![1, 2]);

        let mut ro_tiles = ro_list.tiles.clone();
        let mut hu_tiles = hu_list.tiles.clone();
        ro_tiles.sort();
        hu_tiles.sort();
        let expected_border = vec![p_l1b.clone(), p_l1a.clone(), p_l2.clone()];
        assert_eq!(ro_tiles, expected_border);
        assert_eq!(hu_tiles, expected_border); // shared border tiles overlap exactly here

        // tar entries must match tiles_list.json for every region.
        for (region_id, list) in [("ro", &ro_list), ("hu", &hu_list)] {
            let tar_path = out_dir.join(region_id).join("routing_tiles.tar");
            let mut tar_names: Vec<String> = Archive::new(File::open(&tar_path).unwrap())
                .entries().unwrap()
                .map(|e| e.unwrap().path().unwrap().to_string_lossy().to_string())
                .collect();
            tar_names.sort();
            assert_eq!(tar_names, list.tiles);
        }

        // The far-west tile belongs to neither region and must not appear.
        assert!(!ro_tiles.contains(&p_far));
    }
}