/*
 * Pulsar V3 motor sözleşmesi — `ENGINE-CONTRACT.md` v1'in Kotlin yüzeyi.
 *
 * Kaynaklar: `v3/docs/ENGINE-CONTRACT.md` §2-§6, `v3/schemas/source.schema.json`,
 * `v3/docs/PARADOX-BEHAVIOR.md`, `v3/docs/RUNTIME-DESIGN.md` §3/§8 (NetworkProfile).
 *
 * Bağlayıcı kurallar:
 * - Saf Kotlin/JVM: `android.*` yok; coroutines dışında bağımlılık yok.
 * - Motor yalnız `ctx.http` ve `ctx.images` üzerinden dış dünyaya çıkar.
 * - Motor durumsuzdur; örnek başına mutable alan yoktur, eşzamanlı çağrı alabilir.
 * - Motor `CancellationException`'ı yakalamaz ve sarmalamaz.
 * - Motor duvar saatini okumaz; `uploadedAt` yoksa `null` döner.
 * - Motor sabit `baseUrl`/`User-Agent`/çerez taşımaz; bunlar `EndpointConfig`/`NetworkProfile`'dan gelir.
 *
 * Paket notu: sözleşme metni (§1-§2) paketi `app.pulsar.engine` olarak yazıyor; bu dosya
 * `engine-core/src/main/kotlin/tr/pulsar/v3/core/` altında üretildiği için paket
 * `tr.pulsar.v3.core` seçildi. Bu iki adlandırma rol 01b raporunda açık nokta olarak işaretlendi;
 * sözleşme veya dizin, biri diğerine göre düzeltilmeden aynı derleme biriminde karıştırılmamalı.
 */
package tr.pulsar.v3.core

import java.net.Proxy

// --------------------------------------------------------------------------------------------
// Kimlikler
// --------------------------------------------------------------------------------------------

/** Motor kimliği, ör. `"initmanga"`, `"madara"`, `"direct"`. */
typealias EngineId = String

/** Hook kimliği, ör. `"paradoxscans"` (endpoint satırındaki `hooks` girdisi). */
typealias HookId = String

/**
 * Motorun sahip olduğu opak filtre durumu.
 *
 * Runtime bu haritayı serileştirir ve aynen geri verir; içeriğini yorumlamaz.
 * Anahtar/vurgu anlamı motora aittir (ENGINE-CONTRACT.md §2.1).
 */
typealias FilterState = Map<String, Set<String>>

// --------------------------------------------------------------------------------------------
// Veri satırından gelen, salt-okunur yapılandırma
// --------------------------------------------------------------------------------------------

/**
 * `source.schema.json` endpoint satırının motora görünen izdüşümü.
 *
 * @property id ör. `"keiyoushi-source:tr/paradoxscans"`.
 * @property engineId `technique: "engine:initmanga"` → `"initmanga"`.
 * @property mirrors birincil `base_url` düşünce denenecek aynalar (sıralı).
 * @property params siteden siteye değişen her değer; motor kodu buradan okur.
 * @property network runtime'a ait ağ profili; motor bu nesneyi yorumlamaz.
 * @property hooks bu endpoint'te yüklenecek hook kimlikleri; listede yoksa hook yüklenmez.
 */
data class EndpointConfig(
    val id: String,
    val engineId: EngineId,
    val baseUrl: String,
    val mirrors: List<String> = emptyList(),
    val params: Map<String, String> = emptyMap(),
    val network: NetworkProfile? = null,
    val hooks: List<HookId> = emptyList(),
    val license: String? = null,
)

/** `network.cloudflare` alanının veri modeli (RUNTIME-DESIGN.md §3). */
enum class CloudflareMode { AUTO, OFF }

/**
 * Veri satırındaki `network` nesnesinin motor görünümü.
 *
 * Alan semantiği runtime'ın sahipliğinde (`RUNTIME-DESIGN.md` §3/§8). Motor bu nesneyi
 * **okumaz**; yalnız `EndpointConfig` içinde taşınır. `source.schema.json` şu an alanları
 * serbest bırakıyor; daraltma şema sahibinin (rol 05) işidir.
 *
 * `fragmentSizes` runtime belgesinde `IntArray`; burada `List<Int>` — data class eşitliği
 * dizi referansına değil içeriğe baksın diye.
 */
data class NetworkProfile(
    val tlsFragment: Boolean = false,
    val fragmentSizes: List<Int> = listOf(1, 2),
    val fragmentDelayMs: Int = 10,
    val dohUrl: String? = null,
    val proxy: Proxy? = null,
    val userAgent: String = DEFAULT_USER_AGENT,
    val cookie: String? = null,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val http1: Boolean = false,
    val cloudflare: CloudflareMode = CloudflareMode.AUTO,
    val transient403Retries: Int = 0,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 20_000,
    val callTimeoutMs: Int = 60_000,
) {
    companion object {
        /** RUNTIME-DESIGN.md §3'te kanıtlanan varsayılan UA. */
        const val DEFAULT_USER_AGENT: String =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}

// --------------------------------------------------------------------------------------------
// Runtime kapıları (motor bunların dışına çıkamaz)
// --------------------------------------------------------------------------------------------

/**
 * Tek HTTP yanıtı.
 *
 * Runtime; DoH, TLS parçalama, proxy, Cloudflare köprüsü, retry ve cache'i uygular ve burada
 * yalnız sonucu verir. Motor 4xx/5xx kodlarını kendi akışına göre `Blocked`,
 * `ChallengeRequired` veya `ParseFailure`'a eşler.
 */
class HttpResponse(
    val url: String,
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    val ok: Boolean get() = status in 200..299

    /** `Content-Type` başlığının ham değeri; yoksa `null` (InitManga JSON dalı bunu okur). */
    val contentType: String?
        get() = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
}

/**
 * Runtime'ın tek HTTP kapısı (ENGINE-CONTRACT.md §2.3 kural 1).
 *
 * Motor kendi `OkHttpClient`, `HttpURLConnection` veya `URL.openStream()` istemcisini kuramaz.
 * İstek başlıkları (UA, çerez, referer) `NetworkProfile`'dan runtime tarafında eklenir; motor
 * yalnız işe özel başlıkları (ör. `X-Requested-With`, `Referer`) geçirir.
 */
interface PulsarHttpSource {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResponse

    suspend fun post(url: String, body: String, headers: Map<String, String> = emptyMap()): HttpResponse

    /**
     * HTTP PUT. Varsayılan gövde [post] çağırır; böylece yalnız get/post uygulayan
     * test veya eski runtime kaynakları derlenmeye devam eder. Gerçek PUT isteyen
     * runtime uygulamaları (OkHttp/JVM köprüsü) bunu override eder.
     */
    suspend fun put(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse = post(url, body, headers)
}

/** Çözülmüş ve indirilmiş görsel. `ByteArray` savunmacı kopya olarak verilir. */
class LoadedImage(val bytes: ByteArray, val mime: String?)

/**
 * Motorun gördüğü dar görsel kapısı.
 *
 * Tam hat (`IMAGE-PIPELINE.md`) runtime'ın sahipliğinde; bu arayüz yalnız motorun
 * `ImageRequest` tarifini teslim ettiği noktadır. İndirme/çözme burada yapılmaz, motor
 * içinde yapılmaz. Başarısızlık `ImageDecodeFailure` veya `NetworkFailure` olarak döner.
 */
interface ImagePipeline {
    suspend fun load(request: ImageRequest): LoadedImage
}

/**
 * Bir motor çağrısının tüm dış bağımlılıkları.
 *
 * @property sourceKey `"paradoxscans|tr|manga"` biçiminde stabil kimlik.
 * @property endpoint veri satırından gelen salt-okunur yapılandırma.
 */
class EngineContext(
    val sourceKey: String,
    val endpoint: EndpointConfig,
    val http: PulsarHttpSource,
    val images: ImagePipeline,
) {
    val baseUrl: String get() = endpoint.baseUrl

    fun param(key: String): String? = endpoint.params[key]

    /** Zorunlu parametre yoksa `ParseFailure` fırlatır (motor hatası, veri hatası). */
    fun requireParam(key: String): String =
        endpoint.params[key]
            ?: throw ParseFailure(endpoint.engineId, "param:$key", "zorunlu parametre yok")
}

// --------------------------------------------------------------------------------------------
// Numaralandırmalar
// --------------------------------------------------------------------------------------------

/** Liste türleri. `CATALOG` = tam katalog; her motorda bulunmaz. */
enum class ListKind { POPULAR, LATEST, CATALOG }

enum class FilterType { TEXT, TRI_STATE, CHECK, SELECT, SORT }

/** Filtre şemasının nereden geldiği. `REMOTE` yalnız `filters()` içinde ağa çıkar. */
enum class FilterLevel { NONE, STATIC, REMOTE }

enum class AuthKind { NONE, COOKIE, BEARER, WEBVIEW }

/** Challenge politikası. `CHAPTER_KEY` motor içinde çözülür, dışarı sızmaz. */
enum class ChallengePolicy { NONE, CHAPTER_KEY, CLOUDFLARE_JS }

/**
 * Görsel çözme türü. Motor algoritma yazmaz; tarifi (`ImageDecode`) verir, çözmeyi
 * `ImagePipeline` yapar (ENGINE-CONTRACT.md §6.2).
 */
enum class ImageDecode {
    NONE,
    BASE64_REVERSE,
    AES_CBC_PKCS7,
    CANVAS_DATA_ENC,

    /**
     * DuckScans okuyucusu: ECDH P-256 → HKDF-SHA256 → AES-GCM zarf (DRP1) ve
     * isteğe bağlı dikey dilim karıştırma. Özel anahtar [PageRef.decodeKey] ile
     * taşınır; pipeline onu ağa göndermez.
     */
    DUCK_READER_V1,
}

enum class PublicationStatus { UNKNOWN, ONGOING, COMPLETED, HIATUS, CANCELLED }

enum class BlockKind { CLOUDFLARE, RATE_LIMIT, WAF, GEO, UNKNOWN }

enum class NetKind { DNS, TLS, TIMEOUT, RESET, PROXY }

/**
 * Sayfalama modu.
 *
 * `PAGE` dışındaki modlar için TR'de canlı doğrulanmış örnek yoktur
 * (ENGINE-CONTRACT.md §10); sözleşme bağlayıcıdır, uyum testi sentetik fixture ile koşulur.
 */
enum class PagingMode { PAGE, CURSOR, INFINITE }

/** Hook'un dokunabileceği noktalar. Azami 2 nokta (ENGINE-CONTRACT.md §6.1). */
enum class HookPoint {
    URL_BUILD, REQUEST_HEADERS, LIST_PARSE, DETAIL_PARSE,
    CHAPTER_PARSE, PAGE_PARSE, IMAGE_HEADERS, CHALLENGE,
}

// --------------------------------------------------------------------------------------------
// Filtre ve arama girdileri
// --------------------------------------------------------------------------------------------

data class FilterSchema(val groups: List<FilterGroup>)

data class FilterGroup(
    val id: String,
    val name: String,
    val type: FilterType,
    val options: List<FilterOption> = emptyList(),
)

data class FilterOption(val value: String, val label: String)

data class SearchQuery(
    val text: String,
    val filters: FilterState = emptyMap(),
)

// --------------------------------------------------------------------------------------------
// Çıktı DTO'ları (§2.2). Tüm `url` alanları mutlak URL'dir; göreli URL `ContractViolation`.
// --------------------------------------------------------------------------------------------

data class MangaSummary(
    val url: String,
    val title: String,
    val coverUrl: String? = null,
)

/**
 * Bir manga/seri referansı.
 *
 * @property nativeId sitenin kendi kimliği, ör. `postid-2469` → `"2469"`; bölüm çağrısına yeter.
 */
data class MangaRef(
    val url: String,
    val nativeId: String? = null,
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

/**
 * Bir bölüm.
 *
 * @property number bölüm numarası; kaynak vermiyorsa `null` (tahmin yazılmaz).
 * @property uploadedAt epoch ms; kaynakta yoksa `null`, motor şimdiki zamanı yazmaz.
 * @property locked kilit algısı; `pages()` bu bölümde `Locked` fırlatır, boş liste döndürmez.
 */
data class ChapterRef(
    val url: String,
    val name: String,
    val number: Double?,
    val manga: MangaRef,
    val nativeId: String? = null,
    val uploadedAt: Long? = null,
    val locked: Boolean = false,
)

/**
 * Okuyucu sayfası.
 *
 * @property index 0 tabanlı ve bitişik; `0..n-1`.
 * @property url mutlak URL; çözüm öncesi ham değer olabilir (`decode` tarifiyle).
 * @property referer runtime'ın `ImageRequest.headers` içine eklediği değer.
 */
data class PageRef(
    val index: Int,
    val url: String,
    val decode: ImageDecode = ImageDecode.NONE,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    /**
     * Çözme oturumunun özel anahtarı (PKCS#8). Yalnız [ImageDecode.DUCK_READER_V1]
     * için dolu olabilir; pipeline ağa göndermez, çözme bittikten sonra saklamaz.
     * `equals`/`hashCode` içerik karşılaştırması yapmaz (veri sınıfı kuralı).
     */
    val decodeKey: ByteArray? = null,
) {
    fun decodeKeyCopy(): ByteArray? = decodeKey?.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PageRef) return false
        return index == other.index &&
            url == other.url &&
            decode == other.decode &&
            referer == other.referer &&
            headers == other.headers &&
            decodeKey.contentEquals(other.decodeKey)
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + url.hashCode()
        result = 31 * result + decode.hashCode()
        result = 31 * result + (referer?.hashCode() ?: 0)
        result = 31 * result + headers.hashCode()
        result = 31 * result + decodeKey.contentHashCode()
        return result
    }
}

/**
 * `ImagePipeline`'a verilen görsel isteği tarifi. `imageRequest` IO yapmaz, yalnız bunu üretir.
 */
data class ImageRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val decode: ImageDecode = ImageDecode.NONE,
    val expectedMime: String? = null,
    /** [PageRef.decodeKey]'in savunmacı kopyası; yalnız şifre çözme için. */
    val decodeKey: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImageRequest) return false
        return url == other.url &&
            headers == other.headers &&
            decode == other.decode &&
            expectedMime == other.expectedMime &&
            decodeKey.contentEquals(other.decodeKey)
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + decode.hashCode()
        result = 31 * result + (expectedMime?.hashCode() ?: 0)
        result = 31 * result + decodeKey.contentHashCode()
        return result
    }
}

/** Bir liste sayfası. `next == null` son sayfa demektir. `total` yalnız bilgi amaçlıdır. */
data class MangaPage(
    val items: List<MangaSummary>,
    val next: PageKey?,
    val total: Int? = null,
)

/** Bir bölüm sayfası. `next` moda uygun tipte olmalıdır. */
data class ChapterPage(
    val items: List<ChapterRef>,
    val next: PageKey?,
    val total: Int? = null,
)

// --------------------------------------------------------------------------------------------
// Sayfalama
// --------------------------------------------------------------------------------------------

/**
 * Sayfa anahtarı. `PagingMode` ile eşleşmek zorundadır: `PAGE` → [Number], `CURSOR` → [Cursor],
 * `INFINITE` → [Offset]. Karışık mod `ContractViolation`'dır (ENGINE-CONTRACT.md §3).
 */
sealed interface PageKey {
    /** 1 tabanlı sayfa numarası. Devam: `Number(n + 1)`; `next.value > current.value` zorunlu. */
    data class Number(val value: Int) : PageKey

    /** Sunucunun verdiği opak token (1..2048 bayt). Yorumlanmaz, log'a yazılmaz. */
    data class Cursor(val token: String) : PageKey

    /** 0 tabanlı ofset. Devam: `Offset(offset + alınan_adet)`. */
    data class Offset(val value: Int) : PageKey

    /** İlk çağrı için nötr anahtar. */
    object Start : PageKey
}

/**
 * Motorun ilan ettiği sayfalama planı; her alan tek mod taşır (karışık mod yasak).
 *
 * Aynı site aramada cursor, listede page kullanıyorsa bu iki ayrı alandır (`search`, `popular`).
 */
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

// --------------------------------------------------------------------------------------------
// Yetenekler (§4)
// --------------------------------------------------------------------------------------------

data class ImageHandling(
    val referer: Boolean = false,
    val requiredHeaders: Set<String> = emptySet(),
    val decode: Set<ImageDecode> = setOf(ImageDecode.NONE),
)

/**
 * Motorun beyan ettiği yetenekler. Beyan edilmeyen operasyon çağrılamaz; çağrılırsa
 * `Unsupported` fırlatılır.
 *
 * Veri satırındaki `capabilities` elle yazılmaz; [schemaFlags] çıktısından üretilir ve probe
 * kanıtıyla doğrulanır. Çelişkide motor beyanı kazanır (ENGINE-CONTRACT.md §4 kural 1).
 */
data class EngineCapabilities(
    val lists: Set<ListKind> = emptySet(),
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
    /** Rastgele içerik (`randomPath` yapılandırılmışsa) desteklenir. */
    val random: Boolean = false,
) {
    /** `source.schema.json` `capabilities` enum'una eşleme (ENGINE-CONTRACT.md §4 tablosu). */
    fun schemaFlags(): Set<String> = buildSet {
        if (lists.isNotEmpty()) add("list")
        if (search) add("search")
        if (filters != FilterLevel.NONE) add("filters")
        if (pagination.isNotEmpty()) add("pagination")
        if (chapters) add("chapters")
        if (pages) add("pages")
        if (images.decode.isNotEmpty()) add("images")
        if (auth != AuthKind.NONE) add("auth")
        if (cloudflare) add("cloudflare")
        if (mirrors) add("mirrors")
        if (random) add("random")
    }
}

// --------------------------------------------------------------------------------------------
// Ana arayüz (§2.3)
// --------------------------------------------------------------------------------------------

/**
 * Bir site ailesinin akışı: URL kurma, istek gövdesi, parse, şifre çözme, sayfalama anahtarı.
 *
 * Motor yalnız bu dosyadaki tipleri kullanır; HTTP/görsel işi runtime'a aittir. Varsayılan
 * gövdeler `Unsupported` fırlatır, böylece motor yalnız desteklediği üyeleri override eder.
 *
 * `capabilities` ve `paging` beyanı zorunludur. `imageRequest` bilerek gövdesizdir: motor ya
 * `PageRef` alanlarından türetir ya da kendi başlık/çözüm tarifini döner; `referer` alanı
 * runtime'da `ImageRequest.headers` içine eklenir.
 *
 * ## Uyum örnekleri (ENGINE-CONTRACT.md §8)
 * - `initmanga` (7 TR site): `lists = {POPULAR, LATEST}`, `filters = REMOTE`,
 *   `challenge = CHAPTER_KEY`, `images.decode = {CANVAS_DATA_ENC}`. Chapter-key challenge
 *   (~500 ms bekleme, `403 imc_challenge_required` → tekrar) motor içinde çözülür ve dışarı
 *   sızmaz; `popularUrlSlug`/`latestUrlSlug`/`siteZone` `params`'tan gelir.
 * - `madara` (27 site): `lists = {POPULAR, LATEST, CATALOG}`, `filters = STATIC`, tüm alanlar
 *   `PAGE`. Devam kuralı `items.size == pageSize` **sezgiseldir**; son sayfa tam doluysa bir
 *   fazla istek kabul edilir (Madara.kt:39,94).
 * - `direct-hook` (36 site): ortak akış ailesi yoktur; her site [SiteHook] olarak girer.
 *   Aynı şekil 3 sitede çıkınca ortak motor çıkarılır ve hook'lar silinir (§6.3).
 */
interface SourceEngine {
    val id: EngineId
    val capabilities: EngineCapabilities
    val paging: PagingPlan get() = PagingPlan()
    val version: Int get() = 1

    suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage =
        throw Unsupported(id, "list:$kind")

    suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage =
        throw Unsupported(id, "search")

    /** `REMOTE` ise ağa çıkabilir; `STATIC` ise ağsız sabit şema; `NONE` ise boş şema. */
    suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(emptyList())

    /** Rastgele bir manga ref'i döner; yalnız `randomPath` yapılandırılmış motorlarda. */
    suspend fun random(ctx: EngineContext): MangaRef =
        throw Unsupported(id, "random")

    suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails =
        throw Unsupported(id, "details")

    suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage =
        throw Unsupported(id, "chapters")

    suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> =
        throw Unsupported(id, "pages")

    fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest
}

// --------------------------------------------------------------------------------------------
// Hata sınıfları (§5)
// --------------------------------------------------------------------------------------------

/**
 * Motor hatalarının ortak atası. Sözleşme bu tipi `EngineException` adıyla yazar;
 * [EngineError] aynı tipin diğer adıdır.
 *
 * Runtime retry politikası çağırana göre uygulanır (§5.1): `retryable` yalnız `Blocked`
 * dışındaki geçici hatalarda `true`'dur ve son karar runtime'ındır.
 */
sealed class EngineException(
    val engine: EngineId,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    open val retryable: Boolean get() = false
}

/** Kaynakta istenen öğe yok (ör. 404 sayfası). İstek düzeyi hatadır, sağlık değişmez. */
class NotFound(engine: EngineId, val url: String) :
    EngineException(engine, "kaynak yok: $url")

/**
 * HTML/JSON beklenen yapıda değil (seçici/şema kayması).
 *
 * @property step `"list"`, `"details"`, `"chapters"`, `"pages"`, `"image"` veya `"param:<ad>"`.
 */
class ParseFailure(
    engine: EngineId,
    val step: String,
    val detail: String,
    cause: Throwable? = null,
) : EngineException(engine, "parse hatası [$step]: $detail", cause)

/** Site engelledi. Cloudflare ise runtime WebView çözücüsüne, değilse aynaya gider. */
class Blocked(
    engine: EngineId,
    val status: Int,
    val kind: BlockKind,
) : EngineException(engine, "engellendi: $status/$kind")

/**
 * Motorun kendi içinde çözmesi gereken challenge dışarı sızdıysa runtime bir kez uygular.
 * İkinci sızma `Blocked(WAF)`'a döner (§5.1).
 */
class ChallengeRequired(
    engine: EngineId,
    val token: String,
    val waitMs: Long = 500,
) : EngineException(engine, "challenge gerekli") {
    override val retryable: Boolean = true
}

/** Bölüm kilitli. `pages()` boş liste değil, bu hatayı fırlatır (§4 kural 5). */
class Locked(engine: EngineId, val chapterUrl: String) :
    EngineException(engine, "bölüm kilitli: $chapterUrl")

/**
 * Oturum/erişim adımı gerekli. `webViewUrl` doluysa runtime görünür WebView'ı
 * doğrudan bu adreste açar (ör. reklam kapısı başlangıcı); boşsa bölüm URL'si
 * kullanılır (giriş duvarı).
 */
class AuthRequired(
    engine: EngineId,
    val webViewUrl: String? = null,
) : EngineException(engine, "oturum gerekli")

class RateLimited(engine: EngineId, val retryAfterMs: Long) :
    EngineException(engine, "hız sınırı: ${retryAfterMs}ms") {
    override val retryable: Boolean = true
}

class NetworkFailure(
    engine: EngineId,
    val kind: NetKind,
    cause: Throwable? = null,
) : EngineException(engine, "ağ hatası: $kind", cause) {
    override val retryable: Boolean = true
}

/** Motor bu operasyonu desteklemiyor (yetenek beyanı yok). */
class Unsupported(engine: EngineId, val op: String) :
    EngineException(engine, "desteklenmiyor: $op")

/** Tüm aynalar tükendi. */
class MirrorExhausted(engine: EngineId, val tried: List<String>) :
    EngineException(engine, "tüm aynalar denendi (${tried.size})")

/** Görsel indirilemedi veya çözülemedi. Bölüm düşmez, yalnız görsel atlanır. */
class ImageDecodeFailure(engine: EngineId, val url: String, cause: Throwable? = null) :
    EngineException(engine, "görsel çözülemedi: $url", cause)

/** Motor sözleşmeyi ihlal etti (ör. göreli URL, yanlış `next` tipi). Testte kırmızıdır. */
class ContractViolation(engine: EngineId, val rule: String) :
    EngineException(engine, "sözleşme ihlali: $rule")

/** Sözleşme metnindeki kısa ad; [EngineException] ile aynı tiptir. */
typealias EngineError = EngineException

// --------------------------------------------------------------------------------------------
// Hook katmanı (§6)
// --------------------------------------------------------------------------------------------

/**
 * Runtime'ın hook'a verdiği ham HTTP yanıtı (gövde + başlık).
 *
 * JSON API yanıtları da bu taşıyıcıyla gelir; hook gövdeyi kendisi ayrıştırır.
 */
class RawPage(
    val url: String,
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Hook'a verilen ayrıştırılmış HTML belgesi; bağımlılıksız, salt-okunur seçici portu.
 *
 * Sözleşme metni burada Jsoup `Document`'ını anar. Bu dosya coroutines dışında bağımlılık
 * taşımadığı için Jsoup import edilmez; runtime kendi Jsoup belgesini bu arayüzün arkasında
 * sunar ve CSS seçici semantiği (Jsoup sözdizimi) korunur.
 */
interface Document {
    val url: String

    fun html(): String

    /** CSS seçiciye uyan ilk öğenin metni; eşleşme yoksa `null`. */
    fun text(css: String): String?

    /** CSS seçiciye uyan öğelerin verilen özniteliği; özniteliği olmayan öğeler atlanır. */
    fun attrs(css: String, attribute: String): List<String>

    /** CSS seçiciye uyan öğe sayısı. */
    fun count(css: String): Int
}

/**
 * Tek siteye özel küçük sapma. Varsayılan çözüm değildir (ENGINE-CONTRACT.md §6).
 *
 * `null` dönüş "bu noktayı değiştirmedim" demektir; motorun varsayılanı uygulanır. Hook, motorun
 * DTO'sunu tamamen değiştirebilir ama yeni DTO tipi tanımlayamaz. Azami 120 satır (yorum hariç)
 * ve azami 2 [HookPoint]; aşılırsa yeni motor gerekir. Hook içinde sayfalama durumu biriktirilmez,
 * şifre çözme algoritması yazılmaz; seçiciler `endpoint.params`'tan okunur.
 *
 * `hook:<ad>` tekniğiyle motorsuz sitede, `SourceEngine`'in zorunlu üyelerini taşıyan ince bir
 * `DirectEngine` üzerinden çalışır (§6.1 kural 9); bu sınıfın şekli sözleşmede tanımlı değildir.
 */
interface SiteHook {
    val id: HookId
    val points: Set<HookPoint>

    /** Hangi motorun üstüne bindiği; `"direct"` motorsuz hook'lar için. */
    val engineId: EngineId

    suspend fun onList(ctx: EngineContext, kind: ListKind, page: PageKey, raw: RawPage): MangaPage? = null

    suspend fun onDetails(ctx: EngineContext, ref: MangaRef, doc: Document): MangaDetails? = null

    suspend fun onChapters(ctx: EngineContext, ref: MangaRef, page: PageKey, raw: RawPage): ChapterPage? = null

    suspend fun onPages(ctx: EngineContext, chapter: ChapterRef, doc: Document): List<PageRef>? = null

    fun onImageRequest(ctx: EngineContext, page: PageRef): ImageRequest? = null
}

/** Sözleşme metnindeki kısa ad; [SiteHook] ile aynı tiptir. */
typealias Hook = SiteHook
