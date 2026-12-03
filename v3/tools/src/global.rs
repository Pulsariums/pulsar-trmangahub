//! `global` — TR dışı (global) kapsam analizi.
//!
//! Girdi: `.work/v3/collect/all/ingest-*.json` (dil başına dosyalar).
//! Çıktı: `analysis.json` + 12 satırlık `report.md`.

use serde::Serialize;
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::PathBuf;

/// Runtime'da kayıtlı motorlar (v3/extension EngineRegistry + HarnessEngineRegistry).
const REGISTERED: [&str; 7] = [
    "initmanga",
    "madara",
    "madara_noajax",
    "mangathemesia",
    "uzaymanga",
    "duckscans",
    "zeistmanga",
];

/// Batch seçiminde dil çeşitliliği için tercih sırası.
const LANG_ORDER: [&str; 8] = ["en", "es", "pt", "id", "fr", "ja", "ar", "it"];

#[derive(Serialize, Clone)]
struct Pick {
    slug: String,
    name: String,
    lang: String,
    nsfw: bool,
    base_url: String,
    host: String,
    source_key: String,
    engine: String,
}

#[derive(Serialize, Default, Clone)]
struct EngStat {
    total: usize,
    sfw: usize,
    nsfw: usize,
    registered: bool,
    langs: usize,
}

#[derive(Serialize)]
struct Totals {
    sites: usize,
    unique_source_keys: usize,
    unique_hosts: usize,
    nsfw: usize,
    sfw: usize,
}

#[derive(Serialize)]
struct Testable {
    total: usize,
    sfw: usize,
    nsfw: usize,
    engines: usize,
}

#[derive(Serialize)]
struct Unregistered {
    total: usize,
    direct: usize,
    other: usize,
    top_engines: Vec<(String, usize)>,
    host_sample: Vec<String>,
}

#[derive(Serialize)]
struct Batch {
    engine: String,
    sfw: usize,
    nsfw: usize,
    nsfw_available: usize,
    picks: Vec<Pick>,
}

#[derive(Serialize)]
struct Analysis {
    schema_version: u32,
    generated_at_unix: u64,
    input_dir: String,
    input_files: usize,
    totals: Totals,
    global: Totals,
    by_lang: BTreeMap<String, usize>,
    by_engine: BTreeMap<String, EngStat>,
    registered_engines: Vec<String>,
    testable: Testable,
    unregistered: Unregistered,
    batch: Vec<Batch>,
    batch_total: usize,
}

fn str_of(v: &Value, k: &str) -> String {
    v.get(k).and_then(|x| x.as_str()).unwrap_or("").to_string()
}

fn host_of(url: &str) -> String {
    let rest = url.split("//").nth(1).unwrap_or(url);
    rest.split('/').next().unwrap_or("").trim().to_string()
}

pub fn run(args: &[String]) -> Result<(), String> {
    let mut dir = PathBuf::from(".work/v3/collect/all");
    let mut out_dir = PathBuf::from(".work/v3/global");
    let mut per_engine: usize = 12;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--in" => {
                i += 1;
                dir = PathBuf::from(args.get(i).ok_or("--in değeri yok")?);
            }
            "--out-dir" => {
                i += 1;
                out_dir = PathBuf::from(args.get(i).ok_or("--out-dir değeri yok")?);
            }
            "--per-engine" => {
                i += 1;
                per_engine = args
                    .get(i)
                    .ok_or("--per-engine değeri yok")?
                    .parse()
                    .map_err(|_| "--per-engine sayı değil")?;
            }
            other => return Err(format!("bilinmeyen argüman: {other}")),
        }
        i += 1;
    }

    let mut files: Vec<PathBuf> = fs::read_dir(&dir)
        .map_err(|e| format!("{}: {e}", dir.display()))?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| {
            p.file_name()
                .and_then(|n| n.to_str())
                .map(|n| n.starts_with("ingest-") && n.ends_with(".json"))
                .unwrap_or(false)
        })
        .collect();
    files.sort();

    let mut all: Vec<Value> = Vec::new();
    for f in &files {
        let text = fs::read_to_string(f).map_err(|e| format!("{}: {e}", f.display()))?;
        let doc: Value =
            serde_json::from_str(&text).map_err(|e| format!("{}: {e}", f.display()))?;
        let sites = doc
            .get("sites")
            .and_then(|s| s.as_array())
            .ok_or_else(|| format!("{}: sites dizisi yok", f.display()))?;
        all.extend(sites.iter().cloned());
    }

    // ---- tekil kaynaklar (source_key bazında) ----
    let mut seen_keys: BTreeSet<String> = BTreeSet::new();
    let mut seen_hosts: BTreeSet<String> = BTreeSet::new();
    let mut sites: Vec<Value> = Vec::new();
    for s in all {
        let key = str_of(&s, "source_key");
        if !seen_keys.insert(key) {
            continue;
        }
        if let Some(h) = s.get("base_url").and_then(|v| v.as_str()) {
            let host = host_of(h);
            if !host.is_empty() {
                seen_hosts.insert(host);
            }
        }
        sites.push(s);
    }

    let total_sites = sites.len();
    let total_nsfw = sites
        .iter()
        .filter(|s| s.get("nsfw").and_then(|v| v.as_bool()).unwrap_or(false))
        .count();

    let mut g_sites: Vec<&Value> = Vec::new();
    let mut by_lang: BTreeMap<String, usize> = BTreeMap::new();
    for s in &sites {
        let lang = str_of(s, "lang");
        if lang != "tr" {
            *by_lang.entry(lang.clone()).or_insert(0) += 1;
            g_sites.push(s);
        }
    }

    let mut g_hosts: BTreeSet<String> = BTreeSet::new();
    let mut g_nsfw = 0usize;
    let mut by_engine: BTreeMap<String, EngStat> = BTreeMap::new();
    for s in &g_sites {
        let host = host_of(&str_of(s, "base_url"));
        if !host.is_empty() {
            g_hosts.insert(host);
        }
        let nsfw = s.get("nsfw").and_then(|v| v.as_bool()).unwrap_or(false);
        if nsfw {
            g_nsfw += 1;
        }
        let engine = str_of(s, "engine");
        let e = by_engine.entry(engine.clone()).or_default();
        e.total += 1;
        if nsfw {
            e.nsfw += 1;
        } else {
            e.sfw += 1;
        }
        e.registered = REGISTERED.contains(&engine.as_str());
    }
    // dil çeşitliliği: motor başına kaç farklı dil
    let mut eng_langs: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    for s in &g_sites {
        eng_langs
            .entry(str_of(s, "engine"))
            .or_default()
            .insert(str_of(s, "lang"));
    }
    for (k, v) in eng_langs {
        if let Some(st) = by_engine.get_mut(&k) {
            st.langs = v.len();
        }
    }

    let testable_total = by_engine
        .iter()
        .filter(|(k, _)| REGISTERED.contains(&k.as_str()))
        .map(|(_, v)| v.total)
        .sum::<usize>();
    let testable_sfw = by_engine
        .iter()
        .filter(|(k, _)| REGISTERED.contains(&k.as_str()))
        .map(|(_, v)| v.sfw)
        .sum::<usize>();
    let testable_nsfw = testable_total - testable_sfw;

    let unreg_total = g_sites.len() - testable_total;
    let direct_count = by_engine.get("direct").map(|v| v.total).unwrap_or(0);
    let mut unreg_engines: Vec<(String, usize)> = by_engine
        .iter()
        .filter(|(k, _)| !REGISTERED.contains(&k.as_str()) && k.as_str() != "direct")
        .map(|(k, v)| (k.clone(), v.total))
        .collect();
    unreg_engines.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    let unreg_host_sample: Vec<String> = {
        let mut hosts: BTreeSet<String> = BTreeSet::new();
        for s in g_sites
            .iter()
            .filter(|s| !REGISTERED.contains(&str_of(s, "engine").as_str()))
        {
            let h = host_of(&str_of(s, "base_url"));
            if !h.is_empty() {
                hosts.insert(h);
            }
        }
        hosts.into_iter().take(20).collect()
    };

    // ---- batch: kayıtlı motor başına, host tekilliği + dil çeşitliliği ----
    let mut batch: Vec<Batch> = Vec::new();
    for engine in REGISTERED {
        let mut cands: Vec<Pick> = g_sites
            .iter()
            .filter(|s| str_of(s, "engine") == engine)
            .map(|s| {
                let base_url = str_of(s, "base_url");
                Pick {
                    slug: str_of(s, "slug"),
                    name: str_of(s, "name"),
                    lang: str_of(s, "lang"),
                    nsfw: s.get("nsfw").and_then(|v| v.as_bool()).unwrap_or(false),
                    host: host_of(&base_url),
                    base_url,
                    source_key: str_of(s, "source_key"),
                    engine: engine.to_string(),
                }
            })
            .collect();
        // sıra: tercih edilen dil, sonra SFW, sonra slug
        let rank = |l: &str| {
            LANG_ORDER
                .iter()
                .position(|x| *x == l)
                .map(|p| p as u32)
                .unwrap_or(90)
        };
        cands.sort_by(|a, b| {
            rank(&a.lang)
                .cmp(&rank(&b.lang))
                .then(a.nsfw.cmp(&b.nsfw))
                .then(a.slug.cmp(&b.slug))
        });

        let mut used: BTreeSet<String> = BTreeSet::new();
        let mut picks: Vec<Pick> = Vec::new();
        // global18 için NSFW kotası: en az 2, en çok per_engine/3
        let nsfw_quota = (per_engine / 3).max(2).min(per_engine);
        let sfw_limit = per_engine.saturating_sub(nsfw_quota);

        // dil başına kovalar (dil çeşitliliği için round-robin)
        let mut buckets: BTreeMap<String, Vec<Pick>> = BTreeMap::new();
        for c in &cands {
            buckets.entry(c.lang.clone()).or_default().push(c.clone());
        }
        for v in buckets.values_mut() {
            v.sort_by(|a, b| a.nsfw.cmp(&b.nsfw).then(a.slug.cmp(&b.slug)));
        }
        let mut lang_order: Vec<String> = buckets.keys().cloned().collect();
        lang_order.sort_by(|a, b| rank(a).cmp(&rank(b)).then(a.cmp(b)));

        let mut cursor: BTreeMap<String, usize> = BTreeMap::new();
        // 1. geçiş: SFW, dil başına sırayla birer
        let mut progress = true;
        while picks.len() < sfw_limit && progress {
            progress = false;
            for lang in &lang_order {
                let list = &buckets[lang];
                let mut i = *cursor.get(lang).unwrap_or(&0);
                while i < list.len() {
                    let c = &list[i];
                    i += 1;
                    if c.nsfw || c.host.is_empty() || !used.insert(c.host.clone()) {
                        continue;
                    }
                    picks.push(c.clone());
                    progress = true;
                    break;
                }
                cursor.insert(lang.clone(), i);
                if picks.len() >= sfw_limit {
                    break;
                }
            }
        }
        // 2. geçiş: NSFW (global18) — kalan slotları doldur
        cursor.clear();
        progress = true;
        while picks.len() < per_engine && progress {
            progress = false;
            for lang in &lang_order {
                let list = &buckets[lang];
                let mut i = *cursor.get(lang).unwrap_or(&0);
                while i < list.len() {
                    let c = &list[i];
                    i += 1;
                    if !c.nsfw || c.host.is_empty() || !used.insert(c.host.clone()) {
                        continue;
                    }
                    picks.push(c.clone());
                    progress = true;
                    break;
                }
                cursor.insert(lang.clone(), i);
                if picks.len() >= per_engine {
                    break;
                }
            }
        }
        picks.sort_by(|a, b| a.nsfw.cmp(&b.nsfw).then(rank(&a.lang).cmp(&rank(&b.lang))));
        if !picks.is_empty() {
            let sfw = picks.iter().filter(|p| !p.nsfw).count();
            let nsfw_avail = cands.iter().filter(|c| c.nsfw).count();
            batch.push(Batch {
                engine: engine.to_string(),
                sfw,
                nsfw: picks.len() - sfw,
                nsfw_available: nsfw_avail,
                picks,
            });
        }
    }
    let batch_total: usize = batch.iter().map(|b| b.picks.len()).sum();

    let engines_with_sites = by_engine
        .iter()
        .filter(|(k, v)| REGISTERED.contains(&k.as_str()) && v.total > 0)
        .count();

    let doc = Analysis {
        schema_version: 1,
        generated_at_unix: super::now_unix(),
        input_dir: dir.to_string_lossy().to_string(),
        input_files: files.len(),
        totals: Totals {
            sites: total_sites,
            unique_source_keys: seen_keys.len(),
            unique_hosts: seen_hosts.len(),
            nsfw: total_nsfw,
            sfw: total_sites - total_nsfw,
        },
        global: Totals {
            sites: g_sites.len(),
            unique_source_keys: g_sites.len(),
            unique_hosts: g_hosts.len(),
            nsfw: g_nsfw,
            sfw: g_sites.len() - g_nsfw,
        },
        by_lang,
        by_engine: by_engine.clone(),
        registered_engines: REGISTERED.iter().map(|s| s.to_string()).collect(),
        testable: Testable {
            total: testable_total,
            sfw: testable_sfw,
            nsfw: testable_nsfw,
            engines: engines_with_sites,
        },
        unregistered: Unregistered {
            total: unreg_total,
            direct: direct_count,
            other: unreg_total.saturating_sub(direct_count),
            top_engines: unreg_engines.into_iter().take(12).collect(),
            host_sample: unreg_host_sample,
        },
        batch,
        batch_total,
    };

    fs::create_dir_all(&out_dir).map_err(|e| format!("{}: {e}", out_dir.display()))?;
    let json = serde_json::to_string_pretty(&doc).map_err(|e| e.to_string())?;
    fs::write(out_dir.join("analysis.json"), json + "\n")
        .map_err(|e| format!("{}: {e}", out_dir.display()))?;

    let mut langs: Vec<(String, usize)> = doc.by_lang.iter().map(|(k, v)| (k.clone(), *v)).collect();
    langs.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
    let mut engs: Vec<(String, EngStat)> = doc.by_engine.iter().map(|(k, v)| (k.clone(), v.clone())).collect();
    engs.sort_by(|a, b| b.1.total.cmp(&a.1.total).then(a.0.cmp(&b.0)));
    let registered_stats: Vec<String> = REGISTERED
        .iter()
        .map(|e| {
            let st = by_engine.get(*e).cloned().unwrap_or_default();
            format!("{e} {}/{}/{}", st.total, st.sfw, st.nsfw)
        })
        .collect();
    let pct = |n: usize, d: usize| {
        if d == 0 {
            "0.0".to_string()
        } else {
            format!("{:.1}", n as f64 * 100.0 / d as f64)
        }
    };

    let line5 = langs
        .iter()
        .take(8)
        .map(|(k, v)| format!("{k} {v}"))
        .collect::<Vec<_>>()
        .join(", ");
    let line6 = engs
        .iter()
        .take(8)
        .map(|(k, v)| format!("{k} {}", v.total))
        .collect::<Vec<_>>()
        .join(", ");
    let line8 = registered_stats.join(" | ");
    let batch_engs = doc
        .batch
        .iter()
        .map(|b| format!("{} {} (n{})", b.engine, b.picks.len(), b.nsfw))
        .collect::<Vec<_>>()
        .join(", ");
    let top5 = doc
        .unregistered
        .top_engines
        .iter()
        .take(5)
        .map(|(k, v)| format!("{k} {v}"))
        .collect::<Vec<_>>()
        .join(", ");

    let report = format!(
        "# Global (TR dışı) kapsam raporu — global / global18 APK\n\
         - Toplam ingest: {ts} site / {files} dil dosyası; tekil source_key {tk}, tekil host {th}\n\
         - Global (lang != tr): {gs} site ({gp}%), {gh} tekil host; NSFW {gn} / SFW {gsw}\n\
         - Dil dağılımı (ilk 8): {l5}\n\
         - Motor dağılımı (ilk 8): {l6}\n\
         - Kayıtlı 7 motorla test edilebilir: {tt} site ({tp}%) — SFW {tsf} / NSFW {tn}\n\
         - Motor bazında (toplam/sfw/nsfw): {l8}\n\
         - Motoru olmayan global: {ut} — direct {dr}, diğer theme {ot}; en büyükler: {ute}\n\
         - madara_noajax: ingest'te ayrı işaret yok; 203 madara sitesinin ajax/noajax ayrımı runtime tespiti ister (TR'de 5 site noajax)\n\
         - İlk test batch: {ben} motor, {bt} kaynak (motor başına <= {pe}, host tekil): {be}\n\
         - Batch SFW/NSFW: {bs} / {bn} — global18 için motor başına NSFW kota (~1/3) ayrıldı\n\
         - Çıktı: analysis.json + report.md (.work/v3/global); batch smoke test, tam kapsam motor+hook işi ister\n",
        ts = doc.totals.sites,
        files = doc.input_files,
        tk = doc.totals.unique_source_keys,
        th = doc.totals.unique_hosts,
        gs = doc.global.sites,
        gp = pct(doc.global.sites, doc.totals.sites),
        gh = doc.global.unique_hosts,
        gn = doc.global.nsfw,
        gsw = doc.global.sfw,
        l5 = line5,
        l6 = line6,
        tt = doc.testable.total,
        tp = pct(doc.testable.total, doc.global.sites),
        tsf = doc.testable.sfw,
        tn = doc.testable.nsfw,
        l8 = line8,
        ut = doc.unregistered.total,
        dr = doc.unregistered.direct,
        ot = doc.unregistered.other,
        ute = top5,
        ben = doc.batch.len(),
        bt = doc.batch_total,
        be = batch_engs,
        pe = per_engine,
        bs = doc.batch.iter().map(|b| b.sfw).sum::<usize>(),
        bn = doc.batch.iter().map(|b| b.nsfw).sum::<usize>(),
    );
    fs::write(out_dir.join("report.md"), report).map_err(|e| format!("{}: {e}", out_dir.display()))?;

    println!(
        "[global] {} site, global {}, testable {} (sfw {} / nsfw {}), batch {} -> {}",
        doc.totals.sites,
        doc.global.sites,
        doc.testable.total,
        doc.testable.sfw,
        doc.testable.nsfw,
        doc.batch_total,
        out_dir.display()
    );
    Ok(())
}
