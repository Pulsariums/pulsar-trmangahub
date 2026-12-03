# V3 Motor Sözleşmesi — `SourceEngine`

| Alan | Değer |
|---|---|
| Sürüm | 1.1 (contract v1.1; `schema_version` 1 ile uyumlu) |
| Tarih | 2026-12-03 |
| Sahip | Rol 01 — Engine Architect |
| Girdi | `v3/docs/V3-MIMARI.md`, `v3/docs/PARADOX-BEHAVIOR.md`, `v3/data/engines.json`, `v3/schemas/source.schema.json` |
| Ek referans | Keiyoushi klonu `.work/v3/keiyoushi-source` (yalnız davranış okuması; kod kopyalanmadı) |

Bu belge motorların runtime'a karşı uyacağı sözleşmedir. Motor yazacak her rol (02, 14-18)
bu dosyayı bağlayıcı kabul eder. Sözleşmede olmayan bir yüzey eklemek isteyen rol, önce
bu dosyaya madde ekler; motor içinde sessizce yeni tip tanımlamaz.

---

## 0. Kanıt tabanı

Okunan ve doğrulanan değerler:

- `V3-MIMARI.md` §2: katmanlar `PulsarEngineFactory`, `PulsarHttpSource`, `NetworkProfile`,
  `ImagePipeline`; motorlar `engine/<ad>/`; hook katmanı `hooks/`.
- `V3-MIMARI.md` §7 test matrisi: `home.popular`, `home.latest`, `home.scroll` (2. sayfa/infinite),
  `search.query`, `search.filters`, `manga.chapters` (ilk/son/sayı), `reader.pages`,
  `reader.images` (ilk 3 + son 1), `mirror.fallback`, `cloudflare`.
- `PARADOX-BEHAVIOR.md`: liste `/manga-ranking/`, `/recently-updated/`, `/seri/`; kart
  `div.uk-panel`; sayfalama `ul.uk-pagination` + `page/N/`; arama
  `/wp-json/initlise/v1/search?term=&page=`; bölümler
  `/wp-json/initmanga/v1/chapters?manga_id=&per_page=50&paged=` ve gövde
  `{items,total_pages,current_page}` (snake_case); kilit `div.lock-card`; chapter-key
  challenge (403 `imc_challenge_required` → ~500 ms → 200 `key`); AES-256-CBC/PKCS7;
  görseller `canvas[data-enc]` → base64 → ters çevir → CDN.
- `engines.json` (upstream commit `5582de79d8aefcc287371fe28ab455d0dd93e54c`): 98 TR site;
  dağılım direct 36, madara 27, mangathemesia 15, uzaymanga 7, initmanga 7, duckscans 3,
  zeistmanga 3.
- `initmanga` motor davranışı (klon, davranış referansı): `getPopularManga(page)`,
  `getLatestUpdates(page)`, `getSearchMangaList(page, query, filters)`,
  `supportsFilterFetching`, `fetchFilterData`, `getFilterList`, `getChapterPage(mangaId, page)`,
  `getPageList(chapter)`, görsel çözücü interceptor. `ParadoxScans` yalnız
  `popularUrlSlug`, `latestUrlSlug`, `siteZone` override eder.
- `madara` davranışı: liste `ajaxList(page, mode)`; arama alt sayfaları düzleştirip
  `hasNext` birleştirir; liste devam kuralı `mangas.size == pageSize` (Madara.kt:39,94).
- `mangathemesia` davranışı: `getPopularManga`/`getLatestUpdates` arama yoluna delege;
  `MangasPage(mangas, hasNextPage)`.

Görülmeyen değerler §10'da `BULUNAMADI` olarak listelenmiştir; bu belgede hiçbir yerde
tahmini uç, seçici veya parametre adı yoktur.

---

## 1. Katman sınırı

| Katman | Yapar | Yapmaz |
|---|---|---|
| Runtime | HTTP, TLS parçalama/DoH/proxy, sertifika toleransı, Cloudflare WebView, retry, cache, görsel indirme/çözme, sayfa birleştirme | Site HTML'i yorumlamaz, seçici bilmez |
| Engine | Bir site ailesinin akışı: URL kurma, istek gövdesi, parse, şifre çözme, sayfalama anahtarı üretme | Kendi OkHttp istemcisini kurmaz, UA/çerez saklamaz, global durum tutmaz |
| Hook | Tek sitenin motordan sapan küçük davranışı | Tam akışı yeniden yazmaz, yeni motor eşiğini aşmaz |
| Veri | `Source`/`Endpoint`, `base_url`, `mirrors`, `params`, `network`, `capabilities`, `health` | Davranış (algoritma) taşımaz |

Kural: **motor kod, site veri.** Bir değer siteden siteye değişiyorsa `params`'a gider;
bir *akış* değişiyorsa motor veya hook'a gider. "CSS seçici seti = kaynak" modeli V3'te yoktur
(`V3-MIMARI.md` §1).

Paket adı sözleşme gereği: `tr.pulsar.v3.core`. Motorlar `engine/<engine-id>/`, hook'lar
`hooks/<hook-id>/` altında yaşar; ikisi de `tr.pulsar.v3.core` API'sinden başka tip kullanmaz.

---

## 2. Sözleşme tipleri

```kotlin
package tr.pulsar.v3.core

typealias EngineId = String
typealias HookId = String

// ---- veri satırından gelen, salt-okunur yapılandırma ----
data class EndpointConfig(
    val id: String,                      // "keiyoushi-source:tr/paradoxscans"
    val engineId: EngineId,              // technique "engine:initmanga" -> "initmanga"
    val baseUrl: String,
    val mirrors: List<String> = emptyList(),
    val params: Map<String, String> = emptyMap(),
    val network: NetworkProfile? = null,
    val hooks: List<HookId> = emptyList(),
    val license: String? = null,
)

class EngineContext(
    val sourceKey: String,               // "paradoxscans|tr|manga"
    val endpoint: EndpointConfig,
    val http: PulsarHttpSource,          // tek HTTP kapısı
    val images: ImagePipeline,           // tek görsel kapısı
) {
    val baseUrl: String get() = endpoint.baseUrl
    fun param(key: String): String? = endpoint.params[key]
    fun requireParam(key: String): String =
        endpoint.params[key] ?: throw ParseFailure(endpoint.engineId, "param:$key", "zorunlu parametre yok")
}
```

### 2.1 Liste / arama girdileri

```kotlin
enum class ListKind { POPULAR, LATEST, CATALOG }

data class SearchQuery(
    val text: String,
    val filters: FilterState = emptyMap(),
)

typealias FilterState = Map<String, Set<String>>   // motorun sahip olduğu opak durum

data class FilterSchema(val groups: List<FilterGroup>)
data class FilterGroup(
    val id: String,
    val name: String,
    val type: FilterType,
    val options: List<FilterOption> = emptyList(),
)
enum class FilterType { TEXT, TRI_STATE, CHECK, SELECT, SORT }
data class FilterOption(val value: String, val label: String)
```

`FilterState` runtime tarafından serileştirilir ve aynen geri verilir; runtime içeriğini
yorumlamaz. Uzak filtre şeması (`FilterLevel.REMOTE`) yalnız `filters()` ile çekilir,
liste çağrısı içinde çekilmez.

### 2.2 Çıktı DTO'ları

```kotlin
data class MangaSummary(
    val url: String,                     // kanonik mutlak URL
    val title: String,
    val coverUrl: String? = null,
)

data class MangaRef(
    val url: String,
    val nativeId: String? = null,        // ör. Paradox postid-2469 -> "2469"
)

data class MangaDetails(
    val ref: MangaRef,
    val title: String,
    val coverUrl: String?,
    val description: String?,
    val author: String?,
    val artist: String?,
    val status: PublicationStatus = PublicationStatus.UNKNOWN,
    val genres: List<String> = emptyList(),
    val altTitles: List<String> = emptyList(),
)

enum class PublicationStatus { UNKNOWN, ONGOING, COMPLETED, HIATUS, CANCELLED }

data class ChapterRef(
    val url: String,
    val name: String,
    val number: Double?,
    val manga: MangaRef,
    val nativeId: String? = null,        // ör. chapter_id 453
    val uploadedAt: Long? = null,        // epoch ms; yoksa null (şimdiki zaman yazılmaz)
    val locked: Boolean = false,
)

data class PageRef(
    val index: Int,                      // 0 tabanlı, bitişik
    val url: String,                     // çözüm öncesi ham değer olabilir
    val decode: ImageDecode = ImageDecode.NONE,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

data class ImageRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val decode: ImageDecode = ImageDecode.NONE,
    val expectedMime: String? = null,
)

sealed interface ChapterReadResult {
    data class Pages(val pages: List<PageRef>) : ChapterReadResult
    data class Locked(val chapterUrl: String) : ChapterReadResult
}
```

`PageRef` bu belgede **tek kanonik tanımdır**. `IMAGE-PIPELINE.md` §7 kendi tanımını kaldırıp
buraya referans verir; eski `pageUrls`/`PageListResult` yüzeyi `ChapterReadResult` ile
değiştirildi. Alan eşlemesi:

| IMAGE-PIPELINE §7 alanı | Kanonik karşılık |
|---|---|
| `rawUrl` | `url` (mutlaklaştırma öncesi ham değer olabilir) |
| `source` (`CANVAS_DATA_ENC`/`IMG_ATTR`/`PLAIN`) | `decode` alanı + motorun ürettiği değer; ayrı alan yok |
| `chapterUrl` | `referer` |
| eski `PageListResult` | `ChapterReadResult` |

`url` alanları her zaman mutlaka mutlak URL'dir; göreli URL motorun hatasıdır
(`ContractViolation`). `iframe`/`data:` URL'leri `PageRef.url` olarak dönmez; çözülmüş
nihai görsel URL'si döner.

Kilit bir **sonuçtur, istisna değildir**: kilitli bölümde `ChapterReadResult.Locked` döner; boş
`Pages` dönmek `ContractViolation`'dır (bkz. §4 kural 5).

### 2.3 Ana arayüz

```kotlin
interface SourceEngine {
    val id: EngineId
    val capabilities: EngineCapabilities
    val paging: PagingPlan get() = PagingPlan()
    val version: Int get() = 1

    suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage =
        throw Unsupported(id, "list:$kind")

    suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage =
        throw Unsupported(id, "search")

    suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(emptyList())

    suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails =
        throw Unsupported(id, "details")

    suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage =
        throw Unsupported(id, "chapters")

    suspend fun pages(ctx: EngineContext, chapter: ChapterRef): ChapterReadResult =
        throw Unsupported(id, "pages")

    fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest
}
```

`imageRequest` bilerek gövdesizdir: motor onu ya `page` alanlarından türetir ya da kendi
başlık/çözüm tarifini döner. `referer` alanı `ImageRequest.headers` içine runtime'da eklenir.

Kurallar:

1. Motor yalnız `ctx.http` ve `ctx.images` üzerinden dış dünyaya çıkar. Kendi
   `OkHttpClient`, `HttpURLConnection`, `URL.openStream()` kullanımı sözleşme ihlalidir.
2. `imageRequest` **IO yapmaz**; yalnız istek tarifi üretir. İndirme/çözme `ImagePipeline`'ın işidir.
3. Motor durumsuzdur: örnek başına mutable alan yoktur. Aynı motora eşzamanlı çağrı gelebilir.
4. Motor `CancellationException`'ı yakalamaz ve sarmalamaz.
5. Motor duvar saatini okumaz; `uploadedAt` yalnız kaynaktan gelir, yoksa `null`.
6. Motor sabit `baseUrl`, `User-Agent`, çerez taşımaz; bunlar `EndpointConfig`/`NetworkProfile`'dan gelir.
7. Dönüş sırası deterministiktir: aynı girdi aynı sırayı verir.

### 2.4 Zorunlu istek başlıkları ve sertifika toleransı

Başlıkları motor elle kurmaz; runtime `EndpointConfig.network`/`params` verisinden uygular.
Motor yalnız hangi istek sınıfında hangi başlığın gerektiğini beyan eder (bkz. §8.1 akış tablosu).

| İstek sınıfı | Başlık | Değer | Kanıt |
|---|---|---|---|
| Liste (`/manga-ranking/`, `/recently-updated/`, `/seri/`) | — | Normal GET, ek başlık yok | PARADOX §1 |
| Arama (`/wp-json/initlise/v1/search`) | `X-Requested-With` | `XMLHttpRequest` | PARADOX §2 |
| Bölüm listesi (`/wp-json/initmanga/v1/chapters`) | `X-Requested-With` | `XMLHttpRequest` | PARADOX §4 |
| Bölüm listesi | `Referer` | Detay veya bölüm URL'si | PARADOX §4 |
| Chapter-key (`POST /wp-json/initmanga/v1/chapter-key`) | `X-Requested-With` | `XMLHttpRequest` | IMAGE §4 (API/challenge sınıfı) |
| Chapter-key | `X-WP-Nonce` | Sayfadaki `nonce` doluysa | IMAGE §1, §4 |
| Görsel (`GET <CDN>`) | `Referer` | Bölüm URL'si | IMAGE §4 |

Kurallar:

1. API ve challenge isteklerinde `X-Requested-With: XMLHttpRequest` zorunludur; eksikse site
   HTML gövdesi döndürebilir ve `ParseFailure` oluşur.
2. `X-WP-Nonce` yalnız `nonce` boş değilse gönderilir; boş nonce ile başlık eklenmez.
3. `Referer` runtime'da `PageRef.referer`/bölüm URL'sinden eklenir; motor sabit başlık taşımaz
   (§2.3 kural 6).
4. **Sertifika toleransı**: bazı TR sitelerinin sertifika zinciri hatalıdır (PARADOX §9
   `--ssl-no-revoke` benzeri; IMAGE §4 "site tarafı sertifika zinciri sorunlu"). Tolerans
   `NetworkProfile` içinde tanımlanır ve runtime TLS katmanında uygulanır; motor
   `OkHttpClient`/`TrustManager` kuramaz. Tolerans yalnız doğrulanmış host için açılır ve
   `verify` kanıtına yazılır.

---

## 3. Sayfalama modları

```kotlin
enum class PagingMode { PAGE, CURSOR, INFINITE }

sealed interface PageKey {
    object Start : PageKey                          // moddan bağımsız giriş; motora mod başlangıcı olarak gider
    data class Number(val value: Int) : PageKey     // 1 tabanlı
    data class Cursor(val token: String?) : PageKey // null = başlangıç; non-null 1..2048 bayt opak
    data class Offset(val value: Int) : PageKey     // 0 tabanlı
}

data class MangaPage(
    val items: List<MangaSummary>,
    val next: PageKey?,                  // null = son sayfa
    val total: Int? = null,
)

data class ChapterPage(
    val items: List<ChapterRef>,
    val next: PageKey?,
    val total: Int? = null,
)

data class PagingPlan(
    val popular: PagingMode = PagingMode.PAGE,
    val latest: PagingMode = PagingMode.PAGE,
    val catalog: PagingMode = PagingMode.PAGE,
    val search: PagingMode = PagingMode.PAGE,
    val chapters: PagingMode = PagingMode.PAGE,
) {
    fun forKind(kind: ListKind): PagingMode = when (kind) {
        ListKind.POPULAR -> popular
        ListKind.LATEST -> latest
        ListKind.CATALOG -> catalog
    }
}
```

| Mod | Başlangıç anahtarı | Devam kuralı | Bitiş | Runtime davranışı |
|---|---|---|---|---|
| `PAGE` | `Start` veya `Number(1)` | `Number(n+1)` | `next = null` | Sayfa sayfa değiştirir; toplam sayfa bilinmez |
| `CURSOR` | `Start` veya `Cursor(null)` | Sunucunun verdiği opak `Cursor(token)` | `next = null` | Token'ı aynen taşır, yorumlamaz |
| `INFINITE` | `Start` veya `Offset(0)` | `Offset(offset + alınan_adet)` | `next = null` veya boş liste | Listeye ekler (append), kaydırma ile yükler |

`Start`, her mod için geçerli tek giriş anahtarıdır. Runtime ilk çağrıyı `Start` ile yapar;
motor bunu modun başlangıç anahtarına normalize eder (`PAGE → Number(1)`, `CURSOR → Cursor(null)`,
`INFINITE → Offset(0)`). Motor `Start` ile birlikte modun açık başlangıç anahtarını da kabul
etmek zorundadır; ikisi eşdeğerdir.

Kurallar:

1. `next` anahtarı motorun beyan ettiği modla aynı tipte olmalıdır. `PAGE` motoru
   `Cursor` dönerse `ContractViolation`.
2. `PAGE`: `next.value > current.value` olmalı; aksi halde `ContractViolation`.
3. `CURSOR`: `null` token **başlangıçtır** (0 bayt, geçerli); non-null token 1..2048 bayt
   aralığında ve opaktır. Aynı token iki kez dönerse döngü kabul edilir ve
   `ContractViolation`. Token'a iş anlamı yüklenmez, log'a yazılmaz (yalnız hash).
4. `INFINITE`: `next.value > current.value`; motor çakışan öğe döndürebilir, runtime `url`
   üzerinden tekilleştirir. Yine de motorun çakışmayı en aza indirmesi beklenir.
5. Runtime bekçisi: tek bir oturumda azami 500 sayfa; `next` tekrarı veya boş `items`
   döngüyü bitirir.
6. `total` yalnız bilgi amaçlıdır; akış `total`'a göre kırpılmaz.
7. Karışık mod yasak: bir `PagingPlan` alanı tek mod taşır. Aynı site aramada cursor,
   listede page kullanıyorsa bu iki ayrı alandır (`search`, `popular`).
8. `PAGE` dışındaki modlar için TR'de doğrulanmış gerçek örnek yoktur (§10); mod
   sözleşme olarak bağlayıcıdır, uyum testi sentetik fixture ile koşulur.

---

## 4. Yetenek bayrakları

```kotlin
enum class FilterLevel { NONE, STATIC, REMOTE }
enum class AuthKind { NONE, COOKIE, BEARER, WEBVIEW }
enum class ChallengePolicy { NONE, CHAPTER_KEY, CLOUDFLARE_JS }
enum class ImageDecode { NONE, BASE64_REVERSE, AES_CBC_PKCS7, CANVAS_DATA_ENC }

data class ImageHandling(
    val referer: Boolean = false,
    val requiredHeaders: Set<String> = emptySet(),
    val decode: Set<ImageDecode> = setOf(ImageDecode.NONE),
)

data class EngineCapabilities(
    val listKinds: Set<ListKind> = emptySet(),   // şema: list_kinds ["POPULAR","LATEST","CATALOG"]
    val search: Boolean = false,
    val filters: FilterLevel = FilterLevel.NONE,
    val pagination: Set<PagingMode> = setOf(PagingMode.PAGE),
    val chapters: Boolean = false,
    val pages: Boolean = false,
    val images: ImageHandling = ImageHandling(),
    val auth: AuthKind = AuthKind.NONE,
    val cloudflare: Boolean = false,
    val mirrors: Boolean = false,
    val challenge: ChallengePolicy = ChallengePolicy.NONE,
    val lockedChapters: Boolean = false,
    val related: Boolean = false,
) {
    fun schemaFlags(): Set<String> = buildSet {
        if (listKinds.isNotEmpty()) add("list")
        if (search) add("search")
        if (filters != FilterLevel.NONE) add("filters")
        if (pagination.isNotEmpty()) add("pagination")
        if (chapters) add("chapters")
        if (pages) add("pages")
        if (images.decode.isNotEmpty()) add("images")
        if (auth != AuthKind.NONE) add("auth")
        if (cloudflare) add("cloudflare")
        if (mirrors) add("mirrors")
    }
}
```

Şema eşlemesi (`source.schema.json` `capabilities` enum'u):

| Sözleşme alanı | Şema alanı |
|---|---|
| `listKinds.isNotEmpty()` | `capabilities` → `list` |
| `listKinds` | `list_kinds` → `["POPULAR","LATEST","CATALOG"]` (üst düzey, `capabilities` yanında) |
| `search` | `search` |
| `filters != NONE` | `filters` |
| `pagination.isNotEmpty()` | `pagination` |
| `chapters` | `chapters` |
| `pages` | `pages` |
| `images.decode.isNotEmpty()` | `images` |
| `auth != NONE` | `auth` |
| `cloudflare` | `cloudflare` |
| `mirrors` | `mirrors` |

Kurallar:

1. Veri satırındaki `capabilities` **elle yazılmaz**; `engine.capabilities.schemaFlags()`
   ile üretilir, probe kanıtıyla doğrulanır. Elle yazılmış bayrak ile motor beyanı
   çelişirse motor beyanı kazanır ve veri düzeltilir.
2. Beyan edilmeyen operasyon çağrılamaz; çağrılırsa `Unsupported`.
3. `filters = REMOTE` ise `filters()` ağ çağrısı yapabilir; `STATIC` ise sabit şema döner,
   `NONE` ise boş şema.
4. `challenge != NONE` ise motor challenge'ı **kendi içinde** çözmek zorundadır; dışarı
   sızdırırsa runtime bir kez `ChallengeRequired` politikası uygular (bkz. §5).
5. `lockedChapters` yalnız kilit algılama yeteneğidir; kilitli bölümde `pages()` **istisna
   fırlatmaz**, `ChapterReadResult.Locked` döner. Boş `Pages` dönmek `ContractViolation`'dır.

---

## 5. Hata sınıfları

```kotlin
sealed class EngineException(
    val engine: EngineId,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    open val retryable: Boolean get() = false
}

class NotFound(engine: EngineId, val url: String) :
    EngineException(engine, "kaynak yok: $url")

class ParseFailure(
    engine: EngineId,
    val step: String,          // "list", "details", "chapters", "pages", "image"
    val detail: String,
    cause: Throwable? = null,
) : EngineException(engine, "parse hatası [$step]: $detail", cause)

class Blocked(
    engine: EngineId,
    val status: Int,
    val kind: BlockKind,
) : EngineException(engine, "engellendi: $status/$kind")

enum class BlockKind { CLOUDFLARE, RATE_LIMIT, WAF, GEO, UNKNOWN }

class ChallengeRequired(
    engine: EngineId,
    val token: String,
    val waitMs: Long = 500,
) : EngineException(engine, "challenge gerekli") { override val retryable = true }

class AuthRequired(engine: EngineId) : EngineException(engine, "oturum gerekli")

// Kilit bir istisna değildir; `ChapterReadResult.Locked` olarak döner (bkz. §2.2, §4 kural 5).

class RateLimited(engine: EngineId, val retryAfterMs: Long) :
    EngineException(engine, "hız sınırı: ${retryAfterMs}ms") { override val retryable = true }

class NetworkFailure(
    engine: EngineId,
    val kind: NetKind,
    cause: Throwable? = null,
) : EngineException(engine, "ağ hatası: $kind", cause) { override val retryable = true }

enum class NetKind { DNS, TLS, TIMEOUT, RESET, PROXY }

class Unsupported(engine: EngineId, val op: String) :
    EngineException(engine, "desteklenmiyor: $op")

class MirrorExhausted(engine: EngineId, val tried: List<String>) :
    EngineException(engine, "tüm aynalar denendi (${tried.size})")

class ImageDecodeFailure(engine: EngineId, val url: String, cause: Throwable? = null) :
    EngineException(engine, "görsel çözülemedi: $url", cause)

class ContractViolation(engine: EngineId, val rule: String) :
    EngineException(engine, "sözleşme ihlali: $rule")
```

### 5.1 Retry politikası (runtime uygular)

| Hata | Retry | Davranış |
|---|---|---|
| `ChallengeRequired` | 1 | `waitMs` bekle, aynı isteği tekrar dene; ikinci kez sızarsa `Blocked(WAF)` |
| `RateLimited` | 1 | `retryAfterMs` (üst sınır 30 sn) bekle |
| `NetworkFailure` | 2 | 250 ms, 750 ms + jitter; sonra `MirrorExhausted` |
| `Blocked` | 0 | Cloudflare ise WebView çözücü; değilse ayna |
| `NotFound` | 0 | İstek düzeyi hata; kaynak sağlığı değişmez |
| `ParseFailure` | 0 | Seçici/şema kayması; verify'da `unsupported` adayı |
| `AuthRequired` | 0 | `auth` bayrağı yoksa `Unsupported`'a çevrilir |
| `ImageDecodeFailure` | 0 | Görsel atlanır, bölüm düşmez |
| `ContractViolation` | 0 | Motor hatası; testte kırmızı |

### 5.2 Sağlık eşlemesi

`health.state` yalnız **verify koşusunda** değişir; runtime hata sayacı tutmaz, veri satırını
kendiliğinden `blocked` yapmaz. Eşleme verify aracı içindir:

| Sonuç | `health.state` | Gerekçe |
|---|---|---|
| Tüm zorunlu senaryolar geçti (C1-C12) | `verified` | Tek geçerli `verified` koşulu |
| `Blocked` | `blocked` | Site erişimi engelli (Cloudflare/WAF/GEO) |
| `ChallengeRequired` çözülemedi (ikinci sızma) | `blocked` | Challenge aşılamadı; WAF kabul edilir |
| `AuthRequired` | `blocked` | Oturum olmadan yüzey kapalı; `reason: "auth"` |
| `MirrorExhausted` | `blocked` | Tüm aynalar denendi ve düştü |
| `ParseFailure` | `unsupported` | Seçici/şema kayması; motor siteyi tanımıyor |
| `Unsupported` | `unsupported` | Beyan edilen yüzey yok |
| `ContractViolation` | `unsupported` | Motor sözleşmeyi tutmuyor; testte kırmızı |
| `NotFound` | değişmez (`unknown` kalır) | İstek düzeyi hata; sağlık sinyali değil (§5.1) |
| `RateLimited` | değişmez | Geçici; `retryAfterMs` sonrası tekrar denenir |
| `NetworkFailure` | değişmez; 2 retry sonrası `MirrorExhausted` → `blocked` | Ortam hatası; kalıcıysa ayna tükenmesi |
| `ImageDecodeFailure` | `unknown` (kısmi) | Metin yüzeyi çalışır, C12 düşer; `verified` olamaz |
| `Locked` (sonuç, istisna değil) | değişmez | Bölüm düzeyi durum; kaynak sağlığı değil |
| Hiç koşulmadı veya kısmi | `unknown` | Kanıt yok |

`verified` yalnız tüm zorunlu senaryolar geçince yazılır; zorunlu bir senaryo düşerse önceki
`verified` korunmaz, tabloya göre yeniden hesaplanır. `retired` yalnız veri tarafında
işaretlenir; motor bunu bilmez.

---

## 6. Hook kuralı

Hook, motorun kapsamadığı **tek siteye özel** küçük sapmadır. Varsayılan çözüm değildir.

```kotlin
enum class HookPoint {
    URL_BUILD, REQUEST_HEADERS, LIST_PARSE, DETAIL_PARSE,
    CHAPTER_PARSE, PAGE_PARSE, IMAGE_HEADERS, CHALLENGE,
}

interface SiteHook {
    val id: HookId
    val points: Set<HookPoint>
    val engineId: EngineId              // hangi motorun üstüne biniyor

    suspend fun onList(ctx: EngineContext, kind: ListKind, page: PageKey, raw: RawPage): MangaPage? = null
    suspend fun onDetails(ctx: EngineContext, ref: MangaRef, doc: Document): MangaDetails? = null
    suspend fun onChapters(ctx: EngineContext, ref: MangaRef, page: PageKey, raw: RawPage): ChapterPage? = null
    suspend fun onPages(ctx: EngineContext, chapter: ChapterRef, doc: Document): List<PageRef>? = null
    fun onImageRequest(ctx: EngineContext, page: PageRef): ImageRequest? = null
}
```

`RawPage` ve `Document` runtime'ın sağladığı ham yapılardır (Jsoup `Document` ve HTTP gövdesi).
`null` dönüş "hook bu noktayı değiştirmedi" demektir; motorun varsayılanı uygulanır.

### 6.1 Kullanım koşulları (hepsi zorunlu)

1. Hook tek bir `source_key`/endpoint'e bağlıdır; ikinci siteye uygulanacaksa motor olur.
2. Azami 120 satır (yorum hariç) ve azami 2 `HookPoint`. Aşılırsa yeni motor.
3. Kendi HTTP istemcisi, cache, mutable alan, thread, `delay` dışında zamanlayıcı kuramaz.
4. Tüm IO `ctx.http`/`ctx.images` üzerinden. Görsel indirme yok.
5. `EngineException` dışında istisna yakalayamaz; yakaladığını uygun `EngineException`'a çevirir.
6. Hook, motorun döndürdüğü DTO'yu **tamamen değiştirebilir** ama yeni DTO tipi tanımlayamaz.
7. Kayıt: endpoint satırında **üst düzey** `hooks: ["<hook-id>"]` listelenir; `params` içine hook
   yazılmaz (`params` yalnız `Map<String,String>`). Hook listelenmemişse yüklenmez.
8. Hook'suz motor aynı davranışı üretmek zorundadır; hook yokluğu test edilir.
9. Hook, `hook:<ad>` technique'i ile tek başına da kullanılabilir (motorsuz site). Bu durumda
   hook, `SiteHook`'un yanı sıra `SourceEngine`'in zorunlu üyelerini taşıyan ince bir
   `DirectEngine` üzerinden çalışır.

### 6.2 Yasaklar

- Hook içinde sayfalama durumu biriktirmek (token/offset motordan gelir).
- Hook içinde şifre çözme algoritması yazmak; `ImageDecode` + `ImagePipeline` kullanılır.
- Hook'u "site seçicilerini JSON'a taşımak" için bahane etmek; seçici seti motorun `params`'ıdır.
- Aynı endpoint'te aynı `HookPoint` için iki hook.

### 6.3 Terfi kuralı

- Aynı şekle sahip 3 site hook ile idare ediliyorsa → ortak motor çıkarılır, hook'lar silinir.
- Bir hook 2'den fazla noktaya dokunuyorsa → motor.
- Motorun tamamını saran hook → motor.

---

## 7. Motor ekleme adımları

Karar ağacı:

```
Site davranışı mevcut bir motorla aynı mı?
├─ Evet, yalnız slug/parametre farkı        -> endpoint params (kod yok)
├─ Evet, <=2 küçük sapma                    -> engine + hooks/<id>
├─ Hayır, tek site, tamamen özel            -> hook:<id> (terfi bekler)
└─ Hayır, >=3 site veya yeni akış           -> yeni engine/<id>
```

Adımlar (her adım kanıt üretir):

1. **Kanıt topla.** `pulsar3 probe` ile list/search/details/chapters/pages/images
   senaryolarını çalıştır; ham çıktıyı `.work/v3/probe/<slug>/` altına yaz. Kanıtsız site
   motora alınmaz.
2. **Sınıflandır.** Yukarıdaki karar ağacını uygula; seçimi gerekçesiyle kaydet.
3. **Parametreleri çıkar.** Siteden siteye değişen her değer `params`'a; parametre adları
   `engine/<id>/params.schema.json` içinde tipli ve zorunluluk işaretli olur. Bilinmeyen
   anahtar yükleme anında hata verir (strict).
4. **Motoru yaz.** `engine/<id>/` altında `SourceEngine` uygulaması; `capabilities` ve
   `paging` beyanı zorunlu. Yalnız §2 tipleri.
5. **Kayıt defterine ekle.** `EngineRegistry` açık `mapOf` ile güncellenir; yansıma (reflection)
   yok. Fabrika açılışta tüm endpoint'leri çözer; çözülemeyen endpoint açılışı düşürür.
6. **Veri satırını ekle.** `data/sources.json`/snapshot'ta endpoint: `technique: "engine:<id>"`,
   `base_url`, `params`, `network`, `license`, `health.state = "unknown"`. `capabilities`
   motordan üretilir.
7. **Testleri bağla.** §9 uyum testleri JVM harness'te zorunlu; hook varsa hook'suz varyant
   da koşar.
8. **Doğrula.** `pulsar3 verify` → `health.state = verified` + `health.evidence`
   (liste sayısı, 2. sayfa, bölüm sayısı, sayfa sayısı, görsel mime+bayt). Ancak bundan
   sonra `primary` olabilir.
9. **Snapshot/diff.** Koşu `data/snapshots/<UTC>.json` üretir; aynı girdi aynı `dataset_sha`.

Tanım-olum (DoD): motor kodu + params şeması + kayıt + veri satırı + yeşil uyum testleri +
`verified` kanıtı. Bunlardan biri yoksa iş bitmemiştir; "motor yazıldı" denmez.

---

## 8. Uyum örnekleri

### 8.1 `initmanga` (7 TR site)

Kapsam (`engines.json`): korelimanga, mangaruhu, merlinscans, orimanga, paradoxscans,
ragnarscans, siyahmelek. Referans davranış: `PARADOX-BEHAVIOR.md` §1-7.

Beyan:

```kotlin
class InitMangaEngine : SourceEngine {
    override val id = "initmanga"

    override val capabilities = EngineCapabilities(
        listKinds = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.REMOTE,          // supportsFilterFetching / fetchFilterData
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(
            referer = true,
            decode = setOf(ImageDecode.CANVAS_DATA_ENC),
        ),
        auth = AuthKind.NONE,
        challenge = ChallengePolicy.CHAPTER_KEY,
        lockedChapters = true,
        related = true,                        // supportsRelatedMangas
    )

    override val paging = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,             // /seri/, ölçüldü: 24 kart (44 panel; PARADOX §1)
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,            // per_page=50, paged=n
    )

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage =
        when (kind) {
            ListKind.POPULAR -> listPath(ctx, ctx.requireParam("popularUrlSlug"), page)
            ListKind.LATEST  -> listPath(ctx, ctx.requireParam("latestUrlSlug"), page)
            ListKind.CATALOG -> listPath(ctx, "seri", page)   // PARADOX §1: GET /seri/
        }
}
```

Parametreler (yalnız doğrulanmış olanlar): `popularUrlSlug`, `latestUrlSlug`, `siteZone`.
`ParadoxScans` bu üçünü override eder; başka zorunlu parametre görülmedi. Katalog yolu `/seri/`
motorda sabittir (paradox ölçümü); farklı katalog yolu ölçülen site olursa `params`'a taşınır —
henüz böyle bir ölçüm yok (§10).

Akış uyumu:

| Operasyon | Sözleşme karşılığı | Davranış (kanıt) |
|---|---|---|
| Popüler | `list(POPULAR, Start/Number(n))` | `/<popularUrlSlug>/`; n>1 ise `.../page/n/`; kart `div.uk-panel` |
| Güncel | `list(LATEST, Start/Number(n))` | `/<latestUrlSlug>/`, aynı şablon |
| Katalog | `list(CATALOG, Start/Number(n))` | `GET /seri/`; 24 kart (44 panel; PARADOX §1); n>1 ise `/seri/page/n/` |
| Arama | `search(query, Start/Number(n))` | `GET /wp-json/initlise/v1/search?term=&page=` + `X-Requested-With: XMLHttpRequest`; `post_type=="manga"` süzülür |
| Filtre | `filters(ctx)` | uzak şema; liste çağrısından ayrı |
| Detay | `details(MangaRef)` | `/seri/<slug>/`; `postid-<id>` → `nativeId` |
| Bölüm | `chapters(ref, Start/Number(n))` | `GET /wp-json/initmanga/v1/chapters?manga_id=&per_page=50&paged=n` + `X-Requested-With: XMLHttpRequest` + `Referer`; `next = Number(current_page+1)` eğer `current_page < total_pages` |
| Sayfa | `pages(ChapterRef)` | `div.lock-card` varsa `ChapterReadResult.Locked`; yoksa payload → chapter-key → AES-256-CBC → canvas |
| Görsel | `imageRequest(PageRef)` | `base64(data-enc)` ters çevrilmiş URL + `Referer`; `decode = CANVAS_DATA_ENC` |
| Sertifika | `NetworkProfile` (runtime) | Site sertifika zinciri toleransı (PARADOX §9; IMAGE §4); motor TLS kurmaz |

Kritik akış (motor içinde, dışarı sızmaz):

1. Bölüm HTML'inden `InitMangaEncryptedChapter` (v2/gated) ve `nonce` çıkar.
2. `POST /wp-json/initmanga/v1/chapter-key`, gövde **snake_case** (`chapter_id`, `epoch`,
   `grant`, `verdict`, `score`, `codes`, `challenge_token`); başlık
   `X-Requested-With: XMLHttpRequest` + `nonce` doluysa `X-WP-Nonce: <nonce>`
   (bkz. §2.4).
3. İlk yanıt `403 imc_challenge_required` + `data.token` ise ~500 ms bekle, aynı gövde +
   `challenge_token` ile tekrar dene.
4. `200 {"key":"<64 hex>","e":...}` → 32 bayt anahtar; `iv` payload'dan hex.
5. `ciphertext` base64 → AES-256-CBC/PKCS7 → HTML → `canvas[data-enc]`.
6. İkinci deneme de 403 ise `Blocked(status=403, kind=WAF)`; kilit varsa
   `ChapterReadResult.Locked` döner (istisna değil).

Liste devam kuralı: `ul.uk-pagination` içinde sonraki sayfa bağlantısı varsa
`Number(current+1)`, yoksa `null` (kanıt: §1 "Sayfalama: `ul.uk-pagination` var; sonraki sayfa
`page/N/` yolu").

### 8.2 `madara` (27 TR site)

Beyan:

```kotlin
class MadaraEngine : SourceEngine {
    override val id = "madara"

    override val capabilities = EngineCapabilities(
        listKinds = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        auth = AuthKind.NONE,
    )

    override val paging = PagingPlan() // tüm alanlar PAGE
}
```

Uyum notları:

- `list`: `ajaxList(page, BrowseMode)` davranışı; devam kuralı `items.size == pageSize`
  (Madara.kt:94). Bu bir **sezgisel** kuraldır; son sayfa tam doluysa bir fazla istek
  yapılabilir, bu kabul edilir.
- `search`: arama sonucu alt sayfalardan düzleştirilir; `next`, alt sayfalardan herhangi
  birinde devam varsa `Number(n+1)` (Madara.kt:39).
- `details`/`chapters`/`pages`: site HTML/AJAX şablonu; seçiciler motor içinde sabittir,
  siteye özel sapma hook'a gider.
- Zorunlu parametre yok; `base_url` yeterli. Site başına farklı chapter uç noktası gibi
  sapmalar `params` veya `hooks` ile, **kod çatalı açmadan** çözülür.
- Site bazlı kesin sapma listesi rol 14 raporundadır; bu sözleşme yalnız yüzeyi sabitler.

### 8.3 `direct-hook` (36 direct site)

`direct` bir ortak davranış ailesi değildir; her site kendi Keiyoushi sınıfıdır. Bu yüzden
direct siteler önce **hook** olarak girer, ortak şekil çıkınca motora terfi eder (§6.3).

Veri satırı (`hooks` **üst düzey** alan; `params` içine yazılmaz — şemada `endpoint.hooks`):

```json
{
  "id": "keiyoushi-source:tr/<slug>",
  "repo": "keiyoushi/extensions-source",
  "technique": "hook:<slug>",
  "base_url": "<engines.json base_url>",
  "hooks": ["<slug>"],
  "capabilities": ["list", "search", "chapters", "pages", "images"],
  "health": { "state": "unknown" }
}
```

Hook iskeleti:

```kotlin
class DirectSiteHook(
    override val id: HookId = "<slug>",
    override val engineId: EngineId = "direct",
) : SiteHook {
    override val points = setOf(
        HookPoint.LIST_PARSE,
        HookPoint.DETAIL_PARSE,
        HookPoint.CHAPTER_PARSE,
        HookPoint.PAGE_PARSE,
    )

    override suspend fun onList(
        ctx: EngineContext, kind: ListKind, page: PageKey, raw: RawPage,
    ): MangaPage? {
        // Seçiciler ve sayfalama kuralı: BULUNAMADI (rol 18 sınıflandırma raporu)
        // Dönüş: MangaPage(items, next = ...) veya null (motor varsayılanı)
        TODO("rol 18 raporu")
    }

    override suspend fun onDetails(
        ctx: EngineContext, ref: MangaRef, doc: Document,
    ): MangaDetails? = null    // detay standart ise dokunma

    override suspend fun onChapters(
        ctx: EngineContext, ref: MangaRef, page: PageKey, raw: RawPage,
    ): ChapterPage? = null

    override suspend fun onPages(
        ctx: EngineContext, chapter: ChapterRef, doc: Document,
    ): List<PageRef>? = null
}
```

Uyum kuralları:

- Hook yalnız gerçekten sapan noktaları doldurur; `null` dönen nokta motorun varsayılanıdır.
- Seçiciler hook içinde gömülü sabit değil, `endpoint.params` içinden okunur; böylece aynı
  hook şekli ikinci sitede parametreyle çalışır ve terfi kolaylaşır.
- `POST`/JSON/AES gibi akışlar hook'a yazılmaz; bunlar motor adayıdır.
- Hook 120 satırı veya 2 noktayı aşarsa rol 18 siteyi "motor adayı" olarak işaretler.

---

## 9. Uyum testleri (JVM harness zorunlu)

| ID | Senaryo | Geçme ölçütü |
|---|---|---|
| C1 | `home.popular` | ≥1 öğe; her öğede mutlak `url` + boş olmayan `title` |
| C2 | `home.scroll` | 2. sayfa istenir; `next` zinciri kırılmaz, 500 sayfa bekçisine takılmaz |
| C3 | `home.latest` | C1 ile aynı |
| C4 | `search.query` | Sabit sorgu; sonuçlar `query` ile tutarlı, URL'ler mutlak |
| C5 | `search.filters` | `REMOTE` ise şema ağdan gelir ve önbelleklenmez; `STATIC` ise ağsız |
| C6 | `manga.details` | `title` dolu; `coverUrl` mutlak; `nativeId` bölüm çağrısına yetiyor |
| C7 | `manga.chapters` | İlk sayfa dolu; `next` kuralı moda uygun; son sayfa `null` |
| C8 | `manga.chapters` sayı | `total` varsa `items` sayısıyla çelişmez (hoşgörü: sayfa sınırı) |
| C9 | `reader.pages` | `index` 0..n-1 bitişik; URL'ler benzersiz |
| C10 | `reader.pages` kilit | Kilitli bölümde `ChapterReadResult.Locked`; boş `Pages` geçmez, istisna sızmaz |
| C11 | `reader.pages` challenge | Challenge motor içinde çözülür; `ChallengeRequired` dışarı sızmaz |
| C12 | `reader.images` | İlk 3 + son 1 → HTTP 200, `image/*`, >1024 bayt |
| C13 | `mirror.fallback` | `base_url` düşünce ayna denenir; `NotFound`/`ParseFailure` aynayı tetiklemez |
| C14 | `determinism` | Aynı fixture iki kez → aynı DTO sırası ve alanları (zaman damgası hariç) |
| C15 | `hook-absent` | Hook devre dışıyken motor aynı senaryolarda çalışır (hook zorunlu değil) |

C11 ve C12 `initmanga` için zorunlu; C10 yalnız `lockedChapters=true` motorlarda.
`CURSOR`/`INFINITE` modları için TR'de canlı örnek yok; sentetik fixture ile C2/C7 koşulur.

---

## 10. BULUNAMADI / açık noktalar

- `madara`, `mangathemesia`, `uzaymanga`, `duckscans`, `zeistmanga` için **site başına
  kesin uç yolları, parametre adları ve seçiciler** bu görevde okunmadı; rol 14-17
  raporlarına bağlıdır. Bu belgede yalnız motor yüzeyi ve doğrulanmış genel davranış var.
- 36 `direct` sitenin seçicileri ve sayfalama şekli: **BULUNAMADI** (rol 18).
- `CURSOR` ve `INFINITE` modları için TR'de doğrulanmış canlı örnek: **BULUNAMADI**;
  sözleşme gereği tanımlı, uyum testi sentetik.
- `initmanga` liste devam kuralının Keiyoushi tarafındaki tam hesabı (Madara'daki
  `size == pageSize` benzeri bir sezgi mi, pagination elemanı mı) okunmadı; bu sözleşme
  Paradox'ta doğrulanan `ul.uk-pagination` varlığını esas alır.
- Katalog yolu `/seri/` ve `CATALOG` sayfalaması yalnız Paradox'ta ölçüldü; diğer 6 initmanga
  sitesinin katalog yolu ve sayfa şablonu **BULUNAMADI**. Farklı yol ölçülürse `params`'a taşınır.
- `v3/docs/IMAGE-PIPELINE.md` §7 `PageRef` tanımı, `PageListResult` dönüşü ve §3.4 "kilitli → boş liste"
  ifadesi bu sözleşmeyle çelişiyordu; 2026-12-03 Doc Aligner hizalamasında kanonik §2.2'ye
  bağlandı: yerel `PageRef` kaldırıldı, `pageUrls` → `ChapterReadResult`, kilit →
  `ChapterReadResult.Locked`.
- `auth = WEBVIEW` akışının hangi TR sitede gerektiği: bu görevde ölçülmedi.
- `EngineRegistry` ve `PulsarEngineFactory` sınıf adları `V3-MIMARI.md` §2'den alındı;
  paket yolu `tr.pulsar.v3.core`; Kotlin yüzeyi
  `v3/engine-core/src/main/kotlin/tr/pulsar/v3/core/EngineContract.kt` içinde duruyor.

---

## 11. Değişiklik günlüğü

| Sürüm | Tarih | Değişiklik |
|---|---|---|
| 1.0 | 2026-12-03 | İlk sözleşme (rol 01). |
| 1.1 | 2026-12-03 | 20b denetim düzeltmesi (rol 01): (1) §2.4 eklendi — `X-Requested-With: XMLHttpRequest`, `X-WP-Nonce`, `Referer` ve `NetworkProfile` sertifika toleransı; (2) `PageKey.Start` her modun girişi, `Cursor(token: String?)` ile `null` = başlangıç, `Offset(0)` başlangıç; `ListKind.CATALOG` + `/seri/` yüzeye alındı; (3) §5.2 `health.state` 11 istisna sınıfı + `Locked` sonucu için tam eşlendi; (4) `hooks` üst düzey endpoint alanı; hook kimlikleri `params` içine yazılmaz, şemaya eklendi; (5) `PageRef` tek kanonik tanım (§2.2), IMAGE §7 eşlemesi tablolandı; (6) kilit `ChapterReadResult.Locked` sonucu, `Locked` istisnası silindi; (7) `EngineCapabilities.listKinds` + şemada `list_kinds`. |
| 1.2 | 2026-12-03 | Doc Aligner hizalaması: paket adı tüm belgelerde `tr.pulsar.v3.core`; IMAGE-PIPELINE §7 yerel `PageRef`/`PageListResult` kaldırıldı, kanonik `ChapterReadResult`; kilit `ChapterReadResult.Locked`; `hooks` yalnız üst düzey endpoint alanı. |

## 12. Bağımsızlık kontrolü

Komut: `grep -rniE "pulsar-v2|TlsFragmenting|PulsarSource" v3/docs/ENGINE-CONTRACT.md
v3/schemas/source.schema.json` → **0 eşleşme** (exit 1). Kanıt: 2026-12-03, bu oturumda
çalıştırıldı. Belgede V2 kodu, Kotatsu sınıfı veya TLS parçalama uygulaması referansı yoktur;
tüm bağımlılıklar `V3-MIMARI.md`, `PARADOX-BEHAVIOR.md`, `IMAGE-PIPELINE.md` ve şema ile sınırlıdır.

## 13. Hizalama

- 2026-12-03 — Doc Aligner: eski paket kökü → `tr.pulsar.v3.core` (metin ve `package`);
  IMAGE-PIPELINE §7 yerel `PageRef`/`PageListResult` kaldırıldı, kanonik §2.2'ye bağlandı;
  kilit `ChapterReadResult.Locked`; `hooks` üst düzey endpoint alanı olarak sabitlendi.
