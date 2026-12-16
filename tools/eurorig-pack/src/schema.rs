use anyhow::{bail, Result};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs;
use std::path::Path;

pub const FORMAT_V3: u32 = 3;
pub const ENGINE: &str = "valhalla";
pub const NATIVE_VERSION: &str = "0.6.3";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RegionsConfig {
    pub version: u32,
    pub coverage: String,
    pub base_pack_id: String,
    pub regions: Vec<RegionDef>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RegionDef {
    pub id: String,
    pub name: String,
    pub country_code: String,
    pub bbox: [f64; 4],
    pub neighbors: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ManifestV3 {
    pub format: u32,
    pub engine: String,
    pub native_version: String,
    pub pack_kind: String,
    pub id: String,
    pub name: String,
    pub build_id: String,
    pub osm_timestamp: String,
    pub attribution: String,
    pub bbox: [f64; 4],
    pub sha256: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TilesList {
    pub build_id: String,
    pub pack_id: String,
    pub levels: Vec<u8>,
    pub tiles: Vec<String>,
}

fn check_bbox(bbox: &[f64; 4]) -> Result<()> {
    let (south, west, north, east) = (bbox[0], bbox[1], bbox[2], bbox[3]);
    if !(south >= -90.0 && south < north && north <= 90.0) {
        bail!("invalid bbox latitude range: {:?}", bbox);
    }
    if !(west >= -180.0 && west < east && east <= 180.0) {
        bail!("invalid bbox longitude range: {:?}", bbox);
    }
    Ok(())
}

pub fn load_regions(path: &Path) -> Result<RegionsConfig> {
    let content = fs::read_to_string(path)?;
    let config: RegionsConfig = serde_json::from_str(&content)?;

    if config.version != FORMAT_V3 {
        bail!("regions config version must be {}", FORMAT_V3);
    }
    if config.coverage != "europe-excluding-russia" {
        bail!("regions coverage must be 'europe-excluding-russia'");
    }
    if config.regions.is_empty() {
        bail!("regions config must contain a non-empty 'regions' list");
    }

    let mut ids = std::collections::HashSet::new();
    for region in &config.regions {
        if region.id.to_lowercase() == "ru" || region.id.to_lowercase() == "russia" {
            bail!("Russia is excluded from EuroRig coverage: region id '{}'", region.id);
        }
        if !ids.insert(region.id.clone()) {
            bail!("duplicate region id: {}", region.id);
        }
        check_bbox(&region.bbox)?;
        if region.country_code.len() != 2 || !region.country_code.chars().all(|c| c.is_uppercase()) {
            bail!("region '{}' country_code must be a 2-letter uppercase code", region.id);
        }
    }

    for region in &config.regions {
        for neighbor in &region.neighbors {
            if !ids.contains(neighbor) {
                bail!("region '{}' references unknown neighbor id '{}'", region.id, neighbor);
            }
            if neighbor == &region.id {
                bail!("region '{}' lists itself as a neighbor", region.id);
            }
        }
    }

    Ok(config)
}

pub fn init_way_rules_db(conn: &Connection) -> Result<()> {
    conn.execute_batch(
        r#"
        PRAGMA user_version = 3;
        CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS way_rules (
            way_id INTEGER PRIMARY KEY,
            height REAL NOT NULL,
            width REAL NOT NULL,
            length REAL NOT NULL,
            weight REAL NOT NULL,
            axle REAL NOT NULL,
            maxaxles INTEGER NOT NULL,
            adr_tunnel INTEGER NOT NULL,
            hazmat_mask INTEGER NOT NULL,
            lez_euro INTEGER NOT NULL,
            access_kind INTEGER NOT NULL,
            flags INTEGER NOT NULL,
            tags TEXT NOT NULL,
            source TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS turn_rules (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            from_way INTEGER NOT NULL,
            to_way INTEGER NOT NULL,
            via_ways TEXT NOT NULL,
            via_node INTEGER,
            kind TEXT NOT NULL,
            conditions TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS turn_rules_from ON turn_rules(from_way);
        "#,
    )?;
    Ok(())
}

pub fn init_search_db(conn: &Connection) -> Result<()> {
    conn.execute_batch(
        r#"
        PRAGMA user_version = 3;
        CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS places (
            id INTEGER PRIMARY KEY,
            name TEXT NOT NULL,
            label TEXT NOT NULL,
            category TEXT NOT NULL,
            country TEXT NOT NULL,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            rank INTEGER NOT NULL,
            tags TEXT NOT NULL
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS places_fts USING fts5(
            label, country, category,
            content='places', content_rowid='id',
            tokenize='unicode61 remove_diacritics 2'
        );
        CREATE INDEX IF NOT EXISTS places_cat_loc ON places(category, lat, lon);
        "#,
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_load_repo_regions_json() {
        let path = Path::new("../../tools/europe/regions.json");
        let config = load_regions(path).expect("failed to load regions.json");
        
        let ro = config.regions.iter().find(|r| r.id == "ro").expect("ro missing");
        let hu = config.regions.iter().find(|r| r.id == "hu").expect("hu missing");
        let at = config.regions.iter().find(|r| r.id == "at").expect("at missing");
        
        assert_eq!(ro.country_code, "RO");
        assert_eq!(hu.country_code, "HU");
        assert_eq!(at.country_code, "AT");
        
        assert!(config.regions.iter().all(|r| r.id.to_lowercase() != "ru" && r.id.to_lowercase() != "russia"));
    }

    #[test]
    fn test_init_way_rules_db_schema() {
        let conn = Connection::open_in_memory().unwrap();
        init_way_rules_db(&conn).unwrap();
        
        let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
        assert_eq!(version, 3);
        
        let count: i64 = conn.query_row("SELECT COUNT(*) FROM sqlite_master WHERE type='table'", [], |row| row.get(0)).unwrap();
        assert!(count >= 3); // metadata, way_rules, turn_rules
    }

    #[test]
    fn test_init_search_db_schema() {
        let conn = Connection::open_in_memory().unwrap();
        init_search_db(&conn).unwrap();
        
        let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
        assert_eq!(version, 3);
        
        let fts_exists: bool = conn.query_row(
            "SELECT COUNT(*) > 0 FROM sqlite_master WHERE type='table' AND name='places_fts'",
            [],
            |row| row.get(0)
        ).unwrap();
        assert!(fts_exists);
    }
}