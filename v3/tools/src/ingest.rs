//! `ingest` — Keiyoushi kaynak ağacından ham endpoint satırları üretir.
//!
//! Kullanım:
//!   pulsar3 ingest --repo keiyoushi-source --scope tr --out <json>
//!
//! `--repo` adaptör adıdır (şimdilik yalnız `keiyoushi-source`). Yerel ağaç
//! varsayılan olarak `<kök>/.work/v3/keiyoushi-source` altından okunur;
//! `--source <dir>` ile değiştirilebilir.
//!
//! Çıktı deterministiktir: siteler `(source_key, slug)` sırasına göre yazılır ve
//! zaman damgası yalnızca `--now <unix>` verilirse eklenir.

use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

use crate::Fail;

const ADAPTER: &str = "keiyoushi-source";
const UPSTREAM_REPO: &str = "keiyoushi/extensions-source";
const LICENSE: &str = "Apache-2.0";

#[derive(Serialize)]
struct IngestDoc {
    schema_version: u32,
    adapter: String,
    scope: String,
    upstream: UpstreamRef,
    #[serde(skip_serializing_if = "Option::is_none")]
    generated_at_unix: Option<u64>,
    counts: Counts,
    sites: Vec<SiteRow>,
}

#[derive(Serialize)]
struct UpstreamRef {
    repo: String,
    commit: String,
    source_dir: String,
}

#[derive(Serialize)]
struct Counts {
    sites: usize,
    nsfw: usize,
    engines: usize,
}

#[derive(Serialize)]
struct SiteRow {
    slug: String,
    source_key: String,
    name: String,
    lang: String,
    content_type: String,
    nsfw: bool,
    content_warning: String,
    base_url: String,
    engine: String,
    params: BTreeMap<String, String>,
    upstream: SiteUpstream,
    endpoint: Endpoint,
}

#[derive(Serialize, Deserialize, Clone)]
struct SiteUpstream {
    repo: String,
    path: String,
    commit: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    version_id: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    lib_version: Option<String>,
}

#[derive(Serialize, Deserialize, Clone)]
struct Endpoint {
    id: String,
    endpoint_key: String,
    adapter: String,
    repo: String,
    technique: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    engine_version: Option<String>,
    parser: String,
    base_url: String,
    #[serde(default)]
    mirrors: Vec<String>,
    #[serde(default)]
    params: BTreeMap<String, String>,
    capabilities: Vec<String>,
    license: String,
    upstream: SiteUpstream,
    health: Health,
}

#[derive(Serialize, Deserialize, Clone)]
struct Health {
    state: String,
    evidence_level: String,
    reason: String,
}

pub fn run(args: &[String]) -> Result<(), Fail> {
    let mut repo: Option<String> = None;
    let mut source: Option<PathBuf> = None;
    let mut scope = "tr".to_string();
    let mut commit: Option<String> = None;
    let mut now: Option<u64> = None;
    let mut out: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--repo" | "--adapter" => {
                i += 1;
                repo = Some(need_arg(args, i, "--repo")?);
            }
            "--source" => {
                i += 1;
                source = Some(PathBuf::from(need_arg(args, i, "--source")?));
            }
            "--scope" | "--lang" => {
                i += 1;
                scope = need_arg(args, i, "--scope")?;
            }
            "--commit" => {
                i += 1;
                commit = Some(need_arg(args, i, "--commit")?);
            }
            "--now" => {
                i += 1;
                now = Some(
                    need_arg(args, i, "--now")?
                        .parse()
                        .map_err(|_| Fail::usage("--now bir unix zaman damgası olmalı"))?,
                );
            }
            "--out" => {
                i += 1;
                out = Some(PathBuf::from(need_arg(args, i, "--out")?));
            }
            "-h" | "--help" => {
                return Err(Fail::usage(USAGE));
            }
            other => return Err(Fail::usage(format!("bilinmeyen argüman: {other}"))),
        }
        i += 1;
    }

    let repo = repo.ok_or_else(|| Fail::usage("--repo gerekli (keiyoushi-source)"))?;
    if repo != ADAPTER {
        return Err(Fail::usage(format!(
            "desteklenmeyen adaptör: {repo} (şimdilik yalnız {ADAPTER})"
        )));
    }

    let root = crate::repo_root()
        .ok_or_else(|| Fail::io("repo kökü bulunamadı (v3/data yok)"))?;
    let source = source.unwrap_or_else(|| root.join(".work/v3/keiyoushi-source"));
    let scope_dir = source.join("src").join(&scope);
    if !scope_dir.is_dir() {
        return Err(Fail::io(format!("{} bulunamadı", scope_dir.display())));
    }

    let out_path = out.unwrap_or_else(|| root.join(".work/v3").join(format!("ingest-{scope}.json")));
    let commit = commit.unwrap_or_else(|| crate::git_head(&source));

    let mut entries: Vec<PathBuf> = fs::read_dir(&scope_dir)
        .map_err(|e| Fail::io(format!("{}: {e}", scope_dir.display())))?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| p.is_dir())
        .collect();
    entries.sort();

    let mut sites = Vec::new();
    let mut engines: BTreeSet<String> = BTreeSet::new();

    for dir in &entries {
        let slug = match dir.file_name().and_then(|n| n.to_str()) {
            Some(s) => s.to_string(),
            None => continue,
        };
        let gradle = dir.join("build.gradle.kts");
        let text = match fs::read_to_string(&gradle) {
            Ok(t) => t,
            Err(_) => continue,
        };

        let engine = crate::quoted_after(&text, "theme").unwrap_or_else(|| "direct".to_string());
        let name = crate::quoted_after(&text, "name =").unwrap_or_else(|| slug.clone());
        let lang = crate::quoted_after(&text, "lang =").unwrap_or_else(|| scope.clone());
        let cw = crate::content_warning(&text);
        let base_url = crate::base_url(&text);
        let lib_version = crate::quoted_after(&text, "libVersion").filter(|v| !v.is_empty());
        let version_id = int_after(&text, "versionId");

        let params = site_params(dir);
        let technique = if engine == "direct" {
            "direct".to_string()
        } else {
            format!("engine:{engine}")
        };
        let source_key = format!("{}|{}|manga", host_id(&base_url), lang);
        let parser = format!("{scope}/{slug}");
        let endpoint_key = format!("{ADAPTER}|{UPSTREAM_REPO}|{technique}|{parser}|{lang}");
        let id = format!("{ADAPTER}:{parser}");
        let upstream = SiteUpstream {
            repo: UPSTREAM_REPO.to_string(),
            path: format!("src/{scope}/{slug}"),
            commit: commit.clone(),
            version_id,
            lib_version: lib_version.clone(),
        };

        engines.insert(engine.clone());

        let endpoint = Endpoint {
            id,
            endpoint_key,
            adapter: ADAPTER.to_string(),
            repo: UPSTREAM_REPO.to_string(),
            technique,
            engine_version: lib_version,
            parser,
            base_url: base_url.clone(),
            mirrors: Vec::new(),
            params: params.clone(),
            capabilities: capabilities(),
            license: LICENSE.to_string(),
            upstream: upstream.clone(),
            health: Health {
                state: "unknown".to_string(),
                evidence_level: "upstream-only".to_string(),
                reason: "Yalnız build.gradle.kts ve site sınıfı okundu".to_string(),
            },
        };

        sites.push(SiteRow {
            slug,
            source_key,
            name,
            lang,
            content_type: "manga".to_string(),
            nsfw: cw == "NSFW",
            content_warning: cw,
            base_url,
            engine,
            params,
            upstream,
            endpoint,
        });
    }

    sites.sort_by(|a, b| {
        a.source_key
            .cmp(&b.source_key)
            .then_with(|| a.slug.cmp(&b.slug))
    });

    let doc = IngestDoc {
        schema_version: 1,
        adapter: ADAPTER.to_string(),
        scope: scope.clone(),
        upstream: UpstreamRef {
            repo: UPSTREAM_REPO.to_string(),
            commit,
            source_dir: source.display().to_string(),
        },
        generated_at_unix: now,
        counts: Counts {
            sites: sites.len(),
            nsfw: sites.iter().filter(|s| s.nsfw).count(),
            engines: engines.len(),
        },
        sites,
    };

    crate::write_json(&out_path, &doc).map_err(Fail::io)?;
    eprintln!(
        "[ingest] {} site, {} NSFW, {} motor -> {}",
        doc.counts.sites,
        doc.counts.nsfw,
        doc.counts.engines,
        out_path.display()
    );
    Ok(())
}

const USAGE: &str = "kullanım: pulsar3 ingest --repo keiyoushi-source [--scope tr] \
[--source <dir>] [--commit <sha>] [--now <unix>] [--out <json>]";

fn need_arg(args: &[String], i: usize, flag: &str) -> Result<String, Fail> {
    args.get(i)
        .cloned()
        .filter(|v| !v.starts_with("--"))
        .ok_or_else(|| Fail::usage(format!("{flag} bir değer bekliyor")))
}

fn capabilities() -> Vec<String> {
    [
        "list",
        "search",
        "filters",
        "pagination",
        "chapters",
        "pages",
        "images",
        "mirrors",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect()
}

/// `base_url` → registrable host (şema, yol, port, `www.` ve sondaki nokta atılır).
fn host_id(base_url: &str) -> String {
    let no_scheme = base_url.split("://").last().unwrap_or(base_url);
    let authority = no_scheme.split('/').next().unwrap_or("");
    let host = authority.split('@').last().unwrap_or(authority);
    let host = host.split(':').next().unwrap_or(host);
    let host = host.trim_end_matches('.').to_lowercase();
    let host = host.strip_prefix("www.").unwrap_or(&host).to_string();
    if host.is_empty() {
        "unknown".to_string()
    } else {
        host
    }
}

fn int_after(text: &str, needle: &str) -> Option<u64> {
    let idx = text.find(needle)?;
    let tail = &text[idx + needle.len()..];
    let digits: String = tail
        .chars()
        .skip_while(|c| !c.is_ascii_digit())
        .take_while(|c| c.is_ascii_digit())
        .collect();
    digits.parse().ok()
}

/// Site dizinindeki ilk `.kt` dosyasını (yol sırasıyla) okur.
fn site_params(site_dir: &Path) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    let Some(text) = first_kt_text(site_dir) else {
        return out;
    };

    for (key, needle) in [
        ("manga_url_directory", "mangaUrlDirectory"),
        ("popular_url_slug", "popularUrlSlug"),
        ("latest_url_slug", "latestUrlSlug"),
    ] {
        if let Some(v) = crate::quoted_after(&text, needle) {
            if !v.is_empty() {
                out.insert(key.to_string(), v);
            }
        }
    }
    if let Some(zone) = time_zone(&text) {
        out.insert("time_zone".to_string(), zone);
    }
    out
}

fn time_zone(text: &str) -> Option<String> {
    let idx = text.find("siteZone")?;
    let tail = &text[idx..];
    if tail.contains("ZoneOffset.UTC") {
        return Some("UTC".to_string());
    }
    if let Some(i) = tail.find("ZoneId.of(") {
        return crate::quoted_after(&tail[i..], "of(");
    }
    None
}

fn first_kt_text(dir: &Path) -> Option<String> {
    let mut files: Vec<PathBuf> = Vec::new();
    collect_kt(dir, &mut files);
    files.sort();
    files.iter().find_map(|p| fs::read_to_string(p).ok())
}

fn collect_kt(dir: &Path, out: &mut Vec<PathBuf>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            collect_kt(&path, out);
        } else if path.extension().and_then(|e| e.to_str()) == Some("kt") {
            out.push(path);
        }
    }
}
