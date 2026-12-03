//! `diff` — iki JSON snapshot'ı endpoint düzeyinde karşılaştırır.
//!
//! Kullanım:
//!   pulsar3 diff --a <eski.json> --b <yeni.json> [--out <json>]
//!
//! `--from`/`--to` adları da kabul edilir. Her iki belgede `endpoint_key`
//! taşıyan nesneler toplanır (ingest `sites[]`, merge `sources[].endpoints[]`
//! biçimleri desteklenir). Karşılaştırılan alanlar: technique, base_url,
//! mirrors, params, capabilities, license, retired, upstream.commit,
//! health.state, health.evidence_level. Zaman damgaları (`checked_at`,
//! `generated_at`) bilinçli olarak dışlanır.

use serde_json::{json, Map, Value};
use std::collections::BTreeMap;
use std::path::PathBuf;

use crate::Fail;

#[derive(Clone)]
struct Row {
    source_key: Option<String>,
    value: Value,
}

pub fn run(args: &[String]) -> Result<(), Fail> {
    let mut a: Option<PathBuf> = None;
    let mut b: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--a" | "--from" => {
                i += 1;
                a = Some(PathBuf::from(need_arg(args, i, "--a")?));
            }
            "--b" | "--to" => {
                i += 1;
                b = Some(PathBuf::from(need_arg(args, i, "--b")?));
            }
            "--out" => {
                i += 1;
                out = Some(PathBuf::from(need_arg(args, i, "--out")?));
            }
            "-h" | "--help" => return Err(Fail::usage(USAGE)),
            other => return Err(Fail::usage(format!("bilinmeyen argüman: {other}"))),
        }
        i += 1;
    }

    let a = a.ok_or_else(|| Fail::usage("--a (veya --from) gerekli"))?;
    let b = b.ok_or_else(|| Fail::usage("--b (veya --to) gerekli"))?;

    let doc_a = crate::read_json(&a).map_err(Fail::io)?;
    let doc_b = crate::read_json(&b).map_err(Fail::io)?;

    let eps_a = collect(&doc_a);
    let eps_b = collect(&doc_b);

    let mut added = Vec::new();
    let mut removed = Vec::new();
    let mut changed = Vec::new();

    for key in eps_a.keys() {
        if !eps_b.contains_key(key) {
            removed.push(slim(key, eps_a.get(key).expect("endpoint")));
        }
    }
    for (key, row_b) in &eps_b {
        match eps_a.get(key) {
            None => added.push(slim(key, row_b)),
            Some(row_a) => {
                let (fields, before, after) = compare(&row_a.value, &row_b.value);
                if !fields.is_empty() {
                    changed.push(json!({
                        "endpoint_key": key,
                        "source_key": row_b.source_key.clone().or_else(|| row_a.source_key.clone()),
                        "fields": fields,
                        "before": before,
                        "after": after,
                    }));
                }
            }
        }
    }

    let report = json!({
        "schema_version": 1,
        "a": a.display().to_string(),
        "b": b.display().to_string(),
        "counts": {
            "endpoints_a": eps_a.len(),
            "endpoints_b": eps_b.len(),
            "added": added.len(),
            "removed": removed.len(),
            "changed": changed.len(),
        },
        "added": added,
        "removed": removed,
        "changed": changed,
    });

    match out {
        Some(path) => {
            crate::write_json(&path, &report).map_err(Fail::io)?;
            eprintln!(
                "[diff] +{} -{} ~{} endpoint -> {}",
                added.len(),
                removed.len(),
                changed.len(),
                path.display()
            );
        }
        None => {
            let text = serde_json::to_string_pretty(&report).map_err(|e| Fail::io(e.to_string()))?;
            println!("{text}");
        }
    }
    Ok(())
}

const USAGE: &str =
    "kullanım: pulsar3 diff --a <eski.json> --b <yeni.json> [--out <json>]";

fn need_arg(args: &[String], i: usize, flag: &str) -> Result<String, Fail> {
    args.get(i)
        .cloned()
        .filter(|v| !v.starts_with("--"))
        .ok_or_else(|| Fail::usage(format!("{flag} bir değer bekliyor")))
}

fn slim(key: &str, row: &Row) -> Value {
    json!({
        "endpoint_key": key,
        "source_key": row.source_key,
        "id": row.value.get("id").and_then(Value::as_str).unwrap_or(""),
    })
}

/// Belge içindeki tüm `endpoint_key` taşıyan nesneleri toplar.
fn collect(doc: &Value) -> BTreeMap<String, Row> {
    let mut out = BTreeMap::new();
    walk(doc, None, &mut out);
    out
}

fn walk(v: &Value, ctx: Option<&str>, out: &mut BTreeMap<String, Row>) {
    match v {
        Value::Object(map) => {
            let source_key = map
                .get("source_key")
                .and_then(Value::as_str)
                .or(ctx)
                .map(|s| s.to_string());
            if let Some(ek) = map.get("endpoint_key").and_then(Value::as_str) {
                out.insert(
                    ek.to_string(),
                    Row {
                        source_key: source_key.clone(),
                        value: v.clone(),
                    },
                );
            }
            for child in map.values() {
                walk(child, source_key.as_deref(), out);
            }
        }
        Value::Array(items) => {
            for child in items {
                walk(child, ctx, out);
            }
        }
        _ => {}
    }
}

fn compare(a: &Value, b: &Value) -> (Vec<&'static str>, Map<String, Value>, Map<String, Value>) {
    let fields = [
        "technique",
        "base_url",
        "mirrors",
        "params",
        "capabilities",
        "license",
        "retired",
        "upstream.commit",
        "health.state",
        "health.evidence_level",
    ];

    let mut changed = Vec::new();
    let mut before = Map::new();
    let mut after = Map::new();

    for field in fields {
        let va = normalized(a, field);
        let vb = normalized(b, field);
        if va != vb {
            changed.push(field);
            before.insert(field.to_string(), va);
            after.insert(field.to_string(), vb);
        }
    }
    (changed, before, after)
}

fn normalized(v: &Value, field: &str) -> Value {
    let raw = pointer(v, field);
    match field {
        "base_url" | "technique" | "license" | "upstream.commit" | "health.state"
        | "health.evidence_level" => json!(raw.and_then(Value::as_str).unwrap_or("")),
        "retired" => json!(raw.and_then(Value::as_bool).unwrap_or(false)),
        "capabilities" | "mirrors" => {
            let mut list: Vec<String> = raw
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(|s| s.to_string())
                .collect();
            list.sort();
            json!(list)
        }
        "params" => canonical(raw.cloned().unwrap_or_else(|| json!({}))),
        _ => raw.cloned().unwrap_or(Value::Null),
    }
}

fn pointer<'a>(v: &'a Value, path: &str) -> Option<&'a Value> {
    let mut cur = v;
    for part in path.split('.') {
        cur = cur.get(part)?;
    }
    Some(cur)
}

/// JSON nesnesini anahtar sırası sabit biçimde yeniden üretir (deterministik).
fn canonical(v: Value) -> Value {
    match v {
        Value::Object(map) => {
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort();
            let mut out = Map::new();
            for k in keys {
                out.insert(k.clone(), canonical(map.get(k).expect("anahtar").clone()));
            }
            Value::Object(out)
        }
        Value::Array(items) => Value::Array(items.into_iter().map(canonical).collect()),
        other => other,
    }
}
