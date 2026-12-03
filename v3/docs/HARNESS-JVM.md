# HARNESS-JVM — V3 JVM test koşucusu

Rol: 08 JVM Harness. Girdi: `v3/docs/PARADOX-BEHAVIOR.md`, `v3/docs/V3-MIMARI.md`,
`v3/team/ROLES.md`, `v3/data/engines.json`.
Ölçüm/kanıt dosyaları: `.work/v3/harness/<run_id>/`.

> **Bağımlılık notu:** Bu belge yazılırken `v3/docs/ENGINE-CONTRACT.md` **yoktu** (slot 01 henüz
> teslim etmemiş). Aşağıdaki `SourceEngine`/`EngineFactory` yüzeyi **varsayımdır**; slot 01
> sözleşmeyi yazınca yalnız `HarnessEngineAdapter.kt` uyarlanır. Sözleşmedeki metot adları
> farklıysa senaryo kimlikleri ve kanıt şeması değişmez.

## 0. Amaç ve sınır

- V3 motorlarını (Kotlin/JVM) **doğrudan** koşar; Mihon eklentisi, APK veya cihaz yok.
- Amaç hızlı kapı: "site hâlâ okunuyor mu, motor sözleşmeyi tutuyor mu".
- Kapsam dışı: Cloudflare/WebView çözümü (cihaz probe'u, slot 09), paketleme, UI.
- Ağ gerçek; ama `--record/--replay` ile deterministik tekrar mümkün.
- Kanıtsız "geçti" yok: her senaryo JSON'a assertion bazında yazar; kapı yalnız kanıt
  dosyasından karar verir.

## 1. Koşucu mimarisi

### 1.1 Karar: ayrı `main`, JUnit değil

`:harness` ayrı Gradle modülü (`kotlin("jvm")` + `application`), giriş
`pulsar.harness.MainKt`. JUnit5 yalnız *(opsiyonel)* ince bir `HarnessSelfTest` için
kullanılır; senaryolar JUnit'e bağlanmaz. Gerekçe:

| Gereksinim | JUnit | Ayrı main |
|---|---|---|
| Senaryo seçimi (`--scenarios`) | etiket/filtre dolaylı | doğrudan CLI |
| Senaryo başına timeout + retry | kural dışı, kırılgan | `ExecutorService` + `Future.get(timeout)` |
| JSON kanıt (assertion bazında) | rapora gömülür | birinci sınıf çıktı |
| Tek senaryo çökse de diğerleri koşsun | yeniden dene/ignore gerekir | try/catch, `ERROR` durumu |
| Ağ/ortam hatasını ayırma | assertion ile karışır | `error.kind` alanı |
| CI kapısı | XML rapor ayrıştırma | `exit code` + `gate` komutu |

Gradle yalnız bağımlılık çözümü ve paketleme için kullanılır; test mantığı Gradle'a
gömülmez. `check` görevine ağ gerektirmeyen `:harness:selfTest` bağlanır, canlı matris
`harnessRun` görevidir (CI'da ayrı adım).

```
v3/harness/
├── build.gradle.kts            // application, JDK 17, kotlin("jvm")
└── src/main/kotlin/pulsar/harness/
    ├── Main.kt                 // run | gate | list | record | replay
    ├── Cli.kt                  // arg ayrıştırma, exit kodları
    ├── ScenarioRegistry.kt     // id -> Scenario
    ├── scenarios/*.kt          // 10 senaryo, her biri izole
    ├── engine/HarnessEngineAdapter.kt  // SourceEngine SPI köprüsü
    ├── platform/JvmPlatform.kt // sahte Mihon bağlamı (§2)
    ├── evidence/Evidence.kt    // şema, redaksiyon, kanonik hash
    ├── http/Recorder.kt        // record/replay, fixture
    └── gate/Gate.kt            // eşik değerlendirme (§5)
```

Modül bağımlılığı: `harness` → `:engine-core` (normal `implementation`, Android değil).
Motorlar `ServiceLoader<EngineFactory>` ile bulunur; jar içinde
`META-INF/services/pulsar.engine.EngineFactory`. Birden çok motor aynı JVM'de koşabilir;
her senaryo yeni bir engine örneği ve yeni `JvmPlatform` alır (durum sızmasın).

### 1.2 CLI sözleşmesi

```
harness run    --source <source_key|slug> --engine <id> [--scenarios a,b,...]
               [--base-url <url>] [--profile <ad>] [--level smoke|normal|strict]
               [--out <dir>] [--record <dir> | --replay <dir>] [--json-only]
harness gate   --evidence <run.json> [--level ...]
harness list   [--engine <id>]
```

- `--scenarios` verilmezse `normal` seviyesinin tamamı koşar.
- `--profile` yoksa `v3/data/harness/profiles/<source>.json` aranır; yoksa `default`.
- `--base-url` veri satırındaki `base_url`'i geçersiz kılar (mirror denemesi için).
- Varsayılan çıktı: `.work/v3/harness/<UTC-run-id>/evidence.json`.
- `--json-only`: stdout'a yalnız tek satır özet (`{"gate":"PASS",...}`), loglar stderr.

**Exit kodları:** `0` PASS · `1` hard FAIL · `2` kullanım hatası · `3` ortam/sözleşme
hatası (engine bulunamadı, sınıf yüklenemedi) · `4` tüm senaryolar SKIP.
`gate` alt komutu aynı kodları döner; CI (slot 11) yalnız bu kodu okur.

### 1.3 Koşu akışı

1. `engines.json` + kaynak satırından (`sources.json`, yoksa `--base-url`) config üret.
2. `EngineFactory.create(config, platform)`; kurulum hatası → `ERROR kind=CONTRACT`.
3. Senaryoları **sırayla** koş (paralel değil: site yükü ve kanıt sırası deterministik).
4. Her senaryo: `timeout` içinde çalışır, `NETWORK/TIMEOUT` için en çok 2 deneme
   (backoff 2 s, 5 s); `PARSE/CONTRACT` denemez.
5. Kanıt yaz, `gate` değerlendir, exit kodu dön.

## 2. Android bağımlılıklarını JVM'de karşılama

### 2.1 Temel kural

`engine/**` **saf JVM Kotlin** olmalı: `android.*` importu yasak. Android'e değen her şey
`:extension` adaptöründe kalır. Harness bu yüzden Android SDK/Robolectric yüklemez.
Saf JVM kütüphaneleri olduğu gibi çalışır:

| Kütüphane | JVM durumu | Not |
|---|---|---|
| OkHttp 4/5 | çalışır | okio saf JVM; TLS parçalama `SSLSocketFactory` ile mümkün |
| Jsoup | çalışır | HTML ayrıştırma burada |
| kotlinx.coroutines | çalışır | `runBlocking` ile senaryo sınırı |
| kotlinx.serialization | çalışır | JSON için tercih edilen yol |
| `javax.crypto` AES/CBC | çalışır | JDK 17'de sınırsız güç varsayılan |
| `org.json` | kısmen | Android'inki farklı sürüm; JVM'de `org.json:json` eklenir, motor tercihen kullanmaz |
| `java.util.Base64` | çalışır | `android.util.Base64` **kullanılmaz** |

### 2.2 Sahte Mihon bağlamı: `EnginePlatform`

Motor, Android tiplerini doğrudan görmez; dar bir arayüz görür. Uygulamada
`AndroidPlatform`, harness'ta `JvmPlatform`.

```kotlin
interface EnginePlatform {
    fun prefs(name: String): KeyValueStore          // SharedPreferences yerine
    fun cookies(): MutableMap<String, String>       // CookieManager yerine
    val userAgent: String
    fun nowMs(): Long
    fun log(tag: String, msg: String, t: Throwable? = null)
    fun webViewChallenge(url: String): Boolean      // JVM'de false; cihaz probe'u
}
```

`JvmPlatform`: `prefs` = `ConcurrentHashMap` (koşu dizinine isteğe bağlı yazılır),
`cookies` = bellek içi, `webViewChallenge` = `false`, `log` = stderr.
Harness ayrıca `harness-stubs` modülünde şu Android sınıflarının **güvenlik ağı**
stub'larını sağlar (gerçek import kalırsa `NoClassDefFoundError` yerine anlamlı hata):

| Android tipi | JVM karşılığı |
|---|---|
| `android.util.Log` | stderr'e `TAG: msg` |
| `android.content.SharedPreferences` | `MapSharedPreferences` (`getString`, `edit().putString().apply()`) |
| `android.os.Build.VERSION.SDK_INT` | `34` sabiti (yalnız kütüphane dallanması için) |
| `android.text.Html` | Jsoup `htmlToPlainText` |
| `android.webkit.CookieManager` | `JvmPlatform.cookies()` |
| `android.webkit.WebView` | stub; çağrılırsa `UnsupportedOperationException("jvm: device-only")` |

Stub'lar `harness` runtime classpath'inde; üretim derlemesine **girmez** (`harness-stubs`
yalnız harness bağımlılığı). Robolectric reddedildi: Android runtime indirir, yavaştır ve
motorun Android'e sızdığını gizler; ileride yalnız adaptör testinde düşünülebilir.

### 2.3 JVM'de koşamayanlar

- Cloudflare/WebView doğrulaması: senaryo `cloudflare` bu koşucuda **yok**; istenirse
  `SKIP reason=jvm_unsupported`, sahibi cihaz probe'u.
- Görsel boyut ölçümü: WebP/AVIF için ImageIO eklentisi yok; harness **magic byte +
  boyut + content-type** doğrular, çözünürlüğü yalnız payload veriyorsa kaydeder.
- Windows `--ssl-no-revoke` curl kavramı OkHttp'te yok; sertifika toleransı
  `NetworkProfile` içinde ayrı ele alınır (slot 03).

## 3. Senaryo matrisi

Ortak ön koşul: engine hazır, `base_url` erişilebilir, `--profile` yüklü.
`lock_type != "none" && !is_purchased` kilitli kabul edilir (PARADOX-BEHAVIOR §4).

| # | id | Motor çağrısı | Zorunlu doğrulama | Kanıt alanları | Senaryo bütçesi |
|---|---|---|---|---|---|
| 1 | `home.popular` | `popular(1)` | HTTP 200, öğe ≥ profil (Paradox 20), başlık boş değil, URL mutlak, URL tekil, kapak alanı dolu | `items`, `unique_urls`, `title_coverage`, `sample[3]` | 30 s |
| 2 | `home.latest` | `latest(1)` | aynı + `latest` ile `popular` slug kümesi aynıysa normal WARN, strict FAIL | `items`, `overlap_with_popular` | 30 s |
| 3 | `home.scroll` | `latest(2)` (veya `popular(2)`) | sayfa 2 öğe ≥1, yeni URL oranı ≥0.5, sayfa1 ile tamamen aynı değil | `items`, `new_url_ratio`, `page1_items` | 30 s |
| 4 | `search.query` | `search(q,1)` | HTTP 200, sonuç ≥1, `post_type=="manga"` dışı 0, başlık/URL dolu | `query`, `items`, `non_manga` | 30 s |
| 5 | `search.filters` | `filters()` + filtreli `search` | yetenek varsa filtre listesi>0; filtre uygulanınca 200 ve öğe≥0; sonuç kümesi kaydedilir | `filters[]`, `applied`, `items_before/after` | 30 s |
| 6 | `manga.cover` | `details(list[0].url)` → `image(cover)` | detay 200; kapak URL mutlak; GET 200; `content-type: image/*`; bayt ≥5000; magic byte geçerli | `detail_url`, `cover_url`, `http`, `bytes`, `magic` | 35 s |
| 7 | `manga.chapters` | `details` → `chapters(id,1..last)` | öğe ≥1, slug tekil, numara ayrıştırılabilir, sıra tutarlı (artan/azalan), son sayfa boş değil | `pages_fetched`, `total_items`, `unique_slugs`, `order`, `locked_count` | 45 s |
| 8 | `reader.pages` | `pages(ücretsiz bölüm)` | sayfa ≥1, URL tekil ve mutlak; **ayrıca** kilitli bölümde `ChapterReadResult.Locked` döner, sayfa istenmez (`pages=0`, `locked=true` kanıt alanı) | `chapter_url`, `pages`, `locked_probe` | 50 s |
| 9 | `reader.images` | ilk 3 + son 1 sayfa → `image(url)` | her görsel 200, `image/*`, ≥10240 bayt, magic geçerli, gövdeler tekil | `sampled`, `per_image{bytes,type,magic,sha256}` | 70 s |
| 10 | `mirror.fallback` | alternatif hostta `popular(1)` | en az bir host 200 + öğe ≥1; her host kodu/süresi kaydedilir | `hosts[]{url,http,ms,items}`, `winner` | 60 s |

Süre kuralı: **istek** zaman aşımı 15 sn (`--timeout-ms`); tablodaki değer **senaryo
bütçesidir** (30–70 sn). İkisi aynı terim değildir; raporda ayrı yazılır.

Kurallar:

- `search.filters` yeteneği yoksa (`capabilities` içinde `filters` yok) → `SKIP
  reason=capability_absent`, FAIL değil.
- `reader.images` ücretsiz bölüm bulunamazsa → `SKIP reason=no_free_chapter`.
- `mirror` tek host varsa `SKIP reason=no_alternate_host`; en az 2 host'ta koşar.
- `home.scroll` sayfalama modu motordan gelir (`page|cursor|infinite`); `infinite` ise
  `latest(null)` + cursor ile 2. sayfa istenir, kanıta `pagination=infinite` yazılır.
- Her senaryo `attempts` ve `http[]` (method, url, status, bytes, ms, content_type)
  taşır; ham gövde kanıta konmaz, `sha256` ve ilk 2 KB'lık parse özeti konur.
- Kilitli/ücretli bölüm negatif testi `reader.pages` içinde zorunludur; kilitli bölüm
  yoksa `locked_probe=absent` olarak işaretlenir (FAIL değil, uyarı).

### 3.1 Profil dosyası (ölçülmüş beklentiler)

Siteye özgü sayılar koda gömülmez; `v3/data/harness/profiles/<source>.json` taşır.
Paradox profili PARADOX-BEHAVIOR'daki ölçümlerden gelir (uydurma yok):

```json
{
  "source": "paradoxscans",
  "measured_at": "2026-12-03",
  "source_doc": "v3/docs/PARADOX-BEHAVIOR.md",
  "search_probe": "a",
  "expected": {
    "home.popular": { "min_items": 20, "observed": 44 },
    "home.latest":  { "min_items": 20, "observed": 44 },
    "home.scroll":  { "min_items": 1, "min_new_url_ratio": 0.5, "observed": 33 },
    "search.query": { "min_items": 1,  "observed": 10 },
    "manga.chapters": { "page_size": 50, "min_items": 1, "observed_pages": 3 },
    "reader.pages": { "min_pages": 1, "observed": 11 },
    "reader.images": { "min_bytes": 10240, "observed_bytes": 1184168 }
  }
}
```

`observed` yalnız bilgi; kapı `min_items` / `min_new_url_ratio` / `min_bytes` üzerinden
çalışır. `min_items=20` QA-MATRIX ile aynı sayıdır; observed'ın ~%45'idir (site içeriği
azalabilir, sözleşme bozulmasın). Profil yoksa `min_items=1`.

## 4. Kanıt JSON şeması

Tek dosya: `.work/v3/harness/<run_id>/evidence.json`. Şema sürümlü; alan eklemek geriye
uyumlu, alan silmek `schema_version` artırır. Aşağıdaki örnek Paradox ölçümlerine dayanır
(kaynak: PARADOX-BEHAVIOR.md); **bu koşuda üretilmiş bir koşu değildir**, şema örneğidir.

```json
{
  "schema_version": 1,
  "run_id": "20261203T091500Z-paradoxscans",
  "started_at": "2026-12-03T09:15:00Z",
  "finished_at": "2026-12-03T09:16:12Z",
  "level": "normal",
  "engine": { "id": "initmanga", "version": "0.1.0", "commit": "<git-sha>" },
  "source": { "key": "paradoxscans|tr|manga", "base_url": "https://paradoxscans.com",
              "profile": "paradoxscans" },
  "env": { "jdk": "17.0.x", "os": "windows", "okhttp": "4.x", "jsoup": "1.x",
           "offline": false },
  "summary": { "pass": 10, "fail": 0, "skip": 0, "error": 0, "gate": "PASS",
               "gate_reasons": [] },
  "scenarios": [
    {
      "id": "home.popular",
      "status": "PASS",
      "duration_ms": 1830,
      "attempts": 1,
      "http": [
        { "method": "GET", "url": "https://paradoxscans.com/manga-ranking/",
          "status": 200, "bytes": 424960, "ms": 1740, "content_type": "text/html" }
      ],
      "metrics": { "items": 44, "unique_urls": 44, "title_coverage": 1.0,
                   "cover_coverage": 1.0 },
      "evidence": { "items": 44, "unique_urls": 44 },
      "assertions": [
        { "name": "http.status_200", "ok": true, "expected": 200, "actual": 200 },
        { "name": "list.non_empty", "ok": true, "expected": ">0", "actual": 44 },
        { "name": "list.unique_urls", "ok": true, "expected": ">=0.98", "actual": 1.0 },
        { "name": "item.url_absolute", "ok": true, "expected": "1.0", "actual": 1.0 }
      ],
      "sample": [
        { "title": "<başlık>", "url": "https://paradoxscans.com/seri/<slug>/" }
      ],
      "artifacts": [ "http/home.popular.html.sha256" ]
    },
    {
      "id": "reader.pages",
      "status": "PASS",
      "duration_ms": 4210,
      "attempts": 2,
      "http": [
        { "method": "GET", "url": "https://paradoxscans.com/seri/<slug>/<ch>/",
          "status": 200, "bytes": 88421, "ms": 1210, "content_type": "text/html" },
        { "method": "POST", "url": "https://paradoxscans.com/wp-json/initmanga/v1/chapter-key",
          "status": 403, "bytes": 210, "ms": 410, "content_type": "application/json" },
        { "method": "POST", "url": "https://paradoxscans.com/wp-json/initmanga/v1/chapter-key",
          "status": 200, "bytes": 132, "ms": 480, "content_type": "application/json" }
      ],
      "metrics": { "pages": 11, "locked_probe": "empty", "aes": "ok" },
      "evidence": { "pages": 11 },
      "assertions": [
        { "name": "pages.non_empty", "ok": true, "expected": ">0", "actual": 11 },
        { "name": "pages.unique", "ok": true, "expected": "1.0", "actual": 1.0 },
        { "name": "challenge.retry_ok", "ok": true, "expected": true, "actual": true }
      ],
      "redactions": [ "chapter_key.key", "challenge_token", "decryption_key" ],
      "artifacts": []
    }
  ],
  "run_sha": "sha256:<kanonik-özet>"
}
```

Kurallar:

- Kapı görünümü tek şemadır: `evidence.{items,unique_urls,chapters,pages,image{bytes,type,magic,sha256}}`.
  Bu blok `metrics.*`, `http[]`, `samples[]` alanlarından türetilir; eşleme QA-MATRIX §2.1'dedir.
  Ham alanlar silinmez, `evidence` onların yerine geçmez.
- `status`: `PASS | FAIL | SKIP | ERROR`. `ERROR` yalnız beklenmeyen istisna/kurulum.
- `error`: `{ "kind": "NETWORK|TIMEOUT|PARSE|CONTRACT|AUTH|ENV", "message": "...",
  "stack_hash": "sha256:..." }`; tam stack yalnız `logs/harness.log`'a.
- **Redaksiyon zorunlu:** `key`, `challenge_token`, `decryption_key`, `Cookie`,
  `Set-Cookie`, `Authorization`, proxy kimliği. Değer yerine
  `"<redacted:len=N>"`; uzunluk korunur, içerik yok.
- `run_sha`: `scenarios[].{id,status,metrics,assertions}` + `engine.commit` üzerinden
  kanonik JSON; `duration_ms`, `started_at`, `ms` **dışarıda**. Aynı girdi + aynı site
  yanıtı → aynı `run_sha` (determinizm iddiası yalnız bu alan için geçerli).
- Yanına `evidence.md` (insan özeti) ve `http/<id>.json` (istek/yanıt başlıkları,
  gövde sha256 + ilk 2 KB) yazılır. Görseller `images/<id>-<n>.bin`, tek dosya ≤2 MB,
  en çok 6 örnek.
- `--record <dir>`: normalize edilmiş istek anahtarı → `{status, headers, body.gz,
  sha256}` fixture'ı. `--replay`: aynı anahtarı fixture'dan döner, ağ yok; eşleşmeyen
  istek `ERROR kind=ENV` (sessizce canlıya çıkmaz). Fixture'lar da redakte edilir.

## 5. Geçme/kalma eşikleri

### 5.1 Seviyeler

| Seviye | Senaryolar | Sert eşikler | Kullanım |
|---|---|---|---|
| `smoke` | 1, 4, 7, 8 | yalnız yapısal (non-empty, mutlak URL, tekil) | PR kapısı |
| `normal` | 10 senaryo | yapısal + profil `min_items` | günlük |
| `strict` | 10 senaryo + tam örnekleme (kapak 3, görsel 5) | yapısal + profil + oran eşikleri sert | yayın öncesi |

### 5.2 Eşik tablosu

| Assertion | Sert (normal) | Uyarı | Not |
|---|---|---|---|
| `http.status_200` | zorunlu | — | 3xx takip edilir, son kod sayılır |
| `list.non_empty` | `items >= 1` | — | — |
| `list.min_items` | profil değeri | profil yoksa 1 | Paradox: 20/20; scroll `items>=1` |
| `item.title_non_empty` | oran ≥0.95 | <1.0 | strict: 1.0 |
| `item.url_absolute` | oran =1.0 | — | `http(s)://` |
| `list.unique_urls` | oran ≥0.98 | <1.0 | tam tekrar FAIL |
| `scroll.new_url_ratio` | ≥0.50 | <0.70 | sayfa1 ile aynıysa FAIL |
| `search.non_manga` | `=0` | — | `post_type=="manga"` süzgeci |
| `filters.available` | yetenek varsa >0 | — | yetenek yoksa SKIP |
| `cover.content_type` | `image/*` | — | `application/octet-stream` FAIL |
| `cover.bytes` | ≥5000 | — | 1x1 tracking pixel reddi |
| `image.magic` | örneklerin 1.0'ı | — | JPEG/PNG/WEBP/GIF/AVIF |
| `image.bytes` | ≥10240 | — | Paradox gözlemi 1.184.168 B |
| `chapters.non_empty` | `>=1` | — | — |
| `chapters.slug_unique` | oran =1.0 | — | — |
| `chapters.order` | tutarlı artan **veya** azalan | karışıksa uyarı | sayı ayrıştırılamazsa PARSE |
| `pages.non_empty` | `>=1` | — | ücretsiz bölüm |
| `pages.locked_empty` | kilitli bölümde `ChapterReadResult.Locked`, sayfa `=0` | kilitli yoksa uyarı | negatif test |
| `mirror.any_host` | ≥1 host 200+öğe | — | hiçbiri yoksa FAIL |
| gecikme | kapı yok | `p95 > 8000 ms` uyarı | ilk koşuda ölçülür, sonra profile |

"Uyarı" kapıyı düşürmez; `summary.gate_reasons`'a yazılır. `strict` seviyede oran
uyarıları sertleşir; gecikme yine yalnız uyarıdır (ağ dışı etken).

### 5.3 Kapı mantığı

```
FAIL  : herhangi bir sert assertion false VEYA status=ERROR
SKIP  : yalnız capability_absent | jvm_unsupported | no_free_chapter |
        no_alternate_host | locked_probe yok (uyarı)
PASS  : FAIL yok; SKIP'ler izinli nedenlerden
```

- `NETWORK/TIMEOUT` 2 denemeden sonra FAIL'dir; SKIP'e çevrilemez.
- `PARSE` her zaman FAIL (site değişti veya motor bozuk).
- `CONTRACT` FAIL + exit 3 (SPI uyuşmazlığı).
- Bir senaryo FAIL olsa da kalanlar koşar; rapor tamamlanır.
- Kapı kararı **yalnız** `evidence.json`'dan verilir; stdout özeti bilgilendirmedir.

### 5.4 Ölçüm dürüstlüğü

- Harness hiçbir değeri tahmin etmez: `metrics` yalnız gerçek yanıttan sayılır.
- Ölçülemeyen alan yazılmaz; raporda `BULUNAMADI` görünür (ör. WebP çözünürlüğü).
- `observed` sayıları profile elle yazılır ve `source_doc` ile kaynaklanır; harness
  kendi kendine "beklenti" üretmez.
- İlk canlı koşu `--record` ile fixture üretir; sonraki CI koşuları `--replay` ile
  ağsız ve deterministik çalışır. Canlı doğrulama ayrı `normal` koşudur.

## 6. Çelişki giderme (13d)

| Eski | Yeni |
|---|---|
| `mirror` senaryo kimliği | `mirror.fallback` (QA-MATRIX kanonik kümesi) |
| `home.scroll` için `scroll2` adı | `home.scroll`; ham `page1_items` + `new_url_ratio`, kanıt `evidence.unique_urls` |
| `search.query` bütçesi 25 s | 30 s (senaryo bütçesi aralığı 30–70 s) |
| Profil `min_items` 40/40/30 | 20/20, scroll 1 |
| `reader.pages` `min_pages` 10 | 1 |
| Kapak `cover.bytes` ≥1024 | ≥5000 |
| Görsel `image.bytes` ≥1024, profil 1024 | ≥10240 |
| `home.latest` aynı küme → yalnız WARN | normal WARN, strict FAIL (QA-MATRIX ile aynı) |
| Kanıt yalnız `metrics.*` | `metrics.*` ham kalır; kapı `evidence.*` (§4 kuralı, QA-MATRIX §2.1) |
| “Timeout” hem istek hem senaryo için | istek 15 sn; senaryo bütçesi tablodaki 30–70 sn |

## 7. Hizalama

- 2026-12-03 — Doc Aligner: kilitli bölüm beklentisi `ChapterReadResult.Locked` sonucuna
  bağlandı; "sayfa 0" yalnız kanıt alanıdır, boş `Pages` dönüşü değildir. Paket adı
  `tr.pulsar.v3.core`.
