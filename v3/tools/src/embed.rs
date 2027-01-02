//! `embed` — `v3/data/sources.json` belgesini gzip + base64 olarak
//! `DatasetData.kt` içindeki `B64` sabitine gömer.
//!
//! Veri, dosyanın ham UTF-8 baytlarıdır; Kotlin tarafı `GZIPInputStream` ile
//! açar ve `sources` dizisini okur (bkz. `DatasetLoader`). `--check` üretilen
//! metni mevcut dosyayla karşılaştırır; fark varsa değişiklik yazmaz.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use flate2::write::GzEncoder;
use flate2::Compression;

use crate::repo_root;

/// Kotlin satırı başına base64 karakteri; dex sabiti ve okunabilirlik dengesi.
const CHUNK: usize = 512;

pub fn run(args: &[String]) -> Result<(), String> {
    let mut data: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    let mut check = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--data" => {
                i += 1;
                data = args.get(i).map(PathBuf::from);
            }
            "--out" => {
                i += 1;
                out = args.get(i).map(PathBuf::from);
            }
            "--check" => check = true,
            "-h" | "--help" => {
                usage();
                return Ok(());
            }
            other => return Err(format!("bilinmeyen argüman: {other}")),
        }
        i += 1;
    }

    let root = repo_root().ok_or("repo kökü bulunamadı (v3/data yok)")?;
    let data_path = data.unwrap_or_else(|| root.join("v3/data/sources.json"));
    let out_path = out.unwrap_or_else(|| {
        root.join("v3/extension/src/main/kotlin/tr/pulsar/v3/extension/DatasetData.kt")
    });

    let raw = fs::read(&data_path).map_err(|e| format!("{}: {e}", data_path.display()))?;
    let text = std::str::from_utf8(&raw)
        .map_err(|e| format!("{}: UTF-8 değil: {e}", data_path.display()))?;
    let value: serde_json::Value =
        serde_json::from_str(text).map_err(|e| format!("{}: {e}", data_path.display()))?;
    let count = value
        .get("sources")
        .and_then(|v| v.as_array())
        .map(|a| a.len())
        .ok_or_else(|| format!("{}: 'sources' dizisi yok", data_path.display()))?;

    let mut enc = GzEncoder::new(Vec::new(), Compression::best());
    enc.write_all(&raw).map_err(|e| format!("gzip: {e}"))?;
    let gz = enc.finish().map_err(|e| format!("gzip: {e}"))?;
    let b64 = STANDARD.encode(&gz);

    let kt = render(&b64);

    println!(
        "[embed] {count} kayıt, {} bayt gzip, {} karakter base64 (kaynak: {})",
        gz.len(),
        b64.len(),
        data_path.display()
    );

    if check {
        let existing = fs::read_to_string(&out_path).ok();
        match existing {
            Some(old) if old == kt => {
                println!("[embed] --check: güncel -> {}", out_path.display());
                return Ok(());
            }
            other => {
                report_diff(other.as_deref(), &kt, &out_path);
                return Err(format!(
                    "{} güncel değil; `pulsar3 embed` çalıştırın",
                    out_path.display()
                ));
            }
        }
    }

    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent).map_err(|e| format!("{}: {e}", parent.display()))?;
        }
    }
    fs::write(&out_path, &kt).map_err(|e| format!("{}: {e}", out_path.display()))?;
    println!("[embed] yazıldı -> {}", out_path.display());
    Ok(())
}

/// Kotlin dosyasının tam metnini üretir.
///
/// Parçalar `+` zinciriyle birleştirilmez: 400+ parçalı sabit ifade Kotlin
/// derleyicisinde IR sabit katlama sırasında StackOverflow üretiyor. `listOf`
/// + `joinToString` aynı değeri çalışma anında kurar ve derleyiciyi yormaz.
fn render(b64: &str) -> String {
    let mut out = String::with_capacity(b64.len() + b64.len() / CHUNK * 12 + 256);
    out.push_str("package tr.pulsar.v3.extension\n\n");
    out.push_str("// Üretilmiştir; elle düzenleme. Kaynak: v3/data/sources.json\n");
    out.push_str("internal object DatasetData {\n");
    out.push_str("    val B64: String = listOf(\n");

    let bytes = b64.as_bytes();
    for chunk in bytes.chunks(CHUNK) {
        // base64 alfabesi ASCII'dir; dilim sınırı UTF-8 karakterini bölmez.
        let part = std::str::from_utf8(chunk).unwrap_or_default();
        out.push_str("        \"");
        out.push_str(part);
        out.push_str("\",\n");
    }

    out.push_str("    ).joinToString(\"\")\n");
    out.push_str("}\n");
    out
}

/// `--check` fark özeti; base64 parçalarının tamamını dökmez.
fn report_diff(old: Option<&str>, new: &str, path: &Path) {
    eprintln!("[embed] --check: {} güncel değil", path.display());
    let old_text = old.unwrap_or("");
    if old.is_none() {
        eprintln!("  mevcut: dosya yok");
    } else {
        eprintln!(
            "  mevcut: {} satır, {} bayt",
            old_text.lines().count(),
            old_text.len()
        );
    }
    eprintln!("  yeni  : {} satır, {} bayt", new.lines().count(), new.len());

    for (n, (a, b)) in old_text.lines().zip(new.lines()).enumerate() {
        if a != b {
            eprintln!("  ilk fark: satır {}", n + 1);
            eprintln!("    eski: {}", head(a));
            eprintln!("    yeni: {}", head(b));
            return;
        }
    }
    if old_text.lines().count() != new.lines().count() {
        eprintln!("  fark: satır sayısı");
    }
}

fn head(line: &str) -> String {
    const MAX: usize = 80;
    let trimmed: String = line.chars().take(MAX).collect();
    if line.chars().count() > MAX {
        format!("{trimmed}…")
    } else {
        trimmed
    }
}

fn usage() {
    println!("pulsar3 embed [--data <sources.json>] [--out <DatasetData.kt>] [--check]");
}
