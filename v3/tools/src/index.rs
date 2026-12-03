//! `index` — APK + veri setinden Mihon depo index'ini üretir.
//!
//! Kullanım:
//!   pulsar3 index --apk <path> --pkg <package> --name <name> --version <ver>
//!                 --code <n> --lang <tr|all> --nsfw <0|1>
//!                 --flavor <tr|tr18|global|global18> --out <dir>
//!                 --fingerprint <hex> [--engine <tek> | --engines <e1,e2,...>]
//!                 [--list-engines]
//!
//! Kurallar (v3/docs/PACKAGING.md §1-§7):
//! - Kaynak süzgeci flavor'dan türetilir: tr/tr18 `lang == tr`, global/global18
//!   `lang != tr`; nsfw eşitliktir (SFW pakete 18+ kaynak girmez).
//! - `sources[]` kaynak adına göre kod noktası sırasıyla artan yazılır; `id`
//!   `source_key`'dir ve sıradan bağımsızdır.
//! - `apk` alanı göreli addır (`<pkg>.apk`), istemci depo köküne göre çözer.
//! - Index'te zaman damgası/sayaç/build bilgisi yoktur; aynı girdi bayt-eş çıktı verir.

use serde::Serialize;
use serde_json::Value;
use std::fs;
use std::path::{Path, PathBuf};

use crate::{read_json, repo_root, Fail};

const USAGE: &str = "kullanım: pulsar3 index --apk <path> --pkg <package> --name <name> \
--version <ver> --code <n> --lang <tr|all> --nsfw <0|1> \
--flavor <tr|tr18|global|global18> --out <dir> --fingerprint <hex> \
[--engine <tek> | --engines <e1,e2,...>] [--list-engines]";

const DEFAULT_ENGINE: &str = "engine:initmanga";
const REPO_NAME: &str = "Pulsar Manga Hub";
const REPO_SHORT_NAME: &str = "Pulsar";
const REPO_WEBSITE: &str = "https://github.com/Pulsariums/pulsar-trmangahub";

#[derive(Default)]
struct Args {
    apk: Option<PathBuf>,
    pkg: Option<String>,
    name: Option<String>,
    version: Option<String>,
    code: Option<u64>,
    lang: Option<String>,
    nsfw: Option<u8>,
    flavor: Option<String>,
    out: Option<PathBuf>,
    fingerprint: Option<String>,
    /// Süzülecek `technique` değerleri (`engine:madara` gibi). Boş olamaz.
    engines: Vec<String>,
    extension_lib: String,
    list_engines: bool,
}

pub fn run(args: &[String]) -> Result<(), Fail> {
    let mut a = Args {
        engines: vec![DEFAULT_ENGINE.to_string()],
        extension_lib: "1.6".to_string(),
        ..Args::default()
    };
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--apk" => {
                i += 1;
                a.apk = Some(PathBuf::from(need(args, i, "--apk")?));
            }
            "--pkg" => {
                i += 1;
                a.pkg = Some(need(args, i, "--pkg")?.to_string());
            }
            "--name" => {
                i += 1;
                a.name = Some(need(args, i, "--name")?.to_string());
            }
            "--version" => {
                i += 1;
                a.version = Some(need(args, i, "--version")?.to_string());
            }
            "--code" => {
                i += 1;
                a.code = Some(
                    need(args, i, "--code")?
                        .parse()
                        .map_err(|_| Fail::usage("--code bir sayı olmalı"))?,
                );
            }
            "--lang" => {
                i += 1;
                a.lang = Some(need(args, i, "--lang")?.to_string());
            }
            "--nsfw" => {
                i += 1;
                a.nsfw = Some(
                    need(args, i, "--nsfw")?
                        .parse()
                        .map_err(|_| Fail::usage("--nsfw 0 veya 1 olmalı"))?,
                );
            }
            "--flavor" => {
                i += 1;
                a.flavor = Some(need(args, i, "--flavor")?.to_string());
            }
            "--out" => {
                i += 1;
                a.out = Some(PathBuf::from(need(args, i, "--out")?));
            }
            "--fingerprint" => {
                i += 1;
                a.fingerprint = Some(need(args, i, "--fingerprint")?.to_string());
            }
            "--engine" => {
                i += 1;
                a.engines = vec![normalize_engine(need(args, i, "--engine")?)];
            }
            "--engines" => {
                i += 1;
                a.engines = parse_engines(need(args, i, "--engines")?)?;
            }
            "--extension-lib" => {
                i += 1;
                a.extension_lib = need(args, i, "--extension-lib")?.to_string();
            }
            "--list-engines" => a.list_engines = true,
            "-h" | "--help" => return Err(Fail::usage(USAGE)),
            other => return Err(Fail::usage(format!("bilinmeyen argüman: {other}"))),
        }
        i += 1;
    }

    let root = repo_root().ok_or_else(|| Fail::io("repo kökü bulunamadı (v3/data yok)"))?;
    let sources_path = root.join("v3/data/sources.json");
    let dataset = read_json(&sources_path).map_err(Fail::io)?;
    let sources = dataset
        .get("sources")
        .and_then(Value::as_array)
        .ok_or_else(|| Fail::io(format!("{}: sources dizisi yok", sources_path.display())))?;

    if a.list_engines {
        list_engines(sources);
        return Ok(());
    }

    let apk = a.apk.ok_or_else(|| Fail::usage("--apk gerekli"))?;
    let pkg = a.pkg.ok_or_else(|| Fail::usage("--pkg gerekli"))?;
    let name = a.name.ok_or_else(|| Fail::usage("--name gerekli"))?;
    let version = a.version.ok_or_else(|| Fail::usage("--version gerekli"))?;
    let code = a.code.ok_or_else(|| Fail::usage("--code gerekli"))?;
    let lang = a.lang.ok_or_else(|| Fail::usage("--lang gerekli"))?;
    let nsfw = a.nsfw.ok_or_else(|| Fail::usage("--nsfw gerekli"))?;
    let flavor = a.flavor.ok_or_else(|| Fail::usage("--flavor gerekli"))?;
    let out = a.out.ok_or_else(|| Fail::usage("--out gerekli"))?;
    let fingerprint = a
        .fingerprint
        .ok_or_else(|| Fail::usage("--fingerprint gerekli"))?
        .to_ascii_lowercase();

    validate(&apk, &pkg, &lang, nsfw, &flavor, &fingerprint, &a.engines)?;

    let picked: Vec<&Value> = sources
        .iter()
        .filter(|s| flavor_matches(&flavor, s))
        .filter(|s| has_any_engine(s, &a.engines))
        .collect();

    let mut entries: Vec<SourceEntry> = picked
        .iter()
        .map(|s| SourceEntry {
            name: str_field(s, "name"),
            id: str_field(s, "source_key"),
            lang: str_field(s, "lang"),
            base_url: endpoint_base(s, &a.engines),
        })
        .collect();
    entries.sort_by(|x, y| x.name.cmp(&y.name).then_with(|| x.id.cmp(&y.id)));

    let apk_name = format!("{pkg}.apk");
    let apk_dest = out.join("apk").join(&apk_name);
    copy_file(&apk, &apk_dest)?;

    let index_entry = IndexEntry {
        name: name.clone(),
        pkg: pkg.clone(),
        apk: apk_name.clone(),
        lang: lang.clone(),
        code,
        version: version.clone(),
        nsfw,
        extension_lib: a.extension_lib.clone(),
        sources: entries.clone(),
    };
    write_min(&out.join("index.min.json"), &vec![index_entry])?;

    let repo = RepoJson {
        index_v2: None,
        meta: RepoMeta {
            name: REPO_NAME.to_string(),
            short_name: REPO_SHORT_NAME.to_string(),
            website: REPO_WEBSITE.to_string(),
            signing_key_fingerprint: fingerprint.clone(),
        },
    };
    write_pretty(&out.join("repo.json"), &repo)?;

    let mut map = std::collections::BTreeMap::new();
    for e in &entries {
        map.insert(
            e.id.clone(),
            SourceMapEntry {
                name: e.name.clone(),
                lang: e.lang.clone(),
                base_url: e.base_url.clone(),
            },
        );
    }
    write_pretty(&out.join("source_map.json"), &SourceMap { sources: map })?;

    let icon_dest = out.join("icon").join(format!("{pkg}.png"));
    if let Some(icon_src) = find_icon(&root, &apk, &pkg) {
        copy_file(&icon_src, &icon_dest)?;
        println!("[index] ikon: {}", icon_dest.display());
    }

    println!(
        "[index] {} paket, {} kaynak ({}) -> {}",
        1,
        entries.len(),
        a.engines.join(","),
        out.display()
    );
    Ok(())
}

fn validate(
    apk: &Path,
    pkg: &str,
    lang: &str,
    nsfw: u8,
    flavor: &str,
    fingerprint: &str,
    engines: &[String],
) -> Result<(), Fail> {
    if !apk.is_file() {
        return Err(Fail::io(format!("APK bulunamadı: {}", apk.display())));
    }
    if pkg.trim().is_empty() {
        return Err(Fail::usage("--pkg boş olamaz"));
    }
    if lang != "tr" && lang != "all" {
        return Err(Fail::usage("--lang tr veya all olmalı"));
    }
    if nsfw > 1 {
        return Err(Fail::usage("--nsfw 0 veya 1 olmalı"));
    }
    let expected = match flavor {
        "tr" => ("tr", 0u8),
        "tr18" => ("tr", 1),
        "global" => ("all", 0),
        "global18" => ("all", 1),
        other => {
            return Err(Fail::usage(format!(
                "bilinmeyen flavor: {other} (tr|tr18|global|global18)"
            )))
        }
    };
    if (lang, nsfw) != expected {
        return Err(Fail::usage(format!(
            "flavor {flavor} ile --lang {lang}/--nsfw {nsfw} uyuşmuyor (beklenen {}/{})",
            expected.0, expected.1
        )));
    }
    if fingerprint.len() != 64 || !fingerprint.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Fail::usage("--fingerprint 64 haneli hex olmalı"));
    }
    if engines.is_empty() {
        return Err(Fail::usage("--engine/--engines boş olamaz"));
    }
    Ok(())
}

fn flavor_matches(flavor: &str, s: &Value) -> bool {
    let lang = s.get("lang").and_then(Value::as_str).unwrap_or("");
    let nsfw = s.get("nsfw").and_then(Value::as_bool).unwrap_or(false);
    match flavor {
        "tr" => lang == "tr" && !nsfw,
        "tr18" => lang == "tr" && nsfw,
        "global" => lang != "tr" && !nsfw,
        "global18" => lang != "tr" && nsfw,
        _ => false,
    }
}

/// Virgüllü motor listesi. Her öğe `engine:` öneki olmadan da verilebilir.
fn parse_engines(raw: &str) -> Result<Vec<String>, Fail> {
    let engines: Vec<String> = raw
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(normalize_engine)
        .collect();
    if engines.is_empty() {
        return Err(Fail::usage("--engines en az bir motor içermeli"));
    }
    Ok(engines)
}

fn normalize_engine(raw: &str) -> String {
    let value = raw.trim();
    if value.starts_with("engine:") || value.starts_with("hook:") {
        value.to_string()
    } else {
        format!("engine:{value}")
    }
}

fn has_any_engine(s: &Value, engines: &[String]) -> bool {
    s.get("endpoints")
        .and_then(Value::as_array)
        .map(|eps| {
            eps.iter().any(|e| {
                e.get("technique")
                    .and_then(Value::as_str)
                    .map(|t| engines.iter().any(|engine| engine == t))
                    .unwrap_or(false)
            })
        })
        .unwrap_or(false)
}

/// Motorlardan birine eşleşen endpoint'lerin base_url'i; `primary` id'li
/// endpoint önceliklidir, sonra listedeki motor sırası gelir.
fn endpoint_base(s: &Value, engines: &[String]) -> Option<String> {
    let eps = s.get("endpoints")?.as_array()?;
    let primary = s.get("primary").and_then(Value::as_str).unwrap_or("");
    for engine in engines {
        let mut fallback = None;
        for e in eps {
            if e.get("technique").and_then(Value::as_str) != Some(engine.as_str()) {
                continue;
            }
            let url = e.get("base_url").and_then(Value::as_str).unwrap_or("");
            if url.is_empty() {
                continue;
            }
            let url = url.trim_end_matches('/').to_string();
            if !primary.is_empty() && e.get("id").and_then(Value::as_str) == Some(primary) {
                return Some(url);
            }
            if fallback.is_none() {
                fallback = Some(url);
            }
        }
        if fallback.is_some() {
            return fallback;
        }
    }
    None
}

fn list_engines(sources: &[Value]) {
    let mut counts: std::collections::BTreeMap<String, usize> = std::collections::BTreeMap::new();
    for s in sources {
        if let Some(eps) = s.get("endpoints").and_then(Value::as_array) {
            for e in eps {
                if let Some(t) = e.get("technique").and_then(Value::as_str) {
                    *counts.entry(t.to_string()).or_insert(0) += 1;
                }
            }
        }
    }
    println!("[index] motorlar (endpoint sayısı):");
    for (engine, n) in counts {
        println!("  {engine:<24} {n}");
    }
}

fn str_field(v: &Value, key: &str) -> String {
    v.get(key)
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string()
}

fn need<'a>(args: &'a [String], i: usize, flag: &str) -> Result<&'a str, Fail> {
    args.get(i)
        .map(String::as_str)
        .ok_or_else(|| Fail::usage(format!("{flag} bir değer bekliyor")))
}

fn copy_file(src: &Path, dest: &Path) -> Result<(), Fail> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| Fail::io(format!("{}: {e}", parent.display())))?;
    }
    if src == dest {
        return Ok(());
    }
    fs::copy(src, dest)
        .map(|_| ())
        .map_err(|e| Fail::io(format!("{} -> {}: {e}", src.display(), dest.display())))
}

fn write_min(path: &Path, value: &impl Serialize) -> Result<(), Fail> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| Fail::io(format!("{}: {e}", parent.display())))?;
    }
    let json = serde_json::to_string(value).map_err(|e| Fail::io(e.to_string()))?;
    fs::write(path, json + "\n").map_err(|e| Fail::io(format!("{}: {e}", path.display())))
}

fn write_pretty(path: &Path, value: &impl Serialize) -> Result<(), Fail> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| Fail::io(format!("{}: {e}", parent.display())))?;
    }
    let json = serde_json::to_string_pretty(value).map_err(|e| Fail::io(e.to_string()))?;
    fs::write(path, json + "\n").map_err(|e| Fail::io(format!("{}: {e}", path.display())))
}

/// Paket ikonu: depo kökü `icon/`, `v3/icon/` veya APK'nın yanındaki `icon/`.
fn find_icon(root: &Path, apk: &Path, pkg: &str) -> Option<PathBuf> {
    let file = format!("{pkg}.png");
    let mut candidates = vec![root.join("icon").join(&file), root.join("v3/icon").join(&file)];
    if let Some(dir) = apk.parent() {
        candidates.push(dir.join("icon").join(&file));
    }
    candidates.into_iter().find(|p| p.is_file())
}

#[derive(Serialize, Clone)]
struct SourceEntry {
    name: String,
    id: String,
    lang: String,
    #[serde(rename = "baseUrl", skip_serializing_if = "Option::is_none")]
    base_url: Option<String>,
}

#[derive(Serialize)]
struct IndexEntry {
    name: String,
    pkg: String,
    apk: String,
    lang: String,
    code: u64,
    version: String,
    nsfw: u8,
    #[serde(rename = "extensionLib")]
    extension_lib: String,
    sources: Vec<SourceEntry>,
}

#[derive(Serialize)]
struct RepoJson {
    index_v2: Option<Value>,
    meta: RepoMeta,
}

#[derive(Serialize)]
struct RepoMeta {
    name: String,
    #[serde(rename = "shortName")]
    short_name: String,
    website: String,
    #[serde(rename = "signingKeyFingerprint")]
    signing_key_fingerprint: String,
}

#[derive(Serialize)]
struct SourceMap {
    sources: std::collections::BTreeMap<String, SourceMapEntry>,
}

#[derive(Serialize)]
struct SourceMapEntry {
    name: String,
    lang: String,
    #[serde(rename = "baseUrl", skip_serializing_if = "Option::is_none")]
    base_url: Option<String>,
}
