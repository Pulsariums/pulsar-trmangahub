//! pulsar3 — Pulsar V3 veri seti ve build boru hattı.
//!
//! Phase 0 komutları:
//!   inspect                 upstream/flavor envanterini bas
//!   map-engines             Keiyoushi TR sitelerini motorlara göre haritala
//!
//! Sonraki fazlar: ingest, merge, verify, build, diff, publish.

mod diff;
mod embed;
mod global;
mod index;
mod ingest;
mod merge;
mod probe;
mod table;

use serde::Serialize;
use serde_json::Value;
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};

/// Komut hatası: `code` süreç çıkış kodu, `msg` stderr metni.
pub struct Fail {
    pub code: u8,
    pub msg: String,
}

impl Fail {
    pub fn usage(msg: impl Into<String>) -> Self {
        Fail {
            code: 2,
            msg: msg.into(),
        }
    }

    pub fn io(msg: impl Into<String>) -> Self {
        Fail {
            code: 1,
            msg: msg.into(),
        }
    }
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.is_empty() {
        help();
        return ExitCode::from(2);
    }

    match args[0].as_str() {
        "inspect" => simple(inspect(&args[1..])),
        "map-engines" => simple(map_engines(&args[1..])),
        "probe" => simple(probe::run(&args[1..])),
        "ingest" => failed(ingest::run(&args[1..])),
        "merge" => failed(merge::run(&args[1..])),
        "diff" => failed(diff::run(&args[1..])),
        "embed" => simple(embed::run(&args[1..])),
        "index" => failed(index::run(&args[1..])),
        "global" => simple(global::run(&args[1..])),
        "table" => failed(table::run(&args[1..])),
        "verify" | "build" | "publish" => {
            eprintln!("[pulsar3] '{}' henüz Phase 1'de uygulanacak.", args[0]);
            ExitCode::from(3)
        }
        "-h" | "--help" | "help" => {
            help();
            ExitCode::SUCCESS
        }
        other => {
            eprintln!("[pulsar3] bilinmeyen komut: {other}");
            help();
            ExitCode::from(2)
        }
    }
}

fn simple(result: Result<(), String>) -> ExitCode {
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("[pulsar3] HATA: {err}");
            ExitCode::from(1)
        }
    }
}

fn failed(result: Result<(), Fail>) -> ExitCode {
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("[pulsar3] HATA: {}", err.msg);
            ExitCode::from(err.code)
        }
    }
}

fn help() {
    println!(
        "pulsar3 — Pulsar V3\n\n\
         Kullanım:\n  \
           pulsar3 inspect\n  \
           pulsar3 map-engines --source <keiyoushi-source-dizini> [--out <json>] [--commit <sha>]\n  \
           pulsar3 probe --source paradox [--out <json>]\n  \
           pulsar3 ingest --repo keiyoushi-source [--scope tr] [--source <dir>] [--commit <sha>] [--now <unix>] [--out <json>]\n  \
           pulsar3 merge --in <ingest.json> [--base <sources.json>] [--now <unix>] [--out <json>]\n  \
           pulsar3 diff --a <eski.json> --b <yeni.json> [--out <json>]\n  \
           pulsar3 index --apk <path> --pkg <package> --name <name> --version <ver> --code <n> \\\n\
         \x20              --lang <tr|all> --nsfw <0|1> --flavor <tr|tr18|global|global18> \\\n\
         \x20              --out <dir> --fingerprint <hex> \\\n\
         \x20              [--engine <tek> | --engines <e1,e2,...>] [--list-engines]\n  \
           pulsar3 global [--in <ingest-dizini>] [--out-dir <dir>] [--per-engine <n>]\n  \
           pulsar3 table [--root <repo>] [--out-dir <dir>]\n  \
           pulsar3 embed [--data <sources.json>] [--out <DatasetData.kt>] [--check]\n\n\
         Phase 1+: verify, build, publish"
    );
}

pub(crate) fn repo_root() -> Option<PathBuf> {
    let mut dir = std::env::current_dir().ok()?;
    loop {
        if dir.join("v3").join("data").is_dir() {
            return Some(dir);
        }
        if !dir.pop() {
            return None;
        }
    }
}

pub(crate) fn read_json(path: &Path) -> Result<Value, String> {
    let text = fs::read_to_string(path).map_err(|e| format!("{}: {e}", path.display()))?;
    serde_json::from_str(&text).map_err(|e| format!("{}: {e}", path.display()))
}

pub(crate) fn write_json(path: &Path, value: &impl Serialize) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent).map_err(|e| format!("{}: {e}", parent.display()))?;
        }
    }
    let json = serde_json::to_string_pretty(value).map_err(|e| e.to_string())?;
    fs::write(path, json + "\n").map_err(|e| format!("{}: {e}", path.display()))
}

fn s(v: &Value, key: &str) -> String {
    v.get(key)
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .to_string()
}

fn inspect(_args: &[String]) -> Result<(), String> {
    let root = repo_root().ok_or("repo kökü bulunamadı (v3/data yok)")?;
    let upstreams = read_json(&root.join("v3/data/upstreams.json"))?;
    let flavors = read_json(&root.join("v3/data/flavors.json"))?;

    println!("V3 upstream envanteri");
    println!(
        "{:<24} {:<24} {:<18} {:<12} {}",
        "id", "repo", "type", "license", "role"
    );
    for u in upstreams["upstreams"]
        .as_array()
        .ok_or("upstreams dizisi yok")?
    {
        println!(
            "{:<24} {:<24} {:<18} {:<12} {}",
            s(u, "id"),
            s(u, "repo"),
            s(u, "type"),
            s(u, "license"),
            s(u, "role")
        );
    }

    println!("\nFlavor'lar");
    for f in flavors["flavors"].as_array().ok_or("flavors dizisi yok")? {
        println!(
            "  {:<8} lang={:<4} nsfw={} status={}",
            s(f, "id"),
            s(f, "lang"),
            f["nsfw"].as_u64().unwrap_or(0),
            s(f, "status")
        );
    }
    Ok(())
}

#[derive(Serialize)]
struct Site {
    slug: String,
    name: String,
    engine: String,
    lang: String,
    content_warning: String,
    nsfw: bool,
    base_url: String,
    lib_version: String,
    source_file: String,
}

#[derive(Serialize)]
struct EngineCount {
    id: String,
    tr_sites: usize,
}

#[derive(Serialize)]
struct Totals {
    sites: usize,
    direct: usize,
    engines: usize,
}

#[derive(Serialize)]
struct MapOut {
    schema_version: u32,
    generated_at_unix: u64,
    upstream: String,
    commit: String,
    sites: Vec<Site>,
    engines: Vec<EngineCount>,
    totals: Totals,
}

fn map_engines(args: &[String]) -> Result<(), String> {
    let mut source: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    let mut commit: Option<String> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--source" => {
                i += 1;
                source = args.get(i).map(PathBuf::from);
            }
            "--out" => {
                i += 1;
                out = args.get(i).map(PathBuf::from);
            }
            "--commit" => {
                i += 1;
                commit = args.get(i).cloned();
            }
            other => return Err(format!("bilinmeyen argüman: {other}")),
        }
        i += 1;
    }

    let source = source.ok_or("--source gerekli")?;
    let tr_dir = source.join("src").join("tr");
    if !tr_dir.is_dir() {
        return Err(format!("{} bulunamadı", tr_dir.display()));
    }

    let root = repo_root().ok_or("repo kökü bulunamadı (v3/data yok)")?;
    let out_path = out.unwrap_or_else(|| root.join("v3/data/engines.json"));

    let mut entries: Vec<PathBuf> = fs::read_dir(&tr_dir)
        .map_err(|e| format!("{}: {e}", tr_dir.display()))?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| p.is_dir())
        .collect();
    entries.sort();

    let mut sites = Vec::new();
    let mut engine_counts: BTreeMap<String, usize> = BTreeMap::new();

    for dir in &entries {
        let slug = dir
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("?")
            .to_string();
        let gradle = dir.join("build.gradle.kts");
        let rel = format!(
            "src/tr/{}/build.gradle.kts",
            slug
        );

        let text = fs::read_to_string(&gradle).unwrap_or_default();
        let theme = quoted_after(&text, "theme").unwrap_or_else(|| "direct".to_string());
        let name = quoted_after(&text, "name =").unwrap_or_else(|| slug.clone());
        let lang = quoted_after(&text, "lang =").unwrap_or_default();
        let cw = content_warning(&text);
        let base_url = base_url(&text);
        let lib_version = quoted_after(&text, "libVersion").unwrap_or_default();

        *engine_counts.entry(theme.clone()).or_insert(0) += 1;

        sites.push(Site {
            slug,
            name,
            engine: theme,
            lang,
            nsfw: cw == "NSFW",
            content_warning: cw,
            base_url,
            lib_version,
            source_file: rel,
        });
    }

    let mut engines: Vec<EngineCount> = engine_counts
        .into_iter()
        .map(|(id, tr_sites)| EngineCount { id, tr_sites })
        .collect();
    engines.sort_by(|a, b| b.tr_sites.cmp(&a.tr_sites).then_with(|| a.id.cmp(&b.id)));

    let direct = engines
        .iter()
        .find(|e| e.id == "direct")
        .map(|e| e.tr_sites)
        .unwrap_or(0);

    let engine_dirs = fs::read_dir(source.join("lib-multisrc"))
        .map(|it| {
            it.filter_map(|e| e.ok())
                .filter(|e| e.path().is_dir())
                .count()
        })
        .unwrap_or(0);

    let doc = MapOut {
        schema_version: 1,
        generated_at_unix: now_unix(),
        upstream: "keiyoushi/extensions-source".to_string(),
        commit: commit.unwrap_or_else(|| git_head(&source)),
        totals: Totals {
            sites: sites.len(),
            direct,
            engines: engine_dirs.max(engines.len()),
        },
        sites,
        engines,
    };

    if let Some(parent) = out_path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("{}: {e}", parent.display()))?;
    }
    let json = serde_json::to_string_pretty(&doc).map_err(|e| e.to_string())?;
    fs::write(&out_path, json + "\n").map_err(|e| format!("{}: {e}", out_path.display()))?;

    println!(
        "[map-engines] {} site, {} direct, {} motor -> {}",
        doc.totals.sites,
        doc.totals.direct,
        doc.totals.engines,
        out_path.display()
    );
    for e in doc.engines.iter().take(12) {
        println!("  {:<16} {:>3}", e.id, e.tr_sites);
    }
    Ok(())
}

pub(crate) fn quoted_after(text: &str, needle: &str) -> Option<String> {
    let idx = text.find(needle)?;
    let after = &text[idx + needle.len()..];
    let q1 = after.find('"')?;
    let after2 = &after[q1 + 1..];
    let q2 = after2.find('"')?;
    Some(after2[..q2].to_string())
}

pub(crate) fn content_warning(text: &str) -> String {
    if let Some(idx) = text.find("ContentWarning.") {
        let tail = &text[idx + "ContentWarning.".len()..];
        let value: String = tail
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || *c == '_')
            .collect();
        if !value.is_empty() {
            return value;
        }
    }
    "UNSPECIFIED".to_string()
}

pub(crate) fn base_url(text: &str) -> String {
    let Some(idx) = text.find("baseUrl") else {
        return String::new();
    };
    let rest = &text[idx..];
    let Some(host_idx) = rest.find("http") else {
        return String::new();
    };
    let tail = &rest[host_idx..];
    let end = tail
        .find(|c: char| c == '"' || c == '\'' || c.is_whitespace())
        .unwrap_or(tail.len());
    tail[..end].trim_end_matches('/').to_string()
}

pub(crate) fn git_head(source: &Path) -> String {
    Command::new("git")
        .arg("-C")
        .arg(source)
        .arg("rev-parse")
        .arg("HEAD")
        .output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .unwrap_or_default()
}

pub(crate) fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Unix saniyesini `YYYY-MM-DDTHH:MM:SSZ` biçimine çevirir (UTC).
pub(crate) fn utc_rfc3339(unix: u64) -> String {
    let days = (unix / 86_400) as i64;
    let secs = unix % 86_400;
    let (year, month, day) = civil_from_days(days);
    let (h, m, s) = (secs / 3600, (secs % 3600) / 60, secs % 60);
    format!("{year:04}-{month:02}-{day:02}T{h:02}:{m:02}:{s:02}Z")
}

/// Howard Hinnant `civil_from_days`; 1970-01-01 = 0.
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    (y, m as u32, d as u32)
}
