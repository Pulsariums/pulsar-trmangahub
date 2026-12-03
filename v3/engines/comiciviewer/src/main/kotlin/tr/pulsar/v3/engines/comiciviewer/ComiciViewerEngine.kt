package tr.pulsar.v3.engines.comiciviewer

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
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

/**
 * ComiciViewer ailesi motoru (`engine:comiciviewer`, 29 site).
 *
 * Davranış kaynağı: yerel Keiyoushi klonu
 * `.work/v3/keiyoushi-source/lib-multisrc/comiciviewer/` (libVersion 1.6).
 * Keiyoushi kodu kopyalanmadı; uçlar, alanlar ve akış yeniden yazıldı.
 * Sözleşme: `v3/docs/ENGINE-CONTRACT.md` (SourceEngine v1).
 *
 * Akış:
 * - Popüler: `GET {baseUrl}/ranking/manga` (`rsc: 1`, `X-Requested-With: XMLHttpRequest`)
 *   yanıtındaki Next.js flight gövdesinden `series-list mode-ranking` nesnesi çözülür.
 * - Güncel: `GET {baseUrl}/series/list/up/{page}` HTML, kart `div.series-list-item`.
 * - Katalog: `GET {baseUrl}/series/list/new/{page}` HTML, aynı kart.
 * - Arama: `GET {baseUrl}/api/search?q=&page=&size=`; boş sorguda seçili kategori yolu.
 * - Detay/bölüm: `GET /api/episodes?seriesHash=&episodeFrom=1&episodeTo=9999` ve
 *   kilit için `GET /api/series/access?seriesHash=`.
 * - Okuyucu: `GET /api/episodes/{id}`; `content` görselleri ya da `viewerId` üzerinden
 *   `GET /api/book/contentsInfo` sayfa listesi.
 *
 * TODO(1): Sayfa URL'si `#scramble=[...]` parçalı geldiğinde `ImageDecode` enum'unda
 * karşılık yok; motor `NONE` beyan eder ve parçayı URL'de bırakır (DuckScans TODO(1) ile aynı).
 * TODO(2): Popüler ranking flight gövdesi canlı doğrulanamadı (29/29 site CloudFront geo 403);
 * ayrıştırıcı davranış referansına göre yazıldı, HTML yedeği vardır.
 *
 * Motor durumsuzdur; `baseUrl` tutulmaz, duvar saati okunmaz.
 */
class ComiciViewerEngine : SourceEngine {

    override val id: EngineId = "comiciviewer"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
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
        return when (kind) {
            ListKind.POPULAR -> if (requested > 1) {
                MangaPage(items = emptyList(), next = null)
            } else {
                popular(ctx)
            }
            ListKind.LATEST -> htmlList(ctx, path(ctx, "latestPath", DEFAULT_LATEST_PATH), requested, "list:latest")
            ListKind.CATALOG -> htmlList(ctx, path(ctx, "catalogPath", DEFAULT_CATALOG_PATH), requested, "list:catalog")
        }
    }

    private suspend fun popular(ctx: EngineContext): MangaPage {
        val path = path(ctx, "rankingPath", DEFAULT_RANKING_PATH)
        val url = ctx.baseUrl.trimEnd('/') + path
        val headers = mapOf(
            "rsc" to "1",
            "X-Requested-With" to "XMLHttpRequest",
        )
        val body = fetchBody(ctx, url, headers, STEP_LIST)

        val parsed = parseRanking(ctx.baseUrl, body)
        if (parsed.isNotEmpty()) return MangaPage(items = parsed, next = null, total = parsed.size)

        // Yedek: bazı dağıtımlar ranking HTML'ini sunucu tarafında basar.
        val doc = Jsoup.parse(body, url)
        return parseHtmlList(ctx.baseUrl.trimEnd('/'), doc, 1, STEP_LIST)
    }

    private fun parseRanking(baseUrl: String, body: String): List<MangaSummary> {
        if (body.isBlank()) return emptyList()
        val candidates = listOf(body, unescapeFlight(body))
        for (text in candidates) {
            val marker = text.indexOf(RANKING_MARKER)
            if (marker < 0) continue
            val objectText = enclosingObject(text, marker) ?: continue
            val root = parseObject(objectText) ?: continue
            val children = root["children"] as? JsonArray ?: continue
            val items = children.mapNotNull { rankingItem(baseUrl, it) }
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    /** Flight gövdesinde JSON string içine gömülü kaçışları çözer (kaba, yalnız yedek yol). */
    private fun unescapeFlight(raw: String): String =
        raw.replace("\\\"", "\"").replace("\\/", "/").replace("\\n", "\n")

    /** `marker` konumunu kapsayan dengeli `{...}` bloğunu döndürür. */
    private fun enclosingObject(text: String, marker: Int): String? {
        var depth = 0
        var start = -1
        var i = marker
        while (i >= 0) {
            val c = text[i]
            if (c == '}') depth++
            if (c == '{') {
                if (depth == 0) {
                    start = i
                    break
                }
                depth--
            }
            i--
        }
        if (start < 0) return null

        var braces = 0
        var inString = false
        var escaped = false
        for (j in start until text.length) {
            val c = text[j]
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> braces++
                    '}' -> {
                        braces--
                        if (braces == 0) return text.substring(start, j + 1)
                    }
                }
            }
        }
        return null
    }

    private fun rankingItem(baseUrl: String, element: JsonElement): MangaSummary? {
        if (element !is JsonArray || element.size <= 2) return null
        val hash = (element[2] as? JsonPrimitive)?.contentOrNull ?: return null
        val image = findImage(element) ?: return null
        val title = string(image, "alt")?.trim().orEmpty()
        if (hash.isBlank() || title.isEmpty()) return null
        val cover = imageCover(image)
        return MangaSummary(url = "$baseUrl/series/$hash", title = title, coverUrl = cover)
    }

    private fun findImage(element: JsonElement): JsonObject? = when (element) {
        is JsonObject -> if (element.containsKey("alt")) element else
            element.values.firstNotNullOfOrNull { findImage(it) }
        is JsonArray -> element.firstNotNullOfOrNull { findImage(it) }
        else -> null
    }

    private fun imageCover(image: JsonObject): String? {
        val srcSet = string(image, "srcSet") ?: string(image, "srcset")
        val fromSet = srcSet?.substringAfterLast(", ")?.substringBefore(" ")?.trim()
        return fromSet?.takeIf { it.isNotEmpty() } ?: string(image, "src")
    }

    private fun parseHtmlList(baseUrl: String, doc: Document, page: Int, step: String): MangaPage {
        val items = mutableListOf<MangaSummary>()
        for (element in doc.select(CARD_SELECTOR)) {
            val link = element.selectFirst("a.series-list-item-link") ?: continue
            val href = link.absUrl("href").takeIf { it.isNotBlank() } ?: continue
            val hash = seriesHash(href) ?: continue
            val title = element.selectFirst("div.series-list-item-h span[data-e2e=sliTitle]")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: link.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: continue
            val cover = element.selectFirst("img.series-list-item-img")
                ?.let { firstAttr(it, "data-src", "data-lazy-src", "src") }
                ?.let { absolute(baseUrl, it) }
            items += MangaSummary(url = "$baseUrl/series/$hash", title = title, coverUrl = cover)
        }
        if (items.isEmpty() && page == 1) {
            // Boş liste sayfa sonu olabilir; hata değil. Yalnız gerçek parse kaymasında
            // runtime'ın ParseFailure görmesi için kart yokluğu doğrudan hata sayılmaz.
            return MangaPage(items = emptyList(), next = null)
        }
        val hasNext = doc.selectFirst("a.g-pager-link.mode-active + a.g-pager-link") != null
        return MangaPage(
            items = items,
            next = if (hasNext) PageKey.Number(page + 1) else null,
            total = null,
        )
    }

    private suspend fun htmlList(ctx: EngineContext, path: String, page: Int, step: String): MangaPage {
        val url = ctx.baseUrl.trimEnd('/') + path.trimEnd('/') + "/" + page
        val res = ctx.http.get(url, emptyMap())
        requireSuccess(res.status, url, step)
        if (res.body.isBlank()) throw ParseFailure(id, step, "empty body: $url")
        val doc = Jsoup.parse(res.body, url)
        return parseHtmlList(ctx.baseUrl.trimEnd('/'), doc, page, step)
    }

    // ============================================================== arama

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        val text = query.text.trim()
        if (text.isNotEmpty()) return apiSearch(ctx, text, requested)

        val selected = firstFilter(query.filters, FILTER_CATEGORY)
            ?: path(ctx, "rankingPath", DEFAULT_RANKING_PATH)
        if (selected == path(ctx, "rankingPath", DEFAULT_RANKING_PATH)) return popular(ctx)
        return htmlList(ctx, selected, requested, "search")
    }

    private suspend fun apiSearch(ctx: EngineContext, text: String, page: Int): MangaPage {
        val size = param(ctx, "searchPageSize")?.toIntOrNull() ?: DEFAULT_SEARCH_PAGE_SIZE
        val base = apiUrl(ctx) + "/search"
        val url = withQuery(
            base,
            listOf("q" to text, "page" to page.toString(), "size" to size.toString()),
        )
        val body = fetchBody(ctx, url, XHR, "search")
        val root = parseObject(body) ?: throw ParseFailure(id, "search", "JSON bekleniyordu")
        val seriesResult = root["searchResult"]?.jsonObject?.get("series")?.jsonObject
            ?: throw ParseFailure(id, "search", "searchResult.series yok")
        val total = seriesResult["total"]?.jsonPrimitive?.intOrNull
        val list = seriesResult["series"] as? JsonArray ?: JsonArray(emptyList())
        val items = list.mapNotNull { summaryItem(ctx.baseUrl.trimEnd('/'), it as? JsonObject) }
        val hasNext = total != null && total > page * size
        return MangaPage(
            items = items,
            next = if (hasNext) PageKey.Number(page + 1) else null,
            total = total,
        )
    }

    private fun summaryItem(baseUrl: String, obj: JsonObject?): MangaSummary? {
        if (obj == null) return null
        val hash = string(obj, "id")?.trim().orEmpty()
        val title = string(obj, "name")?.trim().orEmpty()
        if (hash.isEmpty() || title.isEmpty()) return null
        val cover = (obj["images"] as? JsonArray)
            ?.firstNotNullOfOrNull { (it as? JsonObject)?.let { image -> string(image, "url") } }
        return MangaSummary(url = "$baseUrl/series/$hash", title = title, coverUrl = cover)
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val options = filterOptions(ctx)
        if (options.isEmpty()) return FilterSchema(emptyList())
        return FilterSchema(
            listOf(
                FilterGroup(
                    id = FILTER_CATEGORY,
                    name = "Kategori",
                    type = FilterType.SELECT,
                    options = options,
                ),
            ),
        )
    }

    private fun filterOptions(ctx: EngineContext): List<FilterOption> {
        val raw = param(ctx, "filterOptions")
        val pairs = if (raw.isNullOrBlank()) {
            DEFAULT_FILTER_OPTIONS
        } else {
            raw.split("|").mapNotNull { entry ->
                val label = entry.substringBefore("=").trim()
                val value = entry.substringAfter("=", "").trim()
                if (label.isEmpty() || value.isEmpty()) null else label to value
            }
        }
        return pairs.map { (label, value) -> FilterOption(value = value, label = label) }
    }

    // ============================================================== detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val hash = seriesHashOf(ref) ?: throw ParseFailure(id, "details", "seriesHash yok: ${ref.url}")
        val series = fetchSeries(ctx, hash, "details")
        val summary = series["summary"]?.jsonObject
            ?: throw ParseFailure(id, "details", "series.summary yok: $hash")

        val title = string(summary, "name")?.trim().orEmpty()
        if (title.isEmpty()) throw ParseFailure(id, "details", "series adı yok: $hash")
        val author = joinNames(summary["author"])
        val cover = (summary["images"] as? JsonArray)
            ?.firstNotNullOfOrNull { (it as? JsonObject)?.let { image -> string(image, "url") } }
        val genres = (summary["tag"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.let { tag -> string(tag, "name") } }
            .orEmpty()
        val status = when (summary["isCompleted"]?.jsonPrimitive?.booleanOrNull) {
            true -> PublicationStatus.COMPLETED
            false -> PublicationStatus.ONGOING
            null -> PublicationStatus.UNKNOWN
        }

        return MangaDetails(
            ref = MangaRef(url = ref.url, nativeId = hash),
            title = title,
            coverUrl = cover,
            description = decodeDescription(string(summary, "description")),
            author = author,
            artist = author,
            status = status,
            genres = genres,
        )
    }

    private suspend fun fetchSeries(ctx: EngineContext, hash: String, step: String): JsonObject {
        val url = withQuery(
            apiUrl(ctx) + "/episodes",
            listOf("seriesHash" to hash, "episodeFrom" to "1", "episodeTo" to "9999"),
        )
        val body = fetchBody(ctx, url, XHR, step)
        val root = parseObject(body) ?: throw ParseFailure(id, step, "JSON bekleniyordu")
        return root["series"]?.jsonObject ?: throw ParseFailure(id, step, "series yok: $hash")
    }

    /** `description` alanı, JSON string içinde DescriptionNode dizisi taşır. */
    private fun decodeDescription(raw: String?): String? {
        val text = raw?.takeIf { it.isNotBlank() } ?: return null
        val parsed = runCatching { jsonParse.parseToJsonElement(text) }.getOrNull() ?: return text
        val nodes = parsed as? JsonArray ?: return text
        val out = nodes.mapNotNull { node ->
            val children = (node as? JsonObject)?.get("children") as? JsonArray ?: return@mapNotNull null
            children.joinToString("") { child -> descriptionText(child) }
        }.filter { it.isNotBlank() }
        return out.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: text
    }

    private fun descriptionText(element: JsonElement): String {
        val obj = element as? JsonObject ?: return ""
        val own = string(obj, "text")
        val children = (obj["children"] as? JsonArray)?.joinToString("") { descriptionText(it) }.orEmpty()
        return own ?: children
    }

    private fun joinNames(element: JsonElement?): String? {
        val array = element as? JsonArray ?: return null
        val names = array.mapNotNull { (it as? JsonObject)?.let { obj -> string(obj, "name") } }
        return names.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    // ============================================================== bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        if (requested > 1) return ChapterPage(items = emptyList(), next = null)

        val hash = seriesHashOf(ref) ?: throw ParseFailure(id, "chapters", "seriesHash yok: ${ref.url}")
        val series = fetchSeries(ctx, hash, "chapters")
        val access = fetchAccess(ctx, hash)
        val episodes = series["episodes"] as? JsonArray ?: JsonArray(emptyList())

        val items = episodes.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val episodeId = string(obj, "id")?.trim().orEmpty()
            val title = string(obj, "title")?.trim().orEmpty()
            if (episodeId.isEmpty() || title.isEmpty()) return@mapNotNull null
            val entry = access[episodeId]
            val locked = entry?.let { !it.first } ?: false
            ChapterRef(
                url = ctx.baseUrl.trimEnd('/') + "/episodes/" + episodeId,
                name = title,
                number = null,
                manga = MangaRef(url = ref.url, nativeId = hash),
                nativeId = episodeId,
                uploadedAt = obj["datePublished"]?.jsonPrimitive?.longOrNull?.let { it * 1000L },
                locked = locked,
            )
        }.reversed() // upstream: en yeni önce gelir, listeyi ters çevirir.

        return ChapterPage(items = items, next = null, total = items.size)
    }

    /** episodeId -> (hasAccess, accessType) */
    private suspend fun fetchAccess(ctx: EngineContext, hash: String): Map<String, Pair<Boolean, String>> {
        val url = withQuery(apiUrl(ctx) + "/series/access", listOf("seriesHash" to hash))
        val body = fetchBody(ctx, url, XHR, "chapters")
        val root = parseObject(body) ?: return emptyMap()
        val list = root["seriesAccess"]?.jsonObject?.get("episodeAccesses") as? JsonArray ?: return emptyMap()
        val out = HashMap<String, Pair<Boolean, String>>(list.size)
        for (element in list) {
            val obj = element as? JsonObject ?: continue
            val episodeId = string(obj, "episodeId") ?: continue
            val hasAccess = obj["hasAccess"]?.jsonPrimitive?.booleanOrNull ?: true
            out[episodeId] = hasAccess to (string(obj, "accessType") ?: "")
        }
        return out
    }

    // ============================================================== okuyucu

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        if (chapter.locked) throw Locked(id, chapter.url)
        val episodeId = chapter.nativeId?.takeIf { it.isNotBlank() }
            ?: chapter.url.trimEnd('/').substringAfterLast('/')
        if (episodeId.isBlank()) throw ParseFailure(id, "pages", "episode id yok: ${chapter.url}")

        val url = apiUrl(ctx) + "/episodes/" + encode(episodeId)
        val body = fetchBody(ctx, url, XHR, "pages")
        val root = parseObject(body) ?: throw ParseFailure(id, "pages", "JSON bekleniyordu")
        val episode = root["episode"]?.jsonObject
            ?: throw ParseFailure(id, "pages", "episode yok: $episodeId")
        val content = episode["content"] as? JsonArray ?: JsonArray(emptyList())

        val viewerId = content.firstNotNullOfOrNull { element ->
            val obj = element as? JsonObject ?: return@firstNotNullOfOrNull null
            if (string(obj, "type") == "viewer") string(obj, "viewerId") else null
        }

        if (viewerId == null) {
            val urls = content.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                if (string(obj, "type") == "image") string(obj, "url") else null
            }
            val absoluteUrls = urls.mapNotNull { absolute(chapter.url, it) }
            if (absoluteUrls.isEmpty()) throw Locked(id, chapter.url)
            return toPageRefs(absoluteUrls, chapter.url)
        }

        val contentId = episode["contentId"]?.jsonPrimitive?.intOrNull
            ?: throw ParseFailure(id, "pages", "contentId yok: $episodeId")
        val userId = runCatching { fetchUserId(ctx) }.getOrElse { error ->
            if (error is CancellationException) throw error
            null
        }

        val baseParams = buildList {
            add("comici-viewer-id" to viewerId)
            add("contentId" to contentId.toString())
            if (userId != null) add("user-id" to userId)
            add("page-from" to "0")
        }
        val infoBase = apiUrl(ctx) + "/book/contentsInfo"
        val firstBody = fetchBody(ctx, withQuery(infoBase, baseParams + ("page-to" to "0")), XHR, "pages")
        val firstRoot = parseObject(firstBody) ?: throw ParseFailure(id, "pages", "contentsInfo JSON bekleniyordu")
        val totalPages = firstRoot["totalPages"]?.jsonPrimitive?.intOrNull
            ?: throw ParseFailure(id, "pages", "totalPages yok: $episodeId")

        val allBody = fetchBody(ctx, withQuery(infoBase, baseParams + ("page-to" to totalPages.toString())), XHR, "pages")
        val allRoot = parseObject(allBody) ?: throw ParseFailure(id, "pages", "contentsInfo JSON bekleniyordu")
        val result = allRoot["result"] as? JsonArray ?: JsonArray(emptyList())

        val entries = result.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val imageUrl = string(obj, "imageUrl") ?: return@mapNotNull null
            val scramble = string(obj, "scramble")
            val sort = obj["sort"]?.jsonPrimitive?.intOrNull ?: Int.MAX_VALUE
            sort to (if (scramble.isNullOrBlank()) imageUrl else "$imageUrl#scramble=$scramble")
        }.sortedBy { it.first }

        val urls = entries.mapNotNull { absolute(chapter.url, it.second) }
        if (urls.isEmpty()) throw Locked(id, chapter.url)
        return toPageRefs(urls, chapter.url)
    }

    private suspend fun fetchUserId(ctx: EngineContext): String? {
        val body = fetchBody(ctx, apiUrl(ctx) + "/user/info", XHR, "pages")
        val root = parseObject(body) ?: return null
        return root["user"]?.jsonObject?.let { string(it, "id") }
    }

    private fun toPageRefs(urls: List<String>, chapterUrl: String): List<PageRef> {
        val seen = HashSet<String>()
        val out = ArrayList<PageRef>(urls.size)
        for (url in urls) {
            if (!seen.add(url)) continue
            out += PageRef(index = out.size, url = url, decode = ImageDecode.NONE, referer = chapterUrl)
        }
        if (out.isEmpty()) throw ParseFailure(id, "pages", "no unique pages: $chapterUrl")
        return out
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest =
        ImageRequest(
            url = page.url,
            headers = page.headers,
            decode = page.decode,
        )

    // ============================================================== yardımcı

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

    private fun seriesHashOf(ref: MangaRef): String? {
        ref.nativeId?.takeIf { it.isNotBlank() }?.let { return it }
        return seriesHash(ref.url)
    }

    /** `/series/<hash>`, `/series/<hash>/new`, `/<magazine>/series/<hash>`. */
    private fun seriesHash(url: String): String? {
        val path = runCatching { URI(url).path }.getOrNull() ?: return null
        val segments = path.split('/').filter { it.isNotEmpty() }
        val index = segments.indexOf("series")
        if (index < 0 || index + 1 >= segments.size) return null
        return segments[index + 1].takeIf { it.isNotBlank() }
    }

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

    private fun firstAttr(element: org.jsoup.nodes.Element, vararg names: String): String? {
        for (name in names) {
            val value = element.attr(name).trim()
            if (value.isNotEmpty()) return value
        }
        return null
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

    private fun string(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val STEP_LIST = "list"
        const val STEP_DETAILS = "details"
        const val STEP_PAGES = "pages"

        const val RATE_LIMIT_RETRY_MS = 30_000L

        const val DEFAULT_API_PATH = "/api"
        const val DEFAULT_RANKING_PATH = "/ranking/manga"
        const val DEFAULT_LATEST_PATH = "/series/list/up"
        const val DEFAULT_CATALOG_PATH = "/series/list/new"
        const val DEFAULT_SEARCH_PAGE_SIZE = 24

        const val FILTER_CATEGORY = "category"
        const val CARD_SELECTOR = "div.series-list-item"
        const val RANKING_MARKER = "series-list mode-ranking"

        val XHR = mapOf("X-Requested-With" to "XMLHttpRequest")

        /** Upstream `getFilterOptions()`; siteden siteye `filterOptions` parametresi ile değişir. */
        val DEFAULT_FILTER_OPTIONS = listOf(
            "Ranking" to "/ranking/manga",
            "Güncel" to "/series/list/up",
            "Yeni" to "/series/list/new",
            "Tek bölümlük" to "/category/manga/oneShot",
            "Tamamlanmış" to "/category/manga/complete",
            "Pazartesi" to "/category/manga/day/1",
            "Salı" to "/category/manga/day/2",
            "Çarşamba" to "/category/manga/day/3",
            "Perşembe" to "/category/manga/day/4",
            "Cuma" to "/category/manga/day/5",
            "Cumartesi" to "/category/manga/day/6",
            "Pazar" to "/category/manga/day/7",
            "Diğer" to "/category/manga/day/8",
        )
    }
}

private val jsonParse = Json {
    ignoreUnknownKeys = true
    isLenient = true
}
