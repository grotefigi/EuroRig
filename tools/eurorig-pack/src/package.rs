use anyhow::{bail, Result};
use rayon::prelude::*;
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};

use crate::schema::{ManifestV3, RegionsConfig, ENGINE, FORMAT_V3, NATIVE_VERSION};

pub const ATTRIBUTION: &str = "© OpenStreetMap contributors · ODbL 1.0";

pub struct PackArgs {
    pub pack_kind: String,
    pub id: String,
    pub name: String,
    pub build_id: String,
    pub osm_timestamp: String,
    pub bbox: [f64; 4],
    pub routing_tar: PathBuf,
    pub tiles_list: PathBuf,
    pub map_pmtiles: PathBuf,
    pub search_db: PathBuf,
    pub way_rules: Option<PathBuf>,
    pub out_path: PathBuf,
}

pub struct PackSummary {
    pub output_path: PathBuf,
    pub size_bytes: u64,
    pub sha256: String,
}

/// Streaming SHA-256 of a file in 64 KiB chunks, lowercase hex.
pub fn sha256_file(path: &Path) -> Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Build a deterministic `.eurorig3` ZIP: manifest.json + payload files.
pub fn pack_eurorig3(args: PackArgs) -> Result<PackSummary> {
    if args.pack_kind != "base" && args.pack_kind != "region" {
        bail!("pack kind must be 'base' or 'region', got '{}'", args.pack_kind);
    }

    let required: [&PathBuf; 4] = [
        &args.routing_tar,
        &args.tiles_list,
        &args.map_pmtiles,
        &args.search_db,
    ];
    for p in &required {
        if !p.exists() {
            bail!("required input file missing: {}", p.display());
        }
    }

    let way_rules_path: PathBuf = match args.pack_kind.as_str() {
        "region" => {
            let wr = args.way_rules.as_ref().ok_or_else(|| {
                anyhow::anyhow!("region packs require --way-rules <sqlite>")
            })?;
            if !wr.exists() {
                bail!("required input file missing: {}", wr.display());
            }
            wr.clone()
        },
        _ => PathBuf::new(),
    };

    if args.out_path.exists() {
        bail!("output already exists, refusing to overwrite: {}", args.out_path.display());
    }

    // Payloads in deterministic order.
    let mut payload_paths: Vec<(String, PathBuf)> = vec![
        ("routing_tiles.tar".to_string(), args.routing_tar.clone()),
        ("tiles_list.json".to_string(), args.tiles_list.clone()),
        ("map.pmtiles".to_string(), args.map_pmtiles.clone()),
        ("search.sqlite".to_string(), args.search_db.clone()),
    ];
    if args.pack_kind == "region" {
        payload_paths.push(("way_rules.sqlite".to_string(), way_rules_path));
    }

    // Parallel SHA-256 of every payload.
    let hashes: Vec<(String, String)> = payload_paths
        .par_iter()
        .map(|(name, path)| sha256_file(path).map(|h| (name.clone(), h)))
        .collect::<Result<Vec<_>>>()?;

    let manifest = ManifestV3 {
        format: FORMAT_V3,
        engine: ENGINE.to_string(),
        native_version: NATIVE_VERSION.to_string(),
        pack_kind: args.pack_kind.clone(),
        id: args.id.clone(),
        name: args.name.clone(),
        build_id: args.build_id.clone(),
        osm_timestamp: args.osm_timestamp.clone(),
        attribution: ATTRIBUTION.to_string(),
        bbox: args.bbox,
        sha256: hashes.into_iter().collect(),
    };

    if let Some(parent) = args.out_path.parent() {
        fs::create_dir_all(parent)?;
    }
    let file = File::create(&args.out_path)?;
    let mut writer = zip::ZipWriter::new(file);
    let fixed_time = zip::DateTime::from_date_and_time(2024, 1, 1, 0, 0, 0)
        .map_err(|e| anyhow::anyhow!("invalid fixed ZIP timestamp: {}", e))?;
    let opts = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated)
        .last_modified_time(fixed_time)
        .unix_permissions(0o644);

    let manifest_json = serde_json::to_string_pretty(&manifest)?;
    writer.start_file("manifest.json", opts)?;
    writer.write_all(manifest_json.as_bytes())?;

    for (name, path) in &payload_paths {
        let bytes = fs::read(path)?;
        writer.start_file(name, opts)?;
        writer.write_all(&bytes)?;
    }
    writer.finish()?;

    let size = fs::metadata(&args.out_path)?.len();
    if size == 0 {
        bail!("packed archive is empty");
    }
    if size >= 2 * 1024 * 1024 * 1024 {
        bail!("packed archive exceeds the GitHub 2 GiB limit: {} bytes", size);
    }

    let final_sha = sha256_file(&args.out_path)?;

    Ok(PackSummary {
        output_path: args.out_path,
        size_bytes: size,
        sha256: final_sha,
    })
}

#[derive(serde::Serialize)]
struct CatalogV3 {
    format: u32,
    build_id: String,
    base_url: String,
    generated_at: String,
    base_pack: PackEntry,
    regions: Vec<PackEntry>,
}

#[derive(serde::Serialize)]
struct PackEntry {
    id: String,
    name: String,
    url: String,
    sha256: String,
    size_bytes: u64,
}

/// Validate every pack manifest and emit catalog_v3.json.
pub fn make_catalog_v3(
    build_id: &str,
    base_url: &str,
    base_pack: &Path,
    region_packs: &[PathBuf],
    regions_cfg: &RegionsConfig,
    out_path: &Path,
) -> Result<()> {
    if !base_url.starts_with("https://") {
        bail!("base_url must start with https://");
    }
    if out_path.exists() {
        bail!("catalog output already exists: {}", out_path.display());
    }

    let mut all_packs: Vec<PathBuf> = vec![base_pack.to_path_buf()];
    for p in region_packs {
        all_packs.push(p.clone());
    }

    let mut seen_ids = std::collections::HashSet::new();
    let mut base_entry: Option<PackEntry> = None;
    let mut region_entries: Vec<PackEntry> = Vec::new();

    for path in &all_packs {
        let zf = File::open(path)?;
        let mut archive = zip::ZipArchive::new(zf)?;
        let manifest_bytes = {
            let mut mf = archive.by_name("manifest.json")?;
            let mut buf = Vec::new();
            mf.read_to_end(&mut buf)?;
            buf
        };
        let manifest: ManifestV3 = serde_json::from_slice(&manifest_bytes)
            .map_err(|e| anyhow::anyhow!("invalid manifest.json in {}: {}", path.display(), e))?;

        if manifest.format != FORMAT_V3 {
            bail!("pack {} has format {}, expected {}", manifest.id, manifest.format, FORMAT_V3);
        }
        if manifest.engine != ENGINE {
            bail!("pack {} engine '{}' != '{}'", manifest.id, manifest.engine, ENGINE);
        }
        if manifest.native_version != NATIVE_VERSION {
            bail!("pack {} native_version '{}' != '{}'", manifest.id, manifest.native_version, NATIVE_VERSION);
        }
        if manifest.build_id != build_id {
            bail!("pack {} build_id '{}' does not match requested '{}'", manifest.id, manifest.build_id, build_id);
        }
        let lid = manifest.id.to_lowercase();
        if lid == "ru" || lid == "russia" {
            bail!("Russia pack found in catalog: {}", manifest.id);
        }
        if !seen_ids.insert(manifest.id.clone()) {
            bail!("duplicate pack id in catalog: {}", manifest.id);
        }

        let sha = sha256_file(path)?;
        let size = fs::metadata(path)?.len();
        let url = format!(
            "{}/{}",
            base_url.trim_end_matches('/'),
            path.file_name().unwrap().to_string_lossy()
        );
        let entry = PackEntry {
            id: manifest.id.clone(),
            name: manifest.name.clone(),
            url,
            sha256: sha,
            size_bytes: size,
        };

        if manifest.pack_kind == "base" {
            base_entry = Some(entry);
        } else {
            region_entries.push(entry);
        }
    }

    let base_entry = base_entry.ok_or_else(|| anyhow::anyhow!("no base pack found"))?;
    region_entries.sort_by(|a, b| a.id.cmp(&b.id));

    // Cross-check against the regions config: no Russia, no duplicates.
    for r in &regions_cfg.regions {
        let lid = r.id.to_lowercase();
        if lid == "ru" || lid == "russia" {
            bail!("Russia region '{}' present in regions config", r.id);
        }
    }

    let catalog = CatalogV3 {
        format: FORMAT_V3,
        build_id: build_id.to_string(),
        base_url: base_url.to_string(),
        generated_at: "2024-01-01T00:00:00Z".to_string(),
        base_pack: base_entry,
        regions: region_entries,
    };

    fs::write(out_path, serde_json::to_string_pretty(&catalog)?)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::schema::{RegionDef, RegionsConfig};
    use std::fs;

    fn write_payloads(dir: &Path, build_id: &str, pack_id: &str) {
        fs::create_dir_all(dir).unwrap();
        fs::write(dir.join("routing_tiles.tar"), b"tar-bytes").unwrap();
        fs::write(
            dir.join("tiles_list.json"),
            format!(r#"{{"build_id":"{}","pack_id":"{}","levels":[1,2],"tiles":[]}}"#, build_id, pack_id),
        ).unwrap();
        fs::write(dir.join("map.pmtiles"), b"pmtiles-bytes").unwrap();
        fs::write(dir.join("search.sqlite"), b"sqlite-bytes").unwrap();
        fs::write(dir.join("way_rules.sqlite"), b"wayrules-bytes").unwrap();
    }

    #[test]
    fn test_pack_and_make_catalog_v3_end_to_end() {
        let tmp = tempfile::tempdir().unwrap();
        let build_id = "e2e-build-001";

        write_payloads(&tmp.path().join("base"), build_id, "europe-base");
        write_payloads(&tmp.path().join("ro"), build_id, "ro");
        write_payloads(&tmp.path().join("hu"), build_id, "hu");

        let base_out = tmp.path().join("europe-base.eurorig3");
        let ro_out = tmp.path().join("ro.eurorig3");
        let hu_out = tmp.path().join("hu.eurorig3");

        pack_eurorig3(PackArgs {
            pack_kind: "base".to_string(),
            id: "europe-base".to_string(),
            name: "Europe Base".to_string(),
            build_id: build_id.to_string(),
            osm_timestamp: "2024-01-01T00:00:00Z".to_string(),
            bbox: [43.6, 20.2, 48.3, 29.75],
            routing_tar: tmp.path().join("base/routing_tiles.tar"),
            tiles_list: tmp.path().join("base/tiles_list.json"),
            map_pmtiles: tmp.path().join("base/map.pmtiles"),
            search_db: tmp.path().join("base/search.sqlite"),
            way_rules: None,
            out_path: base_out.clone(),
        }).unwrap();

        pack_eurorig3(PackArgs {
            pack_kind: "region".to_string(),
            id: "ro".to_string(),
            name: "Romania".to_string(),
            build_id: build_id.to_string(),
            osm_timestamp: "2024-01-01T00:00:00Z".to_string(),
            bbox: [43.6, 20.2, 48.3, 29.75],
            routing_tar: tmp.path().join("ro/routing_tiles.tar"),
            tiles_list: tmp.path().join("ro/tiles_list.json"),
            map_pmtiles: tmp.path().join("ro/map.pmtiles"),
            search_db: tmp.path().join("ro/search.sqlite"),
            way_rules: Some(tmp.path().join("ro/way_rules.sqlite")),
            out_path: ro_out.clone(),
        }).unwrap();

        pack_eurorig3(PackArgs {
            pack_kind: "region".to_string(),
            id: "hu".to_string(),
            name: "Hungary".to_string(),
            build_id: build_id.to_string(),
            osm_timestamp: "2024-01-01T00:00:00Z".to_string(),
            bbox: [45.75, 16.1, 48.6, 22.95],
            routing_tar: tmp.path().join("hu/routing_tiles.tar"),
            tiles_list: tmp.path().join("hu/tiles_list.json"),
            map_pmtiles: tmp.path().join("hu/map.pmtiles"),
            search_db: tmp.path().join("hu/search.sqlite"),
            way_rules: Some(tmp.path().join("hu/way_rules.sqlite")),
            out_path: hu_out.clone(),
        }).unwrap();

        // Generate the catalog.
        let catalog_out = tmp.path().join("catalog_v3.json");
        let regions_cfg = RegionsConfig {
            version: 3,
            coverage: "europe-excluding-russia".to_string(),
            base_pack_id: "europe-base".to_string(),
            regions: vec![
                RegionDef { id: "ro".to_string(), name: "Romania".to_string(), country_code: "RO".to_string(), bbox: [43.6, 20.2, 48.3, 29.75], neighbors: vec![] },
                RegionDef { id: "hu".to_string(), name: "Hungary".to_string(), country_code: "HU".to_string(), bbox: [45.75, 16.1, 48.6, 22.95], neighbors: vec![] },
            ],
        };
        make_catalog_v3(build_id, "https://example.com/packs", &base_out, &[ro_out.clone(), hu_out.clone()], &regions_cfg, &catalog_out).unwrap();

        // Validate the catalog contents.
        let content = fs::read_to_string(&catalog_out).unwrap();
        let catalog: serde_json::Value = serde_json::from_str(&content).unwrap();

        assert_eq!(catalog["format"], 3);
        assert_eq!(catalog["build_id"], build_id);
        assert!(catalog["base_url"].as_str().unwrap().starts_with("https://"));
        assert_eq!(catalog["base_pack"]["id"], "europe-base");
        assert_eq!(catalog["base_pack"]["sha256"], sha256_file(&base_out).unwrap());
        assert_eq!(catalog["base_pack"]["size_bytes"], fs::metadata(&base_out).unwrap().len());

        let regions = catalog["regions"].as_array().unwrap();
        assert_eq!(regions.len(), 2);
        for r in regions {
            let id = r["id"].as_str().unwrap();
            let path = tmp.path().join(format!("{}.eurorig3", id));
            assert_eq!(r["sha256"], sha256_file(&path).unwrap());
            assert_eq!(r["size_bytes"], fs::metadata(&path).unwrap().len());
            assert!(r["url"].as_str().unwrap().starts_with("https://"));
        }

        // Rejection: mismatched build_id.
        let bad_out = tmp.path().join("catalog_bad.json");
        let err = make_catalog_v3("other-build", "https://example.com/packs", &base_out, &[ro_out.clone()], &regions_cfg, &bad_out);
        assert!(err.is_err(), "mismatched build_id must be rejected");

        // Rejection: non-HTTPS base_url.
        let bad_url_out = tmp.path().join("catalog_http.json");
        let err2 = make_catalog_v3(build_id, "http://example.com", &base_out, &[ro_out.clone()], &regions_cfg, &bad_url_out);
        assert!(err2.is_err(), "non-HTTPS base_url must be rejected");
    }
}