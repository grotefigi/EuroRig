use anyhow::{bail, Result};
use clap::{Parser, Subcommand};
use std::path::PathBuf;

mod schema;
mod restrictions;
mod search;

#[derive(Parser)]
#[command(name = "eurorig-pack")]
#[command(about = "EuroRig Pack v3 tooling: PBF restriction scanner and region validator")]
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
        Commands::BuildSearch { input_pbf, out, country, bbox, base_only, build_id } => {
            let build_id_str = build_id.unwrap_or_else(|| "unknown".to_string());
            let bbox_arr: Option<[f64; 4]> = match bbox {
                Some(v) if v.len() == 4 => Some([v[0], v[1], v[2], v[3]]),
                Some(_) => bail!("--bbox must have exactly 4 values: south,west,north,east"),
                None => None,
            };

            let count = search::build_search(&input_pbf, &out, &country, bbox_arr, base_only, &build_id_str)?;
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
                    println!("  [{}] {} (lat={}, lon={}) - {}", h.category, h.label, h.lat, h.lon, h.name);
                }
            }
        },
    }

    Ok(())
}