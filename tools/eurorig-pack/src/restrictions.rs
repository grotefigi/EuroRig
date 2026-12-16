use anyhow::{bail, Result};
use osmpbf::{Element, ElementReader};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::Path;

pub const ADR_NONE: i32 = 0;
pub const ADR_B: i32 = 2;
pub const ADR_C: i32 = 3;
pub const ADR_D: i32 = 4;
pub const ADR_E: i32 = 5;
pub const ADR_UNKNOWN: i32 = 9;

pub const HAZMAT_GENERAL: u32 = 1;
pub const HAZMAT_WATER: u32 = 2;
pub const HAZMAT_EXPLOSIVES: u32 = 4;

pub const ACCESS_NONE: i32 = 0;
pub const ACCESS_HGV_NO: i32 = 1;
pub const ACCESS_DELIVERY: i32 = 2;
pub const ACCESS_DESTINATION: i32 = 3;
pub const ACCESS_PRIVATE: i32 = 4;
pub const ACCESS_CONDITIONAL: i32 = 5;

pub const FLAG_UNCERTAIN: u32 = 1;
pub const FLAG_ONEWAY_FWD: u32 = 2;
pub const FLAG_ONEWAY_BWD: u32 = 4;
pub const FLAG_OVERRIDE: u32 = 8;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WayOverride {
    pub way_id: i64,
    pub height: Option<f64>,
    pub width: Option<f64>,
    pub length: Option<f64>,
    pub weight: Option<f64>,
    pub axle: Option<f64>,
}

#[derive(Debug, Clone)]
pub struct WayRuleRow {
    pub way_id: i64,
    pub height: f64,
    pub width: f64,
    pub length: f64,
    pub weight: f64,
    pub axle: f64,
    pub maxaxles: i32,
    pub adr_tunnel: i32,
    pub hazmat_mask: u32,
    pub lez_euro: i32,
    pub access_kind: i32,
    pub flags: u32,
    pub tags_json: String,
    pub source: String,
}

#[derive(Debug, Clone)]
pub struct TurnRuleRow {
    pub from_way: i64,
    pub to_way: i64,
    pub via_ways: String,
    pub via_node: Option<i64>,
    pub kind: String,
    pub conditions: String,
}

#[derive(Debug, Clone)]
pub struct ScanStats {
    pub ways_total: usize,
    pub way_rules: usize,
    pub turn_rules: usize,
    pub overrides_applied: usize,
}

pub fn parse_metres(raw: &str) -> Option<f64> {
    let trimmed = raw.trim().to_lowercase();
    
    // Handle feet/inches like "12'6\"" or "12'6"
    if trimmed.contains('\'') && trimmed.contains('"') {
        let parts: Vec<&str> = trimmed.split('\'').collect();
        if parts.len() == 2 {
            let feet_str = parts[0].trim();
            let inches_str = parts[1].trim().trim_matches('"');
            
            let feet: f64 = feet_str.parse().ok()?;
            let inches: f64 = inches_str.parse().unwrap_or(0.0);
            
            let metres = (feet * 0.3048) + (inches * 0.0254);
            return if metres > 0.0 { Some(metres) } else { None };
        }
    }
    
    // Handle feet like "12 ft" or "12ft"
    if trimmed.ends_with("ft") || trimmed.ends_with("feet") {
        let num_str = trimmed.trim_end_matches("ft").trim_end_matches("feet").trim();
        let feet: f64 = num_str.parse().ok()?;
        let metres = feet * 0.3048;
        return if metres > 0.0 { Some(metres) } else { None };
    }
    
    // Handle inches like "12\"" or "12in"
    if trimmed.ends_with('"') || trimmed.ends_with("in") {
        let num_str = trimmed.trim_end_matches('"').trim_end_matches("in").trim();
        let inches: f64 = num_str.parse().ok()?;
        let metres = inches * 0.0254;
        return if metres > 0.0 { Some(metres) } else { None };
    }
    
    // Handle comma decimal like "3,8m" or "3,8 m"
    if trimmed.contains(',') && (trimmed.ends_with('m') || trimmed.ends_with("m ")) {
        let binding = trimmed.replace(',', ".");
        let num_str = binding.trim_end_matches('m').trim();
        let metres: f64 = num_str.parse().ok()?;
        return if metres > 0.0 { Some(metres) } else { None };
    }
    
    // Handle plain metres like "3.8" or "3.8 m"
    let binding = trimmed.replace("m", "");
    let cleaned = binding.trim();
    let metres: f64 = cleaned.parse().ok()?;
    return if metres > 0.0 { Some(metres) } else { None };
}

pub fn parse_tonnes(raw: &str) -> Option<f64> {
    let trimmed = raw.trim().to_lowercase();
    
    // Handle kg like "7500 kg" or "7500kg"
    if trimmed.ends_with("kg") {
        let num_str = trimmed.trim_end_matches("kg").trim();
        let kg: f64 = num_str.parse().ok()?;
        let tonnes = kg / 1000.0;
        return if tonnes > 0.0 { Some(tonnes) } else { None };
    }
    
    // Handle tonnes like "7.5 t" or "7.5t" or "40t"
    let binding = trimmed.replace("t", "");
    let cleaned = binding.trim();
    let tonnes: f64 = cleaned.parse().ok()?;
    return if tonnes > 0.0 { Some(tonnes) } else { None };
}

pub fn parse_adr_tunnel(raw: &str) -> i32 {
    let upper = raw.trim().to_uppercase();
    match upper.as_str() {
        "B" => ADR_B,
        "C" => ADR_C,
        "D" => ADR_D,
        "E" => ADR_E,
        "" => ADR_NONE,
        _ => ADR_UNKNOWN,
    }
}

pub fn extract_way_rule(
    way_id: i64,
    tags: &HashMap<String, String>,
    ov: Option<&WayOverride>,
    ov_source: &str,
) -> Option<WayRuleRow> {
    // Only apply to ways with a highway tag
    if !tags.contains_key("highway") {
        return None;
    }

    let mut height = 0.0f64;
    let mut width = 0.0f64;
    let mut length = 0.0f64;
    let mut weight = 0.0f64;
    let mut axle = 0.0f64;
    let mut maxaxles = 0i32;
    let mut adr_tunnel = ADR_NONE;
    let mut hazmat_mask = 0u32;
    let mut lez_euro = 0i32;
    let mut access_kind = ACCESS_NONE;
    let mut flags = 0u32;
    let mut has_restriction = false;

    // Parse OSM tags
    if let Some(h) = tags.get("maxheight") {
        if let Some(m) = parse_metres(h) {
            height = m;
            has_restriction = true;
        }
    }
    if let Some(w) = tags.get("maxwidth") {
        if let Some(m) = parse_metres(w) {
            width = m;
            has_restriction = true;
        }
    }
    if let Some(l) = tags.get("maxlength") {
        if let Some(m) = parse_metres(l) {
            length = m;
            has_restriction = true;
        }
    }
    if let Some(wt) = tags.get("maxweight") {
        if let Some(t) = parse_tonnes(wt) {
            weight = t;
            has_restriction = true;
        }
    }
    if let Some(ax) = tags.get("maxaxleload") {
        if let Some(t) = parse_tonnes(ax) {
            axle = t;
            has_restriction = true;
        }
    }
    if let Some(mx) = tags.get("maxaxles") {
        if let Ok(n) = mx.parse() {
            maxaxles = n;
            has_restriction = true;
        }
    }
    
    if let Some(adr) = tags.get("adr:tunnel") {
        adr_tunnel = parse_adr_tunnel(adr);
        if adr_tunnel != ADR_NONE {
            has_restriction = true;
        }
    }
    
    if tags.get("hazmat:general").map(|v| v.to_lowercase() == "yes").unwrap_or(false) {
        hazmat_mask |= HAZMAT_GENERAL;
        has_restriction = true;
    }
    if tags.get("hazmat:water").map(|v| v.to_lowercase() == "yes").unwrap_or(false) {
        hazmat_mask |= HAZMAT_WATER;
        has_restriction = true;
    }
    if tags.get("hazmat:explosives").map(|v| v.to_lowercase() == "yes").unwrap_or(false) {
        hazmat_mask |= HAZMAT_EXPLOSIVES;
        has_restriction = true;
    }
    
    if let Some(lez) = tags.get("lez:euro") {
        if lez.to_lowercase() == "yes" {
            lez_euro = 1;
            has_restriction = true;
        }
    }
    
    if let Some(access) = tags.get("access") {
        match access.to_lowercase().as_str() {
            "hgv" => { access_kind = ACCESS_HGV_NO; has_restriction = true; },
            "delivery" => { access_kind = ACCESS_DELIVERY; has_restriction = true; },
            "destination" => { access_kind = ACCESS_DESTINATION; has_restriction = true; },
            "private" => { access_kind = ACCESS_PRIVATE; has_restriction = true; },
            _ => {}
        }
    }
    
    // oneway handling: yes/1/true -> forward-only; -1 -> reverse-only (FLAG_ONEWAY_BWD)
    if let Some(ow) = tags.get("oneway") {
        let owv = ow.trim().to_lowercase();
        if owv == "yes" || owv == "1" || owv == "true" {
            flags |= FLAG_ONEWAY_FWD;
            has_restriction = true;
        } else if owv == "-1" || owv == "-true" {
            flags |= FLAG_ONEWAY_BWD;
            has_restriction = true;
        }
    }

    // Conditional access tags (OSM convention: <key>:conditional="no @ (...)")
    // mark the way as conditionally restricted for HGVs -> ACCESS_CONDITIONAL + FLAG_UNCERTAIN.
    for (key, val) in tags.iter() {
        if key.ends_with(":conditional") && val.to_lowercase().contains("no") {
            access_kind = ACCESS_CONDITIONAL;
            flags |= FLAG_UNCERTAIN;
            has_restriction = true;
        }
    }

    // access=conditional itself also marks conditional HGV access.
    if tags.get("access").map(|v| v.trim().to_lowercase() == "conditional").unwrap_or(false) {
        access_kind = ACCESS_CONDITIONAL;
        flags |= FLAG_UNCERTAIN;
        has_restriction = true;
    }
    
    // Apply override with strict-min merge
    let mut source = "osm".to_string();
    if let Some(override_data) = ov {
        if override_data.way_id == way_id {
            flags |= FLAG_OVERRIDE;
            source = ov_source.to_string();
            
            // Strict-min merge: never weaken existing OSM limits
            if let Some(oh) = override_data.height {
                height = if height > 0.0 { height.min(oh) } else { oh };
            }
            if let Some(ow) = override_data.width {
                width = if width > 0.0 { width.min(ow) } else { ow };
            }
            if let Some(ol) = override_data.length {
                length = if length > 0.0 { length.min(ol) } else { ol };
            }
            if let Some(owt) = override_data.weight {
                weight = if weight > 0.0 { weight.min(owt) } else { owt };
            }
            if let Some(oax) = override_data.axle {
                axle = if axle > 0.0 { axle.min(oax) } else { oax };
            }
            
            has_restriction = true;
        }
    }

    // Return None if completely unrestricted
    if !has_restriction {
        return None;
    }

    // Build compact JSON tags with only relevant restriction keys
    let mut relevant_tags = HashMap::new();
    for key in &["maxheight", "maxwidth", "maxlength", "maxweight", "maxaxleload", "maxaxles", "adr:tunnel", "hazmat:general", "hazmat:water", "hazmat:explosives", "lez:euro", "access", "oneway"] {
        if let Some(val) = tags.get(*key) {
            relevant_tags.insert(key.to_string(), val.clone());
        }
    }
    
    let tags_json = serde_json::to_string(&relevant_tags).unwrap_or_else(|_| "{}".to_string());

    Some(WayRuleRow {
        way_id,
        height,
        width,
        length,
        weight,
        axle,
        maxaxles,
        adr_tunnel,
        hazmat_mask,
        lez_euro,
        access_kind,
        flags,
        tags_json,
        source,
    })
}

pub fn scan_pbf_rules(
    input_pbf: &Path,
    output_db: &Path,
    overrides: Option<&Path>,
    build_id: &str,
) -> Result<ScanStats> {
    // Refuse to overwrite existing output_db
    if output_db.exists() {
        bail!("output database already exists: {}", output_db.display());
    }

    // Load overrides if provided
    let mut override_map: HashMap<i64, WayOverride> = HashMap::new();
    if let Some(ov_path) = overrides {
        let content = fs::read_to_string(ov_path)?;
        let overrides_list: Vec<WayOverride> = serde_json::from_str(&content)?;
        for ov in overrides_list {
            override_map.insert(ov.way_id, ov);
        }
    }

    // Parallel PBF scan using rayon par_map_reduce
    let reader = ElementReader::from_path(input_pbf)?;
    
    let (ways_total, way_rules_vec, turn_rules_vec) = reader.par_map_reduce(
        |element: Element| {
            let mut local_ways = 0usize;
            let mut local_way_rules = Vec::new();
            let mut local_turn_rules = Vec::new();

            match element {
                Element::Way(w) => {
                    local_ways += 1;
                    
                    let tags: HashMap<String, String> = w.tags()
                        .map(|(k, v)| (k.to_string(), v.to_string()))
                        .collect();
                    
                    let ov = override_map.get(&w.id());
                    
                    if let Some(rule) = extract_way_rule(w.id(), &tags, ov, "override") {
                        local_way_rules.push(rule);
                    }
                },
                Element::Relation(r) => {
                    let tags: HashMap<String, String> = r.tags()
                        .map(|(k, v)| (k.to_string(), v.to_string()))
                        .collect();
                    
                    if tags.get("type").map(|v| v.to_lowercase() == "restriction").unwrap_or(false) {
                        // Extract turn restriction info
                        let members = r.members();
                        let mut from_way = None;
                        let mut to_way = None;
                        let mut via_ways = Vec::new();
                        let mut via_node = None;

                        for member in members {
                            // Check role - osmpbf returns Result<&str, Error>
                            let role_str = member.role().unwrap_or("");
                            
                            // Skip type matching entirely, rely on role strings
                            if role_str == "from" {
                                from_way = Some(member.member_id);
                            } else if role_str == "to" {
                                to_way = Some(member.member_id);
                            } else if role_str == "via" {
                                via_ways.push(member.member_id);
                                // Also capture via nodes if present
                                via_node = Some(member.member_id);
                            }
                        }

                        if let (Some(from), Some(to)) = (from_way, to_way) {
                            local_turn_rules.push(TurnRuleRow {
                                from_way: from,
                                to_way: to,
                                via_ways: via_ways.iter().map(|id| id.to_string()).collect::<Vec<_>>().join(","),
                                via_node,
                                kind: tags.get("restriction").cloned().unwrap_or_else(|| "unknown".to_string()),
                                conditions: serde_json::to_string(&tags).unwrap_or_else(|_| "{}".to_string()),
                            });
                        }
                    }
                },
                _ => {}
            }

            (local_ways, local_way_rules, local_turn_rules)
        },
        || (0usize, Vec::new(), Vec::new()),
        |(w1, r1, t1), (w2, r2, t2)| {
            let mut all_rules = r1;
            all_rules.extend(r2);
            let mut all_turns = t1;
            all_turns.extend(t2);
            (w1 + w2, all_rules, all_turns)
        }
    )?;

    // Write to SQLite in single transaction with optimized pragmas
    let mut conn = Connection::open(output_db)?;
    conn.execute_batch("PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;")?;
    
    crate::schema::init_way_rules_db(&conn)?;

    let tx = conn.transaction()?;
    {
        let mut way_stmt = tx.prepare_cached(
            "INSERT OR REPLACE INTO way_rules (way_id, height, width, length, weight, axle, maxaxles, adr_tunnel, hazmat_mask, lez_euro, access_kind, flags, tags, source) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)"
        )?;
        
        for rule in &way_rules_vec {
            way_stmt.execute(params![
                rule.way_id,
                rule.height,
                rule.width,
                rule.length,
                rule.weight,
                rule.axle,
                rule.maxaxles,
                rule.adr_tunnel,
                rule.hazmat_mask,
                rule.lez_euro,
                rule.access_kind,
                rule.flags,
                rule.tags_json,
                rule.source
            ])?;
        }

        let mut turn_stmt = tx.prepare_cached(
            "INSERT INTO turn_rules (from_way, to_way, via_ways, via_node, kind, conditions) VALUES (?1, ?2, ?3, ?4, ?5, ?6)"
        )?;
        
        for turn in &turn_rules_vec {
            turn_stmt.execute(params![
                turn.from_way,
                turn.to_way,
                turn.via_ways,
                turn.via_node,
                turn.kind,
                turn.conditions
            ])?;
        }

        // Write metadata
        tx.execute("INSERT OR REPLACE INTO metadata (key, value) VALUES ('build_id', ?1)", params![build_id])?;
    }
    tx.commit()?;

    // Run integrity check
    let integrity: String = conn.query_row("PRAGMA integrity_check", [], |row| row.get(0))?;
    if integrity != "ok" {
        bail!("SQLite integrity check failed: {}", integrity);
    }

    Ok(ScanStats {
        ways_total,
        way_rules: way_rules_vec.len(),
        turn_rules: turn_rules_vec.len(),
        overrides_applied: override_map.len(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    #[test]
    fn test_parse_metres_and_tonnes() {
        // Metric plain
        assert_eq!(parse_metres("3.8"), Some(3.8));
        assert_eq!(parse_metres("3.8 m"), Some(3.8));
        
        // Comma decimal
        assert_eq!(parse_metres("3,8m"), Some(3.8));
        
        // Feet - use approximate comparison due to floating point
        let feet_result = parse_metres("12 ft").expect("should parse 12 ft");
        assert!((feet_result - 3.6576).abs() < 0.0001);
        
        // Feet and inches
        let fi_result = parse_metres("12'6\"").expect("should parse 12'6\"");
        assert!((fi_result - 3.81).abs() < 0.0001);
        
        // Invalid
        assert_eq!(parse_metres("invalid"), None);
        assert_eq!(parse_metres(""), None);
        
        // Tonnes
        assert_eq!(parse_tonnes("7.5"), Some(7.5));
        assert_eq!(parse_tonnes("7.5 t"), Some(7.5));
        assert_eq!(parse_tonnes("7500 kg"), Some(7.5));
        assert_eq!(parse_tonnes("40t"), Some(40.0));
        assert_eq!(parse_tonnes("invalid"), None);
    }

    #[test]
    fn test_strict_min_override_never_weakens() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "residential".to_string());
        tags.insert("maxheight".to_string(), "3.5 m".to_string());
        
        let ov = WayOverride {
            way_id: 12345,
            height: Some(4.2),
            width: None,
            length: None,
            weight: Some(7.5),
            axle: None,
        };
        
        let rule = extract_way_rule(12345, &tags, Some(&ov), "manual").expect("should produce rule");
        
        // OSM maxheight=3.5 should stay 3.5 (strict-min with override 4.2)
        assert_eq!(rule.height, 3.5);
        
        // Override adds maxweight=7.5
        assert_eq!(rule.weight, 7.5);
        
        // FLAG_OVERRIDE should be set
        assert!(rule.flags & FLAG_OVERRIDE != 0);
    }

    #[test]
    fn test_unrestricted_way_skipped() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "residential".to_string());
        
        let rule = extract_way_rule(99999, &tags, None, "osm");
        assert!(rule.is_none(), "plain highway=residential should return None");
    }

    #[test]
    fn test_adr_tunnel_and_hazmat_flags() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "primary".to_string());
        tags.insert("adr:tunnel".to_string(), "C".to_string());
        tags.insert("hazmat:water".to_string(), "yes".to_string());
        tags.insert("hazmat:explosives".to_string(), "no".to_string());
        
        let rule = extract_way_rule(54321, &tags, None, "osm").expect("should produce rule");
        
        assert_eq!(rule.adr_tunnel, ADR_C);
        assert!(rule.hazmat_mask & HAZMAT_WATER != 0);
        assert!(rule.hazmat_mask & HAZMAT_EXPLOSIVES == 0);
    }

    #[test]
    fn test_oneway_minus_one_sets_bwd_flag() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "primary".to_string());
        tags.insert("oneway".to_string(), "-1".to_string());

        let rule = extract_way_rule(777, &tags, None, "osm").expect("should produce rule");
        assert!(rule.flags & FLAG_ONEWAY_BWD != 0, "oneway=-1 must set FLAG_ONEWAY_BWD");
        assert_eq!(rule.flags & FLAG_ONEWAY_FWD, 0, "oneway=-1 must not set FLAG_ONEWAY_FWD");
    }

    #[test]
    fn test_oneway_yes_sets_fwd_flag() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "primary".to_string());
        tags.insert("oneway".to_string(), "yes".to_string());

        let rule = extract_way_rule(778, &tags, None, "osm").expect("should produce rule");
        assert!(rule.flags & FLAG_ONEWAY_FWD != 0, "oneway=yes must set FLAG_ONEWAY_FWD");
        assert_eq!(rule.flags & FLAG_ONEWAY_BWD, 0);
    }

    #[test]
    fn test_hgv_conditional_sets_access_conditional_and_uncertain() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "primary".to_string());
        tags.insert("hgv:conditional".to_string(), "no @ (Mo-Fr 08:00-18:00)".to_string());

        let rule = extract_way_rule(888, &tags, None, "osm").expect("should produce rule");
        assert_eq!(rule.access_kind, ACCESS_CONDITIONAL);
        assert!(rule.flags & FLAG_UNCERTAIN != 0, "conditional access must set FLAG_UNCERTAIN");
    }

    #[test]
    fn test_access_conditional_tag() {
        let mut tags = HashMap::new();
        tags.insert("highway".to_string(), "residential".to_string());
        tags.insert("access".to_string(), "conditional".to_string());

        let rule = extract_way_rule(999, &tags, None, "osm").expect("should produce rule");
        assert_eq!(rule.access_kind, ACCESS_CONDITIONAL);
        assert!(rule.flags & FLAG_UNCERTAIN != 0);
    }

    #[test]
    fn test_scan_real_warehouse_pbf() {
        let input = Path::new("../../tools/fixtures/warehouse/warehouse.osm.pbf");
        
        // Create a temp path that doesn't exist yet
        let temp_dir = tempfile::tempdir().unwrap();
        let output_path = temp_dir.path().join("test_way_rules.sqlite");
        
        let stats = scan_pbf_rules(input, &output_path, None, "test-build-001").expect("scan failed");
        
        assert!(stats.ways_total > 0, "ways_total should be > 0");
        
        // Verify integrity_check == "ok" and user_version == 3
        let conn = Connection::open(&output_path).unwrap();
        let integrity: String = conn.query_row("PRAGMA integrity_check", [], |row| row.get(0)).unwrap();
        assert_eq!(integrity, "ok");
        
        let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
        assert_eq!(version, 3);
    }
}