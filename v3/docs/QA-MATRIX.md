# QA Matrix — V3 bağımsız doğrulama

Rol 13 çıktısı. Amaç: her senaryo için **hangi ham kanıt**, **hangi eşik**, **kim doğrular**
sorusunu tek yerde kapatmak ve üreticinin kendi işini "geçti" ilan etmesini engellemek.

## 0. Girdi durumu (dürüstlük notu)

| Girdi | Durum | Bu belgede kullanımı |
|---|---|---|
| `v3/docs/PARADOX-BEHAVIOR.md` | var, okundu | canlı ölçüm değerleri (§1-§7) ve Paradox senaryoları |
| `v3/team/ROLES.md` | var, okundu | rol sahipliği, üretici/doğrulayıcı ayrımı |
| `v3/docs/V3-MIMARI.md` | var, okundu | §7 test matrisi, §4 sağlık/kanıt şeması, §5 determinizm ilkesi |
| `v3/docs/PULSAR3-CONTRACT.md` | var, okundu | komut yüzeyi, adım adları, exit kodları, tazelik varsayılanı |
| `v3/docs/HARNESS-JVM.md` | var, okundu | senaryo kimlikleri, `metrics.*` ve 30–70 sn bütçe bu belgeyle eşlendi |
| `v3/docs/HARNESS-DEVICE.md` | var, okundu | cihaz satırları, `evidence` bloğu ve 90 sn bütçe bu belgeyle eşlendi |
| V3 harness tasarımı (rol 08/09) | var | JVM/ADB kanıt alanları artık sözleşmede; eşleme §2.1 |

Bu belgedeki **"ölçülen"** sütunundaki her sayı `PARADOX-BEHAVIOR.md` içinde yazılı canlı
ölçümdür. **"Eşik"** ve **"tasarım kararı"** etiketli değerler bu belgenin kararıdır; ölçüm
gibi sunulmaz.

## 1. İlkeler

1. **Üretici doğrulayıcı olamaz.** Aynı senaryonun kodu/kanıtı rol 02/03/04/07/08/09'dan gelir;
   PASS'ı rol 13 verir. Rol 13 kod yazmaz, düzeltmez, commit etmez.
2. **Beyan kanıt değildir.** "Çalıştı", "200 döndü", "N kayıt" cümlesi kanıt sayılmaz.
   Kanıt = ham stdout/stderr dosyası + sha256 + komut satırı + UTC zaman + pin kümesi.
3. **PASS için iki bağımsız kaynak.** En az biri V3 JVM harness çıktısı (rol 08 sözleşmesi),
   diğeri bağımsız HTTP/byte ölçümü (curl başlık+gövde, dosya boyutu, imza kontrolü).
   İkisi çelişirse kanıt geçerlidir, rapor reddedilir ve çelişki raporlanır.
4. **Ölçülemeyen = INCONCLUSIVE.** Erişilemeyen uç PASS değil BLOCKED'dır. Sessizce geçilmez.
5. **Negatif kontrol zorunlu.** Kapının her zaman yeşil yanmadığını kanıtlayan en az bir
   "canary" senaryosu (Q1) her koşuda FAIL üretmek zorundadır.
6. **Canlı site bit-deterministik değildir.** Determinizm kapısı yalnız veri boru hattına
   (ingest/merge/build, `dataset_sha`) uygulanır; canlı sayaçlar eşik + kayıt ile denetlenir.

## 2. Senaryo × kanıt matrisi

Sütunlar: **ID** | Alt adım | Senaryo | Koşucu | Ham kanıt | Eşik | Üreten | Doğrulayan.
Senaryo kümesi tekildir: `home.popular, home.latest, home.scroll, search.query,
search.filters, manga.cover, manga.chapters, reader.pages, reader.images,
mirror.fallback, cloudflare`. Eski `list.cards`, `manga.detail`, `reader.locked`,
`reader.payload`, `chapter-key.challenge`, `crypto.aes`, `image.decode` adları ayrı ID
değildir; ilgili senaryonun **alt adımıdır**. Eşik ayrıntısı §3'te.

| ID | Alt adım | Senaryo | Koşucu | Ham kanıt | Eşik (özet) | Üreten | Doğrulayan |
|---|---|---|---|---|---|---|---|
| `home.popular` | — | popüler 1. sayfa | `pulsar3 probe` / JVM | `evidence.items`, `evidence.unique_urls` | `items` ≥ 20; `unique_urls/items` = 1.0; HTTP 200; başlık dolu | 02/03 | 13 |
| `home.latest` | — | güncel 1. sayfa | aynı | aynı | `items` ≥ 20; popüler ile aynı küme → normal WARN, strict FAIL | 02/03 | 13 |
| `home.scroll` | — | 2. sayfa / infinite | aynı | `evidence.items`, `evidence.unique_urls` (sayfa 1'de olmayan) | `unique_urls/items` ≥ 0.5; `items` ≥ 1 | 02/03 | 13 |
| `home.popular` | `list.cards` | kart şekli | `pulsar3 probe` | `evidence.items` + kart taraması | tekrar 0; rozet başlığı 0; kart↔detay ≥ 4/6 (tasarım) | 02/03 | 13 |
| `search.query` | — | arama | `pulsar3 probe` | `evidence.items`; JSON dizi `title,url,thumb,post_type` | ≥ 1 sonuç; hepsi `post_type=="manga"`; 4 alan dolu | 02/03 | 13 |
| `search.filters` | — | filtre | `pulsar3 probe` | `evidence.items`; filtreli istek | filtreli küme ≠ filtresiz küme; ≥ 1 | 05 | 13 |
| `manga.cover` | `manga.detail` | detay + kapak | `pulsar3 probe` | `evidence.image.*`; detay HTML | başlık/h1 dolu; `postid-<id>` var; kapak 200 `image/*`, `image.bytes` ≥ 5.000 | 02/04 | 13 |
| `manga.chapters` | `chapters.page1` | ilk sayfa | `pulsar3 probe` | `evidence.chapters`; `items[]`, `total_pages`, `current_page` | ≥ 1; `items` snake_case; slug tekil; sayı alanı sayısal | 02 | 13 |
| `manga.chapters` | `chapters.pagination` | sayfalama | `pulsar3 probe` | `evidence.chapters` + sayfa toplamı | `current_page` artar; toplam = Σ sayfa; son sayfa < per_page | 02 | 13 |
| `reader.pages` | `reader.locked` | kilitli bölüm (negatif) | `pulsar3 probe` | `evidence.pages` = 0 + HTML | `div.lock-card` var VE `pages` = 0 | 02 | 13 |
| `reader.pages` | `reader.payload` | şifreli payload | `pulsar3 probe` | base64 çözümü; `InitMangaEncryptedChapter` | `v,mode,cid,e,g,iv,ciphertext` var; base64 geçerli | 02 | 13 |
| `reader.pages` | `chapter-key.challenge` | iki adımlı anahtar | `pulsar3 probe` | 3 yanıt gövdesi (400/403/200) | 403 + `data.token` → 200 + 64 hex; 400 → FAIL | 02 | 13 |
| `reader.pages` | `crypto.aes` | AES çözümü | `pulsar3 probe` | key/IV/ciphertext; çözüm çıktısı | key 64 hex, IV 32 hex; PKCS7 hatasız | 04 | 13 |
| `reader.pages` | — (ana) | okuyucu sayfaları | `pulsar3 probe` | `evidence.pages`; `canvas[data-enc]` | ≥ 1; tümü `http(s)`; HTML oranı 0 | 02/04 | 13 |
| `reader.images` | `image.decode` | canvas decode | `pulsar3 probe` | `evidence.image.magic` | URL ↔ `data-enc` birebir; magic webp/jpeg/png/avif | 04 | 13 |
| `reader.images` | — (ana) | görsel indirme | `pulsar3 probe` | `evidence.image.{bytes,type,magic,sha256}` | 200/206; `image/*`; `image.bytes` ≥ 10.240; `text/html` 0 | 04 | 13 |
| `mirror.fallback` | — | yedek host | `pulsar3 probe` | `evidence.items`, `evidence.unique_urls` | yedek ≥ `home.popular` eşiği; iki adım kayıtlı | 03 | 13 |
| `cloudflare` | — | CF challenge | ADB | cihaz log + `cf_clearance` bayrağı | cihazda 200; JVM'de **N/A**, PASS değil | 09 | 13 |
| küme dışı: `dataset.ingest` | — | veri boru hattı | Rust `pulsar3` | `dataset_sha`, snapshot, `diff` | aynı girdi → aynı sha; diff boş/açıklamalı | 05/07 | 13 |
| küme dışı: `build.flavor` | — | paketleme | Rust `pulsar3` | 4 flavor artifact + imza | 4/4; versionCode tek; imza aynı | 07/10 | 13 |
| küme dışı: `Q1 canary` | — | negatif canary | CI (11) | bilerek bozuk fixture (HTML sayfa listesi) | FAIL beklenir; PASS → kapı reddedilir | 08 | 13 |

### 2.1 Tek kanıt şeması ve harness eşlemesi

Kapı yalnız `evidence` bloğunu okur. Ölçülmeyen alan yazılmaz; `0` ile `yok` ayrılır.

```
evidence {
  items: int,          # sayılan kart/sonuç
  unique_urls: int,    # tekil URL; home.scroll'da sayfa 1'de olmayan yeni URL
  chapters: int,       # bölüm sayısı
  pages: int,          # okuyucu sayfası
  image: { bytes: int, type: string, magic: string, sha256: string }
}
```

| Kanıt alanı | JVM harness kaynağı (`HARNESS-JVM` §4) | Cihaz probe kaynağı (`HARNESS-DEVICE` §7) | Anlam |
|---|---|---|---|
| `evidence.items` | `scenarios[].metrics.items` | senaryo satırı `evidence.items` | kart/sonuç sayısı |
| `evidence.unique_urls` | `metrics.unique_urls`; `home.scroll` için `page2 − page1` | `evidence.unique_urls` | tekil / yeni URL |
| `evidence.chapters` | `metrics.total_items` | `evidence.chapters` | bölüm sayısı |
| `evidence.pages` | `metrics.pages` | `evidence.pages` | sayfa sayısı |
| `evidence.image.bytes` | `metrics.per_image.bytes` / `http[].bytes` | `samples[].bytes` | indirilen bayt |
| `evidence.image.type` | `metrics.per_image.type` / `http[].content_type` | `samples[].content_type` | MIME |
| `evidence.image.magic` | `metrics.per_image.magic` | `samples[].magic` | ilk 16 bayt imza |
| `evidence.image.sha256` | `metrics.per_image.sha256` | `samples[].sha256` | gövde özeti |

Harness'ın ham `metrics.*`, `http[]`, `counts`, `samples` alanları silinmez; `evidence`
bunların kapı görünümüdür. İki kaynak çelişirse ham kanıt geçerlidir (R-01).

## 3. Geçme eşikleri

### 3.1 Sayı

| Ölçüm | Ölçülen (kanıt) | Eşik | Gerekçe |
|---|---|---|---|
| Popüler kart | 44 (PARADOX §1) | ≥ 20 | sayfa yapısı değişimine tolerans, boş liste hariç |
| Güncel kart | 44 (PARADOX §1) | ≥ 20 | aynı gerekçe; popüler ile aynı küme → normal WARN, strict FAIL |
| Sayfa 2 yeni URL | 33, farklı slug (PARADOX §1) | `unique_urls/items` ≥ 0.5 | sayfa 1 ile kesişim baskınsa seçici/parametre hatası |
| Arama sayfası | 10/kayıt (PARADOX §2) | ≥ 1, alan 4/4 | boş arama = FAIL |
| Bölüm sayfası | 50/kayıt (PARADOX §4) | ≥ 1, ≤ per_page | per_page sunucu sözleşmesi |
| Okuyucu sayfası | 11 (PARADOX §7) | ≥ 1, benzersiz | sıfır = çözüm kırık |
| Tekrar kart | `evidence.items` tekrar taraması (QA tasarımı) | 0 | tekrar = seçici hatası |
| Eşleşme (kart↔detay) | `evidence.items` ↔ detay (QA tasarımı) | ≥ 4/6 | tek istisna site verisi olabilir |

### 3.2 Content-type / gövde

| Varlık | Kabul | Ret |
|---|---|---|
| Sayfa listesi | URL `http(s)` ve görsel | HTTP 200 + `text/html` (probe sayfa-gövde denetimi: HTML oranı 0) |
| Görsel | `image/webp`, `image/jpeg`, `image/png`, `image/avif` | `text/html`, `application/json`, boş gövde |
| API (liste/arama/bölüm) | `application/json`, gövde JSON | HTML hata sayfası, CF challenge gövdesi |
| Anahtar yanıtı | `{"key":"<64 hex>","e":<sayı>}` | 400 `imc_bad_request`, 403 tek başına |
| Kapak | `image/*` | placeholder/1x1, `text/html` |

### 3.3 Boyut

| Varlık | Ölçülen | Eşik | Not |
|---|---|---|---|
| Okuyucu görseli | 1.184.168 bayt, 1920x1080 (PARADOX §7) | ≥ 10.240 bayt | boş/placeholder ayıklama; üst sınır yok |
| Kapak | — (ölçülmedi) | ≥ 5.000 bayt | 1x1 tracking pixel reddi |
| Liste HTML | 415–500 KB (PARADOX §1) | ≥ 20 KB | boş/kesik yanıt reddi |
| Bölüm JSON | 10 KB mertebesi (kanıt dosyası) | ≥ 200 bayt | boş `items` reddi |

Boyut eşiği tek başına PASS sebebi değildir; content-type ve sayı ile birlikte aranır.

### 3.4 Süre

| Kural | Değer | Kaynak |
|---|---|---|
| **İstek** zaman aşımı | 15 sn | `PULSAR3-CONTRACT` §5 `--timeout-ms` varsayılanı (tasarım) |
| **Senaryo bütçesi** (JVM) | 30–70 sn | `HARNESS-JVM` §3 tablosu |
| **Senaryo bütçesi** (cihaz) | 90 sn | `HARNESS-DEVICE` §4.2 |
| CF insan beklemesi | 120 sn (bütçe dışı) | `HARNESS-DEVICE` §5.2 |
| `health.checked_at` tazeliği | 168 saat | `PULSAR3-CONTRACT` §8 `--max-age-hours` varsayılanı (tasarım) |
| Challenge ikinci deneme aralığı | ~500 ms | PARADOX §6 (ölçülen davranış) |
| Matris koşusu üst sınırı | 30 dk (tasarım) | aşarsa FAIL değil INCONCLUSIVE + süre notu |
| Kanıt paketi arşivi | pin commit'ten sonra, ≤ 30 gün (tasarım) | eski kanıt STALE sayılır |

## 4. Doğrulayıcı ajan kuralları (rol 13)

**Yetki**
- Yalnız **okur** ve **komut çalıştırır**. Yazma hakkı tek yer: `/.work/v3/qa/<UTC>/`.
- Kaynak ağacı yalnız `v3/**`; başka ağaçtan kod/veri alınmaz.
- Commit, push, deploy, imza, sürüm değişikliği yok. Üretici dosyası düzeltilmez.
- Agent aracına `model` parametresi verilmez; model ayarlarına dokunulmaz.

**Kanıt toplama**
1. Komutu **kendisi** çalıştırır; üreticinin çıktısını kopyalamaz.
2. `stdout` ve `stderr` ayrı dosyaya yazılır; ikisinin de sha256'sı manifest'e girer.
3. Her PASS için ikinci kaynak: `curl -sS -D <hdr> -o <body> -w '%{http_code} %{content_type} %{size_download}'`
   veya indirilen dosyada `file`/imza baytları.
4. Sayıları **alan adıyla** okur (`evidence.items`, `evidence.unique_urls`,
   `evidence.chapters`, `evidence.pages`, `evidence.image`); tahmin/ortalama yazmaz.
5. Örneklem sabittir: ilk, orta, son. Rastgelelik yoksa seed kaydedilir.
6. Erişim yoksa `BLOCKED` yazar; "muhtemelen çalışır" yazmaz.

**Yasak**
- Üreticiyle aynı oturumda PASS vermek.
- Kendi ürettiği fixture'ı doğrulamak. Q1 fixture'ı rol 08'indir; 13 onu yalnız denetler,
  kapıyı CI (11) çalıştırır.
- Eksik alanı varsayılanla doldurmak; `0` ile `yok` farkını silmek.
- Rapora ölçülmemiş süre/çağrı sayısı yazmak.

## 5. Reddetme nedenleri (sahte "geçti" engeli)

| Kod | Ad | Tetikleyici | Doğrulayıcının yaptığı |
|---|---|---|---|
| R-01 | Beyan kanıtı | Yalnız cümle var, dosya yok | RED, kanıt iste |
| R-02 | Hash uyuşmaz | manifest sha256 ≠ dosya | RED, paket geçersiz |
| R-03 | Eksik alan | Raporda `evidence.items/chapters/pages` yok | RED |
| R-04 | Varsayılan uydurma | Boş değer 0 sayılmış | RED |
| R-05 | HTML sayfa | `evidence.pages` gövdesi `text/html` | FAIL (sayı > 0 olsa bile) |
| R-06 | SAME sayfalama | `home.scroll` `unique_urls/items` < 0.5 | FAIL |
| R-07 | Tekrar kart | liste kanıtında tekrar URL > 0 | FAIL |
| R-08 | Rozet/manü link | kart sayımına rozet/menü bağlantısı girmiş | FAIL / incele |
| R-09 | Kart↔detay farklı | eşleşme < 4/6 | FAIL |
| R-10 | Görsel açılmıyor | `evidence.image.type` `image/*` değil veya gövde `text/html` | FAIL |
| R-11 | Küçük/placeholder | boyut < eşik | FAIL |
| R-12 | Kilit atlanmış | kilitli bölümde sayfa listesi dolu | FAIL (lisans/içerik ihlali) |
| R-13 | Challenge atlanmış | 403 alınmadan 200 anahtar | FAIL (akış taklit) |
| R-14 | Yanlış anahtar | key ≠ 64 hex / IV ≠ 32 hex | FAIL |
| R-15 | AES hatası | PKCS7/decrypt istisnası | FAIL |
| R-16 | CF örtüsü | JVM'de CF varken yedek curl ile "geçti" denmiş | INCONCLUSIVE; cihaz kanıtı iste |
| R-17 | Eski kanıt | zaman yok veya pin'den önce | STALE, yeniden koş |
| R-18 | Üretici=doğrulayıcı | aynı ajan/oturum | RED, bağımsız koşu |
| R-19 | Determinizm kırık | iki ingest farklı `dataset_sha` | FAIL |
| R-20 | Kapı hep yeşil | Q1 canary PASS döndü | Matris geçersiz; kapı onarılana dek hiçbir PASS sayılmaz |

R-05…R-15 otomatik okunur; insan yorumu gerektiren tek durum R-08'dir ve o da FAIL'e çekilir.

## 6. Rapor formatı

### 6.1 Kanıt kaydı (satır başına bir senaryo, NDJSON)

```json
{"scenario":"home.popular","verdict":"PASS","runner":"pulsar3-probe",
 "command":"v3/tools/target/debug/pulsar3 probe --source-key 'paradoxscans|tr|manga' --steps list --out v3/data/probe/2026-12-03T10-15-00Z.json",
 "raw":"qa/2026-12-03T101500Z/home.popular.probe.json","sha256":"<64 hex>","exit":0,
 "evidence":{"items":44,"unique_urls":44},
 "metrics":{"http":200,"content_type":"text/html"},
 "pins":{"repo_commit":"<sha>","pulsar3_sha256":"<64 hex>","dataset_sha":"<sha>",
         "keiyoushi_commit":"<sha>","jdk":"<sürüm>"},
 "checked_for":["R-01","R-03","R-05","R-07"],"ts":"2026-12-03T10:15:00Z"}
```

`verdict` ∈ `PASS | FAIL | INCONCLUSIVE | BLOCKED | STALE`. Başka değer yok.
`metrics` yalnız gerçekten okunan alanları taşır; okunmayan alan hiç yazılmaz.
`probe` çıkış kodu 0 = gerekli tüm adımlar geçti, 4 = en az bir adım başarısız
(`PULSAR3-CONTRACT` §5).

### 6.2 İnsan raporu (en fazla 8 satır, koşu başına)

```
KOŞU <UTC> | pin <repo_commit kısa> | apk <sha256 kısa>
PASS <n> FAIL <n> INCONCLUSIVE <n> BLOCKED <n> STALE <n>
FAIL: <ID:R-kod> ... (yoksa "yok")
INCONCLUSIVE: <ID:neden> ... (yoksa "yok")
KANIT: .work/v3/qa/<UTC>/manifest.json (sha256 <kısa>)
KAPI: Q1 canary <FAIL beklenen/PASS> | sonuç <geçerli/geçersiz>
NOT: <tek satır; yoksa "yok">
```

Kural: FAIL/INCONCLUSIVE listesi boş değilse "yayına hazır" cümlesi yazılmaz.

## 7. Tekrar üretilebilirlik

**Pin kümesi (her koşuda zorunlu)**

| Pin | Kaynak | Doğrulama |
|---|---|---|
| Repo commit + dirty bayrağı | `git rev-parse HEAD`, `git status --porcelain` | dirty ise raporda işaretlenir |
| Keiyoushi commit | `.work/v3/keiyoushi-commit.txt` | dosyadaki değer; HEAD ile karşılaştırılır |
| `pulsar3` ikilisi sha256 | `sha256sum v3/tools/target/debug/pulsar3` (tasarım) | koşudan önce sabitlenir |
| APK sha256 | `build` çıktısı (tasarım) | yalnız `build.flavor` satırında |
| JVM harness classpath sha256 | rol 08 sözleşmesi | pinlenemezse motor satırları BLOCKED |
| JDK sürümü | `java -version` | JVM harness koşucusunun JDK'sı (rol 08) |
| Dataset | `v3/data/snapshots/<UTC>.json` + `dataset_sha` | iki koşu aynı sha |
| Env | probe/harness değişkenleri | manifest'e tam liste (rol 08/09 sözleşmesi) |

**Determinizm kapıları**
- `dataset.ingest`: aynı girdi iki kez → aynı `dataset_sha` (`V3-MIMARI` §5). Fark → R-19.
- `build.flavor`: aynı pin, aynı artifact özeti; sürüm/ikon değişimi ayrı FAIL.
- Canlı site senaryoları: sayı eşitliği değil **eşik + kayıt** aranır; iki koşu arası sapma
  raporda `drift` olarak yazılır, eşik altına düşmedikçe FAIL değildir.

**Dizin düzeni (append-only)**
```
.work/v3/qa/<UTC>/
  manifest.json      # komut → exit → sha256 → süre
  <ID>.stdout
  <ID>.stderr
  <ID>.headers
  <ID>.body          # boyut sınırı aşılırsa yalnız sha256 + ilk 4 KB
  report.ndjson
  report.txt         # §6.2
```
Mevcut bir koşu dizini ezilmez; düzeltme yeni `<UTC>` açar. Böylece "önce kırmızıydı"
iddiası da kanıtlanabilir kalır.

## 8. Sahiplik ve akış

| Aşama | Kim | Çıktı |
|---|---|---|
| Senaryo kodunu/fixture'ı yaz | 02/03/04/05/07/08/09 | kod + kendi `.work/v3/team/<slot>/` kaydı |
| Bağımsız koşu | 13 | `qa/<UTC>/` kanıt paketi, §6.2 rapor |
| Kapı | 11 (CI) | manifest + Q1 canary; FAIL'de merge kapalı |
| Yayın kararı | kullanıcı | yalnız PASS/FAIL tablosu önünde |

FAIL dönerse kanıt paketi **reddetme koduyla** üretici role gider; üretici düzeltir, 13 yeniden
koşar. 13 hiçbir koşulda düzeltmeyi kendisi yapmaz (R-18'in ters yönü de yasak).

## 9. Açık uçlar

1. `HARNESS-JVM.md` ve `HARNESS-DEVICE.md` mevcut; ID, kanıt şeması ve eşikler §2/§2.1/§3'te
   eşlendi. Harness sözleşmesi sonradan değişirse önce bu belge güncellenir, sonra koşu yapılır.
2. `cloudflare` cihazda ölçülür; JVM'de N/A'dır ve PASS sayılmaz (R-16). Cihaz yoksa BLOCKED.
3. Kapak boyutu ve detay HTML boyutu bu repoda ölçülmedi; §3.3'teki eşikler tasarım kararıdır.
4. Q1 canary fixture'ı henüz yok; fixture rol 08'e aittir, doğrulaması 13, kapısı 11'dir.
   Yazılana dek matris "sahte geçti engeli" tam sayılmaz.
5. `PULSAR3-CONTRACT.md` var; ancak `probe`, `ingest`, `merge`, `verify`, `build`, `diff`,
   `publish` bugün stub (exit 3). Bu belgedeki komutlar tasarım düzeyindedir; uygulanınca
   bayrak/exit davranışı sözleşmeden doğrulanır.

## 10. Çelişki giderme (13d)

Önceki sürüm ile bu sürüm arasındaki kapatılan çelişkiler:

| Eski | Yeni |
|---|---|
| §0/§9: `HARNESS-JVM.md` / `HARNESS-DEVICE.md` **yok** | İkisi de var; §0 ve §9 düzeltildi |
| Ayrı ID'ler: `list.cards`, `manga.detail`, `reader.locked`, `reader.payload`, `chapter-key.challenge`, `crypto.aes`, `image.decode`, `dataset.ingest`, `build.flavor` | 11 kanonik senaryo + “alt adım” etiketi; boru hattı satırları “küme dışı” |
| `home.scroll2` (cihaz) | `home.scroll` |
| `evidence.list/chapters/pages`, `metrics.*`, `counts/samples` karışık | Tek `evidence.{items,unique_urls,chapters,pages,image{...}}` + §2.1 eşleme |
| Popüler eşiği ≥20, profil `min_items` 40 | Her ikisi de 20 |
| Kapak 5.000 B / görsel 10.240 B, JVM 1.024 B | 5.000 B / 10.240 B |
| `home.scroll` “3/3 kart farklı” | `unique_urls/items` ≥ 0.5 |
| L2 aynı küme → FAIL (JVM'de WARN) | normal WARN, strict FAIL |
| “Tek adım 15 sn” (istek ile senaryo karışık) | İstek 15 sn; senaryo bütçesi JVM 30–70 sn, cihaz 90 sn |
| Q1 canary “üreten 13” | Üreten 08, doğrulayan 13, kapı 11 |

## 11. Bağımsızlık kontrolü

Bu belge yalnız V3 tasarım kararlarını taşır; başka bir ağaçtan değer veya komut alınmadı.
Kontrol komutu:

```bash
grep -nE "pulsar[-]v2|tools[/]harness|Harness[.]java|TlsFragment[i]ng|Pulsar[S]ource" \
  v3/docs/QA-MATRIX.md v3/docs/HARNESS-JVM.md v3/docs/HARNESS-DEVICE.md
```

Beklenen çıktı: **boş**. Desen, bu satırın kendisini eşlememesi için karakter sınıfıyla
yazıldı; düz metin aramada da eşleşmez. Herhangi bir satır dönerse belge bu kontrolü geçmez.
