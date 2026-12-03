//! `table` — Kaynak / Varyant / Link üçlü tablosunu üretir.
//!
//! Girdiler:
//!   .work/v3/collect/all/ingest-*.json        Keiyoushi (22 dil)
//!   .work/v3/collect/c03/catalogue.json       Nyora veri kaynağı
//!   v3/data/pool-params.json | .work/v3/pool-params.json
//!   v3/data/sources.json                      curated
//!   .work/v3/collect/r06/links.json           TR link tohumu
//!   .work/v3/collect/linkstates/*.json        HTTP gözlemleri
//!   .work/v3/livetest2|livetest/*/evidence.json
//!
//! Kurallar:
//! - `source_key` = normalize host | dil | manga. Nyora aynı anahtara düşerse
//!   tek kaynak iki varyant olur.
//! - Her upstream/curated endpoint ayrı varyanttır; `endpoint_key` varsa
//!   yeni satır açılmaz, params birleştirilir.
//! - Link satırı (source_key, normalize url) çifti başına tektir.
//! - Test yoksa durum `unknown`; linkstates varsa state oradan alınır.

use serde::Serialize;
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

use crate::{read_json, repo_root, write_json, Fail};

// ---------------------------------------------------------------- yardımcılar

fn get_s(v: &Value, key: &str) -> String {
    v.get(key).and_then(Value::as_str).unwrap_or("").to_string()
}

fn get_u(v: &Value, key: &str) -> u64 {
    v.get(key).and_then(Value::as_u64).unwrap_or(0)
}

fn strings(v: &Value, key: &str) -> Vec<String> {
    v.get(key)
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default()
}

/// Host normalize: küçük harf, şema/yol/port at, `www.` ve sondaki nokta sil.
fn norm_host(raw: &str) -> String {
    let mut s = raw.trim().to_lowercase();
    if let Some(i) = s.find("://") {
        s = s[i + 3..].to_string();
    }
    for sep in ['/', '?', '#'] {
        if let Some(i) = s.find(sep) {
            s.truncate(i);
        }
    }
    if let Some(i) = s.rfind('@') {
        s = s[i + 1..].to_string();
    }
    if let Some(i) = s.rfind(':') {
        if s[i + 1..].chars().all(|c| c.is_ascii_digit()) {
            s.truncate(i);
        }
    }
    while s.starts_with("www.") {
        s = s[4..].to_string();
    }
    while s.ends_with('.') {
        s.pop();
    }
    s
}

fn norm_lang(raw: &str) -> String {
    let l = raw.trim().to_lowercase();
    match l.as_str() {
        "" | "und" | "unknown" | "unk" => "all".to_string(),
        _ => l,
    }
}

fn normalize_source_key(raw: &str) -> String {
    let mut it = raw.split('|');
    let host = norm_host(it.next().unwrap_or(""));
    let lang = norm_lang(it.next().unwrap_or(""));
    if host.is_empty() {
        return String::new();
    }
    format!("{host}|{lang}|manga")
}

fn lang_of_key(key: &str) -> String {
    key.split('|').nth(1).unwrap_or("all").to_string()
}

/// URL normalize: şema/host küçük harf, `www.` ve sondaki `/` sil, yol korunur.
fn norm_url(raw: &str) -> String {
    let t = raw.trim();
    if t.is_empty() {
        return String::new();
    }
    let (scheme, rest) = match t.find("://") {
        Some(i) => (t[..i].to_lowercase(), &t[i + 3..]),
        None => ("https".to_string(), t),
    };
    let (host, mut path) = match rest.find('/') {
        Some(i) => (&rest[..i], rest[i..].to_string()),
        None => (rest, String::new()),
    };
    let mut h = host.to_lowercase();
    while h.starts_with("www.") {
        h = h[4..].to_string();
    }
    while h.ends_with('.') {
        h.pop();
    }
    while path.ends_with('/') {
        path.pop();
    }
    if path == "/" {
        path.clear();
    }
    format!("{scheme}://{h}{path}")
}

fn ensure_url(domain: &str) -> String {
    let d = domain.trim();
    if d.starts_with("http://") || d.starts_with("https://") {
        d.to_string()
    } else {
        format!("https://{d}")
    }
}

fn merge_obj(dst: &mut BTreeMap<String, Value>, src: &Value, overwrite: bool) {
    if let Some(obj) = src.as_object() {
        for (k, v) in obj {
            if overwrite || !dst.contains_key(k) {
                dst.insert(k.clone(), v.clone());
            }
        }
    }
}

fn params_map(v: &Value) -> BTreeMap<String, Value> {
    let mut m = BTreeMap::new();
    merge_obj(&mut m, v, true);
    m
}

fn rel_path(root: &Path, path: &Path) -> String {
    path.strip_prefix(root)
        .unwrap_or(path)
        .to_string_lossy()
        .replace('\\', "/")
}

// ------------------------------------------------------------------- girdiler

#[derive(Clone, Default)]
struct LocalEndpoint {
    id: String,
    adapter: String,
    repo: Option<String>,
    path: Option<String>,
    commit: Option<String>,
    technique: String,
    parser: Option<String>,
    engine_version: Option<String>,
    base_url: String,
    mirrors: Vec<String>,
    params: BTreeMap<String, Value>,
    license: Option<String>,
    capabilities: Vec<String>,
}

#[derive(Clone)]
struct LocalSource {
    source_key: String,
    name: String,
    alt_names: BTreeSet<String>,
    lang: String,
    nsfw: bool,
    flavors: Vec<String>,
    primary: Option<String>,
    priority: u8,
    endpoints: BTreeMap<String, LocalEndpoint>,
}

impl LocalSource {
    fn new(key: String) -> Self {
        let lang = lang_of_key(&key);
        LocalSource {
            source_key: key,
            name: String::new(),
            alt_names: BTreeSet::new(),
            lang,
            nsfw: false,
            flavors: Vec::new(),
            primary: None,
            priority: 255,
            endpoints: BTreeMap::new(),
        }
    }
}

/// curated (prio 0) ve pool (prio 1) aynı haritaya yüklenir. Düşük prio kazanır;
/// aynı endpoint_key varsa params birleştirilir, curated değerleri korunur.
fn load_local_file(
    path: &Path,
    prio: u8,
    out: &mut BTreeMap<String, LocalSource>,
) -> Result<(usize, usize), Fail> {
    let doc = read_json(path).map_err(Fail::io)?;
    let arr = doc
        .get("sources")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut ep_count = 0usize;
    for src in &arr {
        let raw_key = get_s(src, "source_key");
        let key = normalize_source_key(&raw_key);
        if key.is_empty() {
            continue;
        }
        let name = get_s(src, "name");
        let lang = norm_lang(&get_s(src, "lang"));
        let nsfw = src.get("nsfw").and_then(Value::as_bool).unwrap_or(false);
        let flavors = strings(src, "flavors");
        let primary = src.get("primary").and_then(Value::as_str).map(str::to_string);
        let alt = strings(src, "alt_names");

        let ls = out
            .entry(key.clone())
            .or_insert_with(|| LocalSource::new(key.clone()));
        if prio <= ls.priority {
            ls.priority = prio;
            if !name.is_empty() {
                ls.name = name;
            }
            if !lang.is_empty() {
                ls.lang = lang;
            }
            if !flavors.is_empty() {
                ls.flavors = flavors;
            }
            if primary.is_some() {
                ls.primary = primary;
            }
        }
        ls.nsfw |= nsfw;
        for a in alt {
            if !a.is_empty() {
                ls.alt_names.insert(a);
            }
        }

        if let Some(endpoints) = src.get("endpoints").and_then(Value::as_array) {
            for e in endpoints {
                ep_count += 1;
                let mut ek = get_s(e, "endpoint_key");
                if ek.is_empty() {
                    let parser = get_s(e, "parser");
                    let lang = get_s(e, "lang");
                    ek = format!("keiyoushi-source|{parser}|{lang}");
                }
                let up = e.get("upstream").cloned().unwrap_or(Value::Null);
                let le = LocalEndpoint {
                    id: get_s(e, "id"),
                    adapter: get_s(e, "adapter"),
                    repo: up
                        .get("repo")
                        .and_then(Value::as_str)
                        .map(str::to_string)
                        .or_else(|| {
                            let r = get_s(e, "repo");
                            if r.is_empty() {
                                None
                            } else {
                                Some(r)
                            }
                        }),
                    path: up.get("path").and_then(Value::as_str).map(str::to_string),
                    commit: up.get("commit").and_then(Value::as_str).map(str::to_string),
                    technique: get_s(e, "technique"),
                    parser: {
                        let p = get_s(e, "parser");
                        if p.is_empty() {
                            None
                        } else {
                            Some(p)
                        }
                    },
                    engine_version: {
                        let v = get_s(e, "engine_version");
                        if v.is_empty() {
                            None
                        } else {
                            Some(v)
                        }
                    },
                    base_url: get_s(e, "base_url"),
                    mirrors: strings(e, "mirrors"),
                    params: params_map(e.get("params").unwrap_or(&Value::Null)),
                    license: {
                        let l = get_s(e, "license");
                        if l.is_empty() {
                            None
                        } else {
                            Some(l)
                        }
                    },
                    capabilities: strings(e, "capabilities"),
                };
                match ls.endpoints.get_mut(&ek) {
                    Some(existing) => {
                        for (k, v) in &le.params {
                            existing.params.entry(k.clone()).or_insert_with(|| v.clone());
                        }
                        if existing.base_url.is_empty() {
                            existing.base_url = le.base_url.clone();
                        }
                        if existing.capabilities.is_empty() {
                            existing.capabilities = le.capabilities.clone();
                        }
                        if existing.mirrors.is_empty() {
                            existing.mirrors = le.mirrors.clone();
                        }
                        if existing.repo.is_none() {
                            existing.repo = le.repo.clone();
                        }
                        if existing.path.is_none() {
                            existing.path = le.path.clone();
                        }
                        if existing.commit.is_none() {
                            existing.commit = le.commit.clone();
                        }
                    }
                    None => {
                        ls.endpoints.insert(ek, le);
                    }
                }
            }
        }
    }
    Ok((arr.len(), ep_count))
}

#[derive(Clone, Serialize)]
struct EvidenceSummary {
    pass: u64,
    fail: u64,
    skip: u64,
    blocked: u64,
    error: u64,
    gate: String,
}

#[derive(Clone)]
struct EvidenceInfo {
    source_key: String,
    engine: String,
    gate: String,
    checked_at: Option<String>,
    error_stage: Option<String>,
    error_kind: Option<String>,
    summary: EvidenceSummary,
    scenarios: BTreeMap<String, String>,
    error_kinds: BTreeMap<String, String>,
    evidence_ref: String,
    rank: u8,
}

fn parse_evidence(path: &Path, rel: &str, rank: u8) -> Option<EvidenceInfo> {
    let doc = read_json(path).ok()?;
    let key = doc.pointer("/source/key")?.as_str()?;
    let key = normalize_source_key(key);
    if key.is_empty() {
        return None;
    }
    let engine = doc
        .pointer("/engine/id")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let sum = doc.get("summary")?;
    let gate = sum.get("gate").and_then(Value::as_str).unwrap_or("").to_string();
    let summary = EvidenceSummary {
        pass: get_u(sum, "pass"),
        fail: get_u(sum, "fail"),
        skip: get_u(sum, "skip"),
        blocked: get_u(sum, "blocked"),
        error: get_u(sum, "error"),
        gate: gate.clone(),
    };

    let scenarios = doc.get("scenarios").and_then(Value::as_array);
    let mut error_stage = None;
    let mut error_kind = None;
    if let Some(sc) = scenarios {
        for s in sc {
            if let Some(err) = s.get("error") {
                if !err.is_null() {
                    error_stage = s.get("id").and_then(Value::as_str).map(str::to_string);
                    error_kind = err.get("kind").and_then(Value::as_str).map(str::to_string);
                    break;
                }
            }
        }
        if error_stage.is_none() {
            for s in sc {
                if s.get("status").and_then(Value::as_str) == Some("FAIL") {
                    error_stage = s.get("id").and_then(Value::as_str).map(str::to_string);
                    error_kind = Some("ASSERT".to_string());
                    break;
                }
            }
        }
    }

    let mut statuses: BTreeMap<String, String> = BTreeMap::new();
    let mut error_kinds: BTreeMap<String, String> = BTreeMap::new();
    if let Some(sc) = scenarios {
        for s in sc {
            let id = match s.get("id").and_then(Value::as_str) {
                Some(id) => id.to_string(),
                None => continue,
            };
            if let Some(st) = s.get("status").and_then(Value::as_str) {
                statuses.insert(id.clone(), st.to_string());
            }
            if let Some(kind) = s
                .get("error")
                .and_then(|e| e.get("kind"))
                .and_then(Value::as_str)
            {
                error_kinds.insert(id, kind.to_string());
            }
        }
    }

    Some(EvidenceInfo {
        source_key: key,
        engine,
        gate,
        checked_at: doc
            .get("finished_at")
            .and_then(Value::as_str)
            .map(str::to_string),
        error_stage,
        error_kind,
        summary,
        scenarios: statuses,
        error_kinds,
        evidence_ref: rel.to_string(),
        rank,
    })
}

fn load_evidence(root: &Path) -> (BTreeMap<String, EvidenceInfo>, usize) {
    let mut map: BTreeMap<String, EvidenceInfo> = BTreeMap::new();
    let mut runs = 0usize;
    for (rel_dir, rank) in [(".work/v3/livetest", 1u8), (".work/v3/livetest2", 2u8)] {
        let dir = root.join(rel_dir);
        if !dir.is_dir() {
            continue;
        }
        let mut subs: Vec<PathBuf> = fs::read_dir(&dir)
            .map(|it| it.filter_map(|e| e.ok()).map(|e| e.path()).collect())
            .unwrap_or_default();
        subs.sort();
        for sub in subs {
            let ev = sub.join("evidence.json");
            if !ev.is_file() {
                continue;
            }
            let name = sub
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("?")
                .to_string();
            let rel = format!("{rel_dir}/{name}/evidence.json");
            let info = match parse_evidence(&ev, &rel, rank) {
                Some(i) => i,
                None => continue,
            };
            runs += 1;
            let key = info.source_key.clone();
            let replace = match map.get(&key) {
                None => true,
                Some(old) => {
                    info.rank > old.rank
                        || (info.rank == old.rank
                            && info.checked_at.clone().unwrap_or_default()
                                > old.checked_at.clone().unwrap_or_default())
                }
            };
            if replace {
                map.insert(key, info);
            }
        }
    }
    (map, runs)
}

// ------------------------------------------------------------------- tablolar

#[derive(Clone, Serialize)]
struct Health {
    state: String,
    reason: String,
    evidence_level: String,
    checked_at: Option<String>,
    error_stage: Option<String>,
    error_kind: Option<String>,
    evidence_ref: Option<String>,
    summary: Option<EvidenceSummary>,
}

fn health_for(ev: Option<&EvidenceInfo>, technique: &str) -> Health {
    if let Some(e) = ev {
        let engine = e.engine.trim();
        let matched = engine.is_empty()
            || technique == engine
            || technique == format!("engine:{engine}");
        if matched {
            let state = match e.gate.as_str() {
                "PASS" => "verified",
                "BLOCKED" => "blocked",
                "FAIL" => "failed",
                _ => "unknown",
            };
            return Health {
                state: state.to_string(),
                reason: format!("live-test gate {}", e.gate),
                evidence_level: "live-test".to_string(),
                checked_at: e.checked_at.clone(),
                error_stage: e.error_stage.clone(),
                error_kind: e.error_kind.clone(),
                evidence_ref: Some(e.evidence_ref.clone()),
                summary: Some(e.summary.clone()),
            };
        }
    }
    Health {
        state: "unknown".to_string(),
        reason: if ev.is_some() {
            "test başka motora ait".to_string()
        } else {
            "test kanıtı yok".to_string()
        },
        evidence_level: "none".to_string(),
        checked_at: None,
        error_stage: None,
        error_kind: None,
        evidence_ref: None,
        summary: None,
    }
}

#[derive(Clone, Serialize)]
struct PublishInfo {
    state: String,
    gate: Option<String>,
    reasons: Vec<String>,
}

/// Yayın kararı yalnız gate=PASS'a bakmaz:
/// - reader.pages / reader.images BLOCKED ise kaynak `blocked` (blocked_reader).
/// - list + chapters + pages + images PASS değilse `partial`.
/// - manga.cover FAIL/BLOCKED ise `partial`.
/// - Dördü de PASS ve cover FAIL/BLOCKED değilse `publishable`.
fn publish_for(ev: Option<&EvidenceInfo>, tested: bool) -> PublishInfo {
    if !tested {
        return PublishInfo {
            state: "unknown".to_string(),
            gate: None,
            reasons: vec!["no-runtime-evidence".to_string()],
        };
    }
    let Some(e) = ev else {
        return PublishInfo {
            state: "unknown".to_string(),
            gate: None,
            reasons: vec!["no-runtime-evidence".to_string()],
        };
    };
    let status = |id: &str| e.scenarios.get(id).map(String::as_str).unwrap_or("");
    let kind = |id: &str| e.error_kinds.get(id).map(String::as_str).unwrap_or("");
    let blocked = |id: &str| {
        status(id).starts_with("BLOCKED") || kind(id).starts_with("BLOCKED")
    };

    let reader_blocked = blocked("reader.pages") || blocked("reader.images");
    if reader_blocked {
        let mut reasons = vec!["blocked_reader".to_string()];
        if blocked("reader.pages") {
            reasons.push("reader.pages-blocked".to_string());
        }
        if blocked("reader.images") {
            reasons.push("reader.images-blocked".to_string());
        }
        return PublishInfo {
            state: "blocked".to_string(),
            gate: Some(e.gate.clone()),
            reasons,
        };
    }

    let mut reasons = Vec::new();
    for id in ["home.popular", "manga.chapters", "reader.pages", "reader.images"] {
        if status(id) != "PASS" {
            reasons.push(format!("{id}-not-pass"));
        }
    }
    let cover = status("manga.cover");
    if cover.is_empty() || cover == "FAIL" || cover == "BLOCKED" || cover.starts_with("BLOCKED") {
        reasons.push(format!(
            "manga.cover-{}",
            if cover.is_empty() { "missing" } else { cover }
        ));
    }
    if reasons.is_empty() {
        PublishInfo {
            state: "publishable".to_string(),
            gate: Some(e.gate.clone()),
            reasons,
        }
    } else {
        PublishInfo {
            state: "partial".to_string(),
            gate: Some(e.gate.clone()),
            reasons,
        }
    }
}

#[derive(Clone, Serialize)]
struct Lineage {
    kind: String,
    repo: Option<String>,
    path: Option<String>,
    commit: Option<String>,
    branch: Option<String>,
}

#[derive(Clone, Serialize)]
struct VariantRow {
    variant_id: String,
    source_key: String,
    origin: String,
    repo: Option<String>,
    path: Option<String>,
    commit: Option<String>,
    upstream_name: String,
    technique: String,
    parser: Option<String>,
    engine_version: Option<String>,
    base_url: String,
    mirrors: Vec<String>,
    params: BTreeMap<String, Value>,
    license: String,
    modified: bool,
    lineage: Vec<Lineage>,
    health: Health,
    #[serde(skip_serializing_if = "Option::is_none")]
    publish: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    capabilities: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    nyora_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    catalogue: Option<Value>,
}

#[derive(Clone)]
struct SourceMeta {
    lang: String,
    name: String,
    name_prio: u8,
    alt_names: BTreeSet<String>,
    nsfw: bool,
    flavors: Option<Vec<String>>,
    primary_hint: Option<String>,
}

fn merge_meta(
    map: &mut BTreeMap<String, SourceMeta>,
    key: &str,
    prio: u8,
    name: &str,
    alt: &[String],
    nsfw: bool,
    flavors: Option<Vec<String>>,
    primary: Option<String>,
) {
    if key.is_empty() {
        return;
    }
    let e = map.entry(key.to_string()).or_insert_with(|| SourceMeta {
        lang: lang_of_key(key),
        name: String::new(),
        name_prio: 255,
        alt_names: BTreeSet::new(),
        nsfw: false,
        flavors: None,
        primary_hint: None,
    });
    if prio < e.name_prio {
        let old = e.name.clone();
        if !old.is_empty() && old != name {
            e.alt_names.insert(old);
        }
        e.name = name.to_string();
        e.name_prio = prio;
    } else if e.name.is_empty() && !name.is_empty() {
        e.name = name.to_string();
        e.name_prio = prio;
    }
    if !name.is_empty() && name != e.name {
        e.alt_names.insert(name.to_string());
    }
    for a in alt {
        if !a.is_empty() && a != &e.name {
            e.alt_names.insert(a.clone());
        }
    }
    e.nsfw |= nsfw;
    if e.flavors.is_none() {
        if let Some(f) = flavors {
            if !f.is_empty() {
                e.flavors = Some(f);
            }
        }
    }
    if e.primary_hint.is_none() {
        e.primary_hint = primary;
    }
}

fn flavors_for(lang: &str, nsfw: bool, local: Option<Vec<String>>) -> Vec<String> {
    if let Some(f) = local {
        if !f.is_empty() {
            return f;
        }
    }
    let id = if lang == "tr" {
        if nsfw {
            "tr18"
        } else {
            "tr"
        }
    } else if nsfw {
        "global18"
    } else {
        "global"
    };
    vec![id.to_string()]
}

// -------------------------------------------------------------------- linkler

#[derive(Clone)]
struct LinkStateRec {
    link_id: String,
    source_key: String,
    norm_url: String,
    state: String,
    checked_at: Option<String>,
    http_status: Option<u16>,
    final_url: Option<String>,
    retry_after: Option<Value>,
    path: String,
}

fn load_linkstates(root: &Path) -> Result<Vec<LinkStateRec>, Fail> {
    let dir = root.join(".work/v3/collect/linkstates");
    if !dir.is_dir() {
        return Ok(Vec::new());
    }
    let mut files: Vec<PathBuf> = fs::read_dir(&dir)
        .map_err(|e| Fail::io(format!("{}: {e}", dir.display())))?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| {
            p.extension().and_then(|x| x.to_str()) == Some("json")
                && p.file_name()
                    .and_then(|n| n.to_str())
                    .map(|n| n.starts_with("lnk-"))
                    .unwrap_or(false)
        })
        .collect();
    files.sort();
    let mut out = Vec::new();
    for p in files {
        let doc = match read_json(&p) {
            Ok(v) => v,
            Err(_) => continue,
        };
        let sk = normalize_source_key(&get_s(&doc, "source_key"));
        let url = get_s(&doc, "url");
        out.push(LinkStateRec {
            link_id: get_s(&doc, "link_id"),
            source_key: sk,
            norm_url: norm_url(&url),
            state: get_s(&doc, "state"),
            checked_at: doc
                .get("checked_at")
                .and_then(Value::as_str)
                .map(str::to_string),
            http_status: doc
                .get("http_status")
                .and_then(Value::as_u64)
                .map(|n| n as u16),
            final_url: doc
                .get("final_url")
                .and_then(Value::as_str)
                .map(str::to_string),
            retry_after: doc
                .get("retry_after")
                .cloned()
                .filter(|v| !v.is_null()),
            path: rel_path(root, &p),
        });
    }
    Ok(out)
}

#[derive(Clone, Serialize)]
struct LinkRow {
    link_id: String,
    source_key: String,
    variant_ids: Vec<String>,
    url: String,
    normalized_url: String,
    kind: String,
    state: String,
    http_status: Option<u16>,
    final_url: Option<String>,
    retry_after: Option<Value>,
    first_seen: Option<String>,
    last_ok: Option<String>,
    last_checked: Option<String>,
    next_check_at: Option<String>,
    streak: u32,
    evidence_ref: Option<String>,
}

#[derive(Default, Clone)]
struct LinkAgg {
    url: String,
    kind_base: bool,
    kind_mirror: bool,
    variants: BTreeSet<String>,
    seed_id: Option<String>,
    state: Option<LinkStateRec>,
    first_seen: Option<String>,
}

#[derive(Clone, Serialize)]
struct SourceRow {
    source_key: String,
    canonical_name: String,
    alt_names: Vec<String>,
    lang: String,
    content_type: String,
    nsfw: bool,
    flavors: Vec<String>,
    primary_variant: String,
    publish: PublishInfo,
    variant_count: usize,
    link_count: usize,
}

#[derive(Serialize)]
struct SourceCounts {
    sources: usize,
    variants: usize,
    links: usize,
    languages: usize,
    nsfw_sources: usize,
    publish: PublishCounts,
    publishable: usize,
    partial: usize,
    blocked: usize,
}

#[derive(Serialize, Default)]
struct PublishCounts {
    publishable: usize,
    partial: usize,
    blocked: usize,
    unknown: usize,
}

#[derive(Serialize)]
struct VariantCounts {
    variants: usize,
    by_origin: BTreeMap<String, usize>,
    by_license: BTreeMap<String, usize>,
    by_health: BTreeMap<String, usize>,
}

#[derive(Serialize)]
struct LinkCounts {
    links: usize,
    by_kind: BTreeMap<String, usize>,
    by_state: BTreeMap<String, usize>,
    with_evidence: usize,
}

#[derive(Serialize)]
struct SourcesOut {
    schema_version: u32,
    inputs: Value,
    counts: SourceCounts,
    sources: Vec<SourceRow>,
}

#[derive(Serialize)]
struct VariantsOut {
    schema_version: u32,
    counts: VariantCounts,
    variants: Vec<VariantRow>,
}

#[derive(Serialize)]
struct LinksOut {
    schema_version: u32,
    counts: LinkCounts,
    links: Vec<LinkRow>,
}

// ------------------------------------------------------------------------ run

pub fn run(args: &[String]) -> Result<(), Fail> {
    let mut root: Option<PathBuf> = None;
    let mut out_dir: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--root" => {
                i += 1;
                root = args.get(i).map(PathBuf::from);
            }
            "--out-dir" => {
                i += 1;
                out_dir = args.get(i).map(PathBuf::from);
            }
            other => return Err(Fail::usage(format!("bilinmeyen argüman: {other}"))),
        }
        i += 1;
    }
    let root = match root {
        Some(r) => r,
        None => repo_root().ok_or_else(|| Fail::io("repo kökü bulunamadı (v3/data yok)"))?,
    };

    // --- Keiyoushi ingest
    let ingest_dir = root.join(".work/v3/collect/all");
    let mut ingest_files: Vec<PathBuf> = fs::read_dir(&ingest_dir)
        .map_err(|e| Fail::io(format!("{}: {e}", ingest_dir.display())))?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| {
            let n = p.file_name().and_then(|x| x.to_str()).unwrap_or("");
            n.starts_with("ingest-") && n.ends_with(".json")
        })
        .collect();
    ingest_files.sort();
    let mut ingest_sites: Vec<Value> = Vec::new();
    for p in &ingest_files {
        let doc = read_json(p).map_err(Fail::io)?;
        if let Some(sites) = doc.get("sites").and_then(Value::as_array) {
            for s in sites {
                ingest_sites.push(s.clone());
            }
        }
    }

    // --- Nyora
    let catalogue_path = root.join(".work/v3/collect/c03/catalogue.json");
    let catalogue_doc = read_json(&catalogue_path).map_err(Fail::io)?;
    let mut catalogue: Vec<Value> = catalogue_doc
        .get("sources")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    catalogue.sort_by(|a, b| get_s(a, "id").cmp(&get_s(b, "id")));

    // --- curated + pool
    let mut local_sources: BTreeMap<String, LocalSource> = BTreeMap::new();
    let curated_path = root.join("v3/data/sources.json");
    let curated_counts = load_local_file(&curated_path, 0, &mut local_sources)?;
    let pool_path = {
        let a = root.join("v3/data/pool-params.json");
        if a.is_file() {
            a
        } else {
            root.join(".work/v3/pool-params.json")
        }
    };
    let pool_counts = load_local_file(&pool_path, 1, &mut local_sources)?;

    // --- kanıt ve link durumları
    let (evidence, evidence_runs) = load_evidence(&root);
    let linkstates = load_linkstates(&root)?;

    // --- R06 link tohumları
    let r06_path = root.join(".work/v3/collect/r06/links.json");
    let r06_doc = read_json(&r06_path).map_err(Fail::io)?;
    let r06_links: Vec<Value> = r06_doc
        .get("links")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let r06_generated = r06_doc
        .get("generated_on")
        .and_then(Value::as_str)
        .map(str::to_string);

    // --- kaynak meta
    let mut meta: BTreeMap<String, SourceMeta> = BTreeMap::new();
    for ls in local_sources.values() {
        merge_meta(
            &mut meta,
            &ls.source_key,
            ls.priority,
            &ls.name,
            &ls.alt_names.iter().cloned().collect::<Vec<_>>(),
            ls.nsfw,
            if ls.flavors.is_empty() {
                None
            } else {
                Some(ls.flavors.clone())
            },
            ls.primary.clone(),
        );
    }
    for site in &ingest_sites {
        let key = normalize_source_key(&get_s(site, "source_key"));
        merge_meta(
            &mut meta,
            &key,
            2,
            &get_s(site, "name"),
            &[],
            site.get("nsfw").and_then(Value::as_bool).unwrap_or(false),
            None,
            None,
        );
    }
    for src in &catalogue {
        let key = normalize_source_key(&format!(
            "{}|{}|manga",
            get_s(src, "domain"),
            norm_lang(&get_s(src, "lang"))
        ));
        let ctype = get_s(src, "contentType");
        let nsfw = src.get("nsfw").and_then(Value::as_bool).unwrap_or(false)
            || ctype.eq_ignore_ascii_case("HENTAI");
        merge_meta(&mut meta, &key, 3, &get_s(src, "name"), &[], nsfw, None, None);
    }

    // --- varyantlar
    let mut variants: Vec<VariantRow> = Vec::new();
    let mut vindex: BTreeMap<String, usize> = BTreeMap::new();

    for site in &ingest_sites {
        let key = normalize_source_key(&get_s(site, "source_key"));
        if key.is_empty() {
            continue;
        }
        let ep = site.get("endpoint").cloned().unwrap_or(Value::Null);
        let mut vid = get_s(&ep, "endpoint_key");
        if vid.is_empty() {
            vid = format!(
                "keiyoushi-source|{}|{}",
                get_s(&ep, "parser"),
                get_s(site, "lang")
            );
        }
        if vindex.contains_key(&vid) {
            continue;
        }
        let up = ep.get("upstream").cloned().unwrap_or_else(|| {
            site.get("upstream").cloned().unwrap_or(Value::Null)
        });
        let repo = up
            .get("repo")
            .and_then(Value::as_str)
            .map(str::to_string)
            .or_else(|| Some("keiyoushi/extensions-source".to_string()));
        let path = up.get("path").and_then(Value::as_str).map(str::to_string);
        let commit = up
            .get("commit")
            .and_then(Value::as_str)
            .map(str::to_string);
        let mut params = params_map(site.get("params").unwrap_or(&Value::Null));
        merge_obj(&mut params, ep.get("params").unwrap_or(&Value::Null), true);
        let base_url = {
            let b = get_s(&ep, "base_url");
            if b.is_empty() {
                get_s(site, "base_url")
            } else {
                b
            }
        };
        let technique = get_s(&ep, "technique");
        let idx = variants.len();
        variants.push(VariantRow {
            variant_id: vid.clone(),
            source_key: key.clone(),
            origin: "upstream".to_string(),
            repo: repo.clone(),
            path: path.clone(),
            commit: commit.clone(),
            upstream_name: get_s(site, "name"),
            technique: technique.clone(),
            parser: {
                let p = get_s(&ep, "parser");
                if p.is_empty() {
                    None
                } else {
                    Some(p)
                }
            },
            engine_version: {
                let v = get_s(&ep, "engine_version");
                if v.is_empty() {
                    None
                } else {
                    Some(v)
                }
            },
            base_url,
            mirrors: strings(&ep, "mirrors"),
            params,
            license: {
                let l = get_s(&ep, "license");
                if l.is_empty() {
                    "Apache-2.0".to_string()
                } else {
                    l
                }
            },
            modified: false,
            lineage: vec![Lineage {
                kind: "upstream".to_string(),
                repo,
                path,
                commit,
                branch: None,
            }],
            health: health_for(evidence.get(&key), &technique),
            publish: None,
            capabilities: {
                let c = strings(&ep, "capabilities");
                if c.is_empty() {
                    None
                } else {
                    Some(c)
                }
            },
            nyora_id: None,
            catalogue: None,
        });
        vindex.insert(vid, idx);
    }

    // curated/pool: aynı endpoint_key varsa params birleştir, yoksa yeni varyant.
    for ls in local_sources.values() {
        for (ek, le) in &ls.endpoints {
            if let Some(&idx) = vindex.get(ek) {
                for (k, v) in &le.params {
                    variants[idx].params.insert(k.clone(), v.clone());
                }
                if variants[idx].base_url.is_empty() {
                    variants[idx].base_url = le.base_url.clone();
                }
                continue;
            }
            let is_pulsar = le.adapter == "pulsar-engine";
            let repo = le.repo.clone().or_else(|| {
                Some(if is_pulsar {
                    "pulsar3".to_string()
                } else {
                    "keiyoushi/extensions-source".to_string()
                })
            });
            let idx = variants.len();
            variants.push(VariantRow {
                variant_id: ek.clone(),
                source_key: ls.source_key.clone(),
                origin: if is_pulsar {
                    "pulsar-engine".to_string()
                } else {
                    "curated".to_string()
                },
                repo: repo.clone(),
                path: le.path.clone(),
                commit: le.commit.clone(),
                upstream_name: ls.name.clone(),
                technique: le.technique.clone(),
                parser: le.parser.clone(),
                engine_version: le.engine_version.clone(),
                base_url: le.base_url.clone(),
                mirrors: le.mirrors.clone(),
                params: le.params.clone(),
                license: le
                    .license
                    .clone()
                    .unwrap_or_else(|| if is_pulsar { "proprietary".into() } else { "Apache-2.0".into() }),
                modified: false,
                lineage: vec![Lineage {
                    kind: if is_pulsar {
                        "curated".to_string()
                    } else {
                        "upstream".to_string()
                    },
                    repo,
                    path: le.path.clone(),
                    commit: le.commit.clone(),
                    branch: None,
                }],
                health: health_for(None, &le.technique),
                publish: if is_pulsar { Some(false) } else { None },
                capabilities: if le.capabilities.is_empty() {
                    None
                } else {
                    Some(le.capabilities.clone())
                },
                nyora_id: None,
                catalogue: None,
            });
            vindex.insert(ek.clone(), idx);
        }
    }

    // Nyora: her katalog kaydı ayrı varyant.
    for src in &catalogue {
        let key = normalize_source_key(&format!(
            "{}|{}|manga",
            get_s(src, "domain"),
            norm_lang(&get_s(src, "lang"))
        ));
        if key.is_empty() {
            continue;
        }
        let nid = get_s(src, "id");
        let mut vid = format!("nyora-data-driven|{nid}");
        if vindex.contains_key(&vid) {
            vid = format!("nyora-data-driven|{nid}|{}", key.split('|').next().unwrap_or(""));
        }
        if vindex.contains_key(&vid) {
            continue;
        }
        let base_url = ensure_url(&get_s(src, "domain"));
        let ctype = get_s(src, "contentType");
        let catalogue = json!({
            "engine": get_s(src, "engine"),
            "content_type": ctype,
            "broken": src.get("broken").and_then(Value::as_bool),
            "anti_bot": src.get("antiBot").cloned().unwrap_or(Value::Null),
            "cf_wall": src.get("cfWall").cloned().unwrap_or(Value::Null),
            "alt_domains": src.get("altDomains").cloned().unwrap_or_else(|| json!([])),
        });
        let technique = format!("data-driven:{}", get_s(src, "engine"));
        let idx = variants.len();
        variants.push(VariantRow {
            variant_id: vid.clone(),
            source_key: key.clone(),
            origin: "nyora-reference".to_string(),
            repo: None,
            path: None,
            commit: None,
            upstream_name: get_s(src, "name"),
            technique: technique.clone(),
            parser: None,
            engine_version: None,
            base_url,
            mirrors: Vec::new(),
            params: params_map(src.get("config").unwrap_or(&Value::Null)),
            license: "none".to_string(),
            modified: false,
            lineage: vec![Lineage {
                kind: "nyora-reference".to_string(),
                repo: None,
                path: None,
                commit: None,
                branch: None,
            }],
            health: health_for(evidence.get(&key), &technique),
            publish: Some(false),
            capabilities: None,
            nyora_id: Some(nid),
            catalogue: Some(catalogue),
        });
        vindex.insert(vid, idx);
    }

    // Güvenlik: varyantı olmayan meta kaynağı kalmasın.
    for v in &variants {
        if !meta.contains_key(&v.source_key) {
            merge_meta(
                &mut meta,
                &v.source_key,
                9,
                &v.upstream_name,
                &[],
                false,
                None,
                None,
            );
        }
    }

    variants.sort_by(|a, b| {
        a.source_key
            .cmp(&b.source_key)
            .then_with(|| a.variant_id.cmp(&b.variant_id))
    });

    // --- linkler
    let mut aggs: BTreeMap<(String, String), LinkAgg> = BTreeMap::new();
    let mut add_link = |source_key: &str, raw: &str, base: bool, vid: &str| {
        let nu = norm_url(raw);
        if nu.is_empty() {
            return;
        }
        let e = aggs
            .entry((source_key.to_string(), nu))
            .or_insert_with(|| LinkAgg {
                url: raw.trim().to_string(),
                ..Default::default()
            });
        if e.url.is_empty() {
            e.url = raw.trim().to_string();
        }
        e.variants.insert(vid.to_string());
        if base {
            e.kind_base = true;
        } else {
            e.kind_mirror = true;
        }
    };
    for v in &variants {
        add_link(&v.source_key, &v.base_url, true, &v.variant_id);
        for m in &v.mirrors {
            add_link(&v.source_key, m, false, &v.variant_id);
        }
    }

    // R06 tohumlarını kimlik ve first_seen ile işle.
    for seed in &r06_links {
        let key = normalize_source_key(&get_s(seed, "source_key"));
        let url = get_s(seed, "url");
        let nu = norm_url(&url);
        if key.is_empty() || nu.is_empty() {
            continue;
        }
        let e = aggs
            .entry((key, nu))
            .or_insert_with(|| LinkAgg {
                url: url.clone(),
                ..Default::default()
            });
        if e.url.is_empty() {
            e.url = url.clone();
        }
        if let Some(id) = seed.get("link_id").and_then(Value::as_str) {
            e.seed_id = Some(id.to_string());
        }
        if e.first_seen.is_none() {
            e.first_seen = r06_generated.clone();
        }
        if get_s(seed, "kind") == "mirror" {
            e.kind_mirror = true;
        } else {
            e.kind_base = true;
        }
        if e.variants.is_empty() {
            for ek in strings(seed, "endpoint_keys") {
                e.variants.insert(ek);
            }
        }
    }

    // Linkstates: (source_key, normalize url) ile eşleştir.
    for ls in &linkstates {
        let k = (ls.source_key.clone(), ls.norm_url.clone());
        if let Some(e) = aggs.get_mut(&k) {
            if e.seed_id.is_none() && !ls.link_id.is_empty() {
                e.seed_id = Some(ls.link_id.clone());
            }
            if e.first_seen.is_none() {
                e.first_seen = r06_generated.clone();
            }
            e.state = Some(ls.clone());
        }
    }

    // Link satırları deterministik sırada; R06 id'leri korunur.
    let mut used_ids: BTreeSet<String> = aggs
        .values()
        .filter_map(|a| a.seed_id.clone())
        .collect();
    let mut next_id = 1usize;
    let mut links: Vec<LinkRow> = Vec::new();
    let mut variant_links: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for ((source_key, nu), agg) in aggs {
        let link_id = match agg.seed_id.clone() {
            Some(id) => id,
            None => loop {
                let cand = format!("lnk-{next_id:03}");
                next_id += 1;
                if used_ids.insert(cand.clone()) {
                    break cand;
                }
            },
        };
        let st = agg.state.as_ref();
        let state = st
            .map(|s| s.state.clone())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "unknown".to_string());
        let checked_at = st.and_then(|s| s.checked_at.clone());
        let last_ok = if state == "live" {
            checked_at.clone()
        } else {
            None
        };
        let kind = if agg.kind_base {
            "base".to_string()
        } else {
            "mirror".to_string()
        };
        let row = LinkRow {
            link_id: link_id.clone(),
            source_key: source_key.clone(),
            variant_ids: agg.variants.iter().cloned().collect(),
            url: agg.url.clone(),
            normalized_url: nu,
            kind,
            state,
            http_status: st.and_then(|s| s.http_status),
            final_url: st.and_then(|s| s.final_url.clone()),
            retry_after: st.and_then(|s| s.retry_after.clone()),
            first_seen: agg.first_seen.clone(),
            last_ok: last_ok.clone(),
            last_checked: checked_at,
            next_check_at: None,
            streak: if last_ok.is_some() { 1 } else { 0 },
            evidence_ref: st.map(|s| s.path.clone()),
        };
        for vid in &row.variant_ids {
            variant_links
                .entry(vid.clone())
                .or_default()
                .push(link_id.clone());
        }
        links.push(row);
    }
    for ids in variant_links.values_mut() {
        ids.sort();
        ids.dedup();
    }

    let link_count_by_source: BTreeMap<String, usize> = {
        let mut m = BTreeMap::new();
        for l in &links {
            *m.entry(l.source_key.clone()).or_insert(0) += 1;
        }
        m
    };

    // --- kaynak satırları
    let mut var_origin: BTreeMap<String, String> = BTreeMap::new();
    let mut var_tested: BTreeMap<String, bool> = BTreeMap::new();
    let mut by_source: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for v in &variants {
        var_origin.insert(v.variant_id.clone(), v.origin.clone());
        var_tested.insert(v.variant_id.clone(), v.health.evidence_ref.is_some());
        by_source
            .entry(v.source_key.clone())
            .or_default()
            .push(v.variant_id.clone());
    }
    for ids in by_source.values_mut() {
        ids.sort();
    }

    let mut id_to_eks: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for ls in local_sources.values() {
        for (ek, le) in &ls.endpoints {
            let v = id_to_eks.entry(le.id.clone()).or_default();
            if !v.contains(ek) {
                v.push(ek.clone());
            }
        }
    }
    for v in id_to_eks.values_mut() {
        v.sort();
    }

    let mut sources: Vec<SourceRow> = Vec::new();
    for (key, m) in &meta {
        let ids = match by_source.get(key) {
            Some(v) if !v.is_empty() => v,
            _ => continue,
        };
        let mut primary: Option<String> = None;
        if let Some(hint) = &m.primary_hint {
            if let Some(cands) = id_to_eks.get(hint) {
                for want in ["upstream", "curated", "pulsar-engine", "nyora-reference"] {
                    if let Some(found) = cands.iter().find(|ek| {
                        ids.contains(*ek)
                            && var_origin.get(*ek).map(|o| o == want).unwrap_or(false)
                    }) {
                        primary = Some(found.clone());
                        break;
                    }
                }
            }
        }
        if primary.is_none() {
            primary = ids
                .iter()
                .find(|id| {
                    var_origin
                        .get(*id)
                        .map(|o| o != "nyora-reference")
                        .unwrap_or(false)
                })
                .cloned();
        }
        let primary = match primary.or_else(|| ids.first().cloned()) {
            Some(p) => p,
            None => continue,
        };
        let canonical = if m.name.is_empty() {
            key.split('|').next().unwrap_or("").to_string()
        } else {
            m.name.clone()
        };
        let mut alt: Vec<String> = m
            .alt_names
            .iter()
            .filter(|a| **a != canonical)
            .cloned()
            .collect();
        alt.sort();
        alt.dedup();
        let tested = ids
            .iter()
            .any(|id| var_tested.get(id).copied().unwrap_or(false));
        let publish = publish_for(evidence.get(key), tested);
        sources.push(SourceRow {
            source_key: key.clone(),
            canonical_name: canonical,
            alt_names: alt,
            lang: m.lang.clone(),
            content_type: "manga".to_string(),
            nsfw: m.nsfw,
            flavors: flavors_for(&m.lang, m.nsfw, m.flavors.clone()),
            primary_variant: primary,
            publish,
            variant_count: ids.len(),
            link_count: *link_count_by_source.get(key).unwrap_or(&0),
        });
    }
    sources.sort_by(|a, b| a.source_key.cmp(&b.source_key));

    let mut publish_counts = PublishCounts::default();
    for s in &sources {
        match s.publish.state.as_str() {
            "publishable" => publish_counts.publishable += 1,
            "partial" => publish_counts.partial += 1,
            "blocked" => publish_counts.blocked += 1,
            _ => publish_counts.unknown += 1,
        }
    }

    // --- doğrulama
    validate(&sources, &variants, &links)?;

    // --- sayımlar
    let mut languages: BTreeSet<String> = BTreeSet::new();
    let mut nsfw_sources = 0usize;
    for s in &sources {
        languages.insert(s.lang.clone());
        if s.nsfw {
            nsfw_sources += 1;
        }
    }
    let mut by_origin: BTreeMap<String, usize> = BTreeMap::new();
    let mut by_license: BTreeMap<String, usize> = BTreeMap::new();
    let mut by_health: BTreeMap<String, usize> = BTreeMap::new();
    for v in &variants {
        *by_origin.entry(v.origin.clone()).or_insert(0) += 1;
        *by_license.entry(v.license.clone()).or_insert(0) += 1;
        *by_health.entry(v.health.state.clone()).or_insert(0) += 1;
    }
    let mut by_kind: BTreeMap<String, usize> = BTreeMap::new();
    let mut by_state: BTreeMap<String, usize> = BTreeMap::new();
    let mut with_evidence = 0usize;
    for l in &links {
        *by_kind.entry(l.kind.clone()).or_insert(0) += 1;
        *by_state.entry(l.state.clone()).or_insert(0) += 1;
        if l.evidence_ref.is_some() {
            with_evidence += 1;
        }
    }

    let inputs = json!({
        "keiyoushi": {
            "path": rel_path(&root, &ingest_dir),
            "files": ingest_files.len(),
            "sites": ingest_sites.len(),
        },
        "nyora": {
            "path": rel_path(&root, &catalogue_path),
            "sources": catalogue.len(),
        },
        "pool": {
            "path": rel_path(&root, &pool_path),
            "sources": pool_counts.0,
            "endpoints": pool_counts.1,
        },
        "curated": {
            "path": rel_path(&root, &curated_path),
            "sources": curated_counts.0,
            "endpoints": curated_counts.1,
        },
        "evidence": {
            "runs": evidence_runs,
            "matched_sources": evidence.len(),
        },
        "linkstates": {
            "path": ".work/v3/collect/linkstates",
            "records": linkstates.len(),
        },
        "r06": {
            "path": rel_path(&root, &r06_path),
            "links": r06_links.len(),
        },
    });

    // --- yaz
    let out = out_dir.unwrap_or_else(|| root.join("v3/data/table"));
    fs::create_dir_all(&out).map_err(|e| Fail::io(format!("{}: {e}", out.display())))?;

    let publishable = publish_counts.publishable;
    let partial = publish_counts.partial;
    let blocked = publish_counts.blocked;
    let sources_out = SourcesOut {
        schema_version: 1,
        inputs: inputs.clone(),
        counts: SourceCounts {
            sources: sources.len(),
            variants: variants.len(),
            links: links.len(),
            languages: languages.len(),
            nsfw_sources,
            publish: publish_counts,
            publishable,
            partial,
            blocked,
        },
        sources: sources.clone(),
    };
    let variants_out = VariantsOut {
        schema_version: 1,
        counts: VariantCounts {
            variants: variants.len(),
            by_origin,
            by_license,
            by_health,
        },
        variants: variants.clone(),
    };
    let links_out = LinksOut {
        schema_version: 1,
        counts: LinkCounts {
            links: links.len(),
            by_kind,
            by_state,
            with_evidence,
        },
        links: links.clone(),
    };

    write_json(&out.join("sources.json"), &sources_out).map_err(Fail::io)?;
    write_json(&out.join("variants.json"), &variants_out).map_err(Fail::io)?;
    write_json(&out.join("links.json"), &links_out).map_err(Fail::io)?;
    write_csv(&out.join("table.csv"), &sources, &variants, &variant_links)?;

    println!(
        "[table] {} kaynak, {} varyant, {} link -> {}",
        sources.len(),
        variants.len(),
        links.len(),
        out.display()
    );
    println!(
        "  publish: {} publishable, {} partial, {} blocked, {} unknown",
        sources_out.counts.publish.publishable,
        sources_out.counts.publish.partial,
        sources_out.counts.publish.blocked,
        sources_out.counts.publish.unknown
    );
    println!("  link state: {:?}", links_out.counts.by_state);
    Ok(())
}

fn validate(sources: &[SourceRow], variants: &[VariantRow], links: &[LinkRow]) -> Result<(), Fail> {
    if sources.len() <= 1000 {
        return Err(Fail::io(format!("kaynak sayısı eşiğin altında: {}", sources.len())));
    }
    if variants.len() <= 2000 {
        return Err(Fail::io(format!("varyant sayısı eşiğin altında: {}", variants.len())));
    }
    if links.len() <= 1000 {
        return Err(Fail::io(format!("link sayısı eşiğin altında: {}", links.len())));
    }

    let mut sk: BTreeSet<&str> = BTreeSet::new();
    let mut seen_sources: BTreeSet<&str> = BTreeSet::new();
    for s in sources {
        if !seen_sources.insert(&s.source_key) {
            return Err(Fail::io(format!("tekrarlı source_key: {}", s.source_key)));
        }
        sk.insert(&s.source_key);
    }

    let mut vids: BTreeMap<&str, &str> = BTreeMap::new();
    for v in variants {
        if !sk.contains(v.source_key.as_str()) {
            return Err(Fail::io(format!(
                "varyantın kaynağı yok: {} -> {}",
                v.variant_id, v.source_key
            )));
        }
        if let Some(old) = vids.insert(&v.variant_id, &v.source_key) {
            return Err(Fail::io(format!(
                "tekrarlı variant_id: {} ({old})",
                v.variant_id
            )));
        }
    }
    for s in sources {
        match vids.get(s.primary_variant.as_str()) {
            Some(source) if *source == s.source_key.as_str() => {}
            Some(source) => {
                return Err(Fail::io(format!(
                    "primary başka kaynağa ait: {} -> {} ({source})",
                    s.source_key, s.primary_variant
                )))
            }
            None => {
                return Err(Fail::io(format!(
                    "primary varyant yok: {} -> {}",
                    s.source_key, s.primary_variant
                )))
            }
        }
    }

    let mut lids: BTreeSet<&str> = BTreeSet::new();
    for l in links {
        if !seen_sources.contains(l.source_key.as_str()) {
            return Err(Fail::io(format!(
                "linkin kaynağı yok: {} -> {}",
                l.link_id, l.source_key
            )));
        }
        if !lids.insert(&l.link_id) {
            return Err(Fail::io(format!("tekrarlı link_id: {}", l.link_id)));
        }
        if l.variant_ids.is_empty() {
            return Err(Fail::io(format!("link varyantsız: {}", l.link_id)));
        }
        for vid in &l.variant_ids {
            if !vids.contains_key(vid.as_str()) {
                return Err(Fail::io(format!(
                    "linkin varyantı yok: {} -> {vid}",
                    l.link_id
                )));
            }
        }
    }
    Ok(())
}

fn csv_field(s: &str) -> String {
    if s.chars().any(|c| c == ',' || c == '"' || c == '\n' || c == '\r') {
        format!("\"{}\"", s.replace('"', "\"\""))
    } else {
        s.to_string()
    }
}

fn write_csv(
    path: &Path,
    sources: &[SourceRow],
    variants: &[VariantRow],
    variant_links: &BTreeMap<String, Vec<String>>,
) -> Result<(), Fail> {
    let by_key: BTreeMap<&str, &SourceRow> =
        sources.iter().map(|s| (s.source_key.as_str(), s)).collect();
    let mut out = String::from(
        "source_key,canonical_name,lang,content_type,nsfw,variant_id,origin,technique,base_url,license,health_state,publish_state,link_ids\n",
    );
    for v in variants {
        let s = match by_key.get(v.source_key.as_str()) {
            Some(s) => *s,
            None => continue,
        };
        let lids = variant_links
            .get(&v.variant_id)
            .map(|ids| ids.join(";"))
            .unwrap_or_default();
        let row = [
            s.source_key.as_str(),
            s.canonical_name.as_str(),
            s.lang.as_str(),
            s.content_type.as_str(),
            if s.nsfw { "true" } else { "false" },
            v.variant_id.as_str(),
            v.origin.as_str(),
            v.technique.as_str(),
            v.base_url.as_str(),
            v.license.as_str(),
            v.health.state.as_str(),
            s.publish.state.as_str(),
            lids.as_str(),
        ];
        out.push_str(
            &row.iter()
                .map(|x| csv_field(x))
                .collect::<Vec<_>>()
                .join(","),
        );
        out.push('\n');
    }
    fs::write(path, out).map_err(|e| Fail::io(format!("{}: {e}", path.display())))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn evidence(
        gate: &str,
        statuses: &[(&str, &str)],
        kinds: &[(&str, &str)],
    ) -> EvidenceInfo {
        EvidenceInfo {
            source_key: "example.com|tr|manga".to_string(),
            engine: "madara".to_string(),
            gate: gate.to_string(),
            checked_at: None,
            error_stage: None,
            error_kind: None,
            summary: EvidenceSummary {
                pass: 0,
                fail: 0,
                skip: 0,
                blocked: 0,
                error: 0,
                gate: gate.to_string(),
            },
            scenarios: statuses
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect(),
            error_kinds: kinds
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect(),
            evidence_ref: "evidence.json".to_string(),
            rank: 1,
        }
    }

    fn all_pass(gate: &str) -> EvidenceInfo {
        evidence(
            gate,
            &[
                ("home.popular", "PASS"),
                ("manga.cover", "PASS"),
                ("manga.chapters", "PASS"),
                ("reader.pages", "PASS"),
                ("reader.images", "PASS"),
            ],
            &[],
        )
    }

    #[test]
    fn normalizes_host_and_url() {
        assert_eq!(
            normalize_source_key("https://WWW.Example.COM./yol|TR|manga"),
            "example.com|tr|manga"
        );
        assert_eq!(
            norm_url("HTTPS://WWW.Example.com/"),
            "https://example.com"
        );
        assert_eq!(normalize_source_key("site.tld|und|manga"), "site.tld|all|manga");
    }

    #[test]
    fn required_scenarios_pass_is_publishable() {
        let e = all_pass("FAIL"); // gate FAIL, yalnız search düşmüş olabilir
        assert_eq!(publish_for(Some(&e), true).state, "publishable");
    }

    #[test]
    fn blocked_reader_is_blocked_even_if_gate_passes() {
        let e = evidence(
            "PASS",
            &[
                ("home.popular", "PASS"),
                ("manga.cover", "PASS"),
                ("manga.chapters", "PASS"),
                ("reader.pages", "PASS"),
                ("reader.images", "BLOCKED"),
            ],
            &[("reader.images", "BLOCKED_AUTH")],
        );
        let p = publish_for(Some(&e), true);
        assert_eq!(p.state, "blocked");
        assert!(p.reasons.iter().any(|r| r == "blocked_reader"));
    }

    #[test]
    fn cover_failure_makes_partial() {
        let e = evidence(
            "PASS",
            &[
                ("home.popular", "PASS"),
                ("manga.cover", "FAIL"),
                ("manga.chapters", "PASS"),
                ("reader.pages", "PASS"),
                ("reader.images", "PASS"),
            ],
            &[],
        );
        assert_eq!(publish_for(Some(&e), true).state, "partial");
    }

    #[test]
    fn untested_is_unknown() {
        assert_eq!(publish_for(None, false).state, "unknown");
    }
}
