/**
 * SEITOOON — yeni motor TASLAĞI (derlenmedi, staging).
 *
 * Kanıtlanan yol (2026-12-05, curl):
 *   1) GET /api/v1/catalog/series?limit=100&sort=popular          -> 200 JSON
 *   2) GET /api/v1/catalog/series/{slug}                          -> 200 JSON
 *   3) GET /api/v1/catalog/series/{slug}/chapters?limit=100       -> 200 JSON (UUID id)
 *   4) GET /api/v1/reader/chapters/{id}/manifest                  -> 200 JSON + seitoon_reader_id çerezi
 *   5) GET {image_url} + x-reader-asset-token: {delivery_token}   -> 200 image/webp
 *
 * HTML bölüm sayfası (`/comics/{slug}/chapters/{chapterSlug}`) 403 Cf-Mitigated: challenge
 * döndüğü için okuyucu HTML'den okunmaz; API yolu kullanılır.
 *
 * Token 5 dakika ömürlüdür ve client_ip_hash + user_agent_hash'e bağlıdır. Runtime'ın
 * çerez kavanozu manifest yanıtındaki `seitoon_reader_id` çerezini korumalı ve aynı UA
 * kullanılmalıdır; aksi halde görsel 403 INVALID_READER_ASSET_TOKEN verir.
 */
package tr.pulsar.v3.engines.seitoon

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ChallengePolicy
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineId
import tr.pulsar.v3.core.FilterGroup
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterOption
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterState
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.ImageHandling
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.ListKind
import tr.pulsar.v3.core.LoadedImage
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
import java.net.URLEncoder
import java.time.Instant

class SeitoonEngine : SourceEngine {

    override val id: EngineId = "seitoon"

    override val capabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        // Filtre seçenekleri /browse HTML formundan çekilir.
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.CURSOR, PagingMode.INFINITE),
        chapters = true,
        pages = true,
        images = ImageHandling(requiredHeaders = setOf(ASSET_HEADER)),
        cloudflare = true,
        challenge = ChallengePolicy.CLOUDFLARE_JS,
    )

    override val paging = PagingPlan(
        popular = PagingMode.CURSOR,
        latest = PagingMode.CURSOR,
        catalog = PagingMode.CURSOR,
        search = PagingMode.CURSOR,
        chapters = PagingMode.INFINITE,
    )

    // ------------------------------------------------------------------ liste / arama

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val sort = when (kind) {
            ListKind.POPULAR -> ctx.param("sort_popular") ?: "popular"
            ListKind.LATEST -> ctx.param("sort_latest") ?: "recently_updated"
            ListKind.CATALOG -> ctx.param("sort_catalog") ?: "recently_updated"
        }
        return seriesPage(ctx, "/api/v1/catalog/series?limit=$PAGE_SIZE&sort=$sort", page)
    }

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val text = query.text.trim()
        val filters = collectFilters(query.filters)
        if (text.isBlank() && filters.isEmpty()) return MangaPage(emptyList(), null)
        // API `q` için 2-120 karakter doğrulaması yapıyor; tek karakterli sorgu 400 döner.
        // Katalogun ilk sayfasını çekip başlıkta yerel filtre uygula.
        if (text.isNotEmpty() && text.length < MIN_SEARCH_QUERY) {
            val sort = filters["sort"]?.firstOrNull()
                ?: ctx.param("sort_catalog")
                ?: "recently_updated"
            val catalog = seriesPage(ctx, catalogPath(sort, filters, q = null), PageKey.Start)
            return MangaPage(
                items = catalog.items.filter { it.title.contains(text, ignoreCase = true) },
                next = null,
            )
        }
        val sort = filters["sort"]?.firstOrNull() ?: DEFAULT_FILTER_SORT
        return seriesPage(ctx, catalogPath(sort, filters, q = text.takeIf { it.isNotBlank() }), page)
    }

    // ------------------------------------------------------------------ filtreler

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val selects = try {
            fetchBrowseSelects(ctx)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        val groups = selects.mapNotNull { select ->
            if (select.options.isEmpty()) return@mapNotNull null
            FilterGroup(
                id = select.name,
                name = select.label.ifBlank { select.name },
                type = FilterType.SELECT,
                options = select.options,
            )
        }
        return FilterSchema(groups = groups)
    }

    private suspend fun fetchBrowseSelects(ctx: EngineContext): List<BrowseSelect> {
        val base = ctx.baseUrl.trimEnd('/')
        val response = ctx.http.get(
            "$base/browse",
            headers = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Referer" to "$base/",
            ),
        )
        if (!response.ok) return emptyList()
        val doc = Jsoup.parse(response.body, response.url)
        return doc.select("form[data-browse-filter-form] select[name]").mapNotNull { select ->
            val name = select.attr("name").trim()
            if (name.isEmpty()) return@mapNotNull null
            val selectId = select.id()
            val label = if (selectId.isNotEmpty()) {
                doc.select("label[for]").firstOrNull { it.attr("for") == selectId }
                    ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            } ?: name
            val options = select.select("option").mapNotNull { option ->
                val value = option.attr("value").trim()
                if (value.isEmpty() || value == "novel") return@mapNotNull null
                val optionLabel = option.text().replace(COUNT_REGEX, "").trim().ifEmpty { value }
                FilterOption(value, optionLabel)
            }
            BrowseSelect(name = name, label = label, options = options)
        }
    }

    private fun collectFilters(filters: FilterState): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        for ((rawKey, values) in filters) {
            val key = rawKey.trim()
            if (key.isEmpty() || key.endsWith(":asc")) continue
            val selected = values.map { it.trim() }.filter { it.isNotEmpty() }
            if (selected.isNotEmpty()) out[key] = selected
        }
        return out
    }

    private fun catalogPath(sort: String, filters: Map<String, List<String>>, q: String?): String {
        val params = ArrayList<String>()
        params += "limit=$PAGE_SIZE"
        params += "sort=${encode(sort)}"
        if (!q.isNullOrBlank()) params += "q=${encode(q)}"
        for ((key, values) in filters) {
            if (key == "sort") continue
            for (value in values) params += "${encode(key)}=${encode(value)}"
        }
        return "/api/v1/catalog/series?${params.joinToString("&")}"
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class BrowseSelect(
        val name: String,
        val label: String,
        val options: List<FilterOption>,
    )

    private suspend fun seriesPage(ctx: EngineContext, path: String, page: PageKey): MangaPage {
        var url = ctx.baseUrl + path
        (page as? PageKey.Cursor)?.let { url += "&cursor=" + URLEncoder.encode(it.token, "UTF-8") }
        val root = getJson(ctx, url, "/browse")
        val data = root.obj("data") ?: throw ParseFailure(id, "list", "data yok")
        val series = data["series"] as? JsonArray ?: throw ParseFailure(id, "list", "data.series yok")
        val meta = root.obj("meta")
        val cursor = meta?.str("cursor")
        val hasMore = meta?.bool("has_more") == true
        val items = series.mapNotNull { element ->
            val s = element as? JsonObject ?: return@mapNotNull null
            if (s.str("content_type") == "novel") return@mapNotNull null
            val slug = s.str("slug") ?: return@mapNotNull null
            MangaSummary(
                url = "${ctx.baseUrl}/comics/$slug",
                title = s.str("title") ?: s.obj("seo")?.str("meta_title") ?: slug,
                coverUrl = mediaUrl(ctx, s.obj("cover_image")?.str("object_key")),
            )
        }
        return MangaPage(items, if (hasMore && !cursor.isNullOrBlank()) PageKey.Cursor(cursor) else null)
    }

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val slug = slugOf(ref.url)
        val root = getJson(ctx, "${ctx.baseUrl}/api/v1/catalog/series/$slug", "${ctx.baseUrl}/comics/$slug")
        val series = root.obj("data")?.obj("series")
            ?: throw ParseFailure(id, "details", "data.series yok")
        val creators = series["creators"] as? JsonArray
        val author = creators?.firstOrNull()?.let { (it as? JsonObject)?.str("name") }
        val genres = (series["genres"] as? JsonArray)
            ?.mapNotNull { g -> (g as? JsonObject)?.let { it.str("name") ?: it.str("slug") } }
            ?: emptyList()
        val alt = (series["alternative_titles"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()
        return MangaDetails(
            ref = MangaRef(url = "${ctx.baseUrl}/comics/$slug", nativeId = slug),
            title = series.str("title") ?: slug,
            coverUrl = mediaUrl(ctx, series.obj("cover_image")?.str("object_key")),
            description = series.str("description"),
            author = author,
            artist = null,
            status = statusOf(series.str("publication_status")),
            genres = genres,
            altTitles = alt,
        )
    }

    // ------------------------------------------------------------------ bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val slug = slugOf(ref.url)
        val all = fetchChapters(ctx, slug)
        // API eskiden yeniye döndürür, site yeniden eskiye gösterir.
        val ordered = all.asReversed()
        val start = (page as? PageKey.Offset)?.value ?: 0
        val slice = ordered.drop(start).take(CHAPTER_PAGE)
        val items = slice.mapNotNull { c ->
            val cSlug = c.str("slug") ?: return@mapNotNull null
            val path = c.str("canonical_path") ?: "/comics/$slug/chapters/$cSlug"
            ChapterRef(
                url = if (path.startsWith("http")) path else ctx.baseUrl + path,
                name = c.str("title") ?: cSlug,
                number = c.str("chapter_number")?.toDoubleOrNull(),
                manga = ref,
                nativeId = c.str("id"),
                uploadedAt = c.str("published_at")?.let { isoToEpoch(it) },
                locked = c.str("access_level") in setOf("locked", "premium"),
            )
        }
        val next = if (start + slice.size < ordered.size) PageKey.Offset(start + slice.size) else null
        return ChapterPage(items, next, total = ordered.size)
    }

    private suspend fun fetchChapters(ctx: EngineContext, slug: String): List<JsonObject> {
        val result = mutableListOf<JsonObject>()
        var cursor: String? = null
        do {
            var url = "${ctx.baseUrl}/api/v1/catalog/series/$slug/chapters?limit=$PAGE_SIZE"
            cursor?.let { url += "&cursor=" + URLEncoder.encode(it, "UTF-8") }
            val root = getJson(ctx, url, "${ctx.baseUrl}/comics/$slug")
            val chapters = root.obj("data")?.get("chapters") as? JsonArray
                ?: throw ParseFailure(id, "chapters", "data.chapters yok")
            chapters.forEach { (it as? JsonObject)?.let(result::add) }
            val meta = root.obj("meta")
            cursor = meta?.str("cursor")?.takeIf { meta.bool("has_more") == true }
        } while (!cursor.isNullOrBlank())
        return result
    }

    // ------------------------------------------------------------------ okuyucu

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val chapterId = chapter.nativeId ?: resolveChapterId(ctx, chapter)
            ?: throw ParseFailure(id, "pages", "bölüm UUID'si yok")
        val manifest = "${ctx.baseUrl}/api/v1/reader/chapters/$chapterId/manifest"
        val root = getJson(ctx, manifest, chapter.url)
        val assets = root.obj("data")?.obj("manifest")?.get("assets") as? JsonArray
            ?: throw ParseFailure(id, "pages", "data.manifest.assets yok")
        val variantName = ctx.param("asset_variant") ?: "reader_desktop"
        val pages = assets.mapNotNull { element ->
            val asset = element as? JsonObject ?: return@mapNotNull null
            val variants = asset.obj("variants") ?: return@mapNotNull null
            val variant = variants.obj("desktop") ?: variants.obj(variantName)
                ?: variants.obj("reader_desktop") ?: variants.obj("reader_mobile")
                ?: return@mapNotNull null
            val image = variant.str("image_url") ?: return@mapNotNull null
            val token = variant.str("delivery_token") ?: return@mapNotNull null
            val pageNumber = asset.str("page_number")?.toIntOrNull() ?: 0
            Triple(pageNumber, image, token)
        }.sortedBy { it.first }.distinctBy { it.first }

        if (pages.isEmpty()) throw ParseFailure(id, "pages", "manifest sayfa listesi boş")
        return pages.mapIndexed { index, (_, image, token) ->
            PageRef(
                index = index,
                url = if (image.startsWith("http")) image else ctx.baseUrl + image,
                decode = tr.pulsar.v3.core.ImageDecode.NONE,
                referer = chapter.url,
                headers = linkedMapOf(
                    ASSET_HEADER to token,
                    "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
                    "Origin" to ctx.baseUrl,
                ),
            )
        }
    }

    private suspend fun resolveChapterId(ctx: EngineContext, chapter: ChapterRef): String? {
        val slug = slugOf(chapter.manga.url)
        val chapterSlug = chapter.url.trimEnd('/').substringAfterLast('/')
        return fetchChapters(ctx, slug).firstOrNull { it.str("slug") == chapterSlug }?.str("id")
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers + buildMap {
            put("Referer", page.referer ?: ctx.baseUrl)
            put("Origin", ctx.baseUrl)
        },
        decode = page.decode,
        expectedMime = null,
    )

    // ------------------------------------------------------------------ yardımcılar

    private suspend fun getJson(ctx: EngineContext, url: String, referer: String): JsonObject {
        val response = ctx.http.get(
            url,
            headers = mapOf(
                "Accept" to "application/json",
                "Origin" to ctx.baseUrl,
                "Referer" to referer,
            ),
        )
        if (!response.ok) throw ParseFailure(id, "http", "HTTP ${response.status}: $url")
        return try {
            Json.parseToJsonElement(response.body) as? JsonObject
                ?: throw ParseFailure(id, "json", "kök nesne değil")
        } catch (e: ParseFailure) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "json", "JSON çözülemedi: $url")
        }
    }

    private fun mediaUrl(ctx: EngineContext, objectKey: String?): String? {
        if (objectKey.isNullOrBlank()) return null
        if (objectKey.startsWith("http")) return objectKey
        val base = ctx.param("media_base") ?: DEFAULT_MEDIA_BASE
        return base.trimEnd('/') + "/" + objectKey.trimStart('/')
    }

    private fun slugOf(url: String): String {
        val path = url.substringAfter("://", url).substringAfter('/', "")
        val parts = path.split('/').filter { it.isNotBlank() }
        return parts.getOrNull(1) ?: parts.firstOrNull() ?: url.trimEnd('/').substringAfterLast('/')
    }

    private fun statusOf(value: String?): PublicationStatus = when (value?.lowercase()) {
        "current", "ongoing", "publishing" -> PublicationStatus.ONGOING
        "completed", "finished" -> PublicationStatus.COMPLETED
        "hiatus", "on_hold" -> PublicationStatus.HIATUS
        "cancelled", "canceled", "dropped" -> PublicationStatus.CANCELLED
        else -> PublicationStatus.UNKNOWN
    }

    private fun isoToEpoch(value: String): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

    companion object {
        private const val ASSET_HEADER = "x-reader-asset-token"
        private const val PAGE_SIZE = "100"
        private const val MIN_SEARCH_QUERY = 2
        private const val CHAPTER_PAGE = 100
        private const val DEFAULT_MEDIA_BASE = "https://media.seitoon.com.tr/seitoon-media/"
        private const val DEFAULT_FILTER_SORT = "popular"
        private val COUNT_REGEX = Regex("""\s*\(\d+\)$""")
    }
}
