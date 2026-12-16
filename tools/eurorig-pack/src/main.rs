use anyhow::{bail, Result};
use clap::{Parser, Subcommand};
use std::path::PathBuf;

mod schema;
mod restrictions;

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
    }

    Ok(())
}