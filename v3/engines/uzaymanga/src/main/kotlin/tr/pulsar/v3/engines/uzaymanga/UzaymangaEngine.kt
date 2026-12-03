package tr.pulsar.v3.engines.uzaymanga

import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ContractViolation
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineId
import tr.pulsar.v3.core.FilterGroup
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterOption
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterState
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ImageHandling
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.ListKind
import tr.pulsar.v3.core.MangaDetails
import tr.pulsar.v3.core.MangaPage
import tr.pulsar.v3.core.MangaRef
import tr.pulsar.v3.core.MangaSummary
import tr.pulsar.v3.core.PageKey
import tr.pulsar.v3.core.PageRef
import tr.pulsar.v3.core.PagingMode
import tr.pulsar.v3.core.PagingPlan
import tr.pulsar.v3.core.ParseFailure
import tr.pulsar.v3.core.PublicationStatus
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.Unsupported
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Uzaymanga motoru — SvelteKit `__data.json` (devalue düz dizi) okuyan 7 TR site.
 *
 * Davranış kaynağı: `.work/v3/team/16/report.md` + ENGINE-CONTRACT.md.
 * Keiyoushi kodu kopyalanmadı; yalnız davranış (uç, parametre, çözüm kuralı) yeniden yazıldı.
 *
 * Siteye göre değişen tek değer `params["cdnUrl"]` (mutlak URL). Manga Kulesi için
 * `cdnUrl = "https://mangakulesi.com/upload"` veri satırında yazılmalıdır; motor `baseUrl`
 * türetmesi yapmaz (TODO 3).
 */
class UzaymangaEngine : SourceEngine {

    override val id: EngineId = "uzaymanga"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        // TODO(4): CDN görsellerinin Referer gerektirip gerektirmediği canlı doğrulanmadı.
        images = ImageHandling(referer = false),
        auth = AuthKind.NONE,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ============================== Liste ==============================

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage =
        when (kind) {
            ListKind.POPULAR -> searchPage(ctx, pageNumber(page, "list:popular"), text = "", filters = POPULAR_FILTERS)
            ListKind.LATEST -> latestPage(ctx, pageNumber(page, "list:latest"))
            ListKind.CATALOG -> throw Unsupported(id, "list:catalog")
        }

    /**
     * `GET {base}/__data.json?page=1`; root.lastEpisodes.data.
     *
     * Sunucu `page>=2` için boş dizi döndürüyor (currentPage/totalPage değerleri de
     * tutarsız: aynı istekte 385/385, sonra 184/213). Bu yüzden tek yanıttaki liste
     * istemci tarafında [CLIENT_PAGE_SIZE]'lık dilimlere bölünür.
     */
    private suspend fun latestPage(ctx: EngineContext, page: Int): MangaPage {
        val root = fetchRoot(
            ctx = ctx,
            path = "/__data.json",
            step = "list:latest",
            params = listOf("page" to "1"),
        )
        val lastEpisodes = root.data.resolveObject(root.value, "lastEpisodes")
            ?: throw ParseFailure(id, "list:latest", "root.lastEpisodes yok")
        val series = root.data.resolveArray(lastEpisodes, "data")
            ?: throw ParseFailure(id, "list:latest", "lastEpisodes.data yok")

        val all = series.mapNotNull { toSummary(root.data, it, ctx) }
        val (items, next) = pageSlice(all, page)
        return MangaPage(items = items, next = next, total = all.size)
    }

    // ============================== Arama ==============================

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage =
        searchPage(ctx, pageNumber(page, "search"), query.text, query.filters)

    /**
     * `GET {base}/manga/__data.json?page=1&x-sveltekit-invalidated=001` + filtreler.
     *
     * Canlı ölçüm (2026-12-03): `page>=2` her zaman `series: []` döndürüyor
     * (totalCount 2, currentPage 4 gibi tutarsız metriklerle); `sayfa`, `offset`,
     * `p`, `pageNo` gibi adlar da çalışmıyor. Bu yüzden ilk sayfa bir kez çekilip
     * [CLIENT_PAGE_SIZE]'lık dilimler hâlinde sunulur.
     */
    private suspend fun searchPage(
        ctx: EngineContext,
        page: Int,
        text: String,
        filters: FilterState,
    ): MangaPage {
        val params = mutableListOf<Pair<String, String>>()
        params += "page" to "1"
        params += "x-sveltekit-invalidated" to "001"
        if (text.isNotBlank()) params += "search" to text
        filterValue(filters, "category")?.let { params += "category" to it }
        filterValue(filters, "status")?.let { params += "status" to it }
        filterValue(filters, "country")?.let { params += "country" to it }
        params += "sort" to (filterValue(filters, "sort")?.takeIf { it in SORT_VALUES } ?: DEFAULT_SORT)

        val root = fetchRoot(ctx, "/manga/__data.json", "search", params)
        val series = root.data.resolveArray(root.value, "series")
            ?: throw ParseFailure(id, "search", "root.series yok")

        val all = series.mapNotNull { toSummary(root.data, it, ctx) }
        val (items, next) = pageSlice(all, page)
        return MangaPage(items = items, next = next, total = all.size)
    }

    /** Tek yanıttaki listeyi [CLIENT_PAGE_SIZE]'lık istemci sayfalarına böler. */
    private fun pageSlice(
        all: List<MangaSummary>,
        page: Int,
    ): Pair<List<MangaSummary>, PageKey?> {
        val from = (page - 1) * CLIENT_PAGE_SIZE
        if (from >= all.size) return emptyList<MangaSummary>() to null
        val to = minOf(from + CLIENT_PAGE_SIZE, all.size)
        val next = if (to < all.size) PageKey.Number(page + 1) else null
        return all.subList(from, to) to next
    }

    // ============================== Filtreler ==============================

    override suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(
        groups = listOf(
            FilterGroup(
                id = "sort",
                name = "Sıralama",
                type = FilterType.SORT,
                options = listOf(
                    FilterOption("new", "En Yeni"),
                    FilterOption("popular", "En Popüler"),
                    FilterOption("name", "A-Z"),
                    FilterOption("update", "Son Güncelleme"),
                ),
            ),
            FilterGroup(
                id = "category",
                name = "Kategori",
                type = FilterType.SELECT,
                options = CATEGORY_OPTIONS,
            ),
            FilterGroup(
                id = "status",
                name = "Durum",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("", "Seçiniz..."),
                    FilterOption("1", "Devam Ediyor"),
                    FilterOption("2", "Tamamlandı"),
                    FilterOption("3", "Durduruldu"),
                ),
            ),
            FilterGroup(
                id = "country",
                name = "Ülke",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("", "Seçiniz..."),
                    FilterOption("1", "Japonya"),
                    FilterOption("2", "Güney Kore"),
                    FilterOption("3", "Çin"),
                    FilterOption("4", "Diğer"),
                ),
            ),
        ),
    )

    // ============================== Detay ==============================

    /**
     * `GET {base}{mangaPath}/__data.json?x-sveltekit-invalidated=001`; root.series.
     *
     * TODO(2): Detay ve bölümler tek yanıttan geliyor; sözleşme iki ayrı çağrı istediği
     * için aynı uç iki kez isteniyor. Runtime'da istek önbelleği yoksa bu bilinçli tekrar.
     */
    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val root = fetchRoot(
            ctx = ctx,
            path = pathOf(ref.url) + "/__data.json",
            step = "details",
            params = listOf("x-sveltekit-invalidated" to "001"),
        )
        val series = root.data.resolveObject(root.value, "series")
            ?: throw ParseFailure(id, "details", "root.series yok")

        val name = root.data.resolveString(series, "name")
            ?: throw ParseFailure(id, "details", "series.name yok")
        val slug = root.data.resolveString(series, "slug")
            ?: throw ParseFailure(id, "details", "series.slug yok")
        val canonicalUrl = "${ctx.baseUrl.trimEnd('/')}/manga/$slug"

        return MangaDetails(
            ref = MangaRef(url = canonicalUrl, nativeId = slug),
            title = name,
            coverUrl = root.data.resolveString(series, "image")?.let { resolveImageUrl(it, ctx) },
            description = root.data.resolveString(series, "description"),
            author = null,
            artist = null,
            status = mapStatus(root.data.resolveInt(series, "status")),
            genres = parseGenres(root.data, series),
            altTitles = emptyList(),
        )
    }

    // ============================== Bölümler ==============================

    /**
     * Bölümler detay yanıtındaki `series.SeriesEpisode[]` dizisinden okunur; hepsi tek
     * sayfada gelir, `next = null`.
     *
     * TODO(5): `page` parametresi kullanılmıyor; site tüm listeyi tek yanıtta veriyor.
     * Sayfa > 1 istenirse boş liste yerine tamamı yeniden döner.
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val root = fetchRoot(
            ctx = ctx,
            path = pathOf(ref.url) + "/__data.json",
            step = "chapters",
            params = listOf("x-sveltekit-invalidated" to "001"),
        )
        val series = root.data.resolveObject(root.value, "series")
            ?: throw ParseFailure(id, "chapters", "root.series yok")
        val seriesSlug = root.data.resolveString(series, "slug")
            ?: throw ParseFailure(id, "chapters", "series.slug yok")

        val items = parseChapters(root.data, series, ref, ctx, seriesSlug)
        return ChapterPage(items = items, next = null, total = items.size)
    }

    private fun parseChapters(
        data: SvelteData,
        series: JsonObject,
        ref: MangaRef,
        ctx: EngineContext,
        seriesSlug: String,
    ): List<ChapterRef> {
        val array = data.resolveArray(series, "SeriesEpisode") ?: return emptyList()
        val base = ctx.baseUrl.trimEnd('/')

        return array.mapNotNull { element ->
            val index = (element as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val chapter = data.objectAt(index) ?: return@mapNotNull null
            val slug = data.resolveString(chapter, "slug")?.trim('/') ?: return@mapNotNull null

            val order = data.resolveString(chapter, "order")?.removeSuffix(".0")
            val rawName = data.resolveString(chapter, "name")
            val name = buildString {
                if (order != null) append("Bölüm $order")
                if (rawName != null && rawName != order) {
                    if (isNotEmpty()) append(" - ")
                    append(rawName)
                }
                if (isEmpty()) append("Bölüm")
            }

            ChapterRef(
                url = "$base/manga/$seriesSlug/$slug",
                name = name,
                number = order?.toDoubleOrNull(),
                manga = ref,
                nativeId = slug,
                uploadedAt = data.resolveDateMs(chapter, "createdDate"),
                locked = false,
            )
        }
    }

    // ============================== Sayfalar ==============================

    /** `GET {base}{chapterPath}/__data.json?x-sveltekit-invalidated=001`; root.episode.images[]. */
    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val root = fetchRoot(
            ctx = ctx,
            path = pathOf(chapter.url) + "/__data.json",
            step = "pages",
            params = listOf("x-sveltekit-invalidated" to "001"),
        )
        val episode = root.data.resolveObject(root.value, "episode")
            ?: throw ParseFailure(id, "pages", "root.episode yok")
        val images = root.data.resolveArray(episode, "images")
            ?: throw ParseFailure(id, "pages", "episode.images yok")

        val pages = ArrayList<PageRef>(images.size)
        for (element in images) {
            val index = (element as? JsonPrimitive)?.intOrNull ?: continue
            val path = root.data.stringAt(index) ?: continue
            if (path.isBlank()) continue
            val imageUrl = resolveImageUrl(path, ctx) ?: continue
            pages += PageRef(
                index = pages.size,              // bitişik, 0 tabanlı
                url = imageUrl,
                decode = ImageDecode.NONE,
                referer = null,
            )
        }
        dropTrailingDuplicate(ctx, pages)
        return pages
    }

    /**
     * Mangakulesi, bölümün ilk görselini son sıraya da koyuyor: dosya adları farklı
     * (`1__*.avif` / `51__*.avif`) ama baytlar aynı. Yalnız ilk ve son sayfa
     * karşılaştırılır; eşitse son sayfa düşürülür. Karşılaştırma [ImagePipeline]
     * üzerinden yapılır, motor kendi HTTP istemcisini kurmaz.
     */
    private suspend fun dropTrailingDuplicate(ctx: EngineContext, pages: MutableList<PageRef>) {
        if (pages.size < 3) return
        val first = pages.first()
        val last = pages.last()
        if (first.url == last.url) {
            pages.removeAt(pages.lastIndex)
            return
        }
        val same = try {
            val firstImage = ctx.images.load(
                ImageRequest(url = first.url, headers = first.headers, decode = first.decode),
            )
            val lastImage = ctx.images.load(
                ImageRequest(url = last.url, headers = last.headers, decode = last.decode),
            )
            firstImage.bytes.contentEquals(lastImage.bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (same) pages.removeAt(pages.lastIndex)
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest =
        ImageRequest(
            url = page.url,
            headers = page.headers,
            decode = page.decode,
        )

    // ============================== devalue çözümü ==============================

    private class SvelteRoot(val data: SvelteData, val value: JsonObject)

    /**
     * SvelteKit `__data.json` → son `type == "data"` düğümünün `data` dizisi → kök nesne (indeks 0).
     * Nesne özelliklerinin değerleri bu diziye tamsayı indekstir.
     */
    private fun parseRoot(body: String, step: String): SvelteRoot {
        val document = try {
            Json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw ParseFailure(id, step, "geçersiz JSON", e)
        }

        val nodes = document["nodes"] as? JsonArray
            ?: throw ParseFailure(id, step, "nodes dizisi yok")
        val dataNode = nodes.filterIsInstance<JsonObject>().lastOrNull { node ->
            (node["type"] as? JsonPrimitive)?.contentOrNull == "data"
        } ?: throw ParseFailure(id, step, "type=data düğümü yok")
        val dataArray = dataNode["data"] as? JsonArray
            ?: throw ParseFailure(id, step, "data dizisi yok")
        val rootValue = dataArray.getOrNull(0) as? JsonObject
            ?: throw ParseFailure(id, step, "kök nesne (indeks 0) yok")

        return SvelteRoot(SvelteData(dataArray), rootValue)
    }

    private class SvelteData(private val array: JsonArray) {

        fun objectAt(index: Int): JsonObject? = array.getOrNull(index) as? JsonObject

        fun stringAt(index: Int): String? =
            (array.getOrNull(index) as? JsonPrimitive)?.contentOrNull

        private fun intAt(index: Int): Int? =
            (array.getOrNull(index) as? JsonPrimitive)?.intOrNull

        private fun indexOf(node: JsonObject, key: String): Int? =
            (node[key] as? JsonPrimitive)?.intOrNull

        fun resolveObject(node: JsonObject, key: String): JsonObject? =
            indexOf(node, key)?.let(::objectAt)

        fun resolveArray(node: JsonObject, key: String): JsonArray? =
            indexOf(node, key)?.let { array.getOrNull(it) as? JsonArray }

        fun resolveString(node: JsonObject, key: String): String? =
            indexOf(node, key)?.let(::stringAt)

        fun resolveInt(node: JsonObject, key: String): Int? =
            indexOf(node, key)?.let(::intAt)

        /**
         * devalue Date: `[<etiket>, "<ISO8601>"]`; `[1]` doğrudan ISO metnidir (indeks değil).
         * Ayrıştırılamazsa `null` döner; şimdiki zaman yazılmaz (sözleşme §2.3 kural 5).
         */
        fun resolveDateMs(node: JsonObject, key: String): Long? {
            val dateArray = resolveArray(node, key) ?: return null
            val iso = (dateArray.getOrNull(1) as? JsonPrimitive)?.contentOrNull ?: return null
            return try {
                Instant.parse(iso).toEpochMilli()
            } catch (e: Exception) {
                null
            }
        }
    }

    // ============================== Yardımcılar ==============================

    /**
     * TODO(6): ENGINE-CONTRACT `PulsarHttpSource` için metot imzası vermiyor; burada
     * `suspend fun get(url: String): String` (gövde metni) varsayıldı. Runtime imzası
     * farklıysa yalnız bu satır uyarlanır; motorun geri kalanı değişmez.
     */
    private suspend fun fetchRoot(
        ctx: EngineContext,
        path: String,
        step: String,
        params: List<Pair<String, String>>,
    ): SvelteRoot {
        val url = buildUrl(ctx.baseUrl, path, params)
        val response = ctx.http.get(url)
        return parseRoot(response.body, step)
    }

    private fun buildUrl(baseUrl: String, path: String, params: List<Pair<String, String>>): String {
        val base = baseUrl.trimEnd('/')
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        if (params.isEmpty()) return base + cleanPath
        val query = params.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8)}"
        }
        return base + cleanPath + "?" + query
    }

    /** Mutlak veya göreli manga/bölüm URL'sinden yol parçası üretir. */
    private fun pathOf(url: String): String {
        val raw = if (url.startsWith("http://") || url.startsWith("https://")) {
            try {
                URI(url).rawPath ?: "/"
            } catch (e: Exception) {
                throw ParseFailure(id, "url", "geçersiz URL: $url", e)
            }
        } else {
            url
        }
        return "/" + raw.trim('/')
    }

    private fun toSummary(data: SvelteData, element: JsonElement, ctx: EngineContext): MangaSummary? {
        val index = (element as? JsonPrimitive)?.intOrNull ?: return null
        val series = data.objectAt(index) ?: return null
        val name = data.resolveString(series, "name") ?: return null
        val slug = data.resolveString(series, "slug") ?: return null
        return MangaSummary(
            url = "${ctx.baseUrl.trimEnd('/')}/manga/$slug",
            title = name,
            coverUrl = data.resolveString(series, "image")?.let { resolveImageUrl(it, ctx) },
        )
    }

    private fun parseGenres(data: SvelteData, series: JsonObject): List<String> {
        val categories = data.resolveArray(series, "resolvedCategories") ?: return emptyList()
        return categories.mapNotNull { element ->
            val index = (element as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val category = data.objectAt(index) ?: return@mapNotNull null
            data.resolveString(category, "title")
        }
    }

    private fun resolveImageUrl(path: String, ctx: EngineContext): String? {
        if (path.isBlank()) return null
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = (ctx.param("cdnUrl") ?: ctx.baseUrl).trimEnd('/')
        return "$base/${path.trimStart('/')}"
    }

    private fun mapStatus(status: Int?): PublicationStatus = when (status) {
        1 -> PublicationStatus.ONGOING
        2 -> PublicationStatus.COMPLETED
        3 -> PublicationStatus.HIATUS
        else -> PublicationStatus.UNKNOWN
    }

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number -> page.value
        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    /** Boş değerler "seçilmemiş" sayılır; determinizm için sıralı ilk değer alınır. */
    private fun filterValue(filters: FilterState, key: String): String? =
        filters[key]?.sorted()?.firstOrNull { it.isNotBlank() }

    private companion object {
        /**
         * Sunucu sayfalaması `page>=2` için boş döndüğünden tek yanıt istemci
         * tarafında bu boyutta dilimlenir. 12 = sitenin görünür son-güncelleme sayısı.
         */
        const val CLIENT_PAGE_SIZE = 12
        const val DEFAULT_SORT = "new"
        val SORT_VALUES = setOf("new", "popular", "name", "update")
        val POPULAR_FILTERS: FilterState = mapOf("sort" to setOf("popular"))

        /** Filters.kt:43-106 — 57 slug, 7 sitenin tamamına aynen gider. */
        val CATEGORY_OPTIONS: List<FilterOption> = listOf(
            FilterOption("", "Seçiniz..."),
            FilterOption("aksiyon", "Aksiyon"),
            FilterOption("avci", "Avcı"),
            FilterOption("bebek", "Bebek"),
            FilterOption("buyu", "Büyü"),
            FilterOption("canavar", "Canavar"),
            FilterOption("cete", "Çete"),
            FilterOption("cin", "Cin"),
            FilterOption("cin-serisi", "Cin-serisi"),
            FilterOption("dogaustu", "Doğaüstü"),
            FilterOption("doktor", "Doktor"),
            FilterOption("dovus", "Dövüş"),
            FilterOption("dovus-sanatlari", "Dövüş-sanatları"),
            FilterOption("dram", "Dram"),
            FilterOption("drama", "Drama"),
            FilterOption("ecchi", "Ecchi"),
            FilterOption("fantastik", "Fantastik"),
            FilterOption("fantezi", "Fantezi"),
            FilterOption("gecmise-donme", "Geçmişe-dönme"),
            FilterOption("geri-donus", "Geri-dönüş"),
            FilterOption("gizem", "Gizem"),
            FilterOption("harem", "Harem"),
            FilterOption("hayattan-kesitler", "Hayattan-kesitler"),
            FilterOption("intikam", "İntikam"),
            FilterOption("isekai", "Isekai"),
            FilterOption("komedi", "Komedi"),
            FilterOption("kule", "Kule"),
            FilterOption("macera", "Macera"),
            FilterOption("manhua", "Manhua"),
            FilterOption("manhwa", "Manhwa"),
            FilterOption("mature", "Mature"),
            FilterOption("murim", "Murim"),
            FilterOption("okul", "Okul"),
            FilterOption("okul-hayati", "Okul-hayatı"),
            FilterOption("oyun", "Oyun"),
            FilterOption("peri", "Peri"),
            FilterOption("reankarnasyon", "Reankarnasyon"),
            FilterOption("reankarne", "Reankarne"),
            FilterOption("romantik", "Romantik"),
            FilterOption("romantizm", "Romantizm"),
            FilterOption("sanal-gerceklik", "Sanal-gerçeklik"),
            FilterOption("sci-fi", "Sci-fi"),
            FilterOption("seinen", "Seinen"),
            FilterOption("seytani", "Şeytani"),
            FilterOption("shounen", "Shounen"),
            FilterOption("siddet", "Şiddet"),
            FilterOption("sistem", "Sistem"),
            FilterOption("spor", "Spor"),
            FilterOption("super-guc", "Super-güç"),
            FilterOption("tarihi", "Tarihi"),
            FilterOption("trajedi", "Trajedi"),
            FilterOption("uzay-manga", "Uzay Manga"),
            FilterOption("webtoon", "Webtoon"),
            FilterOption("yetiskin", "Yetişkin"),
            FilterOption("yildiz", "Yıldız"),
            FilterOption("zindan", "Zindan"),
            FilterOption("zindanlar", "Zindanlar"),
            FilterOption("zorbalar", "Zorbalar"),
        )
    }
}
