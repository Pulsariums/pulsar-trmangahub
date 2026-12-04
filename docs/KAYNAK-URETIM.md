# Kaynak üretimi — tarayıcıdan V3 kaynağına

> **Durum: MVP iskeleti (2026-12-04).** Bu belge uygulanmış bir üretim hattını
> değil, çalışan iskeletin sözleşmesini anlatır. `worker/` Cloudflare'ye
> dağıtılmadı, commit/push yapılmadı, nightly APK üretilmedi. `worker/src/index.ts`
> Node `--experimental-strip-types --check` ile ayrıştırıldı; Cloudflare runtime
> testi ve `tsc` denetimi yapılmadı (repo içinde `wrangler`/`typescript` yok).

Amaç: editörün tarayıcıdan bir site adresi girmesi, worker'ın sayfayı çekip
`engine:generic-html` için seçici önermesi, önerinin test edilmesi ve moderatör
onayından sonra nightly paketine girmesi. Worker **motor çalıştırmaz**; gerçek
doğrulama GitHub Action'daki harness ile yapılır.

## 1. Mevcut V3 sözleşmesi

Bir kaynak kaydı `v3/data/sources.json` içinde şu alanlarla durur
(`v3/schemas/source.schema.json`):

| Alan | Anlam |
|---|---|
| `source_key` | Kararlı kimlik: `domain\|dil\|içerik_türü`, ör. `kairatoon.net\|tr\|manga` |
| `name` | Görünen ad |
| `lang` | `tr`, `all` veya iki harfli dil |
| `nsfw` | Boolean; 18+ işareti |
| `flavors` | `tr`, `tr18`, `global`, `global18` (nightly ayrı paket) |
| `endpoints[0].base_url` | Sitenin kök adresi |
| `endpoints[0].technique` | Bu iş için `engine:generic-html` |
| `endpoints[0].params` | Motor parametreleri (aşağıdaki tablo) |

`generic-html` motorunun okuduğu parametreler
(`v3/engines/generic-html/src/main/kotlin/tr/pulsar/v3/engines/generichtml/GenericHtmlEngine.kt`):

| Parametre | Zorunlu | Varsayılan | Not |
|---|---|---|---|
| `listPath` | Hayır | `/` | Liste sayfasının yolu |
| `itemSelector` | **Evet** | — | Liste kartı (motor `select` eder) |
| `titleSelector` | Hayır | `a` | Kart içinde başlık; metin yoksa `alt` |
| `coverSelector` | Hayır | `img` | `data-src` → `src` → `srcset` sırası |
| `chapterSelector` | **Evet** | — | Detay sayfasındaki bölüm bağlantıları |
| `readerSelector` | **Evet** | — | Bölüm sayfasındaki sayfa görselleri |
| `searchPath` | Hayır | `/?s={query}` | `{query}` ve `{page}` destekler |

> **KARAR — şema sürümü:** `v3/schemas/source.schema.json` üst düzey
> `schema_version` için `const: 1` diyor; üretilen `v3/data/sources.json`
> kayıtları ise `schema_version: 2` taşıyor. Worker kaydı bu alanı **yazmaz**;
> `community.json` birleştiricisi sürümü yalnız dataset üst düzeyinde yazar,
> tek tek kayıtlara `schema_version` eklemez. Şema dosyası bu görevde
> değiştirilmedi.

## 2. Uçtan uca akış

```
editör URL girer
      │
      ▼
POST /api/probe            (worker, tek sayfa, 2 MB / 15 sn)
      │  sezgisel params + aday kayıt + örnek detay/bölüm URL
      ▼
POST /api/test             (worker, en çok 3 sayfa: liste → detay → bölüm)
      │  seçici sayaçları; motor çalışmaz
      ▼
GitHub issue / PR          (aday kayıt + test çıktısı)
      │  moderatör incelemesi
      ▼
v3/data/community.json     (yalnız onaylı kayıtlar)
      │
      ▼
.github/workflows/v3-nightly.yml
      │  kararlı çekirdek + onaylı community
      ▼
manga/v3-nightly/index.min.json  →  nightly APK (ayrı depo URL'si)
```

### 2.1 `POST /api/probe`

Gövde:

```json
{ "url": "https://ornek-site.com", "lang": "tr", "nsfw": false }
```

Worker tek sayfa çeker, `HTMLRewriter` ile sayar ve şu şekilde yanıt verir
(kısaltılmış):

```json
{
  "ok": true,
  "site": { "name": "Örnek Site", "host": "ornek-site.com" },
  "record": {
    "source_key": "ornek-site.com|tr|manga",
    "name": "Örnek Site",
    "lang": "tr",
    "nsfw": false,
    "flavors": ["tr"],
    "endpoints": [{
      "id": "generic-html:ornek-site.com",
      "technique": "engine:generic-html",
      "base_url": "https://ornek-site.com",
      "params": {
        "listPath": "/",
        "itemSelector": "article.card",
        "titleSelector": "h3 a",
        "coverSelector": "img[data-src]",
        "chapterSelector": "a[href*=\"bolum\"]",
        "readerSelector": "img[class*=\"page\"]"
      }
    }]
  },
  "confidence": { "itemSelector": "high", "readerSelector": "low" },
  "samples": { "detailUrl": "…", "chapterUrl": "…" },
  "warnings": ["…"]
}
```

Sezgisel adaylar:

- Kart: `article`, `li`, `div[class*="card"]`, `div[class*="item"]`,
  `div[class*="manga"]`, `div[class*="seri"]`, `div[class*="poster"]`,
  `a[href*="/manga/"]`, `a[href*="/series/"]` ve benzerleri. Seçim; kart sayısı,
  kart başına bağlantı ve görsel oranıyla puanlanır.
- Başlık: `h3 a`, `h2 a`, `h1 a`, `h3`, `h2`, `a[title]`, `a`.
- Kapak: `img[class*="cover"]`, `img[data-src]`, `img[src]`, `img`.
- Bölüm: `a[href*="bolum"]`, `a[href*="chapter"]`, `a[href*="episode"]`,
  `.chapter-list a`, `li.chapter a`.
- Okuyucu: `img[class*="page"]`, `.reader img`, `#reader img`, `img[src*="cdn"]`.
- Arama: HTML'deki GET formunun `action` ve `name` alanından `searchPath`
  üretilir; form yoksa parametre eklenmez (motorun `/?s={query}` varsayılanı).

Öneri **kayıt değildir**. `confidence: "low"` olan alanlar test edilmeden
birleştirilmez.

### 2.2 `POST /api/test`

Gövde:

```json
{
  "baseUrl": "https://ornek-site.com",
  "params": { "listPath": "/", "itemSelector": "article.card", "…": "…" },
  "urls": { "detail": "…", "chapter": "…" }
}
```

`urls` isteğe bağlıdır. Verilmezse worker sırayla:

1. `baseUrl + listPath` sayfasını çeker; `itemSelector`, kart içi başlık ve kapak
   sayılarını döndürür; ilk detay bağlantısını seçer.
2. Detay sayfasını çeker; `chapterSelector` sayısını ve ilk bölüm bağlantısını
   döndürür.
3. Bölüm sayfasını çeker; `readerSelector` sayısını döndürür.

Yanıt `verdict` (`pass`, `partial`, `fail`), adım başına sayaçlar ve sayfadan
okunan `suggestions` (`chapterSelector`, `readerSelector`) içerir. Worker yalnız
HTML sayar; `GenericHtmlEngine` çalıştırmaz, ağ isteği/görsel çözme yapmaz.

### 2.3 GitHub issue / PR

Form doğrudan GitHub'a yazmaz (token/secret yok). Editör JSON'u kopyalar ve
`kaynak-oneri` etiketli bir issue açar. PR akışı tercih edilirse kayıt
`v3/data/community.json` içine eklenir. Issue/PR'de şunlar bulunmalıdır:

- `record` JSON'u (tam)
- `/api/test` çıktısı (sayaçlar ve verdict)
- Test edilen liste, detay ve bölüm URL'leri
- NSFW beyanı ve telif/lisans notu
- Varsa siteye özgü engel (Cloudflare, giriş, JS yükleme)

### 2.4 `community.json` ve onay kapısı

Kanoniik biçim:

```json
{
  "schema_version": 1,
  "updated_at": "2026-12-04T00:00:00Z",
  "sources": [
    {
      "source_key": "ornek-site.com|tr|manga",
      "name": "Örnek Site",
      "lang": "tr",
      "nsfw": false,
      "flavors": ["tr"],
      "endpoints": [
        {
          "id": "generic-html:ornek-site.com",
          "repo": "community",
          "technique": "engine:generic-html",
          "base_url": "https://ornek-site.com",
          "params": {
            "listPath": "/",
            "itemSelector": "article.card",
            "titleSelector": "h3 a",
            "coverSelector": "img[data-src]",
            "chapterSelector": "a[href*=\"bolum\"]",
            "readerSelector": "img[class*=\"page\"]"
          }
        }
      ]
    }
  ]
}
```

`v3-nightly.yml` hem bu nesneyi hem de düz `sources` dizisini kabul eder.
Birleştirici `source_key` çakışmasını reddeder; onaylı kayıt kararlı çekirdekteki
aynı `source_key`'i **ezmez**, çakışma moderatöre gider.

Moderatör kontrol listesi:

- [ ] `source_key` benzersiz ve `domain|dil|manga` biçiminde
- [ ] `base_url` nihai adres (yönlendirme zinciri yok)
- [ ] Liste adımı: en az 3 kart, başlık oranı ≥ %50 (kapak opsiyonel)
- [ ] Detay adımı: en az 1 bölüm bağlantısı
- [ ] Bölüm adımı: en az 1 okuyucu görseli
- [ ] NSFW işareti doğru; 18+ kayıt SFW paketine girmiyor
- [ ] Site telif/ToS açısından kaldırma talebine açık; içerik kopyalanmıyor
- [ ] Test çıktısı issue/PR'ye eklenmiş
- [ ] En az bir maintainer onayı

Onaysız kayıt `community.json`'a girmez. Acil kaldırma: kayıt `community.json`'dan
çıkarılır, bir sonraki nightly'de paket dışında kalır; geçmiş APK'lar ayrıca
dağıtımdan kaldırılır.

## 3. Nightly APK

Nightly, kararlı depodan **ayrı** bir kanaldır; kararlı paketleri etkilemez.

| Alan | Değer |
|---|---|
| Paket adı | `eu.kanade.tachiyomi.extension.all.pulsar.nightly` |
| Depo indeksi | `manga/v3-nightly/index.min.json` |
| Depo meta | `manga/v3-nightly/repo.json` |
| APK | `manga/v3-nightly/eu.kanade.tachiyomi.extension.all.pulsar.nightly.apk` |
| `versionCode` | `GITHUB_RUN_NUMBER` |
| `versionName` | `1.6.<GITHUB_RUN_NUMBER>` (kararlı paketlerle aynı politika) |
| Veri seti | kararlı `v3/data/sources.json` + onaylı `v3/data/community.json` |
| Kullanıcı deposu | Ayrı URL: `…/main/manga/v3-nightly/index.min.json` |

Kurallar:

- Nightly paketi kararlı paketlerle aynı `applicationId` tabanını kullanır ama
  `.nightly` soneki ayrı pakettir; Android'de kararlı sürümün yerine geçmez.
- `versionCode` her koşuda artar; `GITHUB_RUN_NUMBER` bu depoda tekildir.
- İmza, kararlı yayınla aynı keystore/env üzerinden yapılır. Nightly
  `repo.json` içindeki `signingKeyFingerprint`, APK'nın imzasından yazılır;
  elle girilmez. Secret YAML'a yazılmaz.
- Kullanıcı kararlı depoyu ve nightly deposunu ayrı ayrı ekler; nightly deposu
  yalnız nightly paketini listeler.
- **NSFW:** MVP nightly yalnız `nsfw: false` kayıtları paketler. Onaylı NSFW
  kayıtlar `community.json`'da kalır; 18+ nightly (`…pulsar.nightly18`,
  `manga/v3-nightly18/`) bu görevin kapsamı dışındadır. Tek pakete NSFW kayıt
  karıştırmak paketin tamamını 18+ işaretler; yapılmaz.

> **KARAR — Gradle'da nightly flavor/task yok.** `v3/extension/build.gradle.kts`
> yalnız `tr`, `tr18`, `global`, `global18` flavor'larını tanımlar;
> `assembleNightlyRelease` diye bir task yoktur. Görev gereği extension kodu
> değiştirilmedi. Workflow, `V3_NIGHTLY=1` ortam değişkeni ve ayrı
> `manga/v3-nightly/` çıktı yolu sözleşmesini tarif eder; gerçek Gradle adımı
> TODO'dur. `V3_NIGHTLY` şu an Gradle tarafından okunmuyor.

Nightly veri seti üretimi (hedef sözleşme):

```bash
# TODO(v3-nightly): gerçek birleştirme pulsar3/assembleNightlyRelease ile yapılacak.
V3_NIGHTLY=1 \
V3_NIGHTLY_DATASET=.work/v3-nightly/dataset.json \
./gradlew :v3-extension:assembleNightlyRelease
```

Mevcut iskelet workflow'u bunun yerine yalnız `.work/v3-nightly/dataset.json`
ve `manga/v3-nightly/nightly.json` manifesti üretir; **APK ve `index.min.json`
üretmez.** Artifact adı `v3-nightly-<run_number>` olur.

## 4. Worker güvenliği ve sınırları

| Konu | Uygulama |
|---|---|
| Şema | Yalnız `http:` / `https:`; kimlik bilgili URL reddedilir |
| Yerel/özel IPv4 | `0/8`, `10/8`, `100.64/10`, `127/8`, `169.254/16`, `172.16/12`, `192.0.0/24`, `192.0.2/24`, `192.168/16`, `198.18/15`, `198.51.100/24`, `203.0.113/24`, `224/4`, `240/4` |
| IPv6 | IPv6 literalleri bu MVP'de hiç çekilmez (`SSRF_IPV6`); `::`, `::1`, `fc00::/7`, `fe80::/10`, `ff00::/8` ve IPv4-mapped adresler ayrıca reddedilir |
| Metadata | `169.254.169.254`, `100.100.100.200`, `169.254.170.2` aralıklarla kapsanır; `metadata.google.internal` ve `instance-data` adları reddedilir |
| DNS rebinding | `nip.io`, `sslip.io`, `xip.io`, `localtest.me`, `lvh.me` gibi wildcard çözümleyiciler reddedilir; keyfi alan adının özel IP'ye çözülmesi **tam engellenemez** (Workers DNS'i kendi çözer) |
| Bağlantı noktası | `80`, `443`, `8080`, `8443` |
| Yönlendirme | En fazla 3; her `Location` yeniden SSRF kontrolünden geçer |
| Zaman aşımı | İstek + gövde toplamı 15 sn |
| Boyut | Gövde 2 MB; `Content-Length` ön kontrolü + akış sayacı |
| Test sınırı | Test URL'leri probe edilen siteyle aynı alan adı/alt alan adı olmalı |
| Motor | Çalıştırılmaz; yalnız HTML seçici sayımı |
| Secret | Yok; form GitHub token'ı taşımaz |
| CORS | MVP'de `Access-Control-Allow-Origin: *`; üretimde origin allowlist'e alınmalı |
| Hız sınırı | **TODO**: Cloudflare Rate Limiting veya KV kovası; öneri IP başına saatte 10 probe + 30 test |
| Kalıcılık | **TODO**: onay bekleyen adaylar `SOURCES_KV`'ye yazılabilir; MVP'de yazılmıyor |

SSRF dışı kötüye kullanım:

- Worker açık bir proxy değildir; yalnız HTML çeker, yanıtı saklamaz, istemciye
  ham HTML döndürmez.
- Test uç noktası en çok 3 sayfa çeker; aynı istekte site taraması yapılamaz.
- Hız sınırı ve bot koruması üretime almadan önce eklenmelidir; bu iskelet
  sınırsızdır.
- Büyük/derin sayfalar ve JS ile yüklenen içerik desteklenmez; 422/504 okunur
  hata olarak döner.

## 5. Telif, NSFW ve moderasyon

- Worker sayfa içeriğini veya görselleri **kopyalamaz/saklamaz**; yalnız seçici
  ve URL önerir. Kayıtlar içerik barındırmaz.
- Giriş duvarı, ödeme duvarı, DRM veya erişim kontrolü atlatılmaz.
- Site ToS/robots ve telif talepleri gözetilir; kaldırma talebinde kayıt
  `community.json`'dan çıkarılır ve nightly bir sonraki koşuda temizlenir.
- NSFW yalnız kullanıcı beyanıyla işaretlenmez; moderatör doğrular. 18+
  kaynaklar SFW paketine, SFW kaynaklar 18+ paketine karışmaz.
- Aynı site için yinelenen kayıt, ölü alan adı, yönlendirme çiftliği ve
  kullanıcıyı başka siteye gönderen kartlar reddedilir.

## 6. Workflow: `.github/workflows/v3-nightly.yml`

Tetikler: gecelik cron (`17 2 * * *` UTC) ve `workflow_dispatch`.
İzinler: yalnız `contents: read`. Commit, push, release, deploy yok.

Adımlar:

1. `v3/data/community.json` var mı? Yoksa iş yeşil biter, nightly atlanır.
2. `node -e` ile JSON ve kayıt alanları doğrulanır (`source_key`, `endpoints`,
   `base_url`, `technique`, `params`); Python kullanılmaz.
3. Kararlı `v3/data/sources.json` + onaylı SFW community kayıtları
   `.work/v3-nightly/dataset.json` içinde birleştirilir.
4. `assembleNightlyRelease` TODO'dur: Gradle task'ı olmadığı için yalnız
   `manga/v3-nightly/dataset.json` ve `nightly.json` manifesti yazılır.
   `::warning::` ile APK üretilmediği açıkça bildirilir.
5. `manga/v3-nightly/` artifact olarak yüklenir (`v3-nightly-<run_number>`,
   7 gün). Artifact'ta `index.min.json` veya APK yoksa bu iskeletin beklenen
   durumudur.

Workflow YAML'ı secret gerektirmez; `permissions: contents: read` dışında token
izni istemez. Commit/push/release/deploy adımı yoktur.

## 7. Sınırlar ve sonraki işler

- **Motor çalıştırma yok.** `/api/test` yalnız seçici sayar; `GenericHtmlEngine`
  ile gerçek liste/detay/bölüm/görsel doğrulaması GitHub Action harness'inde
  yapılır.
- **JS ile yüklenen siteler** desteklenmez; HTML'de kart yoksa 422 döner.
- **Cloudflare/challenge** sayfaları 403/503 olarak raporlanır; çözülmez.
- **Şema sürümü** uyuşmazlığı (şema 1, veri 2) bu görevde düzeltilmedi.
- **Kalıcılık/hız sınırı** TODO; üretime almadan önce KV + rate limit gerekir.
- **Gradle nightly task'ı** yok; `V3_NIGHTLY=1` sözleşmesi henüz uygulanmadı.
- **Form sunumu**: `worker/public/index.html` statik dosyadır. Worker kökü şu an
  JSON döner; formu aynı kökende sunmak için Cloudflare Assets/Pages bağlanmalı
  veya form başka bir statik kökten açılıp `window.PULSAR_API_BASE` ile worker
  adresine yönlendirilmelidir.
- **TypeScript derleme** yok: repoda `wrangler`/`typescript` bağımlılığı
  bulunmadığı için yalnız sözdizimi kontrolü yapıldı.
- **CPU/plan**: 2 MB HTML probe sırasında iki kez taranır; ücretsiz planın
  düşük CPU sınırında 1102/522 görülebilir. Üretimde ücretli plan ve daha
  küçük sayfa sınırı değerlendirilmeli.

## 8. Dosya haritası

| Yol | İçerik |
|---|---|
| `worker/src/index.ts` | Worker: `/api/probe`, `/api/test`, `/api/health`, SSRF, HTMLRewriter sezgileri |
| `worker/public/index.html` | Statik form: URL/dil/NSFW, öneri JSON'u, kopyala, test |
| `docs/KAYNAK-URETIM.md` | Bu belge |
| `.github/workflows/v3-nightly.yml` | Gece nightly iskeleti ve artifact |

İlgili değişmeyen dosyalar: `v3/engines/generic-html/.../GenericHtmlEngine.kt`
(motor sözleşmesi), `v3/data/sources.json` (kararlı çekirdek),
`v3/extension/build.gradle.kts` (flavor'lar; nightly task'ı yok).
