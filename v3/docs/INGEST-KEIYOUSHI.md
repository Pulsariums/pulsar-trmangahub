# Keiyoushi Adaptörü — Ingest Tasarımı

| Alan | Değer |
|---|---|
| Rol | 06 — Keiyoushi Adapter |
| Tarih | 2026-12-03 |
| Girdi | `.work/v3/keiyoushi-source/src/tr/*/build.gradle.kts`, aynı ağaçtaki `*.kt`, `v3/data/engines.json`, `v3/data/upstreams.json`, `v3/schemas/source.schema.json` |
| Upstream pin | `5582de79d8aefcc287371fe28ab455d0dd93e54c` (`v3/data/engines.json`, `upstreams.json`) |
| Çıktı | Bu belge + §5'teki ham havuz şeması |
| Kod kopyası | Yok. Yalnız alan/override okuması yapıldı. |

Bu belge `pulsar3 ingest --adapter keiyoushi-source` için **girdi/çıktı sözleşmesini**
ve 98 TR kaynağının bugünkü alan doluluk tablosunu tanımlar. Kaynak seçimi, `primary`,
flavor süzgeci ve yayın kararı bu belgenin dışındadır; onlar `merge`, `verify`, `build`
komutlarının işidir (`V3-MIMARI.md` §4-6, `PULSAR3-CONTRACT.md` §6-9).

---

## 0. Kanıt tabanı

Aşağıdaki sayılar bu görevde yerel klondan okunmuştur; GitHub API kullanılmadı.

| Ölçüm | Değer | Kaynak |
|---|---|---|
| TR site dizini | 98 | `ls .work/v3/keiyoushi-source/src/tr` |
| `build.gradle.kts` | 98 | aynı ağaç |
| `*.kt` dosyası | 161 | `find src/tr -name '*.kt'` |
| `@Source` sınıfı | 98 | `grep -rl '@Source'` |
| `lib-multisrc` motor dizini | 86 | `ls lib-multisrc` |
| `theme` tanımlı site | 62 | `grep -l 'theme ='` |
| `theme` yok (direct) | 36 | 98 − 62 |
| `engines.json` site sayısı | 98 | node okuması |
| `engines.json` dağılımı | direct 36, madara 27, mangathemesia 15, uzaymanga 7, initmanga 7, duckscans 3, zeistmanga 3 | aynı dosya |
| `engines.json` `lib_version` | 98/98 = `1.6` | aynı dosya |
| `engines.json` `content_warning` | SAFE 57, MIXED 21, NSFW 20 | aynı dosya |

Doğrulanan altı `lib-multisrc` dizini: `madara`, `mangathemesia`, `uzaymanga`,
`initmanga`, `zeistmanga`, `duckscans`.

---

## 1. Girdi ağacı ve kapsam

```
<source>/
  src/tr/<slug>/build.gradle.kts          # zorunlu, site kaydı
  src/tr/<slug>/src/.../<Sinif>.kt        # @Source sınıfı + Dto/Filters
  lib-multisrc/<theme>/                   # motor varsayılanları (opsiyonel okuma)
```

- `slug` = `src/tr` altındaki **dizin adı**. Başka bir slug alanı yoktur.
- Site sınıfı her zaman `<slug>/src/eu/kanade/tachiyomi/extension/tr/<slug>/` altında
  değildir; bazı sitelerde `Dto.kt`/`Filters.kt` aynı dizinde, bazılarında sınıf dosyası
  farklı ad taşır. Bu yüzden sınıf dosyası **dizin altında `@Source` işaretli ilk `*.kt`**
  olarak bulunur, sabit yol varsayılmaz.
- Ingest ağa çıkmaz. `lib-multisrc` yalnız `theme` dizininin var olup olmadığını
  doğrulamak için okunur; motor kodu çalıştırılmaz, kopyalanmaz.

---

## 2. `build.gradle.kts` alan eşlemesi

### 2.1 Gözlenen DSL sözlüğü

98 dosyada görülen üst düzey ve `source` anahtarları:

```kotlin
keiyoushi {
    name = "<string>"                  // 98/98
    theme = "<string>"                 // 62/98, opsiyonel
    versionCode = <int>                // 98/98
    contentWarning = ContentWarning.<SAFE|MIXED|NSFW>  // 98/98
    libVersion = "<string>"            // 98/98
    deeplink {                         // 35/98, opsiyonel
        host("<host>")                 // toplam 28 satır
        path("<regex>")                // toplam 55 satır
    }
    source {
        name = "<string>"              // 2/98, opsiyonel
        versionId = <int>              // 15/98, opsiyonel
        id = <long>L                   // 2/98, opsiyonel
        lang = "<string>"              // 98/98
        baseUrl = "<url>"              // 94/98
        baseUrl {                      // 4/98
            custom("<url>")
        }
    }
}
```

### 2.2 Alan → ingest eşlemesi

| DSL alanı | Zorunlu | Gözlenen doluluk | Ingest alanı | Kural |
|---|---|---|---|---|
| dizin adı | evet | 98/98 | `slug` | Kimlik. Başka yerde slug override yok. |
| `keiyoushi.name` | evet | 98/98 | `extension_name` | Eklenti/paket görünen adı. |
| `source.name` | hayır | 2/98 | `source_name` | Varsa `source_name`, yoksa `extension_name`. |
| `theme` | hayır | 62/98 | `theme`, `engine` | Yoksa `engine = "direct"`. |
| `versionCode` | evet | 98/98 | `packaging.version_code` | `0` geçerli değerdir; "yok" sayılmaz. |
| `contentWarning` | evet | 98/98 | `content_warning`, `nsfw` | `NSFW` → `nsfw=true`; `MIXED`/`SAFE` → `false`. |
| `libVersion` | evet | 98/98 | `packaging.lib_version` | 98/98 `"1.6"`. |
| `deeplink.host/path` | hayır | 35/98 | `deeplink` | Kaynak sırası korunur. |
| `source.lang` | evet | 98/98 | `lang` | 98/98 `"tr"`. |
| `source.baseUrl` (inline) | evet* | 94/98 | `base_url` | İlk `https://...`; sonda `/` varsa kırpılır. |
| `source.baseUrl { custom(...) }` | evet* | 4/98 | `base_url`, `mirrors` | İlk `custom` → `base_url`; kalanlar → `mirrors`. Gözlenen 4 sitede tek `custom` var. |
| `source.versionId` | hayır | 15/98 | `packaging.version_id` | Paketleme meta verisi; kimlik değil. |
| `source.id` | hayır | 2/98 | `packaging.source_id` | Eski sayısal kimlik; kimlik değil. |

\* `baseUrl` 98/98 dosyada var; 94 inline, 4 blok biçiminde. Blok biçimi de `baseUrl`
sayılır. Bugünkü `map-engines` yardımcısı `baseUrl` sonrası ilk `http` değerini aldığı
için iki biçimi de doğru okur (`v3/tools/src/main.rs`, `base_url()`).

### 2.3 Çıkarım sırası (deterministik)

1. `slug` = dizin adı (dosya sistemi sırası; `sort()` sonrası).
2. `extension_name` = `keiyoushi { name = "..." }` içindeki ilk string.
3. `source_name` = `source { name = "..." }` varsa o, yoksa `extension_name`.
4. `theme` = `theme = "..."` varsa değeri; yoksa `"direct"`.
5. `engine` = `theme` (bkz. §3.2 doğrulaması).
6. `content_warning` = ilk `ContentWarning.<X>`; yoksa `"UNSPECIFIED"`.
7. `nsfw` = `content_warning == "NSFW"`.
8. `base_url` = `source` bloğu içindeki ilk `http...` değeri; sonda `/` kırpılır.
9. `mirrors` = `baseUrl { custom(...) }` içindeki ilk değer dışındakiler.
10. `packaging.*` = `versionCode`, `libVersion`, `versionId`, `id`.
11. `deeplink` = `deeplink` bloğundaki `host(...)`/`path(...)` çiftleri, kaynak sırasıyla.
12. `source_file` = `src/tr/<slug>/build.gradle.kts`.

**Tuzaklar (bu ağaçta doğrulandı):**

- `name =` 100 kez geçer; 98 `keiyoushi.name` + 2 `source.name`.
  İlk eşleşmeyi almak `nemesisscans` ve `trmanga` için **eklenti adını** verir:
  `Nemesis scans` / `Tr Manga`. Uygulama içi kaynak adı ise `Nemesisscans` / `TrManga`.
  Bu yüzden iki alan ayrı tutulur; `source_name` önceliklidir.
- `versionCode = 0` 22 sitede görülür. `0` "alan yok" değildir.
- `theme` yokluğu `direct` demektir; `theme` ile parent sınıf ayrı doğrulanır (§3.2).
- `contentWarning.MIXED` 21 sitede `nsfw=false` üretir. Bu, mevcut `engines.json`
  davranışıdır; `tr` flavor'a MIXED kaynaklar girer. Karar `merge`/`build` politikasına
  aittir; ingest ham `content_warning` alanını korur, yorum katmaz.
- 4 `baseUrl { custom(...) }` sitesi: `laviniafansub`, `mangadusleri`, `mindafansub`,
  `siyahmelek`. Dördünde de tek `custom` satırı okundu.

---

## 3. Site sınıfı ve override çıkarımı

### 3.1 Sınıf dosyasını bulma

- `<slug>/src/**/*.kt` içinde `@Source` işaretli sınıf aranır.
- 98/98 sitede tam olarak bir `@Source` sınıfı bulundu.
- Parent, sınıf bildiriminin `:` sonrasındaki ilk tiptir:
  `abstract class X : Parent(`, `abstract class X :\n    Parent(),`.
- Satır bölünmüş iki örnek: `holyscans` (`: KeiSource(),`) ve `koreliscans`
  (`: MangaThemesia(), ConfigurableSource`). Parser satır sonuna değil, `:` sonrası
  dengeli ifadeye bakmalıdır.

### 3.2 Parent sınıf → engine doğrulaması

| Parent | Site sayısı | `theme` karşılığı | Not |
|---|---|---|---|
| `KeiSource` | 35 + 1 (holyscans, satır bölünmüş) = 36 | `direct` | Tam özel kaynak; V3'te karşılığı yok. |
| `Madara` | 22 | `madara` | |
| `MadaraNoAjax` | 5 | `madara` | Varyant: `params.variant = "noajax"`. |
| `MangaThemesia` | 14 + 1 (koreliscans, satır bölünmüş) = 15 | `mangathemesia` | `koreliscans` ayrıca `ConfigurableSource`. |
| `UzayManga` | 7 | `uzaymanga` | |
| `InitManga` | 7 | `initmanga` | |
| `ZeistManga` | 3 | `zeistmanga` | |
| `DuckScans` | 3 | `duckscans` | |

Toplamlar `theme` dağılımıyla birebir tutar (36 + 27 + 15 + 7 + 7 + 3 + 3 = 98).
`MadaraNoAjax` siteleri: `ghosthentai`, `hayalistic`, `lunascans`, `outcatsscans`,
`webtoonhatti`; beşinin de `theme = "madara"`.

Bu tablo **toplam** doğrulamasıdır. Site bazında `theme` ↔ parent çapraz kontrolü
bu görevde tamamlanmadı; rol 19'un işidir (§9).

### 3.3 `slug` ve `url` override'ı yok

98 sitenin hiçbirinde `override val slug`, `override val url`, `override val baseUrl`
veya `override val lang` **bulunmadı** (`grep` boş döndü). Bu alanlar yalnız
`build.gradle.kts` + dizin adından gelir. Ingest'te bu override'ları aramak gereksizdir;
aranırsa yanlış negatif üretir.

### 3.4 Override envanteri (doğrulanmış sayılar)

`override val` alanları:

| Alan | Tekrar | Hangi grupta |
|---|---:|---|
| `chapterDateFormat` | 22 | themed (Madara ailesi) |
| `chapterMode` | 14 | themed |
| `supportsFilterFetching` | 11 | direct |
| `popularUrlSlug` | 7 | themed (InitManga) |
| `mangaUrlDirectory` | 7 | themed |
| `chapterUrlSelector` | 7 | themed |
| `cdnUrl` | 7 | themed (UzayManga ağırlıklı) |
| `latestUrlSlug` | 6 | themed (InitManga) |
| `mangaDetailsSelectorStatus` | 5 | themed |
| `seriesTypeSelector` | 4 | themed |
| `mangaDetailsSelectorThumbnail` | 4 | themed |
| `supportsLatest` | 3 | 2 direct + 1 themed |
| `siteZone` | 3 | themed (InitManga) |
| `mangaSubString` | 3 | themed |
| `mangaDetailsSelectorTitle` / `Description` / `Author` | 3'er | themed |
| `mangaDetailsSelector` | 3 | themed |
| `altNameSelector` | 3 | themed |

`override val` taşıyan site sayısı: **63** (49 themed + 14 direct).
`override (suspend) fun` taşıyan site sayısı: **58** (22 themed + 36 direct).
Hiç override taşımayan site: **10** (hepsi themed).

Themed 62 sitenin kesişimsiz kırılımı:

| Durum | Site | Yorum |
|---|---:|---|
| Hiç override yok | 10 | Yalnız `baseUrl`/ad; tema varsayılanı yeter. |
| Yalnız `override val` (method yok) | 30 | Deklaratif; `params` ile taşınabilir. |
| Yalnız method, ağ ayarı | 2 | `mangakusu`, `moondaisyscans`; `network` yeter. |
| Yalnız method, parse/akış | 1 | `koreliscans`; hook adayı. |
| Hem `override val` hem method | 19 | 14'ü hook, 5'i yalnız ağ ayarı; 19'u da `params` taşır. |

Kesişimli (tek etiket değil) özet:

- **Ağ-ayarı-only 7 site:** `mangakusu`, `moondaisyscans` (val yok);
  `niverafansub`, `opiatoon`, `ruyamanga`, `tonizutoon`, `yaoiflix` (val var).
- **Hook adayı 15 site:** `aesirscans`, `averisfansub`, `ghosthentai`, `kazescans`,
  `koreliscans`, `laviniafansub`, `lunascans`, `mangatilkisi`, `merlinmanga`,
  `milasub`, `nonafansub`, `raindropfansub`, `sacguzellik`, `strayfansub`,
  `summertoon` (14'ü ayrıca `override val` taşır).
- **Hiç override taşımayan 10 site:** `ailurascans`, `duckscans`, `gafeland`,
  `gaiatoon`, `nirvanamanga`, `oblivionscans`, `outcatsscans`, `patimanga`,
  `sereinscan`, `zenithscans`.

Bu yüzden `treatment.kind` tek etikettir; gerçek ihtiyaç `params + network` veya
`params + hook` olabilir. Ingest satırı bunu `treatment` yanında `overrides` ve
`remote_filter_fetching` ile ayrı ayrı taşır.

### 3.5 Filtreler

- `Filters.kt` dosyası: **29** sitede var.
- `getFilterList` override'ı: **32** sitede var; tamamı `direct`.
- `supportsFilterFetching` (uzak filtre): **11** direct sitede.
- Direct 36 sitenin 4'ünde `getFilterList` yok: `faichisubs`, `juratempest`,
  `sunsetmanga`, `ucracizgiroman`.
- Themed 62 sitenin hiçbirinde `getFilterList` override'ı yok; filtreler tema
  varsayılanından gelir.

Filtre sınıfları siteye özel adlar taşır (`SortFilter`, `TypeFilter`, `StatusFilter`,
`GenreFilter`, `TranslationStatusFilter`, `SortDirectionFilter`, `ScoreFilter`,
`OrderFilter`, `OnlyFreeFilter`, `DateFilter`, `ContentTypeFilter`, `CompletedFilter`,
`AgeFilter`, `AdultFilter`). Bunlar **kod**dur; ingest yalnız `custom_filters=true`
işaretini ve sınıf adlarını kaydeder, filtre seçeneklerini JSON'a çevirmez. Seçenek
listeleri çalışma zamanında üretiliyor olabilir; bu görevde okunmadı.

### 3.6 Override çıkarım algoritması

```
for each `override val NAME [: TYPE] = VALUE` in class file:
    kind = literal(VALUE)   # string | int | bool | enum | zone | list | expr
    if value tek satır ve tırnaklı/sayısal/enum ise:
        record(NAME, unquoted/raw, kind)
    else:
        record(NAME, raw_text, "expr")   # değer yorumlanmaz
```

- Değer **Kotlin olarak çalıştırılmaz**; `ZoneOffset.UTC` gibi ifadeler `raw` olarak
  saklanır.
- Çok satırlı değerler (ör. `listOf(...)`) bir sonraki `override` veya blok kapanışına
  kadar alınır; bugünkü 98 sitede `override val` değerleri tek satırdır.
- Aynı ad birden çok kez geçerse sonuncusu değil, **ilk** bildirim geçerlidir; çakışma
  `warnings[]`'e yazılır.

---

## 4. `engine=direct` → hook gereksinimi

### 4.1 Kanıt

- 36 direct sitenin **36'sı da** `KeiSource` tabanlıdır (35 doğrudan + `holyscans`
  satır bölünmüş).
- 36/36 sitenin `override (suspend) fun` bildirimi vardır; 31'inde `parseAs` (JSON),
  21'inde `Jsoup`/`asJsoup` kullanımı görülür (kesişimli).
- 15'inde `rateLimit`, 21'inde `configureClient`/`OkHttpClient`, 9'unda `WebView`,
  2'sinde tercih ekranı (`getPreferencesLazy`/`setupPreferenceScreen`), 1'inde
  `DDoSGuardInterceptor`, 1'inde `UnscramblerInterceptor` (canvas), 1'inde
  `AssetTokenInterceptor` var.
- `ENGINE-CONTRACT.md` §6/§8.3: hook, **var olan bir motorun** kapsamadığı tek siteye
  özel küçük sapmadır; `POST`/JSON/AES gibi akışlar hook'a yazılmaz, motor adayıdır.
  Hook 120 satırı veya 2 noktayı aşarsa site "motor adayı" olur.

### 4.2 Karar

`engine=direct` için **hook tek başına yeterli değildir**: hook'un bağlanacağı bir
motor yoktur. Doğru teknik:

| Direct site profili | Önerilen |
|---|---|
| JSON API, siteye özel yollar/DTO'lar | Yeni motor adayı (`engine:<yeni>`), tam port. Hook değil. |
| HTML + Jsoup, siteye özel akış | Yeni motor adayı; iki site aynı şekli paylaşırsa ortak motor. |
| Şifreleme/canvas/challenge (mangadenizi, mangatr) | Motor adayı; hook'a yazılmaz. |
| Token/DDoS/WebView (`seitoon`, `mangatr` ve 9 WebView sitesi) | `network` profili + motor içi küçük kanca. |
| Yalnız hız/başlık ayarı | `network` profili; kod gerekmez. |

Sonuç: 36 direct site **36 tam port** demektir. Bunların hiçbiri `hook:<slug>` ile
yayına alınamaz; ham havuzda `treatment.kind="native"` ve
`technique_hint="native:kotlin"` taşır, rol 18 sınıflandırmasından sonra
`engine:<ad>` olur.

Themed siteler için **birincil** ihtiyaç: 15 sitede hook (parse/akış), 7 sitede
`network` profili, 30 sitede `params`, 10 sitede hiçbir şey. Bu etiketler öncelik
sırasına göredir (`hook` > `network` > `params` > `none`); 5 sitede `network` ile
birlikte `params` da gerekir (§3.4).

### 4.3 36 direct sitenin mekanizma özeti

| Sinyal | Site sayısı | Siteler (kanıt dosyası) |
|---|---:|---|
| `parseAs` (JSON) | 31 | `parseAs` yok: `mangadusleri`, `mangamac`, `trmanga`, `webtoonoku`, `xiaoaitoon` |
| `Jsoup`/`asJsoup` | 21 | `araznovel`, `hattorimanga`, `hattoriscans`, `holyscans`, `mangadiyari`, `mangadusleri`, `mangamac`, `mangaship`, `mangatr`, `monomanga`, `nemesisscans`, `okutoon`, `piescans`, `seitoon`, `sleptmanga`, `sunsetmanga`, `toontaku`, `trmanga`, `ucracizgiroman`, `webtoonoku`, `xiaoaitoon` |
| `rateLimit` | 15 | `aerotoon`, `hattorimanga`, `hattoriscans`, `juratempest`, `mangacix`, `mangadiyari`, `mangadusleri`, `mangakutuphanem`, `mangaportali`, `mangatr`, `mangawt`, `mangitto`, `monomanga`, `toontaku`, `webtoonoku` |
| `WebView` | 9 | `araznovel`, `golgebahcesi`, `hattorimanga`, `holyscans`, `kairatoon`, `mangadusleri`, `mangakutuphanem`, `mangatr`, `trmanga` |
| Tercih ekranı | 2 | `holyscans`, `mangakutuphanem` |
| `DDoSGuardInterceptor` | 1 | `mangatr` |
| `UnscramblerInterceptor` (canvas) | 1 | `mangadenizi` |
| `AssetTokenInterceptor` | 1 | `seitoon` |
| `getFilterList` | 32 | 4'ü yok: `faichisubs`, `juratempest`, `sunsetmanga`, `ucracizgiroman` |

Bu tablo site başına **tek** sınıflandırma değildir; bir sitede birden çok sinyal
olabilir. Amaç, tam port kapsamını ve `network` ihtiyacını önceden görmektir.

---

## 5. Ingest JSON şeması

### 5.1 Belge

`ingest --adapter keiyoushi-source` tek belge üretir:

```jsonc
{
  "schema_version": 1,
  "adapter": "keiyoushi-source",
  "upstream": {
    "repo": "keiyoushi/extensions-source",
    "commit": "<40-hex>",
    "source_root": "<verilen --source yolu>",
    "license": "Apache-2.0"
  },
  "generated_at_unix": 1796279582,
  "counts": { "sites": 98, "direct": 36, "themed": 62, "themes": 6,
              "flavors": { "tr": 78, "tr18": 20 } },
  "input_sha": "sha256:<hex>",
  "dataset_sha": "sha256:<hex>",
  "warnings": [],
  "errors": [],
  "sites": [ /* §5.2 */ ]
}
```

- `input_sha`: `slug` sırasında `build.gradle.kts` + `@Source` sınıf dosyasının
  baytları + commit üzerinden SHA-256.
- `dataset_sha`: `generated_at_unix`, `dataset_sha` ve `health.checked_at` dışlanarak
  kanonik JSON üzerinden SHA-256 (§6).
- `counts` türetilmiş alandır; elle yazılmaz.

### 5.2 Site satırı

```jsonc
{
  "id": "keiyoushi-source:tr/paradoxscans",
  "slug": "paradoxscans",
  "source_name": "Paradox Scans",
  "extension_name": "Paradox Scans",
  "lang": "tr",
  "content_warning": "SAFE",
  "nsfw": false,
  "flavors": ["tr"],
  "theme": "initmanga",
  "engine": "initmanga",
  "parent_class": "InitManga",
  "variant": null,
  "base_url": "https://paradoxscans.com",
  "base_url_form": "inline",
  "mirrors": [],
  "deeplink": [],
  "packaging": {
    "version_code": 0,
    "version_id": null,
    "source_id": null,
    "lib_version": "1.6"
  },
  "overrides": [
    { "name": "popularUrlSlug", "value": "manga-ranking", "kind": "string" },
    { "name": "latestUrlSlug", "value": "recently-updated", "kind": "string" },
    { "name": "siteZone", "value": "ZoneOffset.UTC", "kind": "expr" }
  ],
  "custom_filters": false,
  "filter_classes": [],
  "remote_filter_fetching": false,
  "supports_latest": null,
  "hooks": [],
  "retired": false,
  "treatment": {
    "kind": "params",
    "technique_hint": "engine:initmanga",
    "reason": "theme + yalnız deklaratif override"
  },
  "upstream": {
    "repo": "keiyoushi/extensions-source",
    "commit": "<40-hex>",
    "path": "src/tr/paradoxscans"
  },
  "source_file": "src/tr/paradoxscans/build.gradle.kts",
  "class_file": "src/tr/paradoxscans/src/eu/kanade/tachiyomi/extension/tr/paradoxscans/ParadoxScans.kt",
  "health": { "state": "unknown" }
}
```

`supports_latest: null` = sınıfta `supportsLatest` bildirimi yok; motorun varsayılanı
geçerli. `retired`, upstream'den düşen kayıtlar için `merge` tarafından işaretlenir;
ingest yeni satırda `false` yazar. `flavors` türetilmiştir: `nsfw=false` → `tr`,
`nsfw=true` → `tr18` (98 site için 78 + 20; `counts.flavors`).

`treatment.kind` değerleri (öncelik: `native` > `hook` > `network` > `params` > `none`):

| Değer | Anlam | Bu ağaçta sayı |
|---|---|---:|
| `none` | Tema varsayılanı + `baseUrl` yeter | 10 |
| `params` | Yalnız `override val` deklaratif alanlar | 30 |
| `network` | Yalnız `configureClient`/`configureHeaders` | 7 |
| `hook` | Parse/akış `override fun` | 15 (themed) |
| `native` | `direct`; tam port / yeni motor adayı | 36 |

5 `network` sitesi ayrıca `params` taşır; bu tablo **birincil** etiketi gösterir.

`technique_hint` ve `hooks`:

- themed → `technique_hint = "engine:<theme>"` (`engine:madara` +
  `params.variant:"noajax"` dahil). Hook gerekiyorsa `technique` değişmez;
  `hooks: ["hook:<slug>"]` eklenir.
- direct → `technique_hint = "native:kotlin"` (rol 18 sonrası `engine:<ad>` olabilir).
- `hook:<slug>` **tek başına technique olmaz**; her zaman bir `engine:<ad>` tabanının
  yanında `hooks[]` girdisidir.

### 5.3 Ingest → `source.schema.json` eşlemesi

Ham havuz satırı doğrudan `sources.json` değildir; `merge` dönüştürür:

| Ham alan | `source.schema.json` alanı | Not |
|---|---|---|
| `id` | `endpoints[].id` | `keiyoushi-source:tr/<slug>` |
| `base_url` | `endpoints[].base_url` | |
| `mirrors` | `endpoints[].mirrors` | |
| `engine`/`technique_hint` | `endpoints[].technique` | `engine:<ad>` / `native:kotlin`; hook tek başına technique değil |
| `overrides` + `deeplink` + `variant` | `endpoints[].params` | Ad → değer; `deeplink` ayrı anahtar |
| `custom_filters` / `remote_filter_fetching` / `supports_latest` | `endpoints[].params` | Kanıt değil, ipucu; `capabilities`'e yazılmaz |
| `hooks[]` | `endpoints[].params.hooks` | Şemada `hooks` alanı yok (geçici) |
| `treatment.kind` | `endpoints[].params.treatment` | Geçici; şemada `hooks` alanı yok |
| `upstream` | `endpoints[].upstream` | |
| `health` | `endpoints[].health` | Ingest her zaman `unknown` |
| `source_name` | `sources[].name` | `primary` seçimi `merge`'de |
| `flavors[]` | `sources[].flavors` | `nsfw` türevi; `merge` gruplar |

Kurallar:

- Ingest `capabilities` alanını **hiç doldurmaz**; `health.state=unknown` yazar.
  `verified` ve yetenek listesi yalnız `probe` sonrası gelir
  (`PULSAR3-CONTRACT.md` §5, §7). `custom_filters`/`supports_latest` gibi ipuçları
  `params` altında taşınır.
- `hooks` alanı `source.schema.json`'da yok; `ENGINE-CONTRACT.md` §10'daki geçici
  çözüm gereği `params.hooks` altında taşınır.
- `source_key` ham havuzda **üretilmez**. `merge` üretir; kimlik kuralı rol 05'in
  `DATASET-MODEL.md` belgesine aittir (bu depoda yok — `PULSAR3-CONTRACT.md` §0).

---

## 6. Idempotentlik ve determinizm

### 6.1 Anahtarlar

| Anahtar | Değer | Değişmezlik |
|---|---|---|
| `slug` | dizin adı | Dizin yeniden adlandırılmadıkça sabit |
| `id` | `keiyoushi-source:tr/<slug>` | Slug'a bağlı; ada bağlı değil |
| endpoint dedupe | `(repo, technique, parser_id\|domain, lang)` | `V3-MIMARI.md` §4 |
| `input_sha` | commit + dosya baytları | Aynı commit + aynı ağaç → aynı |
| `dataset_sha` | kanonik JSON | `--now` ve commit sabitse aynı |

### 6.2 Kurallar

1. **Sıralama:** `sites[]` `slug` artan (bayt sırası). `overrides[]` ad artan.
   `deeplink[]` kaynak sırası (anlam taşır). `warnings[]`/`errors[]` kod artan.
2. **Zaman:** `generated_at_unix` yalnız `--now` ile pinlenir; hash'e girmez.
   `health.checked_at` ingest'te yok; varsa hash dışıdır.
3. **Yeniden koşu:** Aynı `id` + aynı gövde → satır değişmez. Gövde değişirse satır
   güncellenir; `id` değişmez.
4. **Silinen site:** Upstream'de dizin yoksa satır havuzdan **düşürülmez**; `retired:true`
   ile işaretlenir. Fiziksel silme `merge`/`publish` kararıdır (`V3-MIMARI.md` §4).
5. **Yeniden adlandırma:** `slug` değişirse yeni `id` oluşur; eski `id` `retired` kalır.
   Aynı `base_url` + `lang` eşleşmesi `aliases[]` için ipucudur; otomatik birleştirme
   yapılmaz.
6. **Çakışma:** İki site aynı `(engine, base_url host, lang)` üretirse ikisi de yazılır;
   `warnings[]`'e `duplicate_candidate` eklenir. Tekilleştirme `merge`'in işidir.
7. **Yazma:** `--out` atomik yazılır (geçici dosya + rename). Snapshot her koşuda yeni
   dosyadır; dosya adı UTC'ye bağlıdır. Byte-özdeşlik iddiası **pool** içindir,
   snapshot dosya adı için değil.

### 6.3 `dataset_sha` dışlamaları

- `generated_at_unix`
- `dataset_sha` (kendisi)
- `health.checked_at` (varsa)

Bu üçü dışında tüm alanlar hash'e girer. `input_sha` da hash'e girer; böylece aynı
girdi ağacı aynı sonucu verir.

---

## 7. 98 sitenin alan doluluk oranı

### 7.1 Doluluk

| Alan | Dolu | Oran | Not |
|---|---:|---:|---|
| `slug` (dizin) | 98 | 100.0% | |
| `keiyoushi.name` | 98 | 100.0% | |
| `source.name` | 2 | 2.0% | `nemesisscans`, `trmanga` |
| `lang` | 98 | 100.0% | 98/98 `tr` |
| `baseUrl` (inline) | 94 | 95.9% | |
| `baseUrl { custom }` | 4 | 4.1% | |
| `baseUrl` toplam | 98 | 100.0% | |
| `contentWarning` | 98 | 100.0% | |
| `libVersion` | 98 | 100.0% | 98/98 `1.6` |
| `versionCode` | 98 | 100.0% | `0` dahil |
| `theme` | 62 | 63.3% | Yoksa `direct` |
| `deeplink` | 35 | 35.7% | 55 `path` + 28 `host` satırı |
| `source.versionId` | 15 | 15.3% | |
| `source.id` | 2 | 2.0% | `ghosthentai`, `mangaship` |
| `@Source` sınıfı | 98 | 100.0% | |
| Parent sınıf çözülebildi | 98 | 100.0% | 2 satır bölünmüş |
| `getFilterList` | 32 | 32.7% | Tamamı direct |
| `Filters.kt` | 29 | 29.6% | |

Zorunlu alanlarda eksik yok: `name`, `lang`, `baseUrl`, `contentWarning`, `libVersion`,
`versionCode`, `@Source` sınıfı 98/98. Tek büyük boşluk `theme` (36 direct) ve
`deeplink` (63 site tanımsız).

### 7.2 Dağılımlar

**Motor:**

| Motor | Site | Oran |
|---|---:|---:|
| direct | 36 | 36.7% |
| madara | 27 | 27.6% |
| mangathemesia | 15 | 15.3% |
| uzaymanga | 7 | 7.1% |
| initmanga | 7 | 7.1% |
| duckscans | 3 | 3.1% |
| zeistmanga | 3 | 3.1% |

**Content warning:**

| Değer | Site | Oran | `nsfw` |
|---|---:|---:|---|
| SAFE | 57 | 58.2% | false |
| MIXED | 21 | 21.4% | false |
| NSFW | 20 | 20.4% | true |

**`versionCode`:** 0→22, 1→30, 2→11, 3→9, 4→4, 5→7, 6→3, 7→3, 9→1, 19→1, 20→1,
28→1, 31→1, 42→1, 57→2, 60→1.

**Deeplink (35 site):** 32 direct + 1 duckscans + 1 madara + 1 zeistmanga.
En sık yollar: `/manga/..*` (14), `/series/..*` (5), `/seri/..*` (4),
`/webtoon/..*` (2), `/oku/..*` (2), `/manhwa/..*` (2), `/..*/..*/..*.html` (2).
28 `host(...)` satırı 28 benzersiz yazım üretir; `www.` kırpılınca 17 benzersiz host
kalır. `www.` varyantları ayrı satırdır.

### 7.3 Örtük riskler

1. **MIXED → nsfw=false:** 21 site `tr` flavor'a girer. Paket politikası ayrı karar.
2. **`source.name` 2 sitede farklı:** mevcut `engines.json` eklenti adını taşıyor
   (`Nemesis scans`, `Tr Manga`); uygulama içi ad `Nemesisscans`, `TrManga`.
3. **`versionCode=0` 22 sitede:** "yok" sanılırsa 22 site yanlış elenir.
4. **`id`/`versionId`:** 2 + 15 sitede var; kimlik sanılırsa upstream yeniden
   numaralandırdığında kaynak kaybolur. Kimlik `slug`'dır.
5. **`baseUrl` blok biçimi:** 4 site; düz `baseUrl =` araması bunları kaçırır.
6. **`theme` ↔ parent:** toplamlar tutuyor; site bazında çapraz kontrol yapılmadı.
7. **Direct 36:** hiçbiri tema değil; tam port maliyeti 36 kaynak.

---

## 8. `pulsar3 ingest` sözleşmesi

### 8.1 CLI

`PULSAR3-CONTRACT.md` §6 ile aynı; bu belge yalnız `keiyoushi-source` adaptörünü
somutlaştırır.

```
pulsar3 ingest --adapter keiyoushi-source --source <dir> [--commit <sha>]
               [--lang tr] [--flavor tr] [--now <unix>]
               [--out <json>] [--snapshot-dir <dir>]
```

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--adapter` | evet | — | `keiyoushi-source` |
| `--source` | evet | — | `<dir>/src/tr` aranır |
| `--commit` | hayır | `git -C <source> rev-parse HEAD` | Pin |
| `--lang` | hayır | `tr` | `src/tr` dışına çıkmaz |
| `--flavor` | hayır | `tr` | `flavors[]` etiketini seçer; satır düşürmez (süzgeç `merge`/`build` işi) |
| `--now` | hayır | sistem saati | `generated_at_unix` pini |
| `--out` | hayır | `v3/data/pool/keiyoushi-source.json` | Ham havuz |
| `--snapshot-dir` | hayır | `v3/data/snapshots` | Snapshot hedefi |

### 8.2 Algoritma

1. Repo kökünü bul (`v3/data` yukarı arama). Yoksa **exit 1**.
2. `--source` altında `src/tr` var mı? Yoksa **exit 1**.
3. `src/tr` altındaki dizinleri sırala; her biri için `build.gradle.kts` oku.
4. `build.gradle.kts` yoksa siteyi atla, `errors[]`'e `missing_build_gradle` yaz.
5. §2.3 sırasıyla alanları çıkar.
6. `@Source` sınıfını bul; parent ve override'ları çıkar (§3).
7. `theme` varsa `lib-multisrc/<theme>` varlığını kontrol et; yoksa
   `warnings[]`'e `engine_dir_missing`.
8. `treatment` sınıflandırmasını uygula (§4.2).
9. `input_sha` ve `dataset_sha` hesapla.
10. Pool'u atomik yaz; snapshot'ı `<UTC>.json` olarak yaz.
11. Stdout'a tek satır özet: `98 site (78 tr / 20 tr18), 36 direct, 62 themed -> <out>`.
    `--json` verilirse yalnız JSON.

### 8.3 Çıktı ve exit

- **stdout:** insan özeti; `--json`/`--out` ile yalnız makine çıktısı.
- **stderr:** uyarı/hata.
- **Exit:** 0 başarı; 1 I/O/parse/repo kökü; 2 argüman; 3 uygulanmadı (bugün stub).
- Ağa çıkmaz; `curl`/`git fetch` yok.

### 8.4 Karar tablosu

| Durum | Davranış |
|---|---|
| `src/tr` yok | exit 1, `src/tr bulunamadı` |
| `build.gradle.kts` yok | site atlanır, `errors[]`; diğerleri işlenir |
| `theme` var, `lib-multisrc/<theme>` yok | kayıt korunur, `warnings[]` |
| `baseUrl` yok | `base_url=""`, `errors[]`; site yine yazılır |
| `lang` `tr` değil | `--lang` değeri `tr` değilse site atlanır |
| `contentWarning` yok | `UNSPECIFIED`, `nsfw=false` |
| `@Source` sınıfı yok | `parent_class=null`, `overrides=[]`, `warnings[]` |
| Birden çok `@Source` | ilki alınır, `warnings[]` |
| `deeplink` bozuk | ham metin korunur, `warnings[]` |
| Aynı `slug` iki kez | dosya sistemi engeller; yine de `errors[]` |
| `--now` yok | sistem saati; determinizm iddiası düşer |

### 8.5 Örnek komut

```bash
v3/tools/target/release/pulsar3 ingest \
  --adapter keiyoushi-source \
  --source .work/v3/keiyoushi-source \
  --commit 5582de79d8aefcc287371fe28ab455d0dd93e54c \
  --lang tr --flavor tr --now 1796279582 \
  --out v3/data/pool/keiyoushi-source.json \
  --snapshot-dir v3/data/snapshots
```

Beklenen özet (bu ağaç için): `98 site (78 tr / 20 tr18), 36 direct, 62 themed`.
Beklenen dosya: `v3/data/pool/keiyoushi-source.json` + `v3/data/snapshots/<UTC>.json`.
Bugün komut **exit 3** verir (stub, `main.rs:29-32`).

---

## 9. Açık noktalar / BULUNAMADI

- **Site bazında `theme` ↔ parent eşlemesi** tam olarak doğrulanmadı; yalnız toplamlar
  tutuyor. Rol 19'un çıktısı gelmeden bu eşleme kesin sayılmaz.
- **Filtre seçenekleri:** 32 direct sitenin filtre sınıfları okundu, ancak seçenek
  listelerinin ağdan mı geldiği (`supportsFilterFetching`) site bazında tek tek
  doğrulanmadı. Yalnız 11 sitede `supportsFilterFetching` varlığı ölçüldü.
- **`source.id` / `versionId` anlamı:** 2 ve 15 sitede varlığı doğrulandı; upstream
  bu sayıları ne için kullanıyor, okunmadı. Kimlik olarak kullanılmamalı.
- **`mirrors`:** 4 `baseUrl { custom(...) }` sitesinde tek URL var; çoklu `custom`
  örneği bu ağaçta görülmedi. Gelecekte çoklu `custom` gelirse ilk `base_url`,
  kalanlar `mirrors` kuralı uygulanır.
- **`contentWarning.MIXED` politikası:** 21 site `nsfw=false`; `tr18`'e mi `tr`'ye mi
  gideceği bu belgenin kararı değil. Ham alan korunur.
- **`source_key` üretimi:** `merge`/rol 05'e ait; bu belge yalnız `slug` + host taşır.
  `V3-MIMARI.md` §4 örneği `paradoxscans|tr|manga` (slug ile aynı), şema ise
  `^[a-z0-9.-]+\|...` diyor. İki kuralın tam uzlaşması bu görevde yapılmadı.
- **`source.schema.json`:** `hooks`, `extension_name`, `source_name`, `treatment`
  alanları yok. `ENGINE-CONTRACT.md` §10'daki geçici `params.hooks` çözümü geçerli.
- **Hook satır sınırı:** `ENGINE-CONTRACT.md` 120 satır/2 nokta diyor; 15 themed hook
  adayının satır sayısı bu görevde ölçülmedi.
- **`--flavor` semantiği:** `PULSAR3-CONTRACT.md` §6 bunu "süzgeç" diye tanımlıyor;
  bu tasarım satır düşürmüyor, `flavors[]` etiketliyor. Ham havuzun 98'i korunur,
  gerçek süzgeç `merge`/`build` aşamasındadır. Rol 07'nin bu yorumu onaylaması gerekir.
- **Direct 36'nın kaçı ortak motor şekline indirgenebilir:** rol 18 sınıflandırması
  olmadan bilinmiyor; bu belge yalnız "tam port" der.

---

## Ek A. 98 site — örnek çıktı tablosu

Aşağıdaki tablo `v3/data/engines.json` içeriğinden üretildi (upstream pin
`5582de79…`); yeni ingest çıktısının alan kümesi §5.2'deki gibidir. `name` kolonu
bugünkü `engines.json` değeridir (eklenti adı); `source_name` farkı yalnız
`nemesisscans` ve `trmanga` için §2.3'te açıklandı.

| # | slug | name | engine | CW | base_url |
|---|---|---|---|---|---|
| 1 | aerotoon | AeroToon | direct | SAFE | https://aerotoon.vercel.app |
| 2 | aesirscans | AesirScans | zeistmanga | SAFE | https://www.aesirscans.site |
| 3 | afroditscans | Afrodit Scans | uzaymanga | SAFE | https://afroditscans.com |
| 4 | aftertoon | AfterToon | direct | SAFE | https://aftertoon.com |
| 5 | ailurascans | Ailura Scans | duckscans | MIXED | https://ailurascans.com |
| 6 | amangaplanet | Amanga Planet | mangathemesia | MIXED | https://www.amangaplanet.com.tr |
| 7 | anikiga | Anikiga | madara | SAFE | https://anikiga.com |
| 8 | araznovel | ArazNovel | direct | SAFE | https://manga.araznovel.com |
| 9 | arcurafansub | Arcura Fansub | mangathemesia | MIXED | https://arcurafansub.com |
| 10 | averisfansub | Averis Fansub | madara | NSFW | https://averisfansub.site |
| 11 | diamondfansub | DiamondFansub | madara | SAFE | https://diamondfansub.com |
| 12 | duckscans | Duck Scans | duckscans | SAFE | https://duckscans.com |
| 13 | eldermanga | Elder Manga | uzaymanga | SAFE | https://eldermanga.com |
| 14 | eskimangalar | Eski Mangalar | uzaymanga | SAFE | https://eskimangalar.com |
| 15 | faichisubs | FaichiSubs | direct | SAFE | https://faichisubs.com |
| 16 | gafeland | gafeland | mangathemesia | SAFE | https://gafeland.com |
| 17 | gaiatoon | Gaiatoon | mangathemesia | SAFE | https://gaiatoon.com |
| 18 | ghosthentai | GhosToon | madara | MIXED | https://ghostoon.com |
| 19 | golgebahcesi | Gölge Bahçesi | direct | SAFE | https://golgebahcesi.com |
| 20 | hattorimanga | Hattori Manga | direct | NSFW | https://hattorimanga.net |
| 21 | hattoriscans | Hattori Scans | direct | SAFE | https://hattoriscans.com |
| 22 | hayalistic | Hayalistic | madara | SAFE | https://hayalistic.online |
| 23 | holyscans | Holy Scans | direct | NSFW | https://holyscans.com.tr |
| 24 | juratempest | JuraTempest | direct | SAFE | https://juratempe.st |
| 25 | kairatoon | Kairatoon | direct | SAFE | https://kairatoon.net |
| 26 | kazescans | KazeScans | zeistmanga | SAFE | https://www.kazescans.com |
| 27 | korelimanga | Koreli Manga | initmanga | SAFE | https://korelimanga.com |
| 28 | koreliscans | Koreli Scans | mangathemesia | SAFE | https://www.nabicix.com |
| 29 | kuroimanga | Kuroi Manga | madara | NSFW | https://www.kuroimanga.site |
| 30 | laviniafansub | Lavinia Fansub | madara | NSFW | https://laviniafansub.my |
| 31 | limonmanga | Limon Manga | uzaymanga | SAFE | https://limonmanga.com |
| 32 | lunascans | Luna Scans | madara | NSFW | https://tuhafscans.com |
| 33 | mangacix | MangaciX | direct | MIXED | https://mangacix.net |
| 34 | mangadenizi | MangaDenizi | direct | MIXED | https://mangadenizi.net |
| 35 | mangadiyari | Manga Diyarı | direct | SAFE | https://mangadiyari.com |
| 36 | mangadusleri | Mangadusleri | direct | NSFW | https://mangadusleri.mom |
| 37 | mangakulesi | Manga Kulesi | uzaymanga | SAFE | https://mangakulesi.com |
| 38 | mangakusu | Manga Kusu | mangathemesia | SAFE | https://mangakusu.com |
| 39 | mangakutuphanem | Manga Kütüphanem | direct | SAFE | https://mangakutuphanem.com |
| 40 | mangamac | MangaMAC | direct | SAFE | https://mangamac.com |
| 41 | mangaportali | Manga Portalı | direct | SAFE | https://www.mangaportali.com |
| 42 | mangaruhu | Manga Ruhu | initmanga | SAFE | https://ruhmanga.net |
| 43 | mangaship | Manga Bahçesi | direct | MIXED | https://mangabahcesi.com |
| 44 | mangatepesi | Manga Tepesi | direct | MIXED | https://mangatepesi.com |
| 45 | mangatilkisi | MangaTilkisi | madara | SAFE | https://www.tilkiscans.com |
| 46 | mangatr | Manga-TR | direct | MIXED | https://manga-tr.com |
| 47 | mangawow | MangaWOW | madara | SAFE | https://mangawow.org |
| 48 | mangawt | MangaWT | direct | SAFE | https://mangawt.com |
| 49 | mangitto | Mangitto | direct | NSFW | https://mangtto.com |
| 50 | merlinmanga | Merlin Manga | madara | MIXED | https://merlinmanga.com |
| 51 | merlinscans | Merlin Scans | initmanga | SAFE | https://merlintoon.net |
| 52 | mikrokosmosfansub | Mikrokosmos Fansub | direct | NSFW | https://mikrokosmos.fans |
| 53 | milasub | MilaSub | madara | MIXED | https://millascan.com |
| 54 | mindafansub | Minda Fansub | madara | NSFW | https://mindafansub.nl |
| 55 | monomanga | Mono Manga | direct | MIXED | https://monomanga.com.tr |
| 56 | moondaisyscans | Moon Daisy Scans | mangathemesia | NSFW | https://moondaisyscans.pro |
| 57 | nemesisscans | Nemesis scans | direct | MIXED | https://nemesisscans.com |
| 58 | nirvanamanga | Nirvana Manga | mangathemesia | SAFE | https://nirvanamanga.com |
| 59 | niverafansub | Nivera Fansub | madara | MIXED | https://niverafansub.dev |
| 60 | nonafansub | Nona Fansub | madara | MIXED | https://nonafansub.com |
| 61 | oblivionscans | Oblivion Scans | duckscans | NSFW | https://oblivionscans.com |
| 62 | okutoon | OkuToon | direct | MIXED | https://okutoon.net |
| 63 | opiatoon | Opiatoon | madara | NSFW | https://opiatoon.shop |
| 64 | orimanga | Ori Manga | initmanga | SAFE | https://orimanga.net |
| 65 | otakuangel | OtakuAngel | direct | MIXED | https://otakuangel.com |
| 66 | outcatsscans | Outcats Scans | madara | NSFW | https://outcatscans.net |
| 67 | paradoxscans | Paradox Scans | initmanga | SAFE | https://paradoxscans.com |
| 68 | patimanga | Pati Manga | mangathemesia | SAFE | https://www.patimanga.com |
| 69 | piescans | Piescans | direct | MIXED | https://piescans.com |
| 70 | ragnarscans | Ragnar Scans | initmanga | SAFE | https://ragnarscans2.com |
| 71 | raindropfansub | Raindrop Fansub | mangathemesia | SAFE | https://www.raindropteamfan.com |
| 72 | ruyamanga | Rüya Manga | madara | SAFE | https://www.ruyamanga2.com |
| 73 | sacguzellik | Saç Güzellik | madara | SAFE | https://www.sacguzellik.com |
| 74 | seitoon | Seitoon | direct | SAFE | https://seitoon.com.tr |
| 75 | sereinscan | Serein Scan | mangathemesia | SAFE | https://sereinscan.com |
| 76 | shadowceviri | Shadow Çeviri | zeistmanga | SAFE | https://shadowceviri.blogspot.com |
| 77 | shijiescans | Shijie Scans | mangathemesia | SAFE | https://shijiescans.com |
| 78 | siyahmelek | Siyah Melek | initmanga | NSFW | https://siyahmelek.my |
| 79 | sleptmanga | Slept Manga | direct | SAFE | https://sleptmanga.com.tr |
| 80 | strayfansub | Stray Fansub | mangathemesia | NSFW | https://strayfansub.buzz |
| 81 | summertoon | SummerToon | mangathemesia | SAFE | https://summertoons.org |
| 82 | sunsetmanga | Sunset Manga | direct | MIXED | https://sunsetscans.com.tr |
| 83 | tarotscans | Tarot Scans | madara | SAFE | https://www.tarotscans.com |
| 84 | tenshimanga | Tenshi Manga | uzaymanga | SAFE | https://tenshimanga.com |
| 85 | tonizutoon | TonizuToon | madara | MIXED | https://tonizu.top |
| 86 | toontaku | Toontaku | direct | SAFE | https://toontaku.com |
| 87 | tortugaceviri | Tortuga Ceviri | madara | SAFE | https://tortugaceviri.com |
| 88 | trmanga | Tr Manga | direct | MIXED | https://trmanga.com |
| 89 | turkcemangaoku | Türkçe Manga Oku | madara | SAFE | https://trmangaoku.com |
| 90 | ucracizgiroman | Ücra Çizgi Roman | direct | SAFE | https://www.ucracizgiroman.com |
| 91 | uzaymanga | Uzay Manga | uzaymanga | SAFE | https://uzaymanga.com |
| 92 | webtoonhatti | Webtoon Hatti | madara | SAFE | https://webtoonhatti.club |
| 93 | webtoonia | Webtoonia | madara | NSFW | https://webtoonia.fun |
| 94 | webtoonoku | WebtoonOku | direct | SAFE | https://webtoonoku.org |
| 95 | xiaoaitoon | Xiaoaitoon | direct | NSFW | https://xiaoaitoon.org.tr |
| 96 | yaoiflix | Yaoi Flix | madara | NSFW | https://yaoiflix.fit |
| 97 | yaoimangaoku | Yaoi Manga Oku | madara | NSFW | https://yaoimangaoku.net |
| 98 | zenithscans | Zenith Scans | mangathemesia | SAFE | https://zenithscans.com |
