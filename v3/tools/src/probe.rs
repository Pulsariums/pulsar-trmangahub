//! `pulsar3 probe --source paradox`
//!
//! Paradox Scans uçtan uca doğrulama: liste, arama, detay, bölüm listesi,
//! okuyucu payload'ı, chapter-key challenge, AES-256-CBC çözme, sayfa URL'si
//! ve ilk görselin indirilmesi.
//!
//! Sözleşme: v3/docs/PARADOX-BEHAVIOR.md

use aes::cipher::block_padding::Pkcs7;
use aes::cipher::{BlockDecryptMut, KeyIvInit};
use aes::Aes256;
use base64::engine::general_purpose::{STANDARD, STANDARD_NO_PAD};
use base64::Engine;
use serde_json::{json, Value};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::Duration;

const BASE: &str = "https://paradoxscans.com";
const UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

const DETAIL_PATH: &str = "/seri/infinite-evolution-starting-from-zero/";
const CHAPTER_PATH: &str = "/seri/infinite-evolution-starting-from-zero/bolum-2/";

type CbcDecryptor = cbc::Decryptor<Aes256>;

pub fn run(args: &[String]) -> Result<(), String> {
    let mut source = "paradox".to_string();
    let mut out: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--source" | "--source-key" => {
                i += 1;
                source = args.get(i).cloned().unwrap_or_default();
            }
            "--out" => {
                i += 1;
                out = args.get(i).map(PathBuf::from);
            }
            other => return Err(format!("bilinmeyen argüman: {other}")),
        }
        i += 1;
    }

    if source != "paradox" {
        return Err(format!(
            "desteklenmeyen kaynak: {source} (şu an yalnız 'paradox')"
        ));
    }

    let root = repo_root().ok_or("repo kökü bulunamadı (v3/data yok)")?;
    let out_path = out.unwrap_or_else(|| root.join(".work/v3/probe/paradox.json"));

    let report = probe_paradox();

    if let Some(parent) = out_path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("{}: {e}", parent.display()))?;
    }
    let text = serde_json::to_string_pretty(&report).map_err(|e| e.to_string())?;
    fs::write(&out_path, text + "\n").map_err(|e| format!("{}: {e}", out_path.display()))?;

    print_summary(&report, &out_path);

    if report["ok"].as_bool().unwrap_or(false) {
        Ok(())
    } else {
        Err("en az bir adım başarısız (kanıt JSON'da)".to_string())
    }
}

fn probe_paradox() -> Value {
    let agent = ureq::AgentBuilder::new()
        .timeout(Duration::from_secs(30))
        .user_agent(UA)
        .build();

    let mut steps = serde_json::Map::new();
    let mut ok = true;

    // 1. Liste
    let list = match http_get(&agent, &format!("{BASE}/manga-ranking/"), false, None) {
        Ok(r) => {
            let body = String::from_utf8_lossy(&r.body);
            // Liste kartı = `div.manga-item-grid` (her grid tam 1 `div.uk-panel` taşır).
            // Sayfadaki tüm `uk-panel` 44; 20'si liste dışı (menü/yan panel). Kart sayısı 24.
            let cards = count_div_class_token(&body, "manga-item-grid");
            json!({"status": r.status, "bytes": r.body.len(), "cards": cards})
        }
        Err(e) => {
            ok = false;
            json!({"error": e})
        }
    };
    steps.insert("list".into(), list);

    // 2. Arama
    let search = match http_get(
        &agent,
        &format!("{BASE}/wp-json/initlise/v1/search?term=one&page=1"),
        true,
        Some(&format!("{BASE}/")),
    ) {
        Ok(r) => match serde_json::from_slice::<Value>(&r.body) {
            Ok(v) => {
                let arr = v.as_array();
                let records = arr.map(|a| a.len()).unwrap_or(0);
                let manga = arr
                    .map(|a| {
                        a.iter()
                            .filter(|x| x.get("post_type").and_then(|t| t.as_str()) == Some("manga"))
                            .count()
                    })
                    .unwrap_or(0);
                json!({"status": r.status, "records": records, "manga": manga})
            }
            Err(e) => {
                ok = false;
                json!({"status": r.status, "error": format!("JSON: {e}")})
            }
        },
        Err(e) => {
            ok = false;
            json!({"error": e})
        }
    };
    steps.insert("search".into(), search);

    // 3. Detay
    let mut post_id: Option<u64> = None;
    let details = match http_get(&agent, &format!("{BASE}{DETAIL_PATH}"), false, None) {
        Ok(r) => {
            let body = String::from_utf8_lossy(&r.body);
            let id = extract_post_id(&body);
            post_id = id;
            let og_image = extract_meta_content(&body, "og:image");
            json!({
                "status": r.status,
                "bytes": r.body.len(),
                "post_id": id,
                "og_image": og_image
            })
        }
        Err(e) => {
            ok = false;
            json!({"error": e})
        }
    };
    steps.insert("details".into(), details);

    // 4. Bölüm listesi
    let chapters = match post_id {
        Some(id) => {
            let url = format!("{BASE}/wp-json/initmanga/v1/chapters?manga_id={id}&per_page=50&paged=1");
            match http_get(&agent, &url, true, Some(&format!("{BASE}{DETAIL_PATH}"))) {
                Ok(r) => match serde_json::from_slice::<Value>(&r.body) {
                    Ok(v) => {
                        let items = v.get("items").and_then(|x| x.as_array());
                        let n = items.map(|a| a.len()).unwrap_or(0);
                        let first = items
                            .and_then(|a| a.first())
                            .and_then(|x| x.get("slug"))
                            .and_then(|s| s.as_str())
                            .unwrap_or("");
                        let last = items
                            .and_then(|a| a.last())
                            .and_then(|x| x.get("slug"))
                            .and_then(|s| s.as_str())
                            .unwrap_or("");
                        json!({
                            "status": r.status,
                            "manga_id": id,
                            "items": n,
                            "total_pages": v.get("total_pages").cloned().unwrap_or(Value::Null),
                            "current_page": v.get("current_page").cloned().unwrap_or(Value::Null),
                            "first_slug": first,
                            "last_slug": last
                        })
                    }
                    Err(e) => {
                        ok = false;
                        json!({"status": r.status, "error": format!("JSON: {e}")})
                    }
                },
                Err(e) => {
                    ok = false;
                    json!({"error": e})
                }
            }
        }
        None => {
            ok = false;
            json!({"error": "post_id bulunamadı, bölüm listesi atlandı"})
        }
    };
    steps.insert("chapters".into(), chapters);

    // 5. Okuyucu sayfası + payload
    let mut payload: Option<Value> = None;
    let mut nonce = String::new();
    let chapter_page = match http_get(&agent, &format!("{BASE}{CHAPTER_PATH}"), false, None) {
        Ok(r) => {
            let body = String::from_utf8_lossy(&r.body);
            let scripts = decode_base64_scripts(&body);
            let mut found: Option<Value> = None;
            for js in &scripts {
                if found.is_none() {
                    if let Some(obj) = extract_object_after(js, "InitMangaEncryptedChapter=") {
                        found = serde_json::from_str(&obj).ok();
                    }
                }
                if nonce.is_empty() {
                    if let Some(obj) = extract_object_after(js, "InitMangaData=") {
                        if let Ok(v) = serde_json::from_str::<Value>(&obj) {
                            nonce = v
                                .get("nonce")
                                .and_then(|x| x.as_str())
                                .unwrap_or("")
                                .to_string();
                        }
                    }
                }
            }
            let summary = found.as_ref().map(|p| {
                json!({
                    "cid": p.get("cid").cloned().unwrap_or(Value::Null),
                    "e": p.get("e").cloned().unwrap_or(Value::Null),
                    "g": p.get("g").cloned().unwrap_or(Value::Null),
                    "iv": p.get("iv").cloned().unwrap_or(Value::Null),
                    "ciphertext_chars": p.get("ciphertext").and_then(|c| c.as_str()).map(|s| s.len()).unwrap_or(0)
                })
            });
            payload = found;
            json!({
                "status": r.status,
                "bytes": r.body.len(),
                "nonce": nonce,
                "payload": summary.unwrap_or(Value::Null)
            })
        }
        Err(e) => {
            ok = false;
            json!({"error": e})
        }
    };
    steps.insert("chapter_page".into(), chapter_page);

    let payload = match payload {
        Some(p) => p,
        None => {
            ok = false;
            steps.insert(
                "chapter_key".into(),
                json!({"error": "payload bulunamadı"}),
            );
            steps.insert("decrypt".into(), json!({"error": "payload bulunamadı"}));
            steps.insert("pages".into(), json!({"error": "payload bulunamadı"}));
            steps.insert("image".into(), json!({"error": "payload bulunamadı"}));
            return finish(ok, steps);
        }
    };

    // 6. Anahtar (challenge retry)
    let key_info = request_chapter_key(&payload, &nonce);
    let key_ok = key_info.get("key").and_then(|k| k.as_str()).is_some();
    if !key_ok {
        ok = false;
    }
    let key_hex = key_info
        .get("key")
        .and_then(|k| k.as_str())
        .unwrap_or("")
        .to_string();
    let key_step = json!({
        "first_status": key_info.get("first_status").cloned().unwrap_or(Value::Null),
        "first_code": key_info.get("first_code").cloned().unwrap_or(Value::Null),
        "challenge_token": key_info.get("challenge_token").cloned().unwrap_or(Value::Null),
        "retry_status": key_info.get("retry_status").cloned().unwrap_or(Value::Null),
        "retry_body": key_info.get("retry_body").cloned().unwrap_or(Value::Null),
        "key_hex_len": key_hex.len(),
        "e": key_info.get("e").cloned().unwrap_or(Value::Null),
        "error": key_info.get("error").cloned().unwrap_or(Value::Null)
    });
    steps.insert("chapter_key".into(), key_step);

    // 7. AES çözme
    let mut plaintext: Option<String> = None;
    let decrypt = if key_hex.is_empty() {
        json!({"error": "anahtar alınamadı"})
    } else {
        match decrypt_payload(&key_hex, &payload) {
            Ok(text) => {
                let canvases = text.matches("data-enc=\"").count();
                let out = json!({
                    "ciphertext_bytes": payload.get("ciphertext").and_then(|c| c.as_str()).map(|s| STANDARD.decode(s).map(|b| b.len()).unwrap_or(0)).unwrap_or(0),
                    "plaintext_bytes": text.len(),
                    "canvas_count": canvases
                });
                plaintext = Some(text);
                out
            }
            Err(e) => {
                ok = false;
                json!({"error": e})
            }
        }
    };
    steps.insert("decrypt".into(), decrypt);

    // 8. İlk sayfa URL'si
    let mut first_url: Option<String> = None;
    let pages = match &plaintext {
        Some(text) => match extract_first_data_enc(text) {
            Some(url) => {
                first_url = Some(url.clone());
                json!({"first_url": url})
            }
            None => {
                ok = false;
                json!({"error": "data-enc bulunamadı"})
            }
        },
        None => {
            ok = false;
            json!({"error": "düz metin yok"})
        }
    };
    steps.insert("pages".into(), pages);

    // 9. İlk görsel
    let image = match &first_url {
        Some(url) => match http_get(&agent, url, false, Some(&format!("{BASE}{CHAPTER_PATH}"))) {
            Ok(r) => json!({
                "status": r.status,
                "content_type": r.content_type,
                "bytes": r.body.len(),
                "url": url
            }),
            Err(e) => {
                ok = false;
                json!({"error": e, "url": url})
            }
        },
        None => json!({"error": "URL yok"}),
    };
    if image.get("status").and_then(|s| s.as_u64()) != Some(200) {
        ok = false;
    }
    steps.insert("image".into(), image);

    finish(ok, steps)
}

fn finish(ok: bool, steps: serde_json::Map<String, Value>) -> Value {
    json!({
        "schema_version": 1,
        "source": "paradox",
        "base_url": BASE,
        "checked_at_unix": now_unix(),
        "ok": ok,
        "steps": Value::Object(steps)
    })
}

fn request_chapter_key(payload: &Value, nonce: &str) -> Value {
    let cid = payload.get("cid").and_then(|v| v.as_u64()).unwrap_or(0);
    let epoch = payload.get("e").and_then(|v| v.as_u64()).unwrap_or(0);
    let grant = payload
        .get("g")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let referer = format!("{BASE}{CHAPTER_PATH}");

    let body = json!({
        "chapter_id": cid,
        "epoch": epoch,
        "grant": grant,
        "verdict": "pass",
        "score": 0,
        "codes": [],
        "challenge_token": ""
    })
    .to_string();

    let first = post_key(&fresh_agent(), &body, nonce, &referer);
    let (first_status, first_code, token) = match first {
        Ok((status, val, _raw)) => (
            status,
            val.get("code").and_then(|c| c.as_str()).unwrap_or("").to_string(),
            val.get("data")
                .and_then(|d| d.get("token"))
                .and_then(|t| t.as_str())
                .unwrap_or("")
                .to_string(),
        ),
        Err(e) => {
            return json!({"error": format!("ilk istek: {e}")});
        }
    };

    if token.is_empty() {
        return json!({
            "first_status": first_status,
            "first_code": first_code,
            "error": "challenge token yok"
        });
    }

    // Challenge token ancak ~1 sn sonra kabul ediliyor; 500 ms sınırda kalıyor.
    std::thread::sleep(Duration::from_millis(1200));

    let body2 = json!({
        "chapter_id": cid,
        "epoch": epoch,
        "grant": grant,
        "verdict": "pass",
        "score": 0,
        "codes": [],
        "challenge_token": token
    })
    .to_string();

    match post_key(&fresh_agent(), &body2, nonce, &referer) {
        Ok((status, val, raw)) => json!({
            "first_status": first_status,
            "first_code": first_code,
            "challenge_token": token,
            "retry_status": status,
            "retry_body": raw,
            "key": val.get("key").cloned().unwrap_or(Value::Null),
            "e": val.get("e").cloned().unwrap_or(Value::Null)
        }),
        Err(e) => json!({
            "first_status": first_status,
            "first_code": first_code,
            "challenge_token": token,
            "error": format!("ikinci istek: {e}")
        }),
    }
}

fn fresh_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout(Duration::from_secs(30))
        .user_agent(UA)
        .build()
}

fn post_key(
    agent: &ureq::Agent,
    body: &str,
    nonce: &str,
    referer: &str,
) -> Result<(u16, Value, String), String> {
    let mut req = agent
        .post(&format!("{BASE}/wp-json/initmanga/v1/chapter-key"))
        .set("X-Requested-With", "XMLHttpRequest")
        .set("Content-Type", "application/json")
        .set("Referer", referer);
    if !nonce.is_empty() {
        req = req.set("X-WP-Nonce", nonce);
    }
    let result = req.send_string(body);
    let resp = match result {
        Ok(r) => r,
        Err(ureq::Error::Status(_, r)) => r,
        Err(e) => return Err(format!("taşıma: {e}")),
    };
    let status = resp.status();
    let bytes = read_body(resp)?;
    let raw = String::from_utf8_lossy(&bytes).to_string();
    let val: Value = serde_json::from_slice(&bytes)
        .map_err(|e| format!("JSON: {e}; gövde: {raw}"))?;
    Ok((status, val, raw))
}

fn decrypt_payload(key_hex: &str, payload: &Value) -> Result<String, String> {
    let key = hex::decode(key_hex).map_err(|e| format!("key hex: {e}"))?;
    if key.len() != 32 {
        return Err(format!("anahtar {} bayt (32 bekleniyordu)", key.len()));
    }
    let iv = payload
        .get("iv")
        .and_then(|v| v.as_str())
        .ok_or("iv yok")?;
    let iv = hex::decode(iv).map_err(|e| format!("iv hex: {e}"))?;
    if iv.len() != 16 {
        return Err(format!("iv {} bayt (16 bekleniyordu)", iv.len()));
    }
    let ct_b64 = payload
        .get("ciphertext")
        .and_then(|v| v.as_str())
        .ok_or("ciphertext yok")?;
    let ct = decode_b64(ct_b64)?;

    let pt = CbcDecryptor::new_from_slices(&key, &iv)
        .map_err(|e| format!("şifre çözücü: {e}"))?
        .decrypt_padded_vec_mut::<Pkcs7>(&ct)
        .map_err(|e| format!("AES/PKCS7: {e}"))?;

    String::from_utf8(pt).map_err(|e| format!("UTF-8: {e}"))
}

fn decode_b64(s: &str) -> Result<Vec<u8>, String> {
    STANDARD
        .decode(s)
        .or_else(|_| STANDARD_NO_PAD.decode(s))
        .map_err(|e| format!("base64: {e}"))
}

// ---------- HTML yardımcıları ----------

fn count_div_class_token(html: &str, token: &str) -> usize {
    let mut count = 0;
    let mut rest = html;
    while let Some(idx) = rest.find("<div") {
        let after = &rest[idx..];
        let end = after.find('>').unwrap_or(after.len());
        let tag = &after[..end];
        if tag.contains("class=\"") {
            if let Some(cstart) = tag.find("class=\"") {
                let ctail = &tag[cstart + 7..];
                if let Some(cend) = ctail.find('"') {
                    let classes = &ctail[..cend];
                    if classes.split_whitespace().any(|c| c == token) {
                        count += 1;
                    }
                }
            }
        }
        rest = &after[end.min(after.len())..];
        if rest.is_empty() {
            break;
        }
    }
    count
}

fn extract_post_id(html: &str) -> Option<u64> {
    let idx = html.find("postid-")?;
    let tail = &html[idx + "postid-".len()..];
    let digits: String = tail.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

fn extract_meta_content(html: &str, key: &str) -> Option<String> {
    let mut rest = html;
    while let Some(idx) = rest.find("<meta") {
        let after = &rest[idx..];
        let end = after.find('>')?;
        let tag = &after[..end];
        if tag.contains(key) {
            if let Some(cstart) = tag.find("content=\"") {
                let ctail = &tag[cstart + 9..];
                if let Some(cend) = ctail.find('"') {
                    return Some(ctail[..cend].to_string());
                }
            }
        }
        rest = &after[end..];
    }
    None
}

fn decode_base64_scripts(html: &str) -> Vec<String> {
    let marker = "data:text/javascript;base64,";
    let mut out = Vec::new();
    let mut rest = html;
    while let Some(idx) = rest.find(marker) {
        let tail = &rest[idx + marker.len()..];
        let len = tail
            .char_indices()
            .take_while(|(_, c)| c.is_ascii_alphanumeric() || matches!(c, '+' | '/' | '='))
            .last()
            .map(|(i, c)| i + c.len_utf8())
            .unwrap_or(0);
        if len > 0 {
            if let Ok(bytes) = decode_b64(&tail[..len]) {
                out.push(String::from_utf8_lossy(&bytes).to_string());
            }
        }
        rest = &tail[len..];
    }
    out
}

fn extract_object_after(text: &str, marker: &str) -> Option<String> {
    let idx = text.find(marker)?;
    let tail = &text[idx + marker.len()..];
    let start = tail.find('{')?;
    let bytes = tail.as_bytes();
    let mut depth = 0usize;
    let mut in_str = false;
    let mut escape = false;
    for (i, &b) in bytes.iter().enumerate().skip(start) {
        if in_str {
            if escape {
                escape = false;
            } else if b == b'\\' {
                escape = true;
            } else if b == b'"' {
                in_str = false;
            }
            continue;
        }
        match b {
            b'"' => in_str = true,
            b'{' => depth += 1,
            b'}' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    return Some(tail[start..=i].to_string());
                }
            }
            _ => {}
        }
    }
    None
}

fn extract_first_data_enc(html: &str) -> Option<String> {
    let marker = "data-enc=\"";
    let idx = html.find(marker)?;
    let tail = &html[idx + marker.len()..];
    let end = tail.find('"')?;
    let enc = &tail[..end];
    let bytes = decode_b64(enc).ok()?;
    let reversed: Vec<u8> = bytes.into_iter().rev().collect();
    String::from_utf8(reversed).ok()
}

// ---------- HTTP ----------

struct HttpResp {
    status: u16,
    content_type: String,
    body: Vec<u8>,
}

fn http_get(
    agent: &ureq::Agent,
    url: &str,
    xhr: bool,
    referer: Option<&str>,
) -> Result<HttpResp, String> {
    let mut req = agent.get(url);
    if xhr {
        req = req.set("X-Requested-With", "XMLHttpRequest");
    }
    if let Some(r) = referer {
        req = req.set("Referer", r);
    }
    let result = req.call();
    let resp = match result {
        Ok(r) => r,
        Err(ureq::Error::Status(_, r)) => r,
        Err(e) => return Err(format!("taşıma: {e}")),
    };
    let status = resp.status();
    let content_type = resp.header("content-type").unwrap_or("").to_string();
    let body = read_body(resp)?;
    Ok(HttpResp {
        status,
        content_type,
        body,
    })
}

fn read_body(resp: ureq::Response) -> Result<Vec<u8>, String> {
    use std::io::Read;
    let mut buf = Vec::new();
    resp.into_reader()
        .read_to_end(&mut buf)
        .map_err(|e| format!("okuma: {e}"))?;
    Ok(buf)
}

// ---------- yardımcı ----------

fn repo_root() -> Option<PathBuf> {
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

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn print_summary(report: &Value, out: &Path) {
    println!("[probe] kaynak=paradox ok={}", report["ok"]);
    if let Some(steps) = report["steps"].as_object() {
        for (name, v) in steps {
            let status = v.get("status").map(|s| s.to_string()).unwrap_or_default();
            let extra = if name == "list" {
                format!("{} kart", v["cards"])
            } else if name == "search" {
                format!("{} kayıt", v["records"])
            } else if name == "chapters" {
                format!("{} kayıt", v["items"])
            } else if name == "decrypt" {
                format!("{} canvas", v["canvas_count"])
            } else if name == "image" {
                format!("{} {} bayt", v["content_type"], v["bytes"])
            } else if name == "chapter_key" {
                format!(
                    "retry={} key_hex={}",
                    v["retry_status"], v["key_hex_len"]
                )
            } else if name == "pages" {
                v["first_url"].as_str().unwrap_or("").to_string()
            } else {
                String::new()
            };
            println!("  {:<13} status={:<4} {}", name, status, extra);
        }
    }
    println!("[probe] rapor: {}", out.display());
}
