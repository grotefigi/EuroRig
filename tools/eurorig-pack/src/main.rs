use anyhow::{bail, Result};
use clap::{Parser, Subcommand};
use std::path::PathBuf;

mod schema;
mod restrictions;
mod search;
mod slice;
mod package;

#[derive(Parser)]
#[command(name = "eurorig-pack")]
#[command(about = "EuroRig Pack v3 tooling: PBF restriction scanner, region validator, tile slicer and packager")]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Scan OSM PBF for truck restrictions and build way_rules.sqlite
    ScanRules {
        #[arg(long = "in")]
        input_pbf: PathBuf,
        #[arg(long)]
        out: PathBuf,
        #[arg(long)]
        overrides: Option<PathBuf>,
        #[arg(long)]
        build_id: Option<String>,
    },
    /// Validate regions.json against Pack v3 schema
    ValidateRegions {
        #[arg(long)]
        regions: PathBuf,
    },
    /// Build a compact FTS5 search.sqlite from an OSM PBF
    BuildSearch {
        #[arg(long = "in")]
        input_pbf: PathBuf,
        #[arg(long)]
        out: PathBuf,
        #[arg(long)]
        country: String,
        #[arg(long, value_delimiter = ',')]
        bbox: Option<Vec<f64>>,
        #[arg(long)]
        base_only: bool,
        #[arg(long)]
        no_addresses: bool,
        #[arg(long)]
        build_id: Option<String>,
    },
    /// Query a built search.sqlite for places and truck POIs
    QuerySearch {
        #[arg(long)]
        db: PathBuf,
        #[arg(long = "q")]
        query_text: String,
        #[arg(long)]
        category: Option<String>,
        #[arg(long, default_value_t = 20)]
        limit: usize,
    },
    /// Slice a coherent Valhalla tile directory into europe-base + regional packs
    SliceTiles {
        #[arg(long = "tile-dir")]
        tile_dir: PathBuf,
        #[arg(long)]
        regions: PathBuf,
        #[arg(long = "out-dir")]
        out_dir: PathBuf,
        #[arg(long = "build-id")]
        build_id: String,
        #[arg(long, value_delimiter = ',')]
        only: Option<Vec<String>>,
        #[arg(long = "buffer-deg", default_value_t = 0.25)]
        buffer_deg: f64,
    },
    /// Package a .eurorig3 ZIP with manifest and SHA-256 hashes
    Pack {
        #[arg(long)]
        kind: String,
        #[arg(long)]
        id: String,
        #[arg(long)]
        name: String,
        #[arg(long = "build-id")]
        build_id: String,
        #[arg(long = "osm-timestamp")]
        osm_timestamp: String,
        #[arg(long, value_delimiter = ',')]
        bbox: Vec<f64>,
        #[arg(long = "routing-tar")]
        routing_tar: PathBuf,
        #[arg(long = "tiles-list")]
        tiles_list: PathBuf,
        #[arg(long = "map-pmtiles")]
        map_pmtiles: PathBuf,
        #[arg(long = "search-db")]
        search_db: PathBuf,
        #[arg(long = "way-rules")]
        way_rules: Option<PathBuf>,
        #[arg(long)]
        out: PathBuf,
    },
    /// Generate catalog_v3.json from packaged .eurorig3 archives
    MakeCatalog {
        #[arg(long = "build-id")]
        build_id: String,
        #[arg(long = "base-url")]
        base_url: String,
        #[arg(long)]
        base: PathBuf,
        #[arg(long = "regions-dir")]
        regions_dir: PathBuf,
        #[arg(long = "regions-config")]
        regions_config: PathBuf,
        #[arg(long)]
        out: PathBuf,
    },
}

fn main() -> Result<()> {
    let cli = Cli::parse();

    match cli.command {
        Commands::ScanRules { input_pbf, out: output_db, overrides, build_id } => {
            let build_id_str = build_id.unwrap_or_else(|| "unknown".to_string());
            
            let stats = restrictions::scan_pbf_rules(
                &input_pbf,
                &output_db,
                overrides.as_deref(),
                &build_id_str,
            )?;

            println!("Scan complete:");
            println!("  Ways total: {}", stats.ways_total);
            println!("  Way rules: {}", stats.way_rules);
            println!("  Turn rules: {}", stats.turn_rules);
            println!("  Overrides applied: {}", stats.overrides_applied);
        },
        Commands::ValidateRegions { regions } => {
            let config = schema::load_regions(&regions)?;

            println!("Regions validation passed:");
            println!("  Version: {}", config.version);
            println!("  Coverage: {}", config.coverage);
            println!("  Base pack ID: {}", config.base_pack_id);
            println!("  Regions count: {}", config.regions.len());
        },
        Commands::BuildSearch { input_pbf, out, country, bbox, base_only, no_addresses, build_id } => {
            let build_id_str = build_id.unwrap_or_else(|| "unknown".to_string());
            let bbox_arr: Option<[f64; 4]> = match bbox {
                Some(v) if v.len() == 4 => Some([v[0], v[1], v[2], v[3]]),
                Some(_) => bail!("--bbox must have exactly 4 values: south,west,north,east"),
                None => None,
            };

            let count = search::build_search(&input_pbf, &out, &country, bbox_arr, base_only, no_addresses, &build_id_str)?;
            println!("Search DB built successfully:");
            println!("  Places inserted: {}", count);
            println!("  Output: {}", out.display());
        },
        Commands::QuerySearch { db, query_text, category, limit } => {
            let hits = search::query_search(&db, &query_text, category.as_deref(), limit)?;
            if hits.is_empty() {
                println!("No results for '{}'", query_text);
            } else {
                println!("Results for '{}' ({} hits):", query_text, hits.len());
                for h in &hits {
                    println!(
                        "  [{}] {} (lat={}, lon={}) - {} (id={}, rank={})",
                        h.category, h.label, h.lat, h.lon, h.name, h.id, h.rank
                    );
                }
            }
        },
        Commands::SliceTiles { tile_dir, regions, out_dir, build_id, only, buffer_deg } => {
            let config = schema::load_regions(&regions)?;
            let report = slice::slice_valhalla_tiles(
                &tile_dir,
                &config,
                &out_dir,
                &build_id,
                only.as_deref(),
                buffer_deg,
            )?;

            println!("Tile slicing complete:");
            println!("  Europe-base tiles: {}", report.base_tiles);
            for r in &report.region_results {
                println!("  Region '{}': {} tiles", r.id, r.tile_count);
            }
            if !report.skipped_regions.is_empty() {
                println!("  Skipped regions (no matching tiles): {}", report.skipped_regions.join(", "));
            }
        },
        Commands::Pack { kind, id, name, build_id, osm_timestamp, bbox, routing_tar, tiles_list, map_pmtiles, search_db, way_rules, out } => {
            if bbox.len() != 4 {
                bail!("--bbox must have exactly 4 values: south,west,north,east");
            }
            let summary = package::pack_eurorig3(package::PackArgs {
                pack_kind: kind,
                id,
                name,
                build_id,
                osm_timestamp,
                bbox: [bbox[0], bbox[1], bbox[2], bbox[3]],
                routing_tar,
                tiles_list,
                map_pmtiles,
                search_db,
                way_rules,
                out_path: out,
            })?;

            println!("Pack complete:");
            println!("  Output: {}", summary.output_path.display());
            println!("  Size: {} bytes", summary.size_bytes);
            println!("  SHA-256: {}", summary.sha256);
        },
        Commands::MakeCatalog { build_id, base_url, base, regions_dir, regions_config, out } => {
            let config = schema::load_regions(&regions_config)?;
            let base_canon = std::fs::canonicalize(&base).unwrap_or_else(|_| base.clone());

            let mut region_packs: Vec<PathBuf> = Vec::new();
            for entry in std::fs::read_dir(&regions_dir)? {
                let path = entry?.path();
                if path.extension().map(|e| e == "eurorig3").unwrap_or(false) {
                    let path_canon = std::fs::canonicalize(&path).unwrap_or_else(|_| path.clone());
                    if path_canon != base_canon {
                        region_packs.push(path);
                    }
                }
            }
            region_packs.sort();

            package::make_catalog_v3(&build_id, &base_url, &base, &region_packs, &config, &out)?;
            println!("Catalog written: {}", out.display());
        },
    }

    Ok(())
}