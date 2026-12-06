package tr.pulsar.v3.engines.duckscans

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ChallengePolicy
import tr.pulsar.v3.core.ContractViolation
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineException
import tr.pulsar.v3.core.EngineId
import tr.pulsar.v3.core.FilterGroup
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterOption
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterState
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.HttpResponse
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ImageHandling
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.ListKind
import tr.pulsar.v3.core.Locked
import tr.pulsar.v3.core.MangaDetails
import tr.pulsar.v3.core.MangaPage
import tr.pulsar.v3.core.MangaRef
import tr.pulsar.v3.core.MangaSummary
import tr.pulsar.v3.core.NotFound
import tr.pulsar.v3.core.PageKey
import tr.pulsar.v3.core.PageRef
import tr.pulsar.v3.core.PagingMode
import tr.pulsar.v3.core.PagingPlan
import tr.pulsar.v3.core.ParseFailure
import tr.pulsar.v3.core.PublicationStatus
import tr.pulsar.v3.core.RateLimited
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Collator
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.floor

/**
 * DuckScans motoru — `/api/series`, `/api/chapters` REST uçlarını kullanan 3 TR site.
 *
 * Davranış kaynağı: `.work/v3/team/17/report.md` §2/§3/§5 (yerel Keiyoushi klonu, HEAD 5582de79).
 * Keiyoushi kodu kopyalanmadı; yalnız uç, alan adı, sıralama ve kilit kuralları yeniden yazıldı.
 *
 * Katalog `GET /api/series?limit=1000` ile tek yanıtta gelir; sayfalama yoktur
 * (`MangasPage(..., false)`). Popüler görüntülemeye, güncel `lastChapterAt`'e göre istemcide
 * sıralanır. Arama ve filtreler de istemci tarafındadır; tür listesi
 * `GET /api/admin/categories?names=true&active=true`'dan gelir.
 */
class DuckScansEngine : SourceEngine {

    override val id: EngineId = "duckscans"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(
            referer = true,
            requiredHeaders = setOf(
                "X-Duck-Reader-Key",
                "X-Duck-Reader-Crypto",
                "X-Duck-Scramble-Version",
            ),
            // TODO(1): ECDH+HKDF+AES-GCM ve JPEG dilim çözme `ImageDecode` enum'unda yok.
            // Sözleşmeye yeni bir decode türü eklenene kadar motor NONE beyan eder.
            decode = setOf(ImageDecode.NONE),
        ),
        auth = AuthKind.NONE,
        challenge = ChallengePolicy.NONE,
        lockedChapters = true,
        related = false,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ============================== Liste ==============================

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val requested = pageNumber(page, "list:$kind")
        if (requested > 1) return MangaPage(items = emptyList(), next = null)

        val series = fetchSeries(ctx)
        val ordered = when (kind) {
            ListKind.POPULAR -> series.sortedWith(compareByDescending { it.views })
            ListKind.LATEST -> series.sortedWith(compareByDescending { it.lastChapterAt })
            // TODO(2): Katalog = API'nin ham sırası; ayrı bir "catalog" ucunun varlığı görülmedi.
            ListKind.CATALOG -> series
        }
        val items = ordered.map { it.toSummary(ctx.baseUrl) }
        return MangaPage(items = items, next = null, total = items.size)
    }

    // ============================== Arama ==============================

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        if (requested > 1) return MangaPage(items = emptyList(), next = null)

        val term = query.text.trim().lowercase(Locale.ROOT)
        val selectedStatus = filterValue(query.filters, "status")
        val selectedType = filterValue(query.filters, "type")
        val selectedGenres = query.filters["genre"].orEmpty().filter { it.isNotBlank() }
        val sortKey = filterValue(query.filters, "sort") ?: SORT_VIEWS
        val ascending = filterValue(query.filters, "sortAsc")?.toBooleanStrictOrNull() ?: false

        val comparator: Comparator<Series> = when (sortKey) {
            SORT_LIKES -> compareBy { it.likes }
            SORT_RELEASE -> compareBy { it.releaseDate.orEmpty() }
            SORT_TITLE -> compareBy(Collator.getInstance(Locale.forLanguageTag("tr"))) { it.title }
            else -> compareBy { it.views }
        }

        val matches = fetchSeries(ctx)
            .filter { term.isEmpty() || it.matches(term) }
            .filter { selectedStatus == null || it.status == selectedStatus }
            .filter { selectedType == null || it.type == selectedType }
            .filter { selectedGenres.isEmpty() || selectedGenres.any(it.genre::contains) }
            .sortedWith(if (ascending) comparator else comparator.reversed())

        val items = matches.map { it.toSummary(ctx.baseUrl) }
        return MangaPage(items = items, next = null, total = items.size)
    }

    // ============================== Filtreler ==============================

    /**
     * `supportsFilterFetching = true` olduğu için şema REMOTE'dur: tür listesi ağdan gelir.
     * Ağ hatasında tür grubu olmadan sabit şema döner; TODO(3) bu geri düşüşü işaretler.
     */
    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val genres = try {
            fetchGenres(ctx)
        } catch (e: EngineException) {
            emptyList()
        }

        val groups = mutableListOf(
            FilterGroup(
                id = "sort",
                name = "Sort by",
                type = FilterType.SORT,
                options = listOf(
                    FilterOption(SORT_VIEWS, "Views"),
                    FilterOption(SORT_LIKES, "Likes"),
                    FilterOption(SORT_RELEASE, "Release date"),
                    FilterOption(SORT_TITLE, "Title"),
                ),
            ),
            FilterGroup(
                id = "sortAsc",
                name = "Yön",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("false", "Azalan"),
                    FilterOption("true", "Artan"),
                ),
            ),
            FilterGroup(
                id = "status",
                name = "Status",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("Devam Ediyor", "Devam Ediyor"),
                    FilterOption("Güncel", "Güncel"),
                    FilterOption("Tamamlandı", "Tamamlandı"),
                    FilterOption("Yakında", "Yakında"),
                    FilterOption("Durduruldu", "Durduruldu"),
                    FilterOption("Bırakıldı", "Bırakıldı"),
                ),
            ),
            FilterGroup(
                id = "type",
                name = "Type",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("Manhwa", "Manhwa"),
                    FilterOption("Manga", "Manga"),
                    FilterOption("Manhua", "Manhua"),
                ),
            ),
        )

        if (genres.isNotEmpty()) {
            groups += FilterGroup(
                id = "genre",
                name = "Genres",
                type = FilterType.CHECK,
                options = genres.map { FilterOption(it, it) },
            )
        }
        return FilterSchema(groups)
    }

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val slug = slugOf(ref.url)
            ?: throw ParseFailure(id, "details", "seri slug yok: ${ref.url}")
        val response = ctx.http.get(
            buildUrl(ctx, "/api/series/$slug"),
            xhrHeaders(ctx, "/seri/$slug"),
        )
        ensureOk(response, "details")

        val root = parseObject(response.body, "details")
        val data = root["data"] as? JsonObject
            ?: throw ParseFailure(id, "details", "data nesnesi yok")
        val series = toSeries(data)
            ?: throw ParseFailure(id, "details", "seri alanları eksik")

        val base = ctx.baseUrl.trimEnd('/')
        return MangaDetails(
            ref = MangaRef(url = "$base/seri/$slug", nativeId = slug),
            title = series.title,
            coverUrl = resolveUrl(series.image, ctx.baseUrl),
            description = series.about?.trim()?.ifBlank { null },
            author = series.author.toPerson(),
            artist = series.artist.toPerson(),
            status = mapStatus(series.status),
            genres = (listOfNotNull(series.type?.takeIf { it.isNotBlank() }) + series.genre)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
            altTitles = series.altNames.filterNot { it.equals(series.title, ignoreCase = true) },
        )
    }

    // ============================== Bölümler ==============================

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        if (requested > 1) return ChapterPage(items = emptyList(), next = null)

        val slug = slugOf(ref.url)
            ?: throw ParseFailure(id, "chapters", "seri slug yok: ${ref.url}")
        val url = buildUrl(
            ctx,
            "/api/chapters",
            listOf("series" to slug, "limit" to "9999"),
        )
        val response = ctx.http.get(url, xhrHeaders(ctx, "/seri/$slug"))
        ensureOk(response, "chapters")

        val root = parseObject(response.body, "chapters")
        val data = root["data"] as? JsonArray
            ?: throw ParseFailure(id, "chapters", "data dizisi yok")
        val items = data.mapNotNull { element ->
            val chapter = element as? JsonObject ?: return@mapNotNull null
            toChapter(chapter, slug, ref, ctx)
        }
        return ChapterPage(items = items, next = null, total = items.size)
    }

    // ============================== Sayfalar ==============================

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val segments = chapterSegments(chapter.url)
            ?: throw ParseFailure(id, "pages", "bölüm URL biçimi beklenmedik: ${chapter.url}")
        val (slug, number) = segments

        // Sayfa API'si, bölüm HTML'inin bıraktığı `dsv` ziyaretçi çerezini ister.
        // TODO(4): Motor çerez kavanozunu göremez; bu yüzden bölüm HTML'i her çağrıda açılır.
        val document = ctx.http.get(chapter.url, xhrHeaders(ctx, "/seri/$slug/bolum/$number"))
        ensureOk(document, "pages")

        val url = buildUrl(
            ctx,
            "/api/chapters",
            listOf(
                "series" to slug,
                "chapter" to number,
                "includepages" to "true",
                "limit" to "1",
            ),
        )
        val response = ctx.http.get(url, xhrHeaders(ctx, "/seri/$slug/bolum/$number"))
        ensureOk(response, "pages")

        val root = parseObject(response.body, "pages")
        val data = root["data"] as? JsonArray
            ?: throw ParseFailure(id, "pages", "data dizisi yok")
        val dto = data.firstOrNull() as? JsonObject
            ?: throw ParseFailure(id, "pages", "API boş yanıt döndü")
        if (dto.bool("locked", false)) throw Locked(id, chapter.url)

        val paths = dto.strList("pages")
        if (paths.isEmpty()) throw ParseFailure(id, "pages", "API sayfa listesi boş")

        // Okuyucu dosyaları adlarının sonundaki sayıya göre sıralar.
        val ordered = paths.sortedBy(::pageNumber)
        return ordered.mapIndexed { index, path ->
            PageRef(
                index = index,
                url = resolveUrl(path, ctx.baseUrl)
                    ?: throw ParseFailure(id, "pages", "görsel URL çözülemedi: $path"),
                decode = ImageDecode.NONE, // TODO(1): okuyucu şifrelemesi sözleşmede yok.
                referer = chapter.url,
            )
        }
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers + mapOf("Accept" to "image/webp,image/*;q=0.8"),
        decode = page.decode,
        expectedMime = null,
    )

    // ============================== HTTP / JSON yardımcıları ==============================

    private suspend fun fetchSeries(ctx: EngineContext): List<Series> {
        val url = buildUrl(ctx, "/api/series", listOf("limit" to "1000"))
        val response = ctx.http.get(url, xhrHeaders(ctx, "/series"))
        ensureOk(response, "list")
        val root = parseObject(response.body, "list")
        val data = root["data"] as? JsonArray
            ?: throw ParseFailure(id, "list", "data dizisi yok")
        return data.mapNotNull { element -> (element as? JsonObject)?.let(::toSeries) }
    }

    private suspend fun fetchGenres(ctx: EngineContext): List<String> {
        val url = buildUrl(
            ctx,
            "/api/admin/categories",
            listOf("names" to "true", "active" to "true"),
        )
        val response = ctx.http.get(url, xhrHeaders(ctx, "/series"))
        ensureOk(response, "filters")
        val root = parseObject(response.body, "filters")
        val data = root["data"] as? JsonArray
            ?: throw ParseFailure(id, "filters", "data dizisi yok")
        return data.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun toSeries(obj: JsonObject): Series? {
        val title = obj.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val slug = obj.str("slug")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Series(
            title = title,
            slug = slug,
            altNames = obj.strList("alternativeNames"),
            image = obj.str("image"),
            views = obj.long("views"),
            likes = obj.long("likes"),
            genre = obj.strList("genre"),
            type = obj.str("type"),
            status = obj.str("status"),
            about = obj.str("about"),
            author = obj.str("author"),
            artist = obj.str("artist"),
            releaseDate = obj.str("releaseDate"),
            lastChapterAt = (obj["recentChapters"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.str("createdAt") }
                .mapNotNull(::parseDateMs)
                .maxOrNull() ?: 0L,
        )
    }

    private fun toChapter(
        obj: JsonObject,
        fallbackSlug: String,
        ref: MangaRef,
        ctx: EngineContext,
    ): ChapterRef? {
        val number = obj.dbl("chapterNumber") ?: return null
        val seriesSlug = obj.str("series_slug")?.takeIf { it.isNotBlank() } ?: fallbackSlug
        val numberText = formatNumber(number)
        val allowUnauthenticated =
            (obj["seriesId"] as? JsonObject)?.bool("allowUnauthenticated", true) ?: true

        // TODO(5): Keiyoushi `coinUnlockRequired/coinPrice/earlyAccessDays + şimdiki zaman` ile
        // yeniden hesaplıyor. Sözleşme duvar saati okumayı yasakladığı için sunucunun `locked`
        // alanı esas alınır; erken erişim penceresi doğrulanmadı.
        val locked = obj.bool("locked", false) || !allowUnauthenticated
        val title = obj.str("title")?.trim()?.takeIf { it.isNotEmpty() }
        val base = ctx.baseUrl.trimEnd('/')

        return ChapterRef(
            url = "$base/seri/$seriesSlug/bolum/$numberText",
            name = (if (locked) LOCK_PREFIX else "") + (title ?: "Bölüm $numberText"),
            number = number,
            manga = ref,
            nativeId = null,
            uploadedAt = parseDateMs(obj.str("releaseDate")),
            locked = locked,
        )
    }

    private fun Series.toSummary(baseUrl: String): MangaSummary = MangaSummary(
        url = "${baseUrl.trimEnd('/')}/seri/$slug",
        title = title,
        coverUrl = resolveUrl(image, baseUrl),
    )

    private fun Series.matches(term: String): Boolean =
        title.lowercase(Locale.ROOT).contains(term) ||
            author.orEmpty().lowercase(Locale.ROOT).contains(term) ||
            altNames.any { it.lowercase(Locale.ROOT).contains(term) } ||
            genre.any { it.lowercase(Locale.ROOT).contains(term) }

    private fun mapStatus(value: String?): PublicationStatus =
        when (value?.trim()?.lowercase(Locale.ROOT)) {
            "devam ediyor", "güncel", "ongoing" -> PublicationStatus.ONGOING
            "tamamlandı", "completed" -> PublicationStatus.COMPLETED
            "durduruldu", "hiatus" -> PublicationStatus.HIATUS
            "bırakıldı", "cancelled", "canceled" -> PublicationStatus.CANCELLED
            else -> PublicationStatus.UNKNOWN
        }

    private fun String?.toPerson(): String? = this
        ?.trim()
        ?.takeUnless { it.isEmpty() || it.lowercase(Locale.ROOT) in NO_PERSON }

    private fun buildUrl(
        ctx: EngineContext,
        path: String,
        params: List<Pair<String, String>> = emptyList(),
    ): String {
        val base = ctx.baseUrl.trimEnd('/')
        val clean = if (path.startsWith("/")) path else "/$path"
        if (params.isEmpty()) return base + clean
        val query = params.joinToString("&") { (key, value) -> "${enc(key)}=${enc(value)}" }
        return base + clean + "?" + query
    }

    private fun xhrHeaders(ctx: EngineContext, refererPath: String): Map<String, String> = mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        // Sayfa API'si tarayıcı tarafı aynı-origin kontrolü yapar; başlık yoksa
        // 403 {"error":"Forbidden","message":"... yalnızca aynı origin'den ..."} döner.
        "Sec-Fetch-Site" to "same-origin",
        "Referer" to ctx.baseUrl.trimEnd('/') + "/" + refererPath.trimStart('/'),
    )

    private fun ensureOk(response: HttpResponse, step: String) {
        if (response.ok) return
        when (response.status) {
            404 -> throw NotFound(id, response.url)
            403 -> throw Blocked(id, 403, BlockKind.WAF)
            429 -> throw RateLimited(id, 30_000L)
            in 500..599 -> throw Blocked(id, response.status, BlockKind.UNKNOWN)
            else -> throw ParseFailure(id, step, "HTTP ${response.status}")
        }
    }

    private fun parseObject(body: String, step: String): JsonObject =
        try {
            JSON.parseToJsonElement(body).jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, step, "geçersiz JSON", e)
        }

    private fun resolveUrl(raw: String?, baseUrl: String): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) return null
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        if (value.startsWith("//")) return "https:$value"
        return "${baseUrl.trimEnd('/')}/${value.trimStart('/')}"
    }

    private fun slugOf(url: String): String? {
        val path = uriPath(url)
        val segments = path.split('/').filter { it.isNotBlank() }
        val index = segments.indexOf("seri")
        return if (index >= 0 && index + 1 < segments.size) segments[index + 1] else segments.lastOrNull()
    }

    private fun chapterSegments(url: String): Pair<String, String>? {
        val segments = uriPath(url).split('/').filter { it.isNotBlank() }
        if (segments.size < 4 || segments[0] != "seri" || segments[2] != "bolum") return null
        return segments[1] to segments[3]
    }

    private fun uriPath(url: String): String =
        try {
            URI(url).rawPath ?: "/"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            url.substringBefore('?')
        }

    private fun pageNumber(path: String): Long {
        val decoded = try {
            URLDecoder.decode(
                path.substringBefore('?').substringAfterLast('/'),
                StandardCharsets.UTF_8,
            )
        } catch (e: Exception) {
            path.substringAfterLast('/')
        }
        val stem = decoded.substringBeforeLast('.', decoded)
        val trailing = TRAILING_NUMBER.find(stem)?.groupValues?.get(1)
        val any = NUMBER.findAll(stem).lastOrNull()?.value
        return (trailing ?: any)?.toLongOrNull() ?: 0L
    }

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")

        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    private fun filterValue(filters: FilterState, key: String): String? =
        filters[key]?.sorted()?.firstOrNull { it.isNotBlank() }

    private fun formatNumber(value: Double): String =
        if (value.isFinite() && value == floor(value)) value.toLong().toString() else value.toString()

    private fun parseDateMs(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            try {
                OffsetDateTime.parse(value).toInstant().toEpochMilli()
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: Exception) {
                null
            }
        }
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    private data class Series(
        val title: String,
        val slug: String,
        val altNames: List<String>,
        val image: String?,
        val views: Long,
        val likes: Long,
        val genre: List<String>,
        val type: String?,
        val status: String?,
        val about: String?,
        val author: String?,
        val artist: String?,
        val releaseDate: String?,
        val lastChapterAt: Long,
    )

    private companion object {
        const val LOCK_PREFIX = "🔒 "
        const val SORT_VIEWS = "views"
        const val SORT_LIKES = "likes"
        const val SORT_RELEASE = "releaseDate"
        const val SORT_TITLE = "title"

        val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }
        val NO_PERSON = setOf("n/a", "bilinmiyor", "güncellenecek...")
        val TRAILING_NUMBER = Regex("""(\d+)\s*$""")
        val NUMBER = Regex("""\d+""")
    }
}

// ============================== JSON okuma yardımcıları ==============================

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.long(key: String): Long =
    (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

private fun JsonObject.dbl(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

private fun JsonObject.bool(key: String, default: Boolean): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: default

private fun JsonObject.strList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

// ============================== Okuyucu şifrelemesi (bağlanmadı) ==============================

/**
 * DuckScans okuyucu hattının şifre çözme çekirdeği: ECDH P-256 paylaşılan sırrı → HKDF-SHA256
 * → AES-GCM (DRP1 gövdesi) ve dilim (strip) sırası.
 *
 * TODO(6): Bu blok motora **bağlanmadı** ve çalıştırılmadı. `PulsarHttpSource.get` yalnız
 * `String` gövde döndürür; `ImageRequest` ise oturumluk EC özel anahtarını taşıyamaz.
 * Runtime `ImagePipeline`'a ECDH/GCM + dilim yeniden kodlama yeteneği (yeni `ImageDecode`
 * değeri ve oturum taşıyıcısı) eklenene kadar sayfalar `decode = NONE` ile istenir.
 *
 * Kaynak davranış: `ReaderInterceptor.kt:94-153` (algoritma adları; kod kopyalanmadı).
 */
internal object DuckReaderCrypto {
    private const val WRAP_INFO = "duck-reader-wrap-v1"
    private val MAGIC = "DRP1".toByteArray()

    /** RFC 5869 HKDF-SHA256 (extract + expand). */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))

        val okm = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.reset()
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - offset)
            previous.copyInto(okm, offset, 0, take)
            offset += take
            counter++
        }
        return okm
    }

    fun aesGcmDecrypt(ciphertext: ByteArray, key: ByteArray, iv: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    /**
     * Sunucunun şifreli sayfa gövdesini çözer. `sharedSecret` ECDH çıktısıdır (motor üretmez).
     * Başlık adları: `x-duck-key-salt`, `x-duck-wrapped-key`, `x-duck-key-iv`,
     * `x-duck-wrap-aad`, `x-duck-content-aad`.
     */
    fun decryptPage(
        body: ByteArray,
        sharedSecret: ByteArray,
        header: (String) -> String,
    ): ByteArray {
        fun base64(name: String): ByteArray = Base64.getUrlDecoder().decode(header(name))

        val wrappingKey = hkdfSha256(
            sharedSecret,
            base64("x-duck-key-salt"),
            WRAP_INFO.toByteArray(),
            32,
        )
        val pageKey = aesGcmDecrypt(
            base64("x-duck-wrapped-key"),
            wrappingKey,
            base64("x-duck-key-iv"),
            base64("x-duck-wrap-aad"),
        )
        require(body.size > 16 && body.copyOfRange(0, 4).contentEquals(MAGIC)) {
            "geçersiz şifreli sayfa"
        }
        return aesGcmDecrypt(
            body.copyOfRange(16, body.size),
            pageKey,
            body.copyOfRange(4, 16),
            base64("x-duck-content-aad"),
        )
    }

    /**
     * Dilim sayısı (8..18) ve okuma sırası. `seed`, istekteki `k` veya `s` sorgu parametresidir.
     * Her dilimin üstünde/altında `gutter` boş satır vardır (v5 → 4).
     */
    fun stripOrder(seed: String): IntArray {
        val hash = abs(seedHash(seed))
        val pieces = 8 + (hash % 11).toInt()
        val order = IntArray(pieces) { it }
        var state = hash
        for (i in pieces - 1 downTo 1) {
            state = (9301 * state + 49297) % 233280
            val j = (state % (i + 1)).toInt()
            val tmp = order[i]
            order[i] = order[j]
            order[j] = tmp
        }
        return order
    }

    // JavaScript: `hash = c + ((hash << 5) - hash)`; yalnız kaydırma 32 bite sarmalanır.
    private fun seedHash(seed: String): Long {
        var hash = 0L
        for (character in seed) {
            hash = character.code + ((hash.toInt() shl 5).toLong() - hash)
        }
        return hash
    }
}
