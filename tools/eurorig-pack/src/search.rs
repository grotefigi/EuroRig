use anyhow::{bail, Result};
use osmpbf::{Element, ElementReader};
use rusqlite::{params, Connection};
use std::collections::{HashMap, HashSet};
use std::path::Path;

// ---------------------------------------------------------------------------
// Categories & priority ranks
// ---------------------------------------------------------------------------

pub const RANK_CITY: i32 = 100;
pub const RANK_TOWN: i32 = 85;
pub const RANK_VILLAGE: i32 = 65;
pub const RANK_TRUCK_PARKING: i32 = 80;
pub const RANK_REST_AREA: i32 = 75;
pub const RANK_TRUCK_FUEL: i32 = 75;
pub const RANK_WEIGHBRIDGE: i32 = 70;
pub const RANK_BORDER_CROSSING: i32 = 80;
pub const RANK_FERRY_TERMINAL: i32 = 75;
pub const RANK_LOGISTICS: i32 = 60;
pub const RANK_ADDRESS: i32 = 45;
pub const RANK_STREET: i32 = 50;
pub const RANK_POI: i32 = 30;

// Compact truck POI metadata keys we are allowed to keep.
const ALLOWED_TAG_KEYS: &[&str] = &[
    "hgv", "capacity", "capacity:hgv", "fee", "shower", "toilets", "security",
    "lit", "fence", "cctv", "hazmat", "fuel:adblue", "fuel:HGV_diesel",
    "opening_hours", "ref", "addr:postcode", "addr:city",
];

#[derive(Debug, Clone)]
pub struct PlaceRow {
    pub name: String,
    pub label: String,
    pub category: String,
    pub lat: f64,
    pub lon: f64,
    pub rank: i32,
    pub tags_json: String,
}

#[derive(Debug, Clone)]
pub struct SearchHit {
    pub id: i64,
    pub name: String,
    pub label: String,
    pub category: String,
    pub lat: f64,
    pub lon: f64,
    pub rank: i32,
}

// Intermediate representation for ways awaiting coordinate resolution in pass 2.
#[derive(Debug, Clone)]
struct SearchableWay {
    name: String,
    label: String,
    category: String,
    rank: i32,
    tags_json: String,
    ref_node_id: i64,
}

// ---------------------------------------------------------------------------
// Tag helpers
// ---------------------------------------------------------------------------

fn tag_str<'a>(tags: &'a HashMap<String, String>, key: &str) -> Option<&'a str> {
    tags.get(key).map(|s| s.as_str())
}

fn tag_eq(tags: &HashMap<String, String>, key: &str, value: &str) -> bool {
    tag_str(tags, key).map(|v| v.trim().to_lowercase() == value).unwrap_or(false)
}

fn tag_in(tags: &HashMap<String, String>, key: &str, values: &[&str]) -> bool {
    let v = match tag_str(tags, key) {
        Some(s) => s.trim().to_lowercase(),
        None => return false,
    };
    values.iter().any(|x| *x == v)
}

fn normalize_key(name: &str) -> String {
    name.trim().to_lowercase()
}

fn compact_tags_json(tags: &HashMap<String, String>) -> String {
    let mut kept = HashMap::new();
    for key in ALLOWED_TAG_KEYS {
        if let Some(val) = tags.get(*key) {
            kept.insert(key.to_string(), val.clone());
        }
    }
    serde_json::to_string(&kept).unwrap_or_else(|_| "{}".to_string())
}

// ---------------------------------------------------------------------------
// Node classification
// ---------------------------------------------------------------------------

pub fn classify_node(tags: &HashMap<String, String>, base_only: bool) -> Option<(String, i32, String)> {
    // place categories
    if tag_eq(tags, "place", "city") {
        let name = tag_str(tags, "name").unwrap_or("").to_string();
        return Some(("city".to_string(), RANK_CITY, name));
    }
    if tag_eq(tags, "place", "town") {
        let name = tag_str(tags, "name").unwrap_or("").to_string();
        return Some(("town".to_string(), RANK_TOWN, name));
    }
    if !base_only && tag_in(tags, "place", &["village", "suburb", "hamlet"]) {
        let name = tag_str(tags, "name").unwrap_or("").to_string();
        return Some(("village".to_string(), RANK_VILLAGE, name));
    }

    // truck-relevant node POIs
    if tag_eq(tags, "amenity", "weighbridge") {
        let name = tag_str(tags, "name").unwrap_or("Weighbridge").to_string();
        return Some(("weighbridge".to_string(), RANK_WEIGHBRIDGE, name));
    }
    if tag_eq(tags, "barrier", "border_control") {
        let name = tag_str(tags, "name").unwrap_or("Border crossing").to_string();
        return Some(("border_crossing".to_string(), RANK_BORDER_CROSSING, name));
    }
    if tag_eq(tags, "amenity", "ferry_terminal") {
        let name = tag_str(tags, "name").unwrap_or("Ferry terminal").to_string();
        return Some(("ferry_terminal".to_string(), RANK_FERRY_TERMINAL, name));
    }

    // address nodes: addr:street AND addr:housenumber (never in base_only overview pack)
    if !base_only {
        if let (Some(street), Some(num)) = (tag_str(tags, "addr:street"), tag_str(tags, "addr:housenumber")) {
            let label = format!("{} {}", num.trim(), street.trim());
            return Some(("address".to_string(), RANK_ADDRESS, label));
        }
    }

    None
}

// ---------------------------------------------------------------------------
// Way classification
// ---------------------------------------------------------------------------

pub fn classify_way(tags: &HashMap<String, String>, base_only: bool) -> Option<(String, i32)> {
    // truck_parking: amenity=parking with hgv yes/designated/official, or parking=truck, or truck=yes
    if tag_eq(tags, "amenity", "parking") && tag_in(tags, "hgv", &["yes", "designated", "official"]) {
        return Some(("truck_parking".to_string(), RANK_TRUCK_PARKING));
    }
    if tag_eq(tags, "parking", "truck") || tag_eq(tags, "truck", "yes") {
        return Some(("truck_parking".to_string(), RANK_TRUCK_PARKING));
    }

    // rest_area: highway in (services, rest_area)
    if tag_in(tags, "highway", &["services", "rest_area"]) {
        return Some(("rest_area".to_string(), RANK_REST_AREA));
    }

    // truck_fuel: amenity=fuel with hgv yes/designated, or fuel:HGV_diesel=yes, or fuel:adblue=yes
    if tag_eq(tags, "amenity", "fuel") && (tag_in(tags, "hgv", &["yes", "designated"]) || tag_eq(tags, "fuel:HGV_diesel", "yes") || tag_eq(tags, "fuel:adblue", "yes")) {
        return Some(("truck_fuel".to_string(), RANK_TRUCK_FUEL));
    }

    // logistics: named landuse=industrial OR named building=warehouse OR named industrial=*
    let has_name = tag_str(tags, "name").is_some();
    if !base_only && has_name && (tag_eq(tags, "landuse", "industrial") || tag_eq(tags, "building", "warehouse")) {
        return Some(("logistics".to_string(), RANK_LOGISTICS));
    }
    if !base_only && has_name && tags.keys().any(|k| k.starts_with("industrial=") || k.starts_with("industrial:")) {
        return Some(("logistics".to_string(), RANK_LOGISTICS));
    }

    // address: addr:street AND addr:housenumber on the way (never in base_only overview pack)
    if !base_only && tag_str(tags, "addr:street").is_some() && tag_str(tags, "addr:housenumber").is_some() {
        return Some(("address".to_string(), RANK_ADDRESS));
    }

    // street: named highway ways (base_only drops local streets)
    if has_name && tag_str(tags, "highway").is_some() {
        if base_only {
            // Skip local/residential/service/pedestrian/track/unclassified for base pack.
            if tag_in(tags, "highway", &["residential", "service", "living_street", "pedestrian", "track", "unclassified"]) {
                return None;
            }
        }
        return Some(("street".to_string(), RANK_STREET));
    }

    // poi: other named amenity=fuel or amenity=parking
    if !base_only && has_name && (tag_eq(tags, "amenity", "fuel") || tag_eq(tags, "amenity", "parking")) {
        return Some(("poi".to_string(), RANK_POI));
    }

    None
}

fn way_label(tags: &HashMap<String, String>, category: &str) -> String {
    if let Some(n) = tag_str(tags, "name") {
        return n.to_string();
    }
    match category {
        "truck_parking" => "Truck parking".to_string(),
        "rest_area" => "Rest area".to_string(),
        "truck_fuel" => "Fuel station".to_string(),
        _ => category.to_string(),
    }
}

fn address_label(tags: &HashMap<String, String>) -> String {
    let street = tag_str(tags, "addr:street").unwrap_or("");
    let num = tag_str(tags, "addr:housenumber").unwrap_or("");
    format!("{} {}", num.trim(), street.trim())
}

// ---------------------------------------------------------------------------
// Street deduplication
// ---------------------------------------------------------------------------

fn street_dedup_key(name: &str, lat: f64, lon: f64) -> (String, i32, i32) {
    let nk = normalize_key(name);
    let la = (lat * 100.0).round() as i32;
    let lo = (lon * 100.0).round() as i32;
    (nk, la, lo)
}

pub fn dedupe_street_rows(rows: Vec<PlaceRow>) -> Vec<PlaceRow> {
    let mut seen: HashSet<(String, i32, i32)> = HashSet::new();
    let mut out: Vec<PlaceRow> = Vec::with_capacity(rows.len());
    for row in rows {
        if row.category == "street" {
            let key = street_dedup_key(&row.name, row.lat, row.lon);
            if seen.insert(key) {
                out.push(row);
            }
        } else {
            out.push(row);
        }
    }
    out
}

// ---------------------------------------------------------------------------
// bbox helper
// ---------------------------------------------------------------------------

fn in_bbox(lat: f64, lon: f64, bbox: &[f64; 4]) -> bool {
    let (south, west, north, east) = (bbox[0], bbox[1], bbox[2], bbox[3]);
    lat >= south && lat <= north && lon >= west && lon <= east
}

// ---------------------------------------------------------------------------
// build_search: the 2-pass parallel PBF scan + SQLite write
// ---------------------------------------------------------------------------

pub fn build_search(
    input_pbf: &Path,
    output_db: &Path,
    country_code: &str,
    bbox: Option<[f64; 4]>,
    base_only: bool,
    no_addresses: bool,
    build_id: &str,
) -> Result<usize> {
    if output_db.exists() {
        bail!("output database already exists: {}", output_db.display());
    }

    let reader = ElementReader::from_path(input_pbf)?;

    // ---- Pass 1: collect searchable nodes directly + searchable ways awaiting coords ----
    let (node_rows, searchable_ways) = reader.par_map_reduce(
        |element: Element| {
            let mut local_nodes: Vec<PlaceRow> = Vec::new();
            let mut local_ways: Vec<SearchableWay> = Vec::new();

            match element {
                Element::Node(n) => {
                    let tags: HashMap<String, String> = n.tags().map(|(k, v)| (k.to_string(), v.to_string())).collect();
                    if let Some((category, rank, label)) = classify_node(&tags, base_only) {
                        if !(no_addresses && category == "address") && (bbox.is_none() || in_bbox(n.lat(), n.lon(), &bbox.unwrap())) {
                            local_nodes.push(PlaceRow {
                                name: label.clone(),
                                label,
                                category,
                                lat: n.lat(),
                                lon: n.lon(),
                                rank,
                                tags_json: compact_tags_json(&tags),
                            });
                        }
                    }
                }
                Element::DenseNode(dn) => {
                    let tags: HashMap<String, String> = dn.tags().map(|(k, v)| (k.to_string(), v.to_string())).collect();
                    if let Some((category, rank, label)) = classify_node(&tags, base_only) {
                        if !(no_addresses && category == "address") && (bbox.is_none() || in_bbox(dn.lat(), dn.lon(), &bbox.unwrap())) {
                            local_nodes.push(PlaceRow {
                                name: label.clone(),
                                label,
                                category,
                                lat: dn.lat(),
                                lon: dn.lon(),
                                rank,
                                tags_json: compact_tags_json(&tags),
                            });
                        }
                    }
                }
                Element::Way(w) => {
                    let tags: HashMap<String, String> = w.tags().map(|(k, v)| (k.to_string(), v.to_string())).collect();
                    if let Some((category, rank)) = classify_way(&tags, base_only) {
                        if !(no_addresses && category == "address") {
                            let refs: Vec<i64> = w.refs().collect();
                            if !refs.is_empty() {
                                let ref_node_id = refs[refs.len() / 2];
                                local_ways.push(SearchableWay {
                                    name: tag_str(&tags, "name").unwrap_or("").to_string(),
                                    label: if category == "address" { address_label(&tags) } else { way_label(&tags, &category) },
                                    category,
                                    rank,
                                    tags_json: compact_tags_json(&tags),
                                    ref_node_id,
                                });
                            }
                        }
                    }
                }
                _ => {}
            }

            (local_nodes, local_ways)
        },
        || (Vec::new(), Vec::new()),
        |(mut n1, mut w1), (n2, w2)| {
            n1.extend(n2);
            w1.extend(w2);
            (n1, w1)
        },
    )?;

    // ---- Pass 2: resolve coordinates only for nodes actually needed by searchable ways ----
    let mut way_rows: Vec<PlaceRow> = Vec::new();
    if !searchable_ways.is_empty() {
        let needed_node_ids: HashSet<i64> = searchable_ways.iter().map(|w| w.ref_node_id).collect();

        let reader2 = ElementReader::from_path(input_pbf)?;
        let coord_map: HashMap<i64, (f64, f64)> = reader2.par_map_reduce(
            |element: Element| {
                let mut local_map: HashMap<i64, (f64, f64)> = HashMap::new();
                match element {
                    Element::Node(n) => {
                        if needed_node_ids.contains(&n.id()) {
                            local_map.insert(n.id(), (n.lat(), n.lon()));
                        }
                    }
                    Element::DenseNode(dn) => {
                        if needed_node_ids.contains(&dn.id()) {
                            local_map.insert(dn.id(), (dn.lat(), dn.lon()));
                        }
                    }
                    _ => {}
                }
                local_map
            },
            HashMap::new,
            |mut m1, m2| {
                m1.extend(m2);
                m1
            },
        )?;

        for w in &searchable_ways {
            if let Some((lat, lon)) = coord_map.get(&w.ref_node_id) {
                if bbox.is_none() || in_bbox(*lat, *lon, &bbox.unwrap()) {
                    way_rows.push(PlaceRow {
                        name: w.name.clone(),
                        label: w.label.clone(),
                        category: w.category.clone(),
                        lat: *lat,
                        lon: *lon,
                        rank: w.rank,
                        tags_json: w.tags_json.clone(),
                    });
                }
            }
        }
    }

    // Deduplicate streets by (normalized name, rounded lat, rounded lon).
    let mut all_rows = node_rows;
    all_rows.extend(way_rows);
    let final_rows = dedupe_street_rows(all_rows);

    // ---- Bulk insert into SQLite in one transaction with optimized pragmas ----
    let mut conn = Connection::open(output_db)?;
    conn.execute_batch("PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;")?;
    crate::schema::init_search_db(&conn)?;

    let tx = conn.transaction()?;
    {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO places (name, label, category, country, lat, lon, rank, tags) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)"
        )?;
        for row in &final_rows {
            stmt.execute(params![row.name, row.label, row.category, country_code, row.lat, row.lon, row.rank, row.tags_json])?;
        }

        // Rebuild & optimize FTS5 external-content table.
        tx.execute_batch(
            "INSERT INTO places_fts(places_fts) VALUES('rebuild'); INSERT INTO places_fts(places_fts) VALUES('optimize');"
        )?;
        tx.execute_batch("ANALYZE;")?;

        // Metadata
        let bounds = if final_rows.is_empty() {
            "0.0,0.0,0.0,0.0".to_string()
        } else {
            let min_lat = final_rows.iter().map(|r| r.lat).fold(f64::INFINITY, f64::min);
            let max_lat = final_rows.iter().map(|r| r.lat).fold(f64::NEG_INFINITY, f64::max);
            let min_lon = final_rows.iter().map(|r| r.lon).fold(f64::INFINITY, f64::min);
            let max_lon = final_rows.iter().map(|r| r.lon).fold(f64::NEG_INFINITY, f64::max);
            format!("{},{},{},{}", min_lat, min_lon, max_lat, max_lon)
        };

        tx.execute("INSERT OR REPLACE INTO metadata (key, value) VALUES ('build_id', ?1)", params![build_id])?;
        tx.execute("INSERT OR REPLACE INTO metadata (key, value) VALUES ('country_code', ?1)", params![country_code])?;
        tx.execute("INSERT OR REPLACE INTO metadata (key, value) VALUES ('base_only', ?1)", params![if base_only { "true" } else { "false" }])?;
        tx.execute("INSERT OR REPLACE INTO metadata (key, value) VALUES ('places_count', ?1)", params![final_rows.len().to_string()])?;
        tx.execute("INSERT OR REPLACE INTO metadata (key, value) VALUES ('bounds', ?1)", params![bounds])?;
    }
    tx.commit()?;

    // Integrity check
    let integrity: String = conn.query_row("PRAGMA integrity_check", [], |row| row.get(0))?;
    if integrity != "ok" {
        bail!("SQLite integrity check failed: {}", integrity);
    }

    Ok(final_rows.len())
}

// ---------------------------------------------------------------------------
// query_search helper
// ---------------------------------------------------------------------------

pub fn sanitize_fts_query(query: &str) -> String {
    let mut terms: Vec<String> = Vec::new();
    let mut current = String::new();
    for c in query.chars() {
        if c.is_alphanumeric() {
            current.push(c);
        } else {
            if !current.is_empty() {
                terms.push(format!("{}*", current));
                current.clear();
            }
        }
    }
    if !current.is_empty() {
        terms.push(format!("{}*", current));
    }

    if terms.is_empty() {
        return String::new();
    }
    terms.join(" ")
}

pub fn query_search(db_path: &Path, query: &str, category: Option<&str>, limit: usize) -> Result<Vec<SearchHit>> {
    let fts_query = sanitize_fts_query(query);
    if fts_query.is_empty() {
        bail!("empty search query after sanitization");
    }

    let conn = Connection::open(db_path)?;

    let mut hits: Vec<SearchHit> = Vec::new();

    if let Some(cat) = category {
        let mut stmt = conn.prepare(
            "SELECT p.id, p.name, p.label, p.category, p.lat, p.lon, p.rank FROM places_fts f JOIN places p ON p.id = f.docid WHERE places_fts MATCH ?1 AND p.category = ?2 ORDER BY p.rank DESC, length(p.name) ASC LIMIT ?3"
        )?;
        let rows = stmt.query_map(params![fts_query, cat, limit as i64], |row| {
            Ok(SearchHit {
                id: row.get(0)?,
                name: row.get(1)?,
                label: row.get(2)?,
                category: row.get(3)?,
                lat: row.get(4)?,
                lon: row.get(5)?,
                rank: row.get(6)?,
            })
        })?;
        for r in rows {
            hits.push(r?);
        }
    } else {
        let mut stmt = conn.prepare(
            "SELECT p.id, p.name, p.label, p.category, p.lat, p.lon, p.rank FROM places_fts f JOIN places p ON p.id = f.docid WHERE places_fts MATCH ?1 ORDER BY p.rank DESC, length(p.name) ASC LIMIT ?2"
        )?;
        let rows = stmt.query_map(params![fts_query, limit as i64], |row| {
            Ok(SearchHit {
                id: row.get(0)?,
                name: row.get(1)?,
                label: row.get(2)?,
                category: row.get(3)?,
                lat: row.get(4)?,
                lon: row.get(5)?,
                rank: row.get(6)?,
            })
        })?;
        for r in rows {
            hits.push(r?);
        }
    }

    Ok(hits)
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    fn make_tags(pairs: &[(&str, &str)]) -> HashMap<String, String> {
        pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
    }

    #[test]
    fn test_classify_truck_pois_and_skip_noise() {
        // truck_parking: amenity=parking + hgv=yes
        let t = make_tags(&[("amenity", "parking"), ("hgv", "yes")]);
        let r = classify_way(&t, false).expect("truck_parking expected");
        assert_eq!(r.0, "truck_parking");
        assert_eq!(r.1, RANK_TRUCK_PARKING);

        // truck_fuel: amenity=fuel + fuel:HGV_diesel=yes
        let t2 = make_tags(&[("amenity", "fuel"), ("fuel:HGV_diesel", "yes")]);
        let r2 = classify_way(&t2, false).expect("truck_fuel expected");
        assert_eq!(r2.0, "truck_fuel");

        // rest_area: highway=services
        let t3 = make_tags(&[("highway", "services")]);
        let r3 = classify_way(&t3, false).expect("rest_area expected");
        assert_eq!(r3.0, "rest_area");

        // border_crossing is node-based: barrier=border_control
        let n1 = make_tags(&[("barrier", "border_control")]);
        let rn = classify_node(&n1, false).expect("border_crossing expected");
        assert_eq!(rn.0, "border_crossing");

        // logistics: named building=warehouse
        let t4 = make_tags(&[("name", "ACME Depot"), ("building", "warehouse")]);
        let r4 = classify_way(&t4, false).expect("logistics expected");
        assert_eq!(r4.0, "logistics");

        // noise: amenity=bench must be skipped
        let t5 = make_tags(&[("amenity", "bench")]);
        assert!(classify_way(&t5, false).is_none(), "amenity=bench should be skipped");
    }

    #[test]
    fn test_street_deduplication_and_fts5_diacritics() {
        // Build rows manually: Bucuresti city, Strada Brailui 12 address, and 3 segments of Bulevardul Unirii.
        let mut rows = Vec::new();

        rows.push(PlaceRow {
            name: "București".to_string(),
            label: "București".to_string(),
            category: "city".to_string(),
            lat: 44.4268,
            lon: 26.1025,
            rank: RANK_CITY,
            tags_json: "{}".to_string(),
        });

        rows.push(PlaceRow {
            name: "Strada Brăilei 12".to_string(),
            label: "Strada Brăilei 12".to_string(),
            category: "address".to_string(),
            lat: 44.4300,
            lon: 26.1100,
            rank: RANK_ADDRESS,
            tags_json: "{}".to_string(),
        });

        // Three segments of the same street at nearly identical rounded coords -> dedup to 1 row.
        for (i, lat) in [44.4280, 44.4281, 44.4282].iter().enumerate() {
            rows.push(PlaceRow {
                name: "Bulevardul Unirii".to_string(),
                label: "Bulevardul Unirii".to_string(),
                category: "street".to_string(),
                lat: *lat,
                lon: 26.1050 + (i as f64) * 0.0001,
                rank: RANK_STREET,
                tags_json: "{}".to_string(),
            });
        }

        let deduped = dedupe_street_rows(rows);
        let street_count = deduped.iter().filter(|r| r.category == "street").count();
        assert_eq!(street_count, 1, "3 segments of Bulevardul Unirii must deduplicate to exactly 1 street row");

        // Now insert into a temp SQLite and verify FTS5 diacritic-insensitive matching.
        let temp_dir = tempfile::tempdir().unwrap();
        let db_path = temp_dir.path().join("test_search.sqlite");
        let mut conn = Connection::open(&db_path).unwrap();
        conn.execute_batch("PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;").unwrap();
        crate::schema::init_search_db(&conn).unwrap();

        let tx = conn.transaction().unwrap();
        {
            let mut stmt = tx.prepare_cached(
                "INSERT INTO places (name, label, category, country, lat, lon, rank, tags) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)"
            ).unwrap();
            for row in &deduped {
                stmt.execute(params![row.name, row.label, row.category, "RO", row.lat, row.lon, row.rank, row.tags_json]).unwrap();
            }
            tx.execute_batch("INSERT INTO places_fts(places_fts) VALUES('rebuild'); INSERT INTO places_fts(places_fts) VALUES('optimize');").unwrap();
            tx.execute_batch("ANALYZE;").unwrap();
        }
        tx.commit().unwrap();

        // "bucur" must match "București" (diacritic-insensitive prefix).
        let hits = query_search(&db_path, "bucur", None, 10).unwrap();
        assert!(hits.iter().any(|h| h.name.contains("București")), "'bucur' should match București");

        // "brailei 12" must match "Strada Brăilei 12".
        let hits2 = query_search(&db_path, "brailei 12", None, 10).unwrap();
        assert!(hits2.iter().any(|h| h.name.contains("Brăilei")), "'brailei 12' should match Strada Brăilei 12");
    }

    #[test]
    fn test_base_only_filters_local_streets() {
        // A named highway=residential way must be dropped when base_only=true.
        let t = make_tags(&[("name", "Micul Cartier"), ("highway", "residential")]);
        assert!(classify_way(&t, true).is_none(), "base_only must filter local residential streets");

        // A named highway=primary way must survive base_only.
        let t2 = make_tags(&[("name", "Autostrada A1"), ("highway", "primary")]);
        let r = classify_way(&t2, true).expect("primary street should survive base_only");
        assert_eq!(r.0, "street");

        // service roads are also local and must be filtered.
        let t3 = make_tags(&[("name", "Aleea din spate"), ("highway", "service")]);
        assert!(classify_way(&t3, true).is_none(), "base_only must filter service streets");
    }

    #[test]
    fn test_build_search_on_warehouse_pbf() {
        let input = Path::new("../../tools/fixtures/warehouse/warehouse.osm.pbf");
        let temp_dir = tempfile::tempdir().unwrap();
        let output_path = temp_dir.path().join("test_search.sqlite");

        let count = build_search(input, &output_path, "RO", None, false, false, "test-search-001").expect("build_search failed");

        // The warehouse fixture has named highway ways -> street rows should exist.
        assert!(count > 0, "warehouse PBF should produce at least one searchable row");

        let conn = Connection::open(&output_path).unwrap();
        let integrity: String = conn.query_row("PRAGMA integrity_check", [], |row| row.get(0)).unwrap();
        assert_eq!(integrity, "ok");

        let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
        assert_eq!(version, 3);
    }
}