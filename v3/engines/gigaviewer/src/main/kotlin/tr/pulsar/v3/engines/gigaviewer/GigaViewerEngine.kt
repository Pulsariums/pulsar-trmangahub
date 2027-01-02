package tr.pulsar.v3.engines.gigaviewer

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ContractViolation
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineException
import tr.pulsar.v3.core.EngineId
import tr.pulsar.v3.core.FilterGroup
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterOption
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterType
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
import java.net.URLEncoder
import java.time.Instant
import java.util.Base64

/**
 * GigaViewer ailesi motoru (`engine:gigaviewer`, 19 site).
 *
 * Davranış kaynağı: yerel Keiyoushi klonu
 * `.work/v3/keiyoushi-source/lib-multisrc/gigaviewer/` (libVersion 1.6).
 * Keiyoushi kodu kopyalanmadı; GraphQL sorguları, HTML seçicileri ve uçlar yeniden yazıldı.
 * Sözleşme: `v3/docs/ENGINE-CONTRACT.md` (SourceEngine v1).
 *
 * Akış:
 * - Popüler/güncel: `POST {baseUrl}/graphql` ile `SerialGroup` düğümleri; popüler `likeCount`,
 *   güncel `latestEpisode.publishedAt` ile sıralanır. `listStrategy=html` olan sitelerde
 *   (ör. Shonen Jump+) `GET {baseUrl}/series` HTML'i `ul.series-list li a` ile okunur.
 * - Arama: `searchSeries(keyword:)` GraphQL; boş sorguda seçili koleksiyon düğümü.
 * - Detay: `series(databaseId:)` GraphQL (başlık/yazar/açıklama/kapak/sayılar).
 * - Bölümler: `GET /api/viewer/pagination_readable_products?type=&aggregate_id=&sort_order=desc&offset=`.
 * - Okuyucu: bölüm sayfasındaki `script#episode-json[data-value]` JSON'u; `type == "main"`
 *   sayfalar; `choJuGiga == "baku"` ise URL'ye `#scramble` eklenir.
 *
 * TODO(1): `#scramble` JPEG blok çözme `ImageDecode` enum'unda yok; motor `NONE` beyan eder
 * ve parçayı URL'de bırakır (DuckScans TODO(1) ile aynı).
 * TODO(2): Shonen Jump+ "güncel" listesi upstream'de Tokyo gün adına göre seçilir; sözleşme
 * duvar saati okumayı yasakladığı için ilk `h2.series-list-date-week` bölümü kullanılır.
 * TODO(3): `display_open_at`/`publishedAt` alanları ISO-8601; ayrıştırılamazsa `null` döner.
 *
 * Motor durumsuzdur; `baseUrl` tutulmaz, duvar saati okunmaz.
 */
class GigaViewerEngine : SourceEngine {

    override val id: EngineId = "gigaviewer"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(
            referer = true,
            decode = setOf(ImageDecode.NONE), // TODO(1)
        ),
        lockedChapters = true,
    )

    override val paging: PagingPlan = PagingPlan()

    // ============================================================== liste

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val requested = pageNumber(page, "list:$kind")

        val strategy = param(ctx, "listStrategy") ?: "serialGroups"
        if (strategy.equals("html", ignoreCase = true)) return htmlSeriesList(ctx, kind, requested)

        val ids = seriesListIds(ctx)
        if (ids.isEmpty()) return MangaPage(items = emptyList(), next = null)
        val nodes = fetchSeriesList(ctx, ids)
        val ordered = when (kind) {
            ListKind.POPULAR -> nodes.sortedWith(
                compareByDescending { it.likeCount },
            )
            ListKind.LATEST -> nodes.sortedWith(
                compareByDescending { it.latestPublishedAt ?: Long.MIN_VALUE },
            )
            ListKind.CATALOG -> nodes
        }
        val items = ordered.mapNotNull { it.toSummary(ctx.baseUrl) }
        return paged(items, requested)
    }

    /**
     * Site listeyi tek yanıtta (GraphQL bağlantısı / HTML `/series`) döndürüyor; sunucu tarafı
     * sayfa parametresi yok. İstemci tarafında [LIST_PAGE_SIZE]'lık sayfalara bölünür.
     */
    private fun paged(items: List<MangaSummary>, page: Int): MangaPage {
        val start = (page - 1) * LIST_PAGE_SIZE
        if (start >= items.size || start < 0) {
            return MangaPage(items = emptyList(), next = null, total = items.size)
        }
        val end = minOf(start + LIST_PAGE_SIZE, items.size)
        val next = if (end < items.size) PageKey.Number(page + 1) else null
        return MangaPage(items = items.subList(start, end), next = next, total = items.size)
    }

    private suspend fun htmlSeriesList(ctx: EngineContext, kind: ListKind, page: Int): MangaPage {
        val path = path(ctx, "seriesPath", DEFAULT_SERIES_PATH)
        val url = ctx.baseUrl.trimEnd('/') + path
        val body = fetchBody(ctx, url, emptyMap(), STEP_LIST)
        val doc = Jsoup.parse(body, url)

        val anchors = when (kind) {
            ListKind.LATEST -> {
                // TODO(2): Tokyo gün adı yerine belgedeki ilk hafta-günü bölümü.
                val heading = doc.select("h2.series-list-date-week").firstOrNull()
                val list = heading?.nextElementSibling()
                if (list != null && list.tagName() == "ul") list.select("li a")
                else doc.select(DEFAULT_HTML_SELECTOR)
            }
            else -> doc.select(param(ctx, "popularSelector") ?: DEFAULT_HTML_SELECTOR)
        }

        val items = anchors.mapNotNull { anchor -> htmlItem(ctx.baseUrl, anchor) }
            .distinctBy { it.url }
        return paged(items, page)
    }

    /**
     * Yol tabanlı koleksiyon listesi (ShonenJumpPlus `/series{path}`); seçili
     * `filterOptions` değeri `/` ile başlayıp `:` içermiyorsa GraphQL yerine HTML çekilir.
     */
    private suspend fun fetchCollectionPath(ctx: EngineContext, path: String): MangaPage {
        val url = ctx.baseUrl.trimEnd('/') + DEFAULT_SERIES_PATH + path
        val body = fetchBody(ctx, url, emptyMap(), "search")
        val doc = Jsoup.parse(body, url)
        val selector = param(ctx, "filterCollectionSelector") ?: DEFAULT_HTML_SELECTOR
        val items = doc.select(selector)
            .mapNotNull { anchor -> htmlItem(ctx.baseUrl, anchor) }
            .distinctBy { it.url }
        return MangaPage(items = items, next = null, total = items.size)
    }

    private fun htmlItem(baseUrl: String, anchor: Element): MangaSummary? {
        val href = anchor.absUrl("href").takeIf { it.isNotBlank() } ?: return null
        val title = anchor.selectFirst("h2.series-list-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val image = anchor.selectFirst("div.series-list-thumb img")
        val cover = image?.let { firstAttr(it, "data-src", "data-lazy-src", "src") }
            ?.let { absolute(baseUrl, it) }
        return MangaSummary(url = href, title = title, coverUrl = cover)
    }

    private fun seriesListIds(ctx: EngineContext): List<String> =
        param(ctx, "seriesListIds")
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

    private suspend fun fetchSeriesList(ctx: EngineContext, ids: List<String>): List<SeriesItem> {
        val variables = LinkedHashMap<String, String>()
        ids.forEachIndexed { index, id ->
            val nodeId = if (id.contains(':')) id else "SerialGroup:$id"
            variables["id$index"] = Base64.getEncoder().encodeToString(nodeId.toByteArray(Charsets.UTF_8))
        }
        val data = graphql(ctx, seriesListQuery(variables.keys.toList()), variables, STEP_LIST)
        val out = LinkedHashMap<String, SeriesItem>()
        for (key in variables.keys) {
            val node = data[key]?.jsonObject ?: continue
            val edges = node["series"]?.jsonObject?.get("edges") as? JsonArray ?: continue
            for (edge in edges) {
                val item = (edge as? JsonObject)?.get("node")?.jsonObject ?: continue
                val parsed = SeriesItem.parse(item) ?: continue
                out.putIfAbsent(parsed.databaseId, parsed)
            }
        }
        return out.values.toList()
    }

    // ============================================================== arama

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        if (requested > 1) return MangaPage(items = emptyList(), next = null)

        val text = query.text.trim()
        if (text.isEmpty()) {
            val selected = firstFilter(query.filters, FILTER_COLLECTION)
            // ShonenJumpPlus yol tabanlı koleksiyon filtresi (/oneshot, /finished, /).
            if (selected != null && selected.startsWith("/") && !selected.contains(':')) {
                return fetchCollectionPath(ctx, selected)
            }
            val ids = selected?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: seriesListIds(ctx)
            if (ids.isEmpty()) return MangaPage(items = emptyList(), next = null)
            val items = fetchSeriesList(ctx, ids).mapNotNull { it.toSummary(ctx.baseUrl) }
            return MangaPage(items = items, next = null, total = items.size)
        }

        val data = graphql(ctx, SEARCH_QUERY, mapOf("keyword" to text), "search")
        val edges = data["searchSeries"]?.jsonObject?.get("edges") as? JsonArray ?: JsonArray(emptyList())
        val items = edges.mapNotNull { edge ->
            val node = (edge as? JsonObject)?.get("node")?.jsonObject ?: return@mapNotNull null
            SeriesItem.parse(node)?.toSummary(ctx.baseUrl)
        }
        return MangaPage(items = items, next = null, total = items.size)
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val options = filterOptions(ctx)
        if (options.isEmpty()) return FilterSchema(emptyList())
        return FilterSchema(
            listOf(
                FilterGroup(
                    id = FILTER_COLLECTION,
                    name = "Koleksiyon",
                    type = FilterType.SELECT,
                    options = options,
                ),
            ),
        )
    }

    private fun filterOptions(ctx: EngineContext): List<FilterOption> {
        val raw = param(ctx, "filterOptions")
        if (!raw.isNullOrBlank()) {
            return raw.split("|").mapNotNull { entry ->
                val label = entry.substringBefore("=").trim()
                val ids = entry.substringAfter("=", "").trim()
                if (label.isEmpty() || ids.isEmpty()) null else FilterOption(value = ids, label = label)
            }
        }
        val ids = seriesListIds(ctx)
        if (ids.isEmpty()) return emptyList()
        return listOf(FilterOption(value = ids.joinToString(","), label = "Tümü"))
    }

    // ============================================================== detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val seriesId = resolveSeriesId(ctx, ref, "details")
        val series = fetchSeriesDetails(ctx, seriesId, "details")
        val title = string(series, "title")?.trim().orEmpty()
        if (title.isEmpty()) throw ParseFailure(id, "details", "series başlığı yok: $seriesId")

        val author = series["author"]?.jsonObject?.let { string(it, "name") }
        val cover = string(series, "thumbnailUri")
            ?: series["latestVolume"]?.jsonObject?.let { string(it, "thumbnailUri") }

        return MangaDetails(
            ref = MangaRef(url = ref.url, nativeId = seriesId),
            title = title,
            coverUrl = cover,
            description = string(series, "description"),
            author = author,
            artist = null,
            status = PublicationStatus.UNKNOWN,
        )
    }

    private suspend fun fetchSeriesDetails(ctx: EngineContext, seriesId: String, step: String): JsonObject {
        val data = graphql(ctx, SERIES_QUERY, mapOf("id" to seriesId), step)
        return data["series"]?.jsonObject ?: throw ParseFailure(id, step, "series yok: $seriesId")
    }

    private suspend fun resolveSeriesId(ctx: EngineContext, ref: MangaRef, step: String): String {
        ref.nativeId?.takeIf { it.isNotBlank() }?.let { return it }
        val body = fetchBody(ctx, ref.url, emptyMap(), step)
        val doc = Jsoup.parse(body, ref.url)
        val fromAttr = doc.selectFirst("[data-giga_series]")?.attr("data-giga_series")?.trim()
        if (!fromAttr.isNullOrBlank()) return fromAttr
        val fromRegex = GIGA_SERIES_REGEX.find(body)?.groupValues?.getOrNull(1)
        return fromRegex?.takeIf { it.isNotBlank() }
            ?: throw ParseFailure(id, step, "data-giga_series yok: ${ref.url}")
    }

    // ============================================================== bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        if (requested > 1) return ChapterPage(items = emptyList(), next = null)

        val seriesId = resolveSeriesId(ctx, ref, "chapters")
        val series = fetchSeriesDetails(ctx, seriesId, "chapters")
        val episodeCount = series["episodes"]?.jsonObject?.get("totalCount")?.jsonPrimitive?.intOrNull ?: 0
        val volumeCount = series["volumes"]?.jsonObject?.get("totalCount")?.jsonPrimitive?.intOrNull ?: 0

        val products = ArrayList<Pair<String, JsonObject>>()
        products += fetchProducts(ctx, seriesId, TYPE_EPISODE, episodeCount).map { TYPE_EPISODE to it }
        products += fetchProducts(ctx, seriesId, TYPE_VOLUME, volumeCount).map { TYPE_VOLUME to it }

        val parsed = products.mapNotNull { (requestedType, obj) ->
            val productId = string(obj, "readable_product_id")?.trim().orEmpty()
            val title = string(obj, "title")?.trim().orEmpty()
            if (productId.isEmpty() || title.isEmpty()) return@mapNotNull null

            val viewerUri = string(obj, "viewer_uri")
            val type = viewerUri?.let { runCatching { URI(it).path }.getOrNull() }
                ?.split('/')?.filter { it.isNotEmpty() }?.firstOrNull()
                ?: requestedType
            val chapterUrl = viewerUri?.let { absolute(ctx.baseUrl, it) }
                ?: (ctx.baseUrl.trimEnd('/') + "/" + type + "/" + productId)
            val purchase = obj["purchase_info"]?.jsonObject
            val canRead = purchase?.get("can_read")?.jsonPrimitive?.booleanOrNull ?: false

            ChapterRef(
                url = chapterUrl,
                name = if (type == TYPE_VOLUME) "(Volume) $title" else title,
                number = chapterNumber(title),
                manga = MangaRef(url = ref.url, nativeId = seriesId),
                nativeId = productId,
                uploadedAt = instantMs(string(obj, "display_open_at")),
                locked = !canRead,
            )
        }
        val numbers = assignChapterNumbers(parsed.map { it.number })
        val items = parsed.mapIndexed { index, chapter -> chapter.copy(number = numbers[index]) }

        return ChapterPage(items = items, next = null, total = items.size)
    }

    /** Tam genişlik rakam/işaretleri (０-９, ．, （, ）) ASCII'ye çevirir; başlık kalıpları ASCII bekler. */
    private fun normalizeDigits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(
                when (ch) {
                    in '０'..'９' -> ('0' + (ch - '０'))
                    '．' -> '.'
                    '（' -> '('
                    '）' -> ')'
                    else -> ch
                },
            )
        }
        return sb.toString()
    }

    /** Ürün başlığından bölüm/cilt numarası; GigaViewer sayısal alan vermiyor. */
    private fun chapterNumber(title: String): Double? {
        val normalized = normalizeDigits(title)
        val patterns = listOf(
            Regex("""第\s*(\d+(?:\.\d+)?)\s*[話话回集巻卷]"""),
            Regex("""(?i)(?:chapter|episode|ep|ch|volume|vol)\.?\s*(\d+(?:\.\d+)?)"""),
            Regex("""(\d+(?:\.\d+)?)\s*[話话回]"""),
            Regex("""#\s*(\d+(?:\.\d+)?)"""),
            Regex("""\(\s*(\d+(?:\.\d+)?)\s*\)"""),
            Regex("""(\d+(?:\.\d+)?)"""),
        )
        for (pattern in patterns) {
            pattern.find(normalized)?.groupValues?.getOrNull(1)
                ?.toDoubleOrNull()
                ?.let { return it }
        }
        return null
    }

    /**
     * Ürünler sunucudan azalan sırada gelir (bölümler, ardından ciltler). Sayısal alan olmadığı
     * için başlığında sayı bulunmayan özel kayıtlar (`番外編`, `休載イラスト`, `おまけ`, `最終話`,
     * `特別編`…) ve sırayı bozan cilt kayıtları komşu sayıyı devralır; böylece dönen listede
     * bölüm numaraları tekdüze azalan kalır ve her kaydın bir numarası olur.
     */
    private fun assignChapterNumbers(raw: List<Double?>): List<Double> {
        val out = ArrayList<Double>(raw.size)
        var previous: Double? = null
        for (i in raw.indices) {
            val current = raw[i]
            val value = when {
                current != null && (previous == null || current <= previous) -> current
                previous != null -> previous
                else -> raw.subList(i, raw.size).firstNotNullOfOrNull { it } ?: (raw.size - i).toDouble()
            }
            out += value
            previous = value
        }
        return out
    }

    private suspend fun fetchProducts(
        ctx: EngineContext,
        seriesId: String,
        type: String,
        count: Int,
    ): List<JsonObject> {
        if (count <= 0) return emptyList()
        val base = ctx.baseUrl.trimEnd('/') + path(ctx, "viewerProductsPath", DEFAULT_VIEWER_PRODUCTS_PATH)
        val out = LinkedHashMap<String, JsonObject>()
        var offset = 0
        var guard = 0
        while (out.size < count && guard < MAX_PRODUCT_PAGES) {
            guard++
            val url = withQuery(
                base,
                listOf(
                    "type" to type,
                    "aggregate_id" to seriesId,
                    "sort_order" to "desc",
                    "offset" to offset.toString(),
                ),
            )
            val body = fetchBody(ctx, url, XHR, "chapters")
            val array = runCatching { jsonParse.parseToJsonElement(body) as? JsonArray }.getOrNull()
                ?: throw ParseFailure(id, "chapters", "ürün dizisi bekleniyordu: $type")
            if (array.isEmpty()) break
            for (element in array) {
                val obj = element as? JsonObject ?: continue
                val productId = string(obj, "readable_product_id") ?: continue
                out.putIfAbsent(productId, obj)
            }
            offset += array.size
        }
        return out.values.take(count)
    }

    // ============================================================== okuyucu

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        if (chapter.locked) throw Locked(id, chapter.url)
        val body = fetchBody(ctx, chapter.url, emptyMap(), "pages")
        val doc = Jsoup.parse(body, chapter.url)
        val script = doc.selectFirst("script#episode-json")
            ?: throw ParseFailure(id, "pages", "episode-json yok: ${chapter.url}")
        val raw = script.attr("data-value").trim()
        if (raw.isEmpty()) throw ParseFailure(id, "pages", "episode-json boş: ${chapter.url}")

        val root = parseObject(raw) ?: throw ParseFailure(id, "pages", "episode-json JSON değil")
        val product = root["readableProduct"]?.jsonObject
            ?: throw ParseFailure(id, "pages", "readableProduct yok: ${chapter.url}")
        val pageStructure = product["pageStructure"]?.jsonObject
        val pages = pageStructure?.get("pages") as? JsonArray
        if (pages == null || pages.isEmpty()) throw Locked(id, chapter.url)

        val scrambled = string(pageStructure, "choJuGiga") == "baku"
        val out = ArrayList<PageRef>()
        for (element in pages) {
            val obj = element as? JsonObject ?: continue
            if (string(obj, "type") != "main") continue
            val src = string(obj, "src") ?: continue
            val absoluteUrl = absolute(chapter.url, src) ?: continue
            val url = if (scrambled) "$absoluteUrl#scramble" else absoluteUrl
            out += PageRef(index = out.size, url = url, decode = ImageDecode.NONE, referer = chapter.url)
        }
        if (out.isEmpty()) throw Locked(id, chapter.url)
        return out
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest =
        ImageRequest(
            url = page.url,
            headers = page.headers,
            decode = page.decode,
        )

    // ============================================================== GraphQL / yardımcı

    private suspend fun graphql(
        ctx: EngineContext,
        query: String,
        variables: Map<String, String>,
        step: String,
    ): JsonObject {
        val body = buildJsonObject {
            put("query", query)
            put(
                "variables",
                buildJsonObject {
                    for ((key, value) in variables) put(key, JsonPrimitive(value))
                },
            )
        }.toString()

        val response = ctx.http.post(apiUrl(ctx), body, GRAPHQL_HEADERS)
        requireSuccess(response.status, apiUrl(ctx), step)
        if (response.body.isBlank()) throw ParseFailure(id, step, "empty body")
        val root = parseObject(response.body) ?: throw ParseFailure(id, step, "GraphQL JSON bekleniyordu")
        root["errors"]?.let { errors ->
            if (errors is JsonArray && errors.isNotEmpty()) {
                val message = (errors.firstOrNull() as? JsonObject)?.let { string(it, "message") }
                throw ParseFailure(id, step, "GraphQL hatası: ${message ?: errors}")
            }
        }
        return root["data"]?.jsonObject ?: throw ParseFailure(id, step, "GraphQL data yok")
    }

    private suspend fun fetchBody(
        ctx: EngineContext,
        url: String,
        headers: Map<String, String>,
        step: String,
    ): String {
        val response = ctx.http.get(url, headers)
        requireSuccess(response.status, url, step)
        if (response.body.isBlank()) throw ParseFailure(id, step, "empty body: $url")
        return response.body
    }

    private fun requireSuccess(status: Int, url: String, step: String) {
        if (status in 200..299) return
        throw httpError(status, url, step)
    }

    private fun httpError(status: Int, url: String, step: String): EngineException = when {
        status == 404 -> NotFound(id, url)
        status == 403 -> Blocked(id, status, BlockKind.WAF)
        status == 429 -> RateLimited(id, RATE_LIMIT_RETRY_MS)
        status == 503 -> Blocked(id, status, BlockKind.CLOUDFLARE)
        else -> ParseFailure(id, step, "http $status: $url")
    }

    private fun pageNumber(page: PageKey, step: String): Int = when (page) {
        is PageKey.Number -> page.value
        PageKey.Start -> 1
        else -> throw ContractViolation(id, "$step: PAGE modu bekleniyordu")
    }

    private fun apiUrl(ctx: EngineContext): String =
        ctx.baseUrl.trimEnd('/') + path(ctx, "apiPath", DEFAULT_API_PATH)

    private fun param(ctx: EngineContext, key: String): String? = ctx.param(key)?.takeIf { it.isNotBlank() }

    private fun path(ctx: EngineContext, key: String, fallback: String): String =
        param(ctx, key)?.let { if (it.startsWith("/")) it else "/$it" } ?: fallback

    private fun firstFilter(filters: Map<String, Set<String>>, key: String): String? =
        filters[key]?.firstOrNull { it.isNotBlank() }

    private fun absolute(baseUrl: String, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("data:") || value.startsWith("javascript:")) return null
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        return runCatching { URI(baseUrl).resolve(value).toString() }.getOrNull()
    }

    private fun firstAttr(element: Element, vararg names: String): String? {
        for (name in names) {
            val value = element.attr(name).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun instantMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
    }

    private fun withQuery(base: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return base
        val separator = if (base.contains('?')) "&" else "?"
        return base + separator + params.joinToString("&") { (key, value) ->
            encode(key) + "=" + encode(value)
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun parseObject(body: String): JsonObject? =
        runCatching { jsonParse.parseToJsonElement(body) as? JsonObject }.getOrNull()

    private fun string(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull

    private data class SeriesItem(
        val databaseId: String,
        val title: String,
        val thumbnailUri: String?,
        val permalink: String?,
        val latestPublishedAt: Long?,
        val likeCount: Int,
    ) {
        fun toSummary(baseUrl: String): MangaSummary? {
            val url = absoluteUrl(baseUrl, permalink) ?: return null
            return MangaSummary(
                url = url,
                title = title,
                coverUrl = thumbnailUri?.let { absoluteUrl(baseUrl, it) },
            )
        }

        companion object {
            fun parse(node: JsonObject): SeriesItem? {
                val databaseId = (node["databaseId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val title = (node["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (databaseId.isEmpty() || title.isEmpty()) return null
                val firstEpisode = (node["firstEpisode"] as? JsonObject)?.get("permalink")?.jsonPrimitive?.contentOrNull
                val firstVolume = (node["firstVolume"] as? JsonObject)?.get("permalink")?.jsonPrimitive?.contentOrNull
                val latestEpisode = (node["latestEpisode"] as? JsonObject)?.get("publishedAt")?.jsonPrimitive?.contentOrNull
                val latestVolume = (node["latestVolume"] as? JsonObject)?.get("thumbnailUri")?.jsonPrimitive?.contentOrNull
                val thumbnail = (node["thumbnailUri"] as? JsonPrimitive)?.contentOrNull ?: latestVolume
                val likeCount = (node["likeCount"] as? JsonPrimitive)?.intOrNull ?: 0
                return SeriesItem(
                    databaseId = databaseId,
                    title = title,
                    thumbnailUri = thumbnail,
                    permalink = firstEpisode ?: firstVolume,
                    latestPublishedAt = latestEpisode?.let { raw ->
                        runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
                    },
                    likeCount = likeCount,
                )
            }

            private fun absoluteUrl(baseUrl: String, raw: String?): String? {
                val value = raw?.trim().orEmpty()
                if (value.isEmpty()) return null
                if (value.startsWith("http://") || value.startsWith("https://")) return value
                return runCatching { URI(baseUrl).resolve(value).toString() }.getOrNull()
            }
        }
    }

    private companion object {
        const val STEP_LIST = "list"
        const val RATE_LIMIT_RETRY_MS = 30_000L

        const val DEFAULT_API_PATH = "/graphql"
        const val DEFAULT_SERIES_PATH = "/series"
        const val DEFAULT_VIEWER_PRODUCTS_PATH = "/api/viewer/pagination_readable_products"
        const val DEFAULT_HTML_SELECTOR = "ul.series-list li a"
        const val MAX_PRODUCT_PAGES = 50
        const val LIST_PAGE_SIZE = 20

        const val FILTER_COLLECTION = "collection"
        const val TYPE_EPISODE = "episode"
        const val TYPE_VOLUME = "volume"

        val XHR = mapOf("X-Requested-With" to "XMLHttpRequest")
        val GRAPHQL_HEADERS = XHR + ("Content-Type" to "application/json")
        val GIGA_SERIES_REGEX = Regex("""data-giga_series=["'](\d+)["']""")

        const val SERIES_LIST_ITEM_FRAGMENT = """
            fragment SeriesListItem on Series {
              databaseId
              title
              thumbnailUri
              firstEpisode {
                permalink
              }
              firstVolume {
                permalink
              }
              latestEpisode {
                publishedAt
              }
              latestVolume {
                thumbnailUri
              }
              likeCount
            }
        """

        const val SERIES_LIST_FRAGMENT = """
            fragment SeriesList on Node {
              ... on SerialGroup {
                series {
                  edges {
                    node {
                      ...SeriesListItem
                    }
                  }
                }
              }
              ... on Genre {
                series {
                  edges {
                    node {
                      ...SeriesListItem
                    }
                  }
                }
              }
            }
        """ + "\n" + SERIES_LIST_ITEM_FRAGMENT

        const val SEARCH_QUERY = """
            query Search(${"$"}keyword: String!) {
              searchSeries(keyword: ${"$"}keyword) {
                edges {
                  node {
                    ...SeriesListItem
                  }
                }
              }
            }
        """ + "\n" + SERIES_LIST_ITEM_FRAGMENT

        const val SERIES_QUERY = """
            query Series(${"$"}id: String!) {
              series(databaseId: ${"$"}id) {
                databaseId
                title
                author {
                  name
                }
                description
                thumbnailUri
                firstEpisode {
                  permalink
                }
                firstVolume {
                  permalink
                }
                latestVolume {
                  thumbnailUri
                }
                episodes: readableProducts(types: [EPISODE], first: 0) {
                  totalCount
                }
                volumes: readableProducts(types: [VOLUME], first: 0) {
                  totalCount
                }
              }
            }
        """

        fun seriesListQuery(keys: List<String>): String {
            val definitions = keys.joinToString(", ") { "${"$"}$it: ID!" }
            val nodes = keys.joinToString(" ") { "$it: node(id: ${"$"}$it) { ...SeriesList }" }
            return "query($definitions) { $nodes }\n$SERIES_LIST_FRAGMENT"
        }
    }
}

private val jsonParse = Json {
    ignoreUnknownKeys = true
    isLenient = true
}
