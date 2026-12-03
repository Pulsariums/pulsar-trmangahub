# V3 Veri Seti Modeli — Source, Endpoint, Kimlik, Snapshot

Rol 05 çıktısı. Girdi: `v3/schemas/source.schema.json`, `v3/docs/PARADOX-BEHAVIOR.md`,
`v3/data/upstreams.json`, `v3/data/engines.json`, `v3/data/flavors.json`,
`.work/v3/keiyoushi-source` (commit `5582de79d8aefcc287371fe28ab455d0dd93e54c`).

Bu belge **sözleşmedir**; kod Rol 07'nin (`pulsar3`) işidir. Burada tanımlı alan adları
ve sıralama kuralları değişirse `dataset_sha` da değişir, bu yüzden sürüm artırılır.

Kanıt düzeyleri:

| Düzey | Anlamı | Bu belgedeki kullanım |
|---|---|---|
| `runtime` | Motor gerçekten koştu, istek/yanıt ölçüldü | Henüz yok |
| `site-manual` | Site elle ölçüldü (curl/kayıt dosyası) | Paradox: `PARADOX-BEHAVIOR.md` |
| `upstream-only` | Yalnız kaynak kodu / build dosyası okundu | 7 InitManga sitesi |
| `none` | Hiçbir kanıt yok | Kendi motorumuz (henüz kod yok) |

---

## 1. Kavram modeli

```
Source (kavram)                     Endpoint (uygulama)
────────────────                    ───────────────────
source_key  ← kimlik                endpoint_key ← tekilleştirme
host_cluster + lang + type          adapter + repo + technique + parser + lang
        │                                   │
        ├── aliases[] (host grafiği)        ├── base_url / mirrors (çalışma anı)
        ├── endpoints[] ────────────────────┘
        ├── primary (seçim sonucu)
        └── publish {state, reasons}
```

- **Source** kullanıcıya görünen şeydir: bir site, bir dil, bir içerik türü.
- **Endpoint** o source'a veri sağlayan somut yoldur: upstream repo + motor + parser + dil.
- Aynı source'un birden çok endpoint'i olabilir (Keiyoushi kodu, kendi motorumuz, JAR).
- Yayında **tek** `primary` vardır. Diğerleri `candidate`/`fallback` olarak durur, silinmez.
- Host değişimi (301, mirror, rebrand) Source kimliğini değiştirmez; alias grafiğine kenar ekler.

---

## 2. Anahtarlar

### 2.1 Host normalizasyonu

Girdi: `base_url`, `mirrors[]`, upstream `baseUrl`, alias kanıtları.

1. Şema at (`https://`), yol/query at.
2. Küçük harfe indir, IDNA/punycode uygula, sondaki noktayı at.
3. `www.` önekini at.
4. Registrable domain (eTLD+1) al: `c1.skycdn.online` → `skycdn.online`.
5. IP, `localhost`, `.onion`, port taşıyan host kimlik hesabına **girmez**; `unsupported_host` işaretlenir.

`host_id` = normalize edilmiş registrable domain.

### 2.2 `source_key`

```
source_key = <canonical_host> "|" <lang> "|" <content_type>
```

- `canonical_host`: alias grafiğinin çözümlediği temsilci düğüm (bkz. §4.2).
- `lang`: `tr`, `all` veya 2 harfli ISO 639-1.
- `content_type`: `manga` | `manhwa` | `novel` | `video`.
- Desen (v1'den devralınır): `^[a-z0-9.-]+\|(tr|all|[a-z]{2})\|(manga|manhwa|novel|video)$`

`source_key` **stabil**dir: mirror/rebrand sonrası canonical_host değişirse yeni anahtar
oluşur ve eski anahtar `merged_into` ile yönlendirilir (silinmez).

### 2.3 `endpoint_key` (dedupe anahtarı)

```
endpoint_key = <adapter> "|" <repo> "|" <technique> "|" <parser_id> "|" <lang>
```

Normalleştirme: her parça `trim` + küçük harf; boş parça `-` olur; `repo` yoksa
kendi motorumuz için `pulsar3` yazılır.

Örnekler:

```
keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/paradoxscans|tr
pulsar-engine|pulsar3|engine:initmanga|tr/paradoxscans|tr
keiyoushi-apk|keiyoushi/extensions||paradoxscans|tr
```

Kurallar:

- `base_url` **anahtara girmez**. Domain değişince yeni endpoint oluşmaz; `base_url` diff'te değişir.
- `parser_id` upstream'deki dizin/slug'dır (`tr/paradoxscans`); upstream yeniden adlandırırsa
  `upstream.path` değişir, anahtar değişmez — çünkü parser_id son segmenttir.
- `versionId`/`libVersion` anahtara girmez; `upstream` altında taşınır (anlamı §10'da açık).
- Aynı anahtar iki adaptörden gelirse çakışma kuralı §4, C1 uygulanır.

`endpoint_key` insan-okur ve kararlıdır; `id` (görünen ad) ayrıdır:
`<adapter>:<path>` (ör. `keiyoushi-source:tr/paradoxscans`, `pulsar:initmanga:tr/paradoxscans`).

---

## 3. Şema v2 önerisi

Mevcut `v3/schemas/source.schema.json` (v1) tek source'u tarif ediyor; kimlik, kanıt düzeyi,
override ve yayın durumu yok. Önerilen dosya **`v3/schemas/source.v2.json`** (bu belgeye gömülü;
sınır gereği ayrı dosya yazılmadı):

```json
{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "title": "Pulsar V3 Source v2",
  "type": "object",
  "required": ["schema_version", "source_key", "identity", "name", "lang",
               "content_type", "nsfw", "endpoints", "primary", "publish"],
  "properties": {
    "schema_version": { "const": 2 },
    "source_key": { "type": "string" },
    "identity": {
      "type": "object",
      "required": ["canonical_host", "host_cluster", "aliases"],
      "properties": {
        "canonical_host": { "type": "string" },
        "host_cluster": { "type": "array", "items": { "type": "string" }, "uniqueItems": true },
        "aliases": {
          "type": "array",
          "items": {
            "type": "object",
            "required": ["host", "type", "evidence"],
            "properties": {
              "host": { "type": "string" },
              "type": {
                "enum": ["redirect", "mirror", "rebrand", "cdn", "parked", "aggregator"]
              },
              "first_seen": { "type": "string" },
              "evidence": {
                "type": "object",
                "required": ["kind", "ref"],
                "properties": {
                  "kind": { "enum": ["http", "html", "upstream", "manual", "probe"] },
                  "ref": { "type": "string" }
                }
              }
            }
          }
        },
        "merged_into": { "type": "string" }
      }
    },
    "name": { "type": "string" },
    "alt_names": { "type": "array", "items": { "type": "string" } },
    "lang": { "type": "string" },
    "content_type": { "enum": ["manga", "manhwa", "novel", "video"] },
    "nsfw": { "type": "boolean" },
    "flavors": {
      "type": "array",
      "items": { "enum": ["tr", "tr18", "global", "global18", "test"] }
    },
    "endpoints": { "type": "array", "minItems": 1, "items": { "$ref": "#/definitions/endpoint" } },
    "primary": { "type": "string", "description": "endpoint id" },
    "publish": {
      "type": "object",
      "required": ["state", "reasons"],
      "properties": {
        "state": { "enum": ["publishable", "test-only", "unpublishable"] },
        "reasons": { "type": "array", "items": { "type": "string" } }
      }
    },
    "overrides": { "type": "array", "items": { "type": "string" }, "description": "etkin override id'leri" },
    "ingest": { "$ref": "#/definitions/ingest" }
  },
  "definitions": {
    "ingest": {
      "type": "object",
      "properties": {
        "adapter": { "type": "string" },
        "upstream_commit": { "type": "string" },
        "source_file": { "type": "string" },
        "source_blob_sha256": { "type": "string" },
        "collected_at": { "type": "string" }
      }
    },
    "endpoint": {
      "type": "object",
      "required": ["id", "endpoint_key", "adapter", "repo", "technique",
                   "base_url", "capabilities", "license", "health"],
      "properties": {
        "id": { "type": "string" },
        "endpoint_key": { "type": "string" },
        "adapter": {
          "enum": ["keiyoushi-source", "keiyoushi-apk", "nyora-dd", "kotatsu-redo",
                   "kototoro-jar", "v2-catalogue", "pulsar-engine", "manual-overrides"]
        },
        "repo": { "type": "string" },
        "technique": { "type": "string" },
        "engine_version": { "type": "string" },
        "parser": { "type": "string" },
        "base_url": { "type": "string" },
        "mirrors": { "type": "array", "items": { "type": "string" } },
        "params": { "type": "object" },
        "hooks": { "type": "array", "items": { "type": "string" } },
        "network": { "type": "object" },
        "capabilities": {
          "type": "array",
          "items": { "enum": ["list", "search", "filters", "pagination", "chapters",
                              "pages", "images", "auth", "cloudflare", "mirrors"] }
        },
        "license": { "type": "string" },
        "upstream": {
          "type": "object",
          "properties": {
            "repo": { "type": "string" },
            "path": { "type": "string" },
            "commit": { "type": "string" },
            "version_id": { "type": "integer" },
            "lib_version": { "type": "string" }
          }
        },
        "health": {
          "type": "object",
          "required": ["state", "evidence_level"],
          "properties": {
            "state": { "enum": ["verified", "blocked", "unsupported", "unknown"] },
            "evidence_level": { "enum": ["runtime", "site-manual", "upstream-only", "none"] },
            "reason": { "type": "string" },
            "checked_at": { "type": "string" },
            "evidence": { "type": "object" },
            "evidence_ref": { "type": "string" }
          }
        },
        "role": { "enum": ["primary", "candidate", "fallback", "reference"] },
        "priority": { "type": "integer" },
        "retired": { "type": "boolean" }
      }
    }
  }
}
```

Veri seti sarmalayıcısı (`v3/data/sources.json`, öneri):

```json
{
  "schema_version": 2,
  "dataset": {
    "generated_at": "<UTC>",
    "dataset_sha": "<64 hex>",
    "counts": { "sources": 8, "endpoints": 9, "publishable": 0, "test_only": 8 },
    "inputs": [{ "path": "v3/data/upstreams.json", "sha256": "<64 hex>" }],
    "previous": "v3/data/snapshots/20261203T093300Z.json"
  },
  "flavors": ["tr", "tr18", "global", "global18"],
  "sources": []
}
```

`flavors` alanı `v3/data/flavors.json`'dan **kopyalanmaz**, ingest sırasında okunur ve
sarmalayıcıya yazılır; kaynak dosya `inputs` içinde hash'lenir.

---

## 4. Örnek kayıtlar

Aşağıdaki 8 kayıt `engines.json` (slug/name/nsfw/base_url) ve `build.gradle.kts` +
site sınıflarındaki `override val popularUrlSlug / latestUrlSlug / mangaUrlDirectory`
değerlerinden üretildi. **Hiçbiri çalıştırılmadı**; bu yüzden `health.state = "unknown"`,
`publish.state = "test-only"`.

```json
{
  "sources": [
    {
      "schema_version": 2,
      "source_key": "paradoxscans.com|tr|manga",
      "identity": {
        "canonical_host": "paradoxscans.com",
        "host_cluster": ["paradoxscans.com"],
        "aliases": []
      },
      "name": "Paradox Scans",
      "alt_names": [],
      "lang": "tr",
      "content_type": "manga",
      "nsfw": false,
      "flavors": ["tr"],
      "endpoints": [
        {
          "id": "keiyoushi-source:tr/paradoxscans",
          "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/paradoxscans|tr",
          "adapter": "keiyoushi-source",
          "repo": "keiyoushi/extensions-source",
          "technique": "engine:initmanga",
          "engine_version": "1.6",
          "parser": "tr/paradoxscans",
          "base_url": "https://paradoxscans.com",
          "mirrors": [],
          "params": {
            "manga_url_directory": "seri",
            "popular_url_slug": "manga-ranking",
            "latest_url_slug": "recently-updated",
            "time_zone": "UTC"
          },
          "network": { "user_agent": "chrome-desktop", "xhr_header": "X-Requested-With" },
          "capabilities": ["list", "search", "filters", "pagination",
                           "chapters", "pages", "images", "mirrors"],
          "license": "Apache-2.0",
          "upstream": {
            "repo": "keiyoushi/extensions-source",
            "path": "src/tr/paradoxscans",
            "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c"
          },
          "health": {
            "state": "unknown",
            "evidence_level": "site-manual",
            "reason": "Site davranışı elle ölçüldü; bu endpoint'in motoru çalıştırılmadı",
            "evidence_ref": "v3/docs/PARADOX-BEHAVIOR.md",
            "evidence": {
              "list_cards": 44,
              "list_page2_cards": 33,
              "chapters_first": "bolum-142",
              "chapters_last": "bolum-93",
              "images_example": "https://c1.skycdn.online/init-manga/init-manga/2469/2/0001.webp"
            }
          },
          "role": "primary",
          "priority": 0,
          "retired": false
        },
        {
          "id": "pulsar:initmanga:tr/paradoxscans",
          "endpoint_key": "pulsar-engine|pulsar3|engine:initmanga|tr/paradoxscans|tr",
          "adapter": "pulsar-engine",
          "repo": "pulsar3",
          "technique": "engine:initmanga",
          "engine_version": "0.0.0-design",
          "parser": "tr/paradoxscans",
          "base_url": "https://paradoxscans.com",
          "mirrors": [],
          "params": {
            "manga_url_directory": "seri",
            "popular_url_slug": "manga-ranking",
            "latest_url_slug": "recently-updated",
            "time_zone": "UTC"
          },
          "network": { "user_agent": "chrome-desktop", "xhr_header": "X-Requested-With" },
          "capabilities": ["list", "search", "filters", "pagination",
                           "chapters", "pages", "images", "mirrors"],
          "license": "proprietary",
          "health": {
            "state": "unknown",
            "evidence_level": "none",
            "reason": "Motor henüz yazılmadı; sözleşme PARADOX-BEHAVIOR.md"
          },
          "role": "candidate",
          "priority": 10,
          "retired": false
        }
      ],
      "primary": "keiyoushi-source:tr/paradoxscans",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    },

    {
      "schema_version": 2,
      "source_key": "korelimanga.com|tr|manga",
      "identity": { "canonical_host": "korelimanga.com", "host_cluster": ["korelimanga.com"], "aliases": [] },
      "name": "Koreli Manga",
      "alt_names": [],
      "lang": "tr", "content_type": "manga", "nsfw": false, "flavors": ["tr"],
      "endpoints": [{
        "id": "keiyoushi-source:tr/korelimanga",
        "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/korelimanga|tr",
        "adapter": "keiyoushi-source", "repo": "keiyoushi/extensions-source",
        "technique": "engine:initmanga", "engine_version": "1.6", "parser": "tr/korelimanga",
        "base_url": "https://korelimanga.com", "mirrors": [],
        "params": { "manga_url_directory": "manga", "popular_url_slug": "manga-ranking", "latest_url_slug": "recently-updated" },
        "capabilities": ["list", "search", "filters", "pagination", "chapters", "pages", "images", "mirrors"],
        "license": "Apache-2.0",
        "upstream": { "repo": "keiyoushi/extensions-source", "path": "src/tr/korelimanga", "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c", "lib_version": "1.6" },
        "health": { "state": "unknown", "evidence_level": "upstream-only", "reason": "Yalnız build.gradle.kts ve site sınıfı okundu" },
        "role": "primary", "priority": 0, "retired": false
      }],
      "primary": "keiyoushi-source:tr/korelimanga",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    },

    {
      "schema_version": 2,
      "source_key": "ruhmanga.net|tr|manga",
      "identity": { "canonical_host": "ruhmanga.net", "host_cluster": ["ruhmanga.net"], "aliases": [] },
      "name": "Manga Ruhu",
      "alt_names": [],
      "lang": "tr", "content_type": "manga", "nsfw": false, "flavors": ["tr"],
      "endpoints": [{
        "id": "keiyoushi-source:tr/mangaruhu",
        "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/mangaruhu|tr",
        "adapter": "keiyoushi-source", "repo": "keiyoushi/extensions-source",
        "technique": "engine:initmanga", "engine_version": "1.6", "parser": "tr/mangaruhu",
        "base_url": "https://ruhmanga.net", "mirrors": [],
        "params": { "manga_url_directory": "manga", "popular_url_slug": "manga-ranking", "latest_url_slug": "recently-updated" },
        "capabilities": ["list", "search", "filters", "pagination", "chapters", "pages", "images", "mirrors"],
        "license": "Apache-2.0",
        "upstream": { "repo": "keiyoushi/extensions-source", "path": "src/tr/mangaruhu", "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c", "version_id": 2, "lib_version": "1.6" },
        "health": { "state": "unknown", "evidence_level": "upstream-only", "reason": "Yalnız build.gradle.kts ve site sınıfı okundu" },
        "role": "primary", "priority": 0, "retired": false
      }],
      "primary": "keiyoushi-source:tr/mangaruhu",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    },

    {
      "schema_version": 2,
      "source_key": "merlintoon.net|tr|manga",
      "identity": { "canonical_host": "merlintoon.net", "host_cluster": ["merlintoon.net"], "aliases": [] },
      "name": "Merlin Scans",
      "alt_names": [],
      "lang": "tr", "content_type": "manga", "nsfw": false, "flavors": ["tr"],
      "endpoints": [{
        "id": "keiyoushi-source:tr/merlinscans",
        "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/merlinscans|tr",
        "adapter": "keiyoushi-source", "repo": "keiyoushi/extensions-source",
        "technique": "engine:initmanga", "engine_version": "1.6", "parser": "tr/merlinscans",
        "base_url": "https://merlintoon.net", "mirrors": [],
        "params": { "popular_url_slug": "seri-siralamasi", "latest_url_slug": "son-guncellenenler" },
        "capabilities": ["list", "search", "filters", "pagination", "chapters", "pages", "images", "mirrors"],
        "license": "Apache-2.0",
        "upstream": { "repo": "keiyoushi/extensions-source", "path": "src/tr/merlinscans", "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c", "version_id": 2, "lib_version": "1.6" },
        "health": { "state": "unknown", "evidence_level": "upstream-only", "reason": "Yalnız build.gradle.kts ve site sınıfı okundu" },
        "role": "primary", "priority": 0, "retired": false
      }],
      "primary": "keiyoushi-source:tr/merlinscans",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    },

    {
      "schema_version": 2,
      "source_key": "orimanga.net|tr|manga",
      "identity": { "canonical_host": "orimanga.net", "host_cluster": ["orimanga.net"], "aliases": [] },
      "name": "Ori Manga",
      "alt_names": [],
      "lang": "tr", "content_type": "manga", "nsfw": false, "flavors": ["tr"],
      "endpoints": [{
        "id": "keiyoushi-source:tr/orimanga",
        "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/orimanga|tr",
        "adapter": "keiyoushi-source", "repo": "keiyoushi/extensions-source",
        "technique": "engine:initmanga", "engine_version": "1.6", "parser": "tr/orimanga",
        "base_url": "https://orimanga.net", "mirrors": [],
        "params": { "manga_url_directory": "manga", "popular_url_slug": "manga-siralamasi", "latest_url_slug": "yakin-zamanda-guncellendi" },
        "capabilities": ["list", "search", "filters", "pagination", "chapters", "pages", "images", "mirrors"],
        "license": "Apache-2.0",
        "upstream": { "repo": "keiyoushi/extensions-source", "path": "src/tr/orimanga", "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c", "lib_version": "1.6" },
        "health": { "state": "unknown", "evidence_level": "upstream-only", "reason": "Yalnız build.gradle.kts ve site sınıfı okundu" },
        "role": "primary", "priority": 0, "retired": false
      }],
      "primary": "keiyoushi-source:tr/orimanga",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    },

    {
      "schema_version": 2,
      "source_key": "ragnarscans2.com|tr|manga",
      "identity": { "canonical_host": "ragnarscans2.com", "host_cluster": ["ragnarscans2.com"], "aliases": [] },
      "name": "Ragnar Scans",
      "alt_names": [],
      "lang": "tr", "content_type": "manga", "nsfw": false, "flavors": ["tr"],
      "endpoints": [{
        "id": "keiyoushi-source:tr/ragnarscans",
        "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/ragnarscans|tr",
        "adapter": "keiyoushi-source", "repo": "keiyoushi/extensions-source",
        "technique": "engine:initmanga", "engine_version": "1.6", "parser": "tr/ragnarscans",
        "base_url": "https://ragnarscans2.com", "mirrors": [],
        "params": { "manga_url_directory": "manga", "popular_url_slug": "webtoon-siralamasi", "latest_url_slug": "son-guncellemeler" },
        "capabilities": ["list", "search", "filters", "pagination", "chapters", "pages", "images", "mirrors"],
        "license": "Apache-2.0",
        "upstream": { "repo": "keiyoushi/extensions-source", "path": "src/tr/ragnarscans", "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c", "version_id": 2, "lib_version": "1.6" },
        "health": { "state": "unknown", "evidence_level": "upstream-only", "reason": "Yalnız build.gradle.kts ve site sınıfı okundu" },
        "role": "primary", "priority": 0, "retired": false
      }],
      "primary": "keiyoushi-source:tr/ragnarscans",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    },

    {
      "schema_version": 2,
      "source_key": "siyahmelek.my|tr|manga",
      "identity": { "canonical_host": "siyahmelek.my", "host_cluster": ["siyahmelek.my"], "aliases": [] },
      "name": "Siyah Melek",
      "alt_names": [],
      "lang": "tr", "content_type": "manga", "nsfw": true, "flavors": ["tr18"],
      "endpoints": [{
        "id": "keiyoushi-source:tr/siyahmelek",
        "endpoint_key": "keiyoushi-source|keiyoushi/extensions-source|engine:initmanga|tr/siyahmelek|tr",
        "adapter": "keiyoushi-source", "repo": "keiyoushi/extensions-source",
        "technique": "engine:initmanga", "engine_version": "1.6", "parser": "tr/siyahmelek",
        "base_url": "https://siyahmelek.my", "mirrors": [],
        "params": { "manga_url_directory": "manga", "popular_url_slug": "manga-ranking", "latest_url_slug": "recently-updated" },
        "capabilities": ["list", "search", "filters", "pagination", "chapters", "pages", "images", "mirrors"],
        "license": "Apache-2.0",
        "upstream": { "repo": "keiyoushi/extensions-source", "path": "src/tr/siyahmelek", "commit": "5582de79d8aefcc287371fe28ab455d0dd93e54c", "version_id": 2, "lib_version": "1.6" },
        "health": { "state": "unknown", "evidence_level": "upstream-only", "reason": "Yalnız build.gradle.kts ve site sınıfı okundu" },
        "role": "primary", "priority": 0, "retired": false
      }],
      "primary": "keiyoushi-source:tr/siyahmelek",
      "publish": { "state": "test-only", "reasons": ["no-runtime-evidence"] },
      "overrides": []
    }
  ]
}
```

Notlar (kanıt):

- `manga_url_directory` yalnız override edilen sitelerde yazıldı; Merlin ve Paradox'ta
  engine varsayılanı `seri` olduğu için alan yok. Varsayılan `InitManga.kt` satır 58.
- Ragnar'da `latestUrlSlug` override edilmemiş; engine varsayılanı `son-guncellemeler`.
  Bu **sitenin** o yolu gerçekten sunduğu anlamına gelmez; health `unknown` bu yüzden.
- `time_zone: "UTC"` yalnız Paradox'ta var (`ParadoxScans.kt`, `ZoneOffset.UTC`).
- `siyahmelek` NSFW; `contentWarning.NSFW` + `nsfw=true`, `flavors: ["tr18"]`.

---

## 5. Aynı kaynağın iki endpoint'i (Paradox)

`source_key = paradoxscans.com|tr|manga` altında iki endpoint var:

| | `keiyoushi-source:tr/paradoxscans` | `pulsar:initmanga:tr/paradoxscans` |
|---|---|---|
| adapter | `keiyoushi-source` | `pulsar-engine` |
| technique | `engine:initmanga` | `engine:initmanga` (aynı sözleşme) |
| kanıt | Kaynak kod + elle site ölçümü | Yok (tasarım) |
| evidence_level | `site-manual` | `none` |
| health | `unknown` | `unknown` |
| lisans | Apache-2.0 | proprietary |
| rol | `primary` | `candidate` |

Seçim sonucu: keiyoushi endpoint'i `primary`, çünkü §9 sıralamasında
`evidence_level` kendi-motor tercihinden önce gelir. Kendi motorumuz runtime kanıtı
ürettiğinde (`health.state=verified`, `evidence_level=runtime`) §9 sıralaması onu
`primary` yapar; bu geçiş **sadece** doğrulama koşusunda olur, upstream commit
güncellenmesiyle olmaz.

Aynı anahtar iki adaptörden gelirse (ör. `keiyoushi-source` + `keiyoushi-apk`):
`keiyoushi-source` veri sahibi, `keiyoushi-apk` yalnız dağıtım/doğrulama kaynağıdır (C1).

---

## 6. Kimlik çakışma kuralları

Alias grafiği: düğüm = `host_id`, kenar = `{from, to, type, evidence}`.

### 6.1 Kenar türleri

| type | Kimliğe etkisi | Kabul koşulu |
|---|---|---|
| `redirect` | Birleştirir | HTTP 301/302 zinciri, son URL farklı host |
| `mirror` | Birleştirir | Aynı içerik, aynı slug uzayı; iki yönde de ölçüm |
| `rebrand` | Birleştirir | Eski host yeni host'a yönlendiriyor veya aynı `postid`/slug'lar |
| `cdn` | **Etkisiz** | Görsel/JS host'u; asla source'a katılmaz |
| `parked` | Etkisiz, `blocked` adayı | Park sayfası; endpoint üretmez |
| `aggregator` | Etkisiz | Başka sitelerin listesini toplayan host |

`cdn` ve `aggregator` kenarları grafikte durur (diff'te görünür) ama canonical_host
seçimine girmez. Örnek: `c1.skycdn.online` Paradox'un CDN'i; Paradox source'una merge edilmez.

### 6.2 Canonical seçimi (deterministik)

1. Geçerli `pin_identity` override'ı varsa o kazanır.
2. Aksi halde bağlı bileşendeki en yüksek **gelen kenar sayısı** (in-degree, yalnız
   kimlik taşıyan türler) kazanır.
3. Eşitlikte `lexicographic(host_id)` küçük olan kazanır.
4. Bileşende döngü varsa ingest **durmaz**; o bileşen `conflict` olarak işaretlenir,
   hiçbir source yayına alınmaz, rapor diff'e yazılır.

### 6.3 Çakışma tablosu

| # | Durum | Kural | Override gerekir? |
|---|---|---|---|
| C1 | Aynı `endpoint_key` iki adaptörden | Adaptör önceliği: `pulsar-engine` > `keiyoushi-source` > `kotatsu-redo` > `kototoro-jar` > `keiyoushi-apk` > `nyora-dd` > `v2-catalogue`. Kaybeden `role=reference`, silinmez | Hayır |
| C2 | Aynı host, farklı isim | Tek source; isimler `alt_names`'e eklenir. `name` = override, yoksa en eski `first_seen`'lı endpoint'in adı, yoksa `lexicographic` | Hayır |
| C3 | İki endpoint `role=primary` | Sıralama kazananı belirler; kaybeden `candidate`'a düşer. İkisi de aynı `endpoint_key` ise C1 | Hayır |
| C4 | Alias döngüsü | Bileşen `conflict`; yayın yok | Evet (`break_alias`) |
| C5 | Aynı host, farklı `content_type` | Ayrı source (anahtar tür içerir); alias **çapraz türe kurulmaz** | Hayır |
| C6 | Aynı host, farklı `lang` | Ayrı source; host_cluster paylaşılır, alias çapraz dilde `rebrand_cross_lang` olarak işaretlenir | Hayır |
| C7 | `nsfw` uyuşmazlığı | `OR` kuralı: herhangi bir endpoint/site NSFW ise source NSFW. SFW'ye zorlamak override ister | Evet |
| C8 | Source iki flavor'a düşüyor | `tr` + `tr18` çakışırsa `tr18` kazanır (NSFW); SFW flavor'dan çıkarılır | Hayır |
| C9 | Aynı host iki farklı site (park/aggregator) | `parked`/`aggregator` endpoint üretmez; source yalnız gerçek site | Hayır |
| C10 | Upstream parser silinmiş | Endpoint `retired=true`; source başka endpoint'le yaşar; hiç yoksa `unpublishable` | Hayır |

C7 istisnası: `siyahmelek` gibi `nsfw=true` bir siteyi `tr` paketine sokmak **yalnız**
`set nsfw=false` override'ı + gerekçe + kanıt ile mümkündür; varsayılan değildir.

### 6.4 Manuel override

Depo: `v3/data/overrides.json` — **append-only** defter. Kayıt silinmez; `revoked_by`
ile iptal edilir. Her kayıt:

```json
{
  "id": "sha256:<ilk 16 hex>",
  "target": { "kind": "source|endpoint|host", "key": "paradoxscans.com|tr|manga" },
  "op": "pin_primary|pin_identity|set|unset|merge_hosts|suppress|break_alias",
  "field": "publish.state",
  "value": "publishable",
  "reason": "JVM harness 2026-12-05 koşusu: 11/11 senaryo geçti",
  "evidence": { "kind": "probe", "ref": ".work/v3/harness/run-20261205.json" },
  "author": "<isim>",
  "created_at": "<UTC>",
  "expires_at": "<UTC>",
  "revoked_by": null
}
```

Uygulama sırası (deterministik): `pin_identity` → `merge_hosts` → `break_alias` →
`set`/`unset` → `suppress` → `pin_primary`. Aynı hedefe birden çok override varsa
`created_at` sonra `id` sıralaması; sonuncusu kazanır.

Sınırlar:

- Override **lisans kapısını delemez** (G2). GPL endpoint'i Apache paketine sokamaz.
- Override `health.state=blocked` bir endpoint'i `verified` yapamaz; yalnız `suppress`
  veya `pin_primary` (uygun adaylar arasında) yapabilir.
- `expires_at` geçmiş override etkisizdir ama defterde kalır; diff'te `expired` görünür.
- Her override `reason` + `evidence` taşımak zorunda; eksikse ingest reddeder.
- Override'ın kendisi `dataset_sha`'ya **girmez**; çözümlenmiş sonuç girer (bkz. §8).

---

## 7. Snapshot ve diff

### 7.1 Snapshot

- Yol: `v3/data/snapshots/<UTC>.json`, `<UTC>` = `YYYYMMDDTHHMMSSZ` (ör. `20261203T093300Z`).
- İçerik: çözümlenmiş (override uygulanmış) tam veri seti + `dataset_sha` + `inputs`.
- Snapshot **değişmez** (immutable). Yeniden üretim aynı dosyayı ezmez; yeni zaman damgası yazar.
- Önceki snapshot: aynı dizindeki, dosya adı sözlük sırasına göre mevcut olandan
  **küçük en büyük** dosya. `previous` alanı da yazılır (izlenebilirlik).
- `latest` kopyası yoktur; tüketiciler `previous`/manifest üzerinden gider.

### 7.2 Diff algoritması

```
diff(prev, curr):
  P = index(prev.sources, key=source_key)
  C = index(curr.sources, key=source_key)
  changes = []

  for key in sort(union(P.keys, C.keys)):
      if key not in P: changes += {op:"source_added", source_key:key}; continue
      if key not in C: changes += {op:"source_removed", source_key:key}; continue

      compare source fields: name, alt_names(set), lang, nsfw, flavors(set), primary, publish
      if primary changed: changes += {op:"primary_changed", from, to, trace:selection_trace(curr,key)}

      EP = index(P[key].endpoints, key=endpoint_key)
      EC = index(C[key].endpoints, key=endpoint_key)
      for ek in sort(union):
          endpoint_added / endpoint_removed
          compare: technique, base_url, mirrors(set), params(canonical),
                   capabilities(set), license, retired, upstream.commit,
                   health.state, health.evidence_level
      compare aliases by (from,to,type): alias_added / alias_removed
      compare host_cluster: host_added / host_removed

  compare overrides ledger: override_added / revoked / expired
  sort changes by (op, source_key, endpoint_key, field)
  return {schema_version, prev_sha, curr_sha, counts:{...}, changes}
```

Kurallar:

- Karşılaştırma **çözümlenmiş** veri üzerinde; ham adaptör çıktısı diff'e girmez.
- Kümeler (`capabilities`, `flavors`, `mirrors`, `host_cluster`) sırasız karşılaştırılır.
- `params` ve `evidence` kanonik JSON ile karşılaştırılır (§8.1).
- `checked_at`, `generated_at`, `collected_at` diff'te **gösterilmez** (gürültü).
  Kanıt değişimi `health.state`/`evidence_level` üzerinden görünür.
- Diff çıktısı `dataset_sha`'ya girmez; ayrı dosya (`snapshots/<UTC>.diff.json`) veya
  stdout. Kapı kararı Rol 11'in işidir; bu belge yalnız veri üretir.
- Aynı snapshot iki kez diff'lenirse aynı çıktı (deterministik sıralama).

---

## 8. `dataset_sha` (deterministik)

### 8.1 Kanonikleştirme

- UTF-8, BOM yok, LF.
- Nesne anahtarları Unicode kod noktası sırasına göre artan.
- Dizi sırası anlamlıysa korunur; anlamsızsa (kümeler) anahtar/değer sırasına göre sıralanır.
- Sayılar: tam sayı ondalık, üs yok, `-0` yok. Ondalık kullanılmaz (skorlar tam sayı).
- `null` alanlar yazılmaz; boş dizi `[]` olarak yazılır.
- String kaçışı RFC 8785 (JCS) kuralları.
- Kanonik JSON'dan sonra `sha256` → 64 küçük hex.

### 8.2 Hash kapsamı

`dataset_sha = sha256(canonical({schema_version, flavors, sources[]}))`

- `sources` `source_key`'e göre sıralı; her source içinde `endpoints` `endpoint_key`'e,
  `identity.aliases` `(host,type)`'a, `host_cluster` sözlük sırasına göre.
- **Hariç tutulan (VOLATILE) alanlar:** `dataset.generated_at`, `dataset.dataset_sha`,
  `ingest.collected_at`, `health.checked_at`, `health.evidence` içindeki `*_at` anahtarları,
  `run_id`, `previous`, `inputs`.
- `health.state`, `health.evidence_level`, `license`, `retired`, `publish.state` **dahildir**.
- Override defterinin kendisi hariç; uygulanmış sonuç (`overrides[]` etkin id listesi ve
  değişen alanlar) dahildir. Etkisiz/expired override sha'yı değiştirmez.
- `inputs[]` ayrı tutulur (`path` + `sha256`); izlenebilirlik için yayınlanır, sha'ya girmez.

Determinizm testi (Rol 07/13 için kapı):

1. Aynı girdi dosyaları + aynı override defteri → iki koşu → **aynı** `dataset_sha`.
2. Yalnız `checked_at` değişirse → `dataset_sha` **değişmez**.
3. `health.state` `unknown`→`verified` → `dataset_sha` **değişir**.
4. `params` içinde anahtar sırası değişirse → `dataset_sha` **değişmez**.

---

## 9. Seçim politikası

Her source için `primary` seçimi. Sıra kesin; erken aşama kazanırsa sonrakiler bakılmaz.

### 9.1 Sert kapılar (geçemeyen aday listeye girmez)

| # | Kapı | Kural |
|---|---|---|
| G1 | `retired` | `true` ise aday değil |
| G2 | lisans | `apache-2.0`, `mit`, `bsd-*`, `proprietary` (kendi kodumuz) geçer. `gpl-3.0` yalnız `gpl` flavor'ında (şu an yok) → mevcut flavor'larda **elenir**. `none` yalnız `manual-overrides` adaptöründe ve veri-only ise geçer |
| G3 | sağlık | `blocked` / `unsupported` elenir |
| G4 | yetenek | `{list, chapters, pages, images}` alt kümesi zorunlu |
| G5 | suppress | `suppress` override'ı olan endpoint elenir |

### 9.2 Sıralama (lexicographic tuple, küçük kazanır)

1. **`pin_primary` override** (geçerli ve aday kapılardan geçmişse)
2. **`health.state`**: `verified`=0, `unknown`=1
3. **`health.evidence_level`**: `runtime`=0, `site-manual`=1, `upstream-only`=2, `none`=3
4. **`capability_score`** (büyük iyi, negatifi alınır):
   `list=3, search=2, filters=1, pagination=1, chapters=2, pages=3, images=3,
   auth=0, cloudflare=1, mirrors=1`
5. **Kendi motoru**: `adapter == pulsar-engine` = 0, diğer = 1
6. **Tazelik**: `health.checked_at` en yeni = 0 (yoksa sona)
7. **`endpoint_key`** sözlük sırası (son ve deterministik eşitlik bozucu)

### 9.3 Primary değişim kuralları (histerezis)

- Upstream commit güncellenmesi primary'yi **değiştirmez** (V3-MIMARI §5).
- Incumbent kapılardan geçiyorsa ve meydan okuyan aynı `health.state` + aynı
  `evidence_level` ise primary **değişmez** (skor farkı tek başına yetmez).
- Meydan okuyan `verified` ve incumbent `unknown` ise devralır.
- Incumbent G3'ü kaybederse (blocked/unsupported) veya `retired` olursa:
  sıradaki uygun aday primary olur; aday yoksa source `unpublishable`, silinmez.
- `pin_primary` her zaman kazanır (kapılar içinde); süresi dolunca normal sıralamaya döner.
- Primary her değişimde `selection_trace` üretir (aday listesi + elenme nedeni);
  diff'e yazılır, veri setine yazılmaz.

### 9.4 Yayın durumu

| `publish.state` | Koşul | Nerede görünür |
|---|---|---|
| `publishable` | En az bir aday `health.state=verified` **ve** `evidence_level=runtime`, kapılar tamam | İlgili flavor |
| `test-only` | Aday var ama runtime kanıtı yok | `test` flavor / geliştirme |
| `unpublishable` | Hiç aday yok veya tümü kapılarda elendi | Hiçbir flavor; diff'te raporlanır |

Bu belgedeki 8 kayıt `test-only`: hiçbiri runtime doğrulanmadı. Paradox'un
`site-manual` kanıtı yayın kapısı için yeterli değildir; yalnız primary sıralamasında
`upstream-only`'den üstündür.

---

## 10. Açık noktalar / doğrulanmayanlar

- `versionId` (2) alanının InitManga'da ne yaptığı **doğrulanmadı**; yalnız taşınır,
  davranışa etki ettiği varsayılmaz.
- Ragnar'da `latestUrlSlug` override edilmemiş; `son-guncellemeler` yolunun sitede
  gerçekten çalıştığı ölçülmedi.
- 7 InitManga sitesinin hiçbirinde liste/bölüm/okuyucu ölçümü yok; `health=unknown` doğru değer.
- Paradox ölçümleri `PARADOX-BEHAVIOR.md`'deki tarihli curl kanıtlarına dayanır; motor
  koşusu değildir.
- Alias örnekleri bu belgede gerçek hostlarla **üretilmedi**; gerçek mirror/redirect
  kenarları ancak ölçümle eklenir. Kural tablosu (C1–C10) kanıt bekler, varsayım değildir.
- `dataset_sha` için RFC 8785 uyumu hedeflenir; Rol 07 hangi kütüphaneyi kullandığını
  yazmalı, farklı kanonikleştirme farklı sha üretir.

## 11. Hizalama

- 2026-12-03 — Doc Aligner: endpoint şemasına üst düzey `hooks` alanı eklendi
  (`array<string>`); hook kimlikleri `params` içine yazılmaz. Paket adı `tr.pulsar.v3.core`;
  `PageRef`/`ChapterReadResult` bu belgede tanımlanmaz, ENGINE-CONTRACT §2.2 kanoniktir.
