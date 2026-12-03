# HARNESS-DEVICE — ADB Cihaz Probe Tasarımı

Rol: 09 — Device Probe
Tarih: 2026-12-03
Durum: tasarım (uygulama yok)

## 0. Girdi durumu ve doğrulanmayanlar

| Girdi | Durum |
|---|---|
| `v3/docs/HARNESS-JVM.md` | Okundu; senaryo matrisi §3, `EnginePlatform` §2.2, kanıt şeması §4 referans alındı |
| `v3/docs/PACKAGING.md` | Okundu; paket adları §2, imza §4, `versionCode/versionName` §6 |
| `v3/team/ROLES.md` | Okundu; rol 09 kapsamı: "ADB ile extension APK'sını yükleyip aynı senaryoları koşan probe tasarımı; CF/WebView" |
| `v3/docs/V3-MIMARI.md` | Okundu; test matrisi §7, CF/WebView §3, paketler §6 |
| `v3/docs/QA-MATRIX.md` | Okundu; N2 (cloudflare) satırı, R-16 ve doğrulayıcı kuralları referans alındı |
| `v3/tools/src/probe.rs` | Okundu; `pulsar3 probe` yüzeyi ve rapor alanları (bugün stub) |

Doğrulanmayan değerler / ortam eksikleri:

- `adb` bu makinede **yok** (`command -v adb` boş, yaygın SDK yollarında yok) → **ortam eksiği**. Aşağıdaki komutlar tasarım sözleşmesidir; bu makinede çalıştırılmadı, tasarım komutların varlığına bağlı değildir.
- Kototoro'nun Android paket adı `org.skepsun.kototoro` **varsayıldı**. Cihazda `pm list packages` ile sabitlenmeden kullanılmamalı.
- V3 host/debug probe paketinin varlığı **henüz yok**; C seçeneği bu artefakta bağlıdır. Paket adı BULUNAMADI.
- V3 extension fabrika sınıfının tam adı `PACKAGING.md` §9'da doğrulanmadı; bu belgede `PulsarV3Source` fabrikası olarak anılır.
- Cihaz modeli/API seviyesi/WebView sürümü ölçülmedi.

## 1. Karar: probe biçimi

### 1.1 Kısıt

Extension APK'sı tek başına çalışan bir uygulama değildir. Manifest'te
`uses-feature android:name="tachiyomi.extension"` ve
`meta-data tachiyomi.extension.class = ...PulsarV3SourceFactory` vardır; sınıflar
`eu.kanade.tachiyomi.source.*` (Mihon source-api) ve host runtime'ına bağlıdır.
Bu yüzden "APK'yı kur, içindeki kaynağı doğrudan çağır" ancak API'yi ve loader'ı
yanında taşıyan bir host ile mümkündür.

### 1.2 Seçenek karşılaştırması

| # | Seçenek | Nasıl çalışır | Artı | Eksi / risk | Karar |
|---|---|---|---|---|---|
| A | **Tek başına probe APK** (extension'ı kendi içine gömer) | Probe uygulaması source-api + loader + extension sınıflarını tek APK'da taşır | Host kurulumu gerekmez; tek `adb install` | Mihon source-api'yi paketlemek gerekir; host runtime davranışı birebir olmaz; Kototoro kodu alınırsa GPL-3.0 bulaşır; extension'ın `applicationId`/imza kimliği ile çakışır | **Yalnız V3 runtime kendi kendine yeterliyse** (paketleme kararı çıkınca) |
| B | **Extension APK içine gömülü ProbeActivity / instrumentation** | Probe sınıfı extension APK'sının içinde, aynı classloader'da | Kurulum basit; kaynak sınıflarına doğrudan erişim | `eu.kanade.tachiyomi.source.*` host'tan gelir; extension tek başına açılınca `NoClassDefFoundError`; host WebView/CF çözücüsü yok | **Red** |
| C | **Host uygulama içinde debug probe** (instrumentation veya imza korumalı service) | Probe, V3 host'un debug varyantında; üretim `SourceManager`/extension loader'ı ve WebView'ı aynen kullanır | Üretimle aynı sınıf yükleme, ağ yığını, WebView, çerez; doğrudan metot çağrısı; güçlü kanıt | Host debug build ve kaynak gerekir; release cihazda çalışmaz | **Birincil hedef** |
| D | **Stok Kototoro/Mihon + ADB UI otomasyonu** | Kaynaklar uygulamada gezilir; `uiautomator`/`input`/`screencap`/`logcat` ile kanıt | Host kaynağı gerekmez; gerçek kullanıcı yolunu test eder | Senaryo başına sayı/URL toplamak zayıf; her ekran için UI bağımlılığı; CF'de insan şart; yavaş | **Yedek / Faz 0** |
| E | Masaüstü JVM koşucu | `pulsar3 probe` / `v3/harness` (`HARNESS-JVM.md`) | Hızlı, deterministik | WebView CF çözücüsü yok, Mihon ABI yok; motor kaynakları kapanmaz | **Kapsam dışı** (rol 08) |

### 1.3 Karar

1. **Varsayılan (Faz 0): D** — stok Kototoro + ADB UI otomasyonu. Amaç: cihaz,
   kurulum, WebView ve CF davranışını ölçmek; senaryo matrisini kanıt formatına
   oturtmak.
2. **Kalıcı hedef: C** — V3 host debug varyantı çıkınca probe, üretim
   `SourceManager` + extension loader + WebView çözücüsünü çağırır. Aynı senaryo
   JSON'u korunur; yalnız yürütücü değişir.
3. **A yalnız koşullu**: V3 runtime kendi APK'sında source-api ve loader taşıyorsa
   (paketleme/CI kararı) tek başına probe'a izin verilir. Bu koşul yoksa A yasak.
4. **B hiçbir koşulda kullanılmaz.**

Karar tablosu (uygulama anında):

| Durum | Yapılacak |
|---|---|
| V3 host debug build var | C |
| V3 host yok, stok Kototoro kurulu | D |
| V3 runtime kendi kendine yeterli APK üretiyor | A |
| Extension tek başına kurulup açılıyor ama kaynak oluşmuyor | B'ye dönme; C/D'ye geç, `error_class=HOST_RUNTIME_YOK` yaz |
| Host debug build var ama extension imzası farklı | Probe `SIGNATURE_MISMATCH` verir; imza hizalanmadan koşmaz |

## 2. Mimari ve veri akışı

```
┌──────────────┐   1 install     ┌────────────────────┐
│ CI / operatör│ ──────────────► │ Cihaz: V3 host      │
│ (adb)        │                 │  + extension APK    │
└──────┬───────┘                 └─────────┬──────────┘
       │ 2 probe komutu                    │ 3 üretim loader
       ▼                                   ▼
┌──────────────┐                 ┌────────────────────┐
│ Probe yürütücü│ ──────────────► │ SourceManager       │
│ (instrument.) │                 │  → PulsarV3Source   │
└──────┬───────┘                 │  → PulsarHttpSource │
       │ 4 senaryo                │  → WebView (CF)     │
       │                          └─────────┬──────────┘
       │ 5 NDJSON                          │ 6 gerçek HTTP
       ▼                                   ▼
┌──────────────┐                 ┌────────────────────┐
│ App files dir│                 │ Site / CDN          │
│ /probe/*.json│                 └────────────────────┘
└──────┬───────┘
       │ 7 adb pull
       ▼
┌──────────────┐
│ CI artifact  │  → QA-MATRIX kapısı
└──────────────┘
```

Bileşenler:

| Bileşen | Sorumluluk |
|---|---|
| `ProbeRunner` | Senaryo listesini okur, kaynağı çözer, sırayla koşar, NDJSON yazar |
| `SourceResolver` | `source_key` / domain / `@name:` ile host'un kaynak listesinden kaynak seçer (`HARNESS-JVM.md` ile aynı öncelik) |
| `Scenario` | Tek ölçüm birimi; `home.popular`, `home.latest`, `home.scroll`, `search.query`, `search.filters`, `manga.cover`, `manga.chapters`, `reader.pages`, `reader.images`, `mirror.fallback`, `cloudflare` |
| `EvidenceWriter` | Atomik NDJSON satırı; her satır tek senaryo; yarım koşuda son satır yazılmaz |
| `HumanGate` | İnsan müdahalesi gereken durumu işaretler, bekler, devam sinyali alır |
| `ImageVerifier` | Gerçek bayt indirir, MIME/magic/decode/sha256 üretir |

## 3. APK yükleme ve sınıf yükleme

### 3.1 Kurulum öncesi

1. Paket adı ve sürüm hedefi sabitlenir (`PACKAGING.md` §2):
   - test kanalı: `eu.kanade.tachiyomi.extension.all.pulsar.test` (CI artefaktı, index'e girmez)
   - tr: `eu.kanade.tachiyomi.extension.all.pulsar.tr`
   - tr18 / global / global18: `...pulsar.tr18`, `...pulsar.global`, `...pulsar.global18`
2. APK imzası host'un kabul ettiği imzayla aynı olmalı (`PACKAGING.md` §4: tek keystore,
   sabit `signingKeyFingerprint`). Farklıysa Mihon/Kototoro "trusted" yolunda yüklemeyi
   reddeder; probe bunu `SIGNATURE_MISMATCH` sayar.
3. `versionCode = GITHUB_RUN_NUMBER`, `versionName = "3.<minor>.<code>"` (`PACKAGING.md` §6).
   Sürüm kuralı build betiğinden okunur, burada yeniden tanımlanmaz. `v3/extension/` bu
   tarihte **boş** olduğu için build betiği henüz yok (ortam eksiği); kural belgede sabittir.

### 3.2 Kurulum ve doğrulama

```bash
adb install -r -d -g apk/eu.kanade.tachiyomi.extension.all.pulsar.test.apk
adb shell pm list packages | grep pulsar
adb shell dumpsys package eu.kanade.tachiyomi.extension.all.pulsar.test \
  | grep -E "versionCode|versionName|firstInstallTime|lastUpdateTime"
adb shell cmd package resolve-activity --brief \
  eu.kanade.tachiyomi.extension.all.pulsar.test
```

Beklenen: `pm list packages` satırı vardır; `versionCode` build numarasıyla
eşleşir; `resolve-activity` extension'da launcher olmadığı için boş/`No activity`
dönebilir (bu normaldir, hata değildir).

### 3.3 Host tarafında sınıf yükleme

Probe kendi loader'ını yazmaz; host'un üretim loader'ını çağırır. Tasarım
sözleşmesi (V3 host için):

1. `PackageManager.getPackageInfo(pkg, GET_META_DATA | GET_SIGNING_CERTIFICATES)`
2. `ApplicationInfo.sourceDir` → APK yolu.
3. `uses-feature tachiyomi.extension` var mı? Yoksa kaynak listelenmez.
4. `meta-data tachiyomi.extension.class` → fabrika sınıfı.
5. `PathClassLoader(apkPath, host.classLoader)` (API 26+; altında
   `DexClassLoader` + özel optimized dir).
6. Fabrika `createSources()` → kaynak örnekleri.
7. Kaynak `CatalogueSource` mı, V3 motoru (`SourceEngine`) mı ayrılır; `HARNESS-JVM.md`
   §2.2 ayrımı korunur (motor: suspend API; katalog: legacy `fetch*`).

Kurallar:

- Extension APK'sı **host sınıf yoluna eklenmez**. Aksi hâlde çift sınıf /
  `INVALID_ARCHIVE` oluşur (`HARNESS-JVM.md` §2.1 aynı kuralı taşır).
- Loader önbelleği paket başına tutulur; yeni `versionCode` görülünce kapatılır.
- Android 11+ paket görünürlüğü: host manifest'inde `<queries>` veya
  `QUERY_ALL_PACKAGES` yoksa `getPackageInfo` `NameNotFoundException` verir.
  Probe bunu `PACKAGE_VISIBILITY` olarak raporlar; çözüm host manifest'indedir.
- `source_key` çözümü `HARNESS-JVM.md` sırasıyla aynıdır: (a) katalog domain,
  (b) `pulsar/<lang>/<hash>` id, (c) baseUrl host, (d) ad. Bulunamazsa
  `KAPSAM_DISI` / `AD_ESLESMEDI`.

## 4. Senaryo çalıştırma ve sonuç toplama

### 4.1 Senaryo matrisi

`V3-MIMARI.md` §7 ve QA-MATRIX §2 kanonik kümesiyle birebir (11 ID):

| ID | Senaryo | Ölçülen | Zorunlu |
|---|---|---|---|
| `home.popular` | Popüler liste 1. sayfa | kart sayısı, ilk 3 başlık/URL | Evet |
| `home.latest` | Güncel liste 1. sayfa | kart sayısı | Evet |
| `home.scroll` | 2. sayfa / infinite | yeni URL oranı, 1. sayfa ile kesişim | Evet |
| `search.query` | Sabit sorgu (`one piece`) | sonuç sayısı, ilk sonuç | Evet |
| `search.filters` | Bilinen filtre | sonuç sayısı, filtre yankısı | Varsa |
| `manga.cover` | Detay | başlık, kapak URL, durum | Evet |
| `manga.chapters` | Bölüm listesi | toplam, ilk/son bölüm | Evet |
| `reader.pages` | Okuyucu | sayfa sayısı, ilk/son sayfa URL | Evet |
| `reader.images` | Gerçek indirme | ilk 3 + son 1: kod, tür, bayt, decode | Evet |
| `mirror.fallback` | Mirror/alias | yedek host'tan aynı sonuç | Varsa |
| `cloudflare` | CF challenge | çözüm süresi, çerez, son kod | Varsa |

`list.cards`, `manga.detail`, `reader.locked`, `reader.payload`, `chapter-key.challenge`,
`crypto.aes`, `image.decode` ayrı senaryo değildir; tablodaki senaryonun **alt adımıdır**
(QA-MATRIX §2). NDJSON'da `scenario` yalnız yukarıdaki 11 ID'den birini taşır; alt adım
`step` alanına yazılır.

### 4.2 Yürütme protokolü

1. Probe'a senaryo listesi verilir (instrumentation argümanı veya
   `/sdcard/Android/data/<pkg>/files/probe/plan.json`).
2. Her senaryo izole çalışır: hata diğerini durdurmaz; `try/finally` ile
   kaynak/response kapatılır.
3. Zaman aşımları: **istek** zaman aşımı 15 sn; **senaryo bütçesi** 90 sn.
   CF insan beklemesi 120 sn olup senaryo bütçesine sayılmaz. JVM senaryo bütçeleri
   `HARNESS-JVM.md` §3 tablosundadır (30–70 sn); istek süresi iki koşucuda da 15 sn'dir.
4. Yeniden deneme: yalnız ağ kaynaklı hatalarda 2 kez, 2 sn artan bekleme.
   4xx (403/404) ve parse hatası yeniden denenmez.
5. Sıra: `home.popular → home.latest → home.scroll → search.query →
   search.filters → manga.cover → manga.chapters → reader.pages →
   reader.images → mirror.fallback → cloudflare`. İlk zorunlu senaryo
   düşerse sonrakiler `SKIP` (bağımlı), ama yine satır yazılır.
6. Sonuç sınıfları:

| Sonuç | Anlam | Kapıya etkisi |
|---|---|---|
| `PASS` | Tüm zorunlu alanlar ve eşikler sağlandı | Geçer |
| `FAIL` | Ölçüm yapıldı, eşik altı / yanlış içerik | Düşer |
| `UNVERIFIED` | Çağrı döndü ama kanıt eksik (ör. URL var, bayt yok) | Geçmez; `pending` |
| `BLOCKED_HUMAN` | CF Turnstile/login/yaş kapısı | Geçmez; insan kuyruğu |
| `SKIP` | Bağımlı senaryo düştü veya yetenek yok | Karar vermez |
| `ERROR` | Beklenmeyen istisna / cihaz hatası | Düşer, ayrı sınıf |

7. Her satır sonunda `evidence_sha256` (satırın kendi içeriği hariç) yazılır;
   CI tarafı satırı yeniden hesaplayıp doğrular.

### 4.3 Toplu koşu

- Tek kaynak: `-e source paradoxscans.com`
- Birden çok: `-e sources "$(cat sources.txt)"` (virgülle)
- Tüm test paketi: `-e all true`; kaynak listesi host'tan alınır.
- Paralellik: cihazda tek probe süreci; kaynaklar arası sıralı. Aynı anda iki
  `am instrument` başlatılırsa ikincisi `INSTRUMENTATION_RUNNING` ile reddedilir.

## 5. Cloudflare / WebView ve insan müdahalesi

### 5.1 Otomatik kısım

1. CF şüphesi: yanıt 403/503 + `text/html` + gövdede `cf-challenge`,
   `Just a moment`, `__cf_chl`; veya `cf_clearance` çerezi yok.
2. Host'un WebView çözücüsü çağrılır (Mihon `CloudflareKiller` eşdeğeri).
   Kurallar:
   - WebView yalnız ana iş parçacığında oluşturulur.
   - `CookieManager.setAcceptCookie(true)`, çözüm sonrası `flush()`.
   - Çerez `CookieManager.getCookie(url)` ile alınır; **kanıta yazılmaz**,
     yalnız `cf_clearance` var/yok ve sha256 yazılır.
   - Bekleme: en fazla 30 sn; 500 ms aralıkla `cf_clearance` ve DOM kontrolü.
3. Çözüm sonrası senaryo yeniden denenir (1 kez). Başarılıysa `cloudflare=PASS`,
   `solved_ms` yazılır.

### 5.2 İnsan müdahalesi gereken yerler

| Durum | Sinyal | Probe davranışı | Operatör |
|---|---|---|---|
| Turnstile etkileşimli kutu | `needs_human=true`, `reason=TURNSTILE` | `BLOCKED_HUMAN`, 120 sn bekler | Ekrandan dokunur |
| Login / üyelik duvarı | `reason=LOGIN` | `BLOCKED_HUMAN` | Giriş yapar, sonra devam |
| Yaş kapısı / içerik onayı | `reason=AGE_GATE` | `BLOCKED_HUMAN` | Onaylar |
| Çerez/consent duvarı | `reason=CONSENT` | `BLOCKED_HUMAN` | Kabul/reddeder |
| 2FA / e-posta doğrulama | `reason=2FA` | `BLOCKED_HUMAN` | Kod girer |
| `Just a moment` 2 turda çözülmedi | `reason=CF_LOOP` | `BLOCKED_HUMAN` | WebView'ı açar |
| 429 + JS challenge | `reason=RATE_LIMIT` | `FAIL` (insan değil) | Yok; sonraki koşu |

İnsan akışı:

1. Probe cihazda host'un WebView ekranını açar ve `WAITING_HUMAN` durumuna geçer.
2. Operatör cihazı kullanır (veya ADB ile `input tap/text`).
3. Operatör "devam" der: probe `files/probe/resume` dosyasını görür veya
   `adb shell am broadcast -a <pkg>.probe.RESUME` alır.
4. Probe çerezi yeniden okur, senaryoyu baştan koşar.
5. Sonuç `PASS` olsa bile `human_assisted=true` yazılır; QA matrisi bunu ayrı
   sayar (insan yardımıyla geçen senaryo otomatik geçmiş sayılmaz).

Yasak: kimlik bilgisi/çerez değerinin JSON'a yazılması, CAPTCHA çözüm servisi
kullanımı, insan onayı olmadan otomatik tıklama döngüsü.

## 6. Gerçek görsel indirme doğrulaması

`reader.pages` URL üretir; `reader.images` **gerçekten indirir**. `HARNESS-JVM.md` §3
senaryo 9 (`reader.images`) deseni korunur: istek kaynağın kendi `getImageRequest(page)` metoduyla
kurulur; elle Referer uydurulmaz (CDN hotlink koruması yanlış negatif üretir).

Ölçülen alanlar (her görsel için):

| Alan | Kural |
|---|---|
| `http_code` | 200 veya 206 |
| `content_type` | `image/*` (jpeg/png/webp/avif/gif) |
| `bytes` | ≥ 10.240 (kapak için ≥ 5.000) |
| `magic` | ilk 16 bayt hex: JPEG `ffd8ff`, PNG `89504e47`, WebP `52494646....57454250`, AVIF `....6674797061766966` |
| `decode` | `BitmapFactory.decodeStream` başarılı; `width ≥ 300 && height ≥ 300` |
| `sha256` | indirilen baytların özeti |
| `is_html` | gövde `text/html` ise FAIL (CF/hatasayfası) |

Örnekleme: ilk 3 ve son 1 sayfa. Tamamı indirilmez; disk bütçesi 20 MB.
Geçici dosyalar `/sdcard/Android/data/<pkg>/files/probe/img/` altında, koşu
sonunda silinir; yalnız sha256 + boyut + MIME kanıtta kalır.

Eşikler (kaynak `health` alanına yazılacak):

| Senaryo | Geçme eşiği |
|---|---|
| `home.popular` | kart ≥ 20, ilk 3 kartta başlık ve URL dolu |
| `home.latest` | kart ≥ 20 |
| `home.scroll` | yeni URL oranı ≥ 0.5 (`evidence.unique_urls/items`), `items` ≥ 1 |
| `search.query` | sonuç ≥ 1, ilk sonuçta başlık+URL |
| `manga.cover` | başlık/URL dolu; kapak `image/*` ve `image.bytes` ≥ 5.000 |
| `manga.chapters` | bölüm ≥ 1, ilk ve son bölümde ad+URL |
| `reader.pages` | sayfa ≥ 1, ilk sayfa URL'si http(s) |
| `reader.images` | 4/4 örnekte kod 200/206 + `image/*` + `image.bytes` ≥ 10.240 + decode |
| `cloudflare` | `cf_clearance` var, çözüm ≤ 30 sn, sonraki istek 200 |

## 7. Kanıt JSON şeması

Dosya: `/sdcard/Android/data/<pkg>/files/probe/<run_id>.ndjson` (satır başına bir
senaryo). Üst bilgi ilk satırdır.

```json
{"schema":"pulsar.device.v1","run_id":"2026-12-03T101500Z-ab12","device":{"model":"<Build.MODEL>","api":34,"webview":"<paket/sürüm>"},"host":{"pkg":"<host>","versionCode":123},"extension":{"pkg":"eu.kanade.tachiyomi.extension.all.pulsar.test","versionCode":7,"sha256":"<apk>"},"started_at":"2026-12-03T10:15:00Z"}
```

Senaryo satırı:

```json
{
  "source_key": "paradoxscans|tr|manga",
  "domain": "paradoxscans.com",
  "scenario": "reader.images",
  "step": "",
  "result": "PASS",
  "started_at": "2026-12-03T10:15:12Z",
  "duration_ms": 4210,
  "counts": {"sampled": 4, "passed": 4},
  "evidence": {"image":{"bytes":1184168,"type":"image/webp",
                        "magic":"52494646...","sha256":"<hex>"}},
  "samples": [
    {"role":"first","url":"https://.../0001.webp","http_code":200,
     "content_type":"image/webp","bytes":1184168,"magic":"52494646...",
     "width":1920,"height":1080,"sha256":"<hex>","decode":true}
  ],
  "error_class": "",
  "error": "",
  "human_assisted": false,
  "evidence_sha256": "<satır özeti>"
}
```

Kurallar:

- `evidence` bloğu QA-MATRIX §2.1 ile aynı şemadır:
  `{items, unique_urls, chapters, pages, image{bytes,type,magic,sha256}}`. Yalnız ölçülen
  alan yazılır; ham `counts`/`samples` silinmez, `evidence` onların kapı görünümüdür.
- `scenario` yalnız 11 kanonik ID'den biri; alt adım (`image.decode`, `reader.locked` vb.)
  `step` alanında taşınır.
- Görülmeyen değer yazılmaz; alan `null` değil, hiç eklenmez. Zorunlu alan
  yoksa `result=UNVERIFIED`.
- Çerez/token/parola yazılmaz; yalnız varlık bayrağı ve hash.
- `error_class` sözlüğü: `NETWORK`, `TIMEOUT`, `HTTP_403`, `HTTP_404`,
  `CF_CHALLENGE`, `CF_LOOP`, `PARSE`, `EMPTY`, `HTML_PAGE`, `SIGNATURE_MISMATCH`,
  `PACKAGE_VISIBILITY`, `HOST_RUNTIME_YOK`, `DEVICE`, `UNKNOWN`.
- Satırlar atomik yazılır (`write` + `fsync`); koşu kesilirse yarım satır yoktur.
- `evidence_sha256`, satırın `evidence_sha256` alanı çıkarıldıktan sonra
  hesaplanır (`HARNESS-JVM.md` §4 `run_sha` gibi deterministik).

## 8. ADB komut sözleşmesi

Cihaz hazırlığı:

```bash
adb devices -l
adb shell getprop ro.build.version.sdk
adb shell dumpsys webviewupdate | grep -E "Current WebView package|versionName"
adb shell svc power stayon true
adb shell settings put system screen_off_timeout 1800000
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
```

Kurulum / güncelleme:

```bash
adb install -r -d -g apk/eu.kanade.tachiyomi.extension.all.pulsar.test.apk
adb shell pm list packages | grep pulsar
adb shell dumpsys package eu.kanade.tachiyomi.extension.all.pulsar.test | grep versionCode
```

Probe koşusu (C — instrumentation):

```bash
adb shell am force-stop <host.pkg>
adb logcat -c
adb shell am instrument -w -r \
  -e source paradoxscans.com \
  -e scenarios home.popular,home.latest,home.scroll,search.query,manga.chapters,reader.pages,reader.images \
  <probe.pkg>/<runner>
adb logcat -d -s PulsarProbe:I > device-log.txt
adb pull /sdcard/Android/data/<host.pkg>/files/probe/ ./probe-evidence/
```

Probe koşusu (D — UI otomasyonu):

```bash
adb shell am start -n <host.pkg>/<launcher.activity>
adb shell uiautomator dump /sdcard/window.xml
adb pull /sdcard/window.xml
adb exec-out screencap -p > screen.png
adb shell input tap <x> <y>
adb shell input text 'one%spiece'
adb shell input keyevent KEYCODE_BACK
```

CF / insan:

```bash
adb exec-out screencap -p > human-cf.png
adb shell uiautomator dump /sdcard/window.xml && adb pull /sdcard/window.xml
adb shell am broadcast -a <host.pkg>.probe.RESUME
```

Kanıt toplama:

```bash
adb pull /sdcard/Android/data/<host.pkg>/files/probe/2026-12-03T101500Z-ab12.ndjson
adb shell dumpsys package <ext.pkg> > package-dump.txt
adb shell getprop > props.txt
adb bugreport bugreport.zip
```

Notlar:

- `adb` bu makinede bulunamadı; komutlar cihaz bağlandığında SDK
  `platform-tools` yolu ile çalıştırılır. Yol sabitlenene kadar `BULUNAMADI`.
- `run-as` yalnız debug host'ta çalışır; release'te kanıt `adb pull` ile
  app-specific dizinden alınır (API 30+ erişilebilir).
- Aynı anda tek `am instrument`; paralel koşu cihazda kilitlenir.

## 9. CI ve kapı

1. Cihaz koşusu gece/etiketli iş; her PR'da değil.
2. Artefakt: `probe-evidence/<run_id>.ndjson` + `device-log.txt` + `package-dump.txt`.
3. Kapı kuralı (QA-MATRIX ile hizalanır):
   - `home.popular`, `home.scroll`, `search.query`, `manga.chapters`,
     `reader.pages`, `reader.images` → `PASS` zorunlu.
   - `cloudflare` varsa: `PASS` veya `BLOCKED_HUMAN` (insan kuyruğu; otomatik
     geçiş sayılmaz).
   - Herhangi bir zorunlu senaryo `FAIL`/`ERROR` → kaynak `failed`.
   - `UNVERIFIED`/`BLOCKED_HUMAN` → `pending`, yayına girmez.
4. Sahte geçiş engeli: `PASS` yalnız yukarıdaki eşikler + gerçek görsel baytı +
   `evidence_sha256` doğrulaması ile verilir. Probe'un "tamam" demesi kanıt değildir.

## 10. Riskler ve açık noktalar

| Risk | Etki | Önlem |
|---|---|---|
| Host debug build yok | C uygulanamaz | Faz 0'da D; paketleme kararını bekle |
| Android 11 paket görünürlüğü | Extension hiç görünmez | Host manifest `<queries>`; probe `PACKAGE_VISIBILITY` raporlar |
| İmza uyuşmazlığı | Yükleme reddi | CI'da aynı keystore; probe ön kontrol |
| WebView eski | CF çözülmez | `dumpsys webviewupdate`; minimum sürüm eşiği |
| İnsan müdahalesi ölçeklenmez | Koşu yavaş | `BLOCKED_HUMAN` kuyruğu; otomatik sayma yok |
| GPL bulaşması | Lisans ihlali | A seçeneğinde Kototoro kodu kullanma; `LICENSES.md` |
| ADB yolu/cihaz yok (ortam eksiği) | Bu makinede koşu yapılamadı | Tasarım komutlara bağlı değil; cihaz bağlanınca SDK `platform-tools` yolu sabitlenir |

## 11. Çelişki giderme (13d)

| Eski | Yeni |
|---|---|
| `home.scroll2` | `home.scroll` (QA-MATRIX/HARNESS-JVM kanonik ID) |
| Ölçü birimi “yeni kart ≥ 10” | `evidence.unique_urls/items` ≥ 0.5 (yeni URL oranı) |
| `bytes` ≥ 10.000, kapak ≥ 3.000 | Görsel ≥ 10.240 B, kapak ≥ 5.000 B |
| “Ağ çağrısı 90 sn, senaryo toplamı 180 sn” | İstek 15 sn, senaryo bütçesi 90 sn |
| Kanıt yalnız `counts/samples` | `evidence.{items,unique_urls,chapters,pages,image{...}}` + ham `counts/samples` |
| Ayrı senaryo sanılan `reader.locked`, `chapter-key.challenge` vb. | İlgili kanonik senaryonun `step` alt adımı |
| QA-MATRIX N2 adı | `cloudflare` (kanonik ID) |
| `home.latest` eşiği belirsiz | ≥ 20 (QA-MATRIX ile aynı) |

## 12. Uygulama sırası (sonraki adım)

1. Faz 0: D ile tek kaynakta (`paradoxscans.com`) 6 zorunlu senaryoyu elle koş,
   NDJSON şemasını dondur.
2. Host debug varyantı çıkınca C: `ProbeRunner` + `SourceResolver` + `HumanGate`.
3. `ImageVerifier` ve eşikler; 4/4 görsel kuralı.
4. CI artefakt + QA-MATRIX kapısı.
5. Paket/flavor ve imza kuralları `PACKAGING.md` §2/§4/§6 ile hizalı; build betiği
   çıkınca §3.1'deki değerleri doğrula.

## 13. Bağımsızlık kontrolü

Bu belge yalnız `v3/**` tasarım kararlarını ve V3 artefaktlarını taşır; önceki hat
ağacından dosya, sınıf veya komut alınmadı; girdi tablosu V3 belgeleriyle sınırlıdır.
Kontrol komutu (desenler köşeli parantezle yazıldı ki komut kendi metnini eşlemesin):

```bash
grep -nE "tools[/]harness|Harness[.]java|run[.]sh|pulsar[-]v2|Pulsar[S]ource" v3/docs/HARNESS-DEVICE.md
```

Beklenen çıktı: **boş**. Herhangi bir satır dönerse belge bağımsızlık kontrolünü geçmez.

## 14. Hizalama

- 2026-12-03 — Doc Aligner: paket/`PageRef`/`ChapterReadResult` yüzeyi bu belgede geçmiyor;
  `tr.pulsar.v3.core` ve kanonik `ChapterReadResult.Locked` ile çelişki yok, içerik değişmedi.
