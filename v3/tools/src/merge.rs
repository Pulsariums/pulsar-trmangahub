//! `merge` — ingest havuzunu taban veri setiyle birleştirir.
//!
//! Kullanım:
//!   pulsar3 merge --in <ingest.json> [--base <sources.json>] --out <json>
//!
//! Kurallar:
//! - Endpoint tekilleştirme anahtarı `endpoint_key`'dir.
//! - Aynı anahtar hem ingest hem taban veri setinde varsa taban kaydı kazanır
//!   (kanıt/rol alanları korunur), ingest yalnız eksik alanları doldurur.
//! - `primary`: `health.state=verified` > `unknown`; eşitlikte evidence_level,
//!   yetenek skoru ve `endpoint_key` sıralaması. Runtime kanıtı yoksa kaynak
//!   `test-only` olur; hiç aday yoksa `unpublishable`.
//! - `sources[]` `source_key` artan, `endpoints[]` `id` artan sırada yazılır.

use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, BTreeSet};
use std::path::PathBuf;

use crate::Fail;

#[derive(Default)]
struct Agg {
    source_key: String,
    name: Option<String>,
    alt_names: BTreeSet<String>,
    lang: Option<String>,
    content_type: Option<String>,
    nsfw: bool,
    flavors: BTreeSet<String>,
    overrides: BTreeSet<String>,
    identity: Option<Value>,
    endpoints: BTreeMap<String, Value>,
}

pub fn run(args: &[String]) -> Result<(), Fail> {
    let mut input: Option<PathBuf> = None;
    let mut base: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    let mut now: Option<u64> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--in" | "--inputs" => {
                i += 1;
                input = Some(PathBuf::from(need_arg(args, i, "--in")?));
            }
            "--base" => {
                i += 1;
                base = Some(PathBuf::from(need_arg(args, i, "--base")?));
            }
            "--out" => {
                i += 1;
                out = Some(PathBuf::from(need_arg(args, i, "--out")?));
            }
            "--now" => {
                i += 1;
                now = Some(
                    need_arg(args, i, "--now")?
                        .parse()
                        .map_err(|_| Fail::usage("--now bir unix zaman damgası olmalı"))?,
                );
            }
            "-h" | "--help" => return Err(Fail::usage(USAGE)),
            other => return Err(Fail::usage(format!("bilinmeyen argüman: {other}"))),
        }
        i += 1;
    }

    let root = crate::repo_root().ok_or_else(|| Fail::io("repo kökü bulunamadı (v3/data yok)"))?;
    let input = input.ok_or_else(|| Fail::usage("--in gerekli"))?;
    let base_path = base.unwrap_or_else(|| root.join("v3/data/sources.json"));
    let out_path = out.unwrap_or_else(|| root.join(".work/v3/merged.json"));

    let ingest = crate::read_json(&input).map_err(Fail::io)?;
    let base_doc = if base_path.is_file() {
        Some(crate::read_json(&base_path).map_err(Fail::io)?)
    } else {
        eprintln!("[merge] taban veri seti yok, yalnız ingest kullanılıyor: {}", base_path.display());
        None
    };

    let mut sources: BTreeMap<String, Agg> = BTreeMap::new();
    ingest_into(&ingest, &mut sources)?;
    if let Some(base_doc) = &base_doc {
        base_into(base_doc, &mut sources)?;
    }

    let flavor_list = base_doc
        .as_ref()
        .and_then(|d| d.get("flavors"))
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_else(|| {
            ["tr", "tr18", "global", "global18"]
                .iter()
                .map(|s| Value::String(s.to_string()))
                .collect()
        });

    let built: Vec<Value> = sources
        .into_values()
        .map(|agg| finalize_source(agg))
        .collect();

    let endpoints_total: usize = built
        .iter()
        .map(|s| s["endpoints"].as_array().map(|a| a.len()).unwrap_or(0))
        .sum();
    let publishable = built
        .iter()
        .filter(|s| s.pointer("/publish/state").and_then(Value::as_str) == Some("publishable"))
        .count();
    let test_only = built
        .iter()
        .filter(|s| s.pointer("/publish/state").and_then(Value::as_str) == Some("test-only"))
        .count();

    let ts = crate::utc_rfc3339(now.unwrap_or_else(crate::now_unix));
    let doc = json!({
        "schema_version": 2,
        "dataset": {
            "generated_at": ts,
            "counts": {
                "sources": built.len(),
                "endpoints": endpoints_total,
                "publishable": publishable,
                "test_only": test_only,
            }
        },
        "flavors": flavor_list,
        "sources": built,
    });

    crate::write_json(&out_path, &doc).map_err(Fail::io)?;
    eprintln!(
        "[merge] {} kaynak, {} endpoint, {} publishable, {} test-only -> {}",
        built.len(),
        endpoints_total,
        publishable,
        test_only,
        out_path.display()
    );
    Ok(())
}

const USAGE: &str = "kullanım: pulsar3 merge --in <ingest.json> [--base <sources.json>] \
[--now <unix>] [--out <json>]";

fn need_arg(args: &[String], i: usize, flag: &str) -> Result<String, Fail> {
    args.get(i)
        .cloned()
        .filter(|v| !v.starts_with("--"))
        .ok_or_else(|| Fail::usage(format!("{flag} bir değer bekliyor")))
}

fn ingest_into(doc: &Value, sources: &mut BTreeMap<String, Agg>) -> Result<(), Fail> {
    if let Some(sites) = doc.get("sites").and_then(Value::as_array) {
        for site in sites {
            let key = site
                .get("source_key")
                .and_then(Value::as_str)
                .ok_or_else(|| Fail::io("ingest: sites[] öğesinde source_key yok"))?;
            let agg = sources.entry(key.to_string()).or_default();
            agg.source_key = key.to_string();
            agg.name = Some(str_of(site, "name"));
            agg.lang = Some(str_of(site, "lang"));
            agg.content_type = Some(str_of(site, "content_type"));
            agg.nsfw = site.get("nsfw").and_then(Value::as_bool).unwrap_or(false);

            let mut ep = match site.get("endpoint") {
                Some(v) => v.clone(),
                None => endpoint_from_site(site),
            };
            if ep.get("endpoint_key").and_then(Value::as_str).is_none() {
                return Err(Fail::io(format!("ingest: {key} endpoint_key taşımıyor")));
            }
            normalize_endpoint(&mut ep);
            agg.endpoints
                .insert(str_of(&ep, "endpoint_key"), ep);
        }
    }

    if let Some(list) = doc.get("sources").and_then(Value::as_array) {
        for source in list {
            let key = source
                .get("source_key")
                .and_then(Value::as_str)
                .ok_or_else(|| Fail::io("ingest: sources[] öğesinde source_key yok"))?;
            let agg = sources.entry(key.to_string()).or_default();
            apply_meta(agg, source, false);
            for ep in source.get("endpoints").and_then(Value::as_array).into_iter().flatten() {
                if let Some(ek) = ep.get("endpoint_key").and_then(Value::as_str) {
                    let mut ep = ep.clone();
                    normalize_endpoint(&mut ep);
                    agg.endpoints.insert(ek.to_string(), ep);
                }
            }
        }
    }

    Ok(())
}

fn base_into(doc: &Value, sources: &mut BTreeMap<String, Agg>) -> Result<(), Fail> {
    let list = doc
        .get("sources")
        .and_then(Value::as_array)
        .ok_or_else(|| Fail::io("taban: sources dizisi yok"))?;
    for source in list {
        let key = source
            .get("source_key")
            .and_then(Value::as_str)
            .ok_or_else(|| Fail::io("taban: sources[] öğesinde source_key yok"))?;
        let agg = sources.entry(key.to_string()).or_default();
        apply_meta(agg, source, true);
        if let Some(identity) = source.get("identity") {
            agg.identity = Some(identity.clone());
        }
        if let Some(list) = source.get("overrides").and_then(Value::as_array) {
            for o in list.iter().filter_map(Value::as_str) {
                agg.overrides.insert(o.to_string());
            }
        }
        for ep in source.get("endpoints").and_then(Value::as_array).into_iter().flatten() {
            let Some(ek) = ep.get("endpoint_key").and_then(Value::as_str) else {
                continue;
            };
            match agg.endpoints.get_mut(ek) {
                Some(existing) => overlay(existing, ep),
                None => {
                    let mut ep = ep.clone();
                    normalize_endpoint(&mut ep);
                    agg.endpoints.insert(ek.to_string(), ep);
                }
            }
        }
    }
    Ok(())
}

fn apply_meta(agg: &mut Agg, source: &Value, overwrite: bool) {
    for (field, slot) in [
        ("name", &mut agg.name),
        ("lang", &mut agg.lang),
        ("content_type", &mut agg.content_type),
    ] {
        if let Some(v) = source.get(field).and_then(Value::as_str) {
            if overwrite || slot.is_none() {
                *slot = Some(v.to_string());
            }
        }
    }
    if overwrite || !agg.nsfw {
        agg.nsfw = agg.nsfw || source.get("nsfw").and_then(Value::as_bool).unwrap_or(false);
    }
    if let Some(list) = source.get("alt_names").and_then(Value::as_array) {
        for n in list.iter().filter_map(Value::as_str) {
            agg.alt_names.insert(n.to_string());
        }
    }
    if let Some(list) = source.get("flavors").and_then(Value::as_array) {
        for f in list.iter().filter_map(Value::as_str) {
            agg.flavors.insert(f.to_string());
        }
    }
}

fn endpoint_from_site(site: &Value) -> Value {
    let key = str_of(site, "source_key");
    // Ingest çıktısında motor parametreleri `endpoint.params` altındadır;
    // üst düzey `params` yoktur. İkisini de destekle.
    let nested = site.get("endpoint");
    let params = nested
        .and_then(|e| e.get("params"))
        .or_else(|| site.get("params"))
        .cloned()
        .unwrap_or_else(|| json!({}));
    let mirrors = nested
        .and_then(|e| e.get("mirrors"))
        .cloned()
        .unwrap_or_else(|| json!([]));
    let capabilities = nested
        .and_then(|e| e.get("capabilities"))
        .cloned()
        .unwrap_or_else(|| json!([]));
    let mut ep = json!({
        "id": key,
        "endpoint_key": key,
        "base_url": str_of(site, "base_url"),
        "params": params,
        "mirrors": mirrors,
        "capabilities": capabilities,
        "upstream": site.get("upstream").cloned().unwrap_or_else(|| json!({})),
        "health": {"state": "unknown", "evidence_level": "upstream-only"},
    });
    normalize_endpoint(&mut ep);
    ep
}

fn normalize_endpoint(ep: &mut Value) {
    let Some(obj) = ep.as_object_mut() else {
        return;
    };
    obj.entry("mirrors").or_insert_with(|| json!([]));
    obj.entry("params").or_insert_with(|| json!({}));
    obj.entry("capabilities").or_insert_with(|| json!([]));
    obj.entry("license").or_insert_with(|| json!("unknown"));
    obj.entry("retired").or_insert_with(|| json!(false));
    obj.entry("health")
        .or_insert_with(|| json!({"state": "unknown", "evidence_level": "none"}));
    obj.entry("role").or_insert_with(|| json!("candidate"));
    obj.entry("priority").or_insert_with(|| json!(10));
}

/// Kaynak kaydı üstüne yazar; taban alanları ingest alanlarını ezer.
fn overlay(dst: &mut Value, src: &Value) {
    let (Some(dst_obj), Some(src_obj)) = (dst.as_object_mut(), src.as_object()) else {
        return;
    };
    for (k, v) in src_obj {
        match k.as_str() {
            // Taban kaydı kazanır ama ingest'in getirdiği eksik motor
            // parametrelerini silmez; yalnız boş anahtarları doldurur.
            "params" => {
                if let Some(dst_params) = dst_obj.get_mut("params").and_then(Value::as_object_mut) {
                    if let Some(src_params) = v.as_object() {
                        for (pk, pv) in src_params {
                            dst_params.entry(pk.clone()).or_insert_with(|| pv.clone());
                        }
                    }
                } else {
                    dst_obj.insert(k.clone(), v.clone());
                }
            }
            "mirrors" | "capabilities" => {
                if let Some(dst_list) = dst_obj.get_mut(k).and_then(Value::as_array_mut) {
                    if let Some(src_list) = v.as_array() {
                        for item in src_list {
                            if !dst_list.contains(item) {
                                dst_list.push(item.clone());
                            }
                        }
                    }
                } else {
                    dst_obj.insert(k.clone(), v.clone());
                }
            }
            _ => {
                dst_obj.insert(k.clone(), v.clone());
            }
        }
    }
}

fn finalize_source(mut agg: Agg) -> Value {
    if agg.flavors.is_empty() {
        let lang = agg.lang.clone().unwrap_or_else(|| "tr".to_string());
        let flavor = if agg.nsfw {
            "tr18"
        } else if lang == "tr" {
            "tr"
        } else {
            "global"
        };
        agg.flavors.insert(flavor.to_string());
    }
    if agg.flavors.contains("tr18") {
        agg.flavors.remove("tr");
    }
    if agg.flavors.contains("global18") {
        agg.flavors.remove("global");
    }

    let (primary, publish_state) = select_primary(&agg.endpoints);

    let mut endpoints: Vec<Value> = agg.endpoints.into_values().collect();
    endpoints.sort_by(|a, b| str_of(a, "id").cmp(&str_of(b, "id")));
    for (i, ep) in endpoints.iter_mut().enumerate() {
        let Some(obj) = ep.as_object_mut() else { continue };
        let id = obj.get("id").and_then(Value::as_str).unwrap_or("").to_string();
        if Some(id.as_str()) == primary.as_deref() {
            obj.insert("role".into(), json!("primary"));
            obj.insert("priority".into(), json!(0));
        } else if obj.get("role").and_then(Value::as_str) != Some("reference") {
            obj.insert("role".into(), json!("candidate"));
            obj.insert("priority".into(), json!(10 + i as i64));
        }
        obj.insert("retired".into(), json!(obj.get("retired").and_then(Value::as_bool).unwrap_or(false)));
    }

    let reasons: Vec<&str> = match publish_state {
        "publishable" => vec![],
        "test-only" => vec!["no-runtime-evidence"],
        _ => vec!["no-candidate"],
    };

    let mut record = match agg.identity.take() {
        Some(identity) => {
            let mut m = Map::new();
            m.insert("identity".into(), identity);
            Value::Object(m)
        }
        None => {
            let host = agg
                .source_key
                .split('|')
                .next()
                .unwrap_or("unknown")
                .to_string();
            json!({
                "identity": {
                    "canonical_host": host,
                    "host_cluster": [host],
                    "aliases": []
                }
            })
        }
    };
    let obj = record.as_object_mut().expect("kaynak nesnesi");
    obj.insert("schema_version".into(), json!(2));
    obj.insert("source_key".into(), json!(agg.source_key));
    obj.insert("name".into(), json!(agg.name.unwrap_or_default()));
    obj.insert(
        "alt_names".into(),
        json!(agg.alt_names.into_iter().collect::<Vec<_>>()),
    );
    obj.insert("lang".into(), json!(agg.lang.unwrap_or_else(|| "tr".into())));
    obj.insert(
        "content_type".into(),
        json!(agg.content_type.unwrap_or_else(|| "manga".into())),
    );
    obj.insert("nsfw".into(), json!(agg.nsfw));
    obj.insert(
        "flavors".into(),
        json!(agg.flavors.into_iter().collect::<Vec<_>>()),
    );
    obj.insert("endpoints".into(), Value::Array(endpoints));
    obj.insert("primary".into(), json!(primary.unwrap_or_default()));
    obj.insert(
        "publish".into(),
        json!({"state": publish_state, "reasons": reasons}),
    );
    obj.insert(
        "overrides".into(),
        json!(agg.overrides.into_iter().collect::<Vec<_>>()),
    );
    record
}

/// `(primary id, publish.state)` döndürür.
fn select_primary(endpoints: &BTreeMap<String, Value>) -> (Option<String>, &'static str) {
    let mut candidates: Vec<(String, &Value, i64)> = Vec::new();
    for ep in endpoints.values() {
        if ep.get("retired").and_then(Value::as_bool).unwrap_or(false) {
            continue;
        }
        let state = ep
            .pointer("/health/state")
            .and_then(Value::as_str)
            .unwrap_or("unknown");
        if matches!(state, "blocked" | "unsupported") {
            continue;
        }
        let id = ep
            .get("id")
            .and_then(Value::as_str)
            .unwrap_or_else(|| ep.get("endpoint_key").and_then(Value::as_str).unwrap_or(""))
            .to_string();
        candidates.push((id, ep, cap_score(ep)));
    }

    if candidates.is_empty() {
        return (None, "unpublishable");
    }

    candidates.sort_by(|a, b| {
        rank(a.1)
            .cmp(&rank(b.1))
            .then_with(|| b.2.cmp(&a.2))
            .then_with(|| a.0.cmp(&b.0))
    });

    let (id, ep, _) = &candidates[0];
    let state = ep
        .pointer("/health/state")
        .and_then(Value::as_str)
        .unwrap_or("unknown");
    let evidence = ep
        .pointer("/health/evidence_level")
        .and_then(Value::as_str)
        .unwrap_or("none");
    let publish = if state == "verified" && evidence == "runtime" {
        "publishable"
    } else {
        "test-only"
    };
    (Some(id.clone()), publish)
}

fn rank(ep: &Value) -> (u8, u8) {
    let state = ep
        .pointer("/health/state")
        .and_then(Value::as_str)
        .unwrap_or("unknown");
    let evidence = ep
        .pointer("/health/evidence_level")
        .and_then(Value::as_str)
        .unwrap_or("none");
    let state_rank = match state {
        "verified" => 0,
        "unknown" => 1,
        _ => 9,
    };
    let evidence_rank = match evidence {
        "runtime" => 0,
        "site-manual" => 1,
        "upstream-only" => 2,
        "none" => 3,
        _ => 4,
    };
    (state_rank, evidence_rank)
}

fn cap_score(ep: &Value) -> i64 {
    let mut score = 0;
    for cap in ep
        .get("capabilities")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
    {
        score += match cap {
            "list" => 3,
            "search" => 2,
            "filters" => 1,
            "pagination" => 1,
            "chapters" => 2,
            "pages" => 3,
            "images" => 3,
            "cloudflare" => 1,
            "mirrors" => 1,
            _ => 0,
        };
    }
    score
}

fn str_of(v: &Value, key: &str) -> String {
    v.get(key)
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string()
}
