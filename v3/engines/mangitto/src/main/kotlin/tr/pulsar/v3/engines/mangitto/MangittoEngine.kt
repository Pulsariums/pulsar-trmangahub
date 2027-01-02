/**
 * MANGITTO — Nuxt/JSON motoru.
 *
 * Ölçülen uçlar (2026-12-06, curl; çerez yok, CF challenge yok):
 *   GET /api/manga/populer?skip=0&take=50 -> 200 {"mangas":[...],"total":1270}
 *   GET /api/manga/latest?skip=0&take=50  -> 200 {"chapters":[{"manga":{...}}],"total":103418}
 *   GET /api/manga/search?page=1&q=a      -> 200 {"hits":[...],"estimatedTotalHits":544}
 *        sayfa boyutu 42 (p1=42, p2=42)
 *   GET /api/manga/{slug}                 -> 200 detay (genres[].name, coverImage, status)
 *   GET /api/manga/{slug}/chapters?skip=0&take=50 -> 200 {"chapters":[{"chapter":0.01}],"total":393}
 *   GET /api/manga/{slug}/{chapter}       -> 200 {"cdn","uploads":[{"fansubId","fileLength"}]}
 *   Görsel: ${cdn}/manga/$slug/$chapter/$n-$fansubId.webp -> 200 image/webp
 */
package tr.pulsar.v3.engines.mangitto

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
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
import tr.pulsar.v3.core.NotFound
import tr.pulsar.v3.core.PageKey
import tr.pulsar.v3.core.PageRef
import tr.pulsar.v3.core.PagingMode
import tr.pulsar.v3.core.PagingPlan
import tr.pulsar.v3.core.ParseFailure
import tr.pulsar.v3.core.PublicationStatus
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.Unsupported
import java.net.URLEncoder

class MangittoEngine : SourceEngine {

    override val id: EngineId = "mangitto"

    override val capabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        // Tür listesi /api/genres'tan çekilir; ağ başarısızsa params fallback kullanılır.
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(),
        cloudflare = true,
    )

    override val paging = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ------------------------------------------------------------------ liste

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val current = pageNumber(page)
        val skip = (current - 1) * PAGE_SIZE
        return when (kind) {
            ListKind.POPULAR -> {
                val root = apiJson(
                    ctx,
                    "${ctx.baseUrl}/api/manga/populer?skip=$skip&take=$PAGE_SIZE",
                    "list",
                )
                val mangas = root.array("mangas", "list")
                val items = mangas.mapNotNull { summaryOf(ctx, it as? JsonObject ?: return@mapNotNull null) }
                MangaPage(items, nextPage(skip + mangas.size, root.int("total"), current), root.int("total"))
            }

            ListKind.LATEST -> {
                val root = apiJson(
                    ctx,
                    "${ctx.baseUrl}/api/manga/latest?skip=$skip&take=$PAGE_SIZE",
                    "list",
                )
                val chapters = root.array("chapters", "list")
                val seen = LinkedHashSet<String>()
                val items = chapters.mapNotNull { element ->
                    val manga = (element as? JsonObject)?.get("manga") as? JsonObject
                        ?: return@mapNotNull null
                    summaryOf(ctx, manga)
                }.filter { seen.add(it.url) }
                // Keiyoushi ile aynı devam kuralı: ham bölüm sayısı üzerinden.
                MangaPage(items, nextPage(skip + chapters.size, root.int("total"), current), root.int("total"))
            }

            ListKind.CATALOG -> throw Unsupported(id, "list:CATALOG")
        }
    }

    // ------------------------------------------------------------------ arama

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val text = query.text.trim()
        val filters = query.filters
        val hasFilters = filters.values.any { values -> values.any { it.isNotBlank() } }
        if (text.isBlank() && !hasFilters) return MangaPage(emptyList(), null)
        val current = pageNumber(page)
        // API, diyakritikli sorguda (ör. "ü") Meilisearch eşleşmesini kaybedip tüm
        // kataloğu 42'lik sayfalar hâlinde döndürüyor; ASCII katlama bunu önlüyor.
        val folded = fold(text)
        val queryParams = mutableListOf<String>()
        queryParams += "page=$current"
        queryParams += "q=${URLEncoder.encode(folded, "UTF-8")}"
        val genres = filters[FILTER_GENRES].orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (genres.isNotEmpty()) {
            queryParams += "genres=${URLEncoder.encode(genres.joinToString(","), "UTF-8")}"
        }
        if (flagChecked(filters, FILTER_ADULT)) queryParams += "isAdult=true"
        if (flagChecked(filters, FILTER_COMPLETED)) queryParams += "isFinished=true"
        filterValue(filters, FILTER_SCORE)?.let {
            queryParams += "meanScore=${URLEncoder.encode(it, "UTF-8")}"
        }
        filterValue(filters, FILTER_DATE)?.let {
            queryParams += "releaseDate=${URLEncoder.encode(it, "UTF-8")}"
        }
        val root = apiJson(
            ctx,
            "${ctx.baseUrl}/api/manga/search?${queryParams.joinToString("&")}",
            "search",
        )
        val hits = root.array("hits", "search")
        val tokens = folded.split(Regex("\\s+")).filter { it.length >= 3 }
        val items = hits.mapNotNull { element ->
            val document = (element as? JsonObject)?.get("document") as? JsonObject
                ?: return@mapNotNull null
            summaryOf(ctx, document)
        }.filter { item ->
            // Sorgu tokenlarından hiçbiri başlıkta yoksa alakasız kart sayılmaz.
            tokens.isEmpty() || tokens.any { fold(item.title).contains(it) }
        }
        val total = root.int("estimatedTotalHits")
        val next = if (total != null && current * SEARCH_PAGE_SIZE < total) {
            PageKey.Number(current + 1)
        } else {
            null
        }
        return MangaPage(items, next, total)
    }

    // ------------------------------------------------------------------ filtreler

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val paramGenres = genreOptionsFromParams(ctx)
        val genres = if (paramGenres.isNotEmpty()) {
            paramGenres
        } else {
            try {
                fetchGenres(ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }

        return FilterSchema(
            groups = buildList {
                if (genres.isNotEmpty()) {
                    add(
                        FilterGroup(
                            id = FILTER_GENRES,
                            name = "Manga Türü",
                            type = FilterType.CHECK,
                            options = genres,
                        ),
                    )
                }
                add(
                    FilterGroup(
                        id = FILTER_ADULT,
                        name = "Yetişkinlere yönelik içerik",
                        type = FilterType.CHECK,
                        options = listOf(FilterOption("1", "Yetişkinlere yönelik içerik")),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_COMPLETED,
                        name = "Tamamlanmış seri",
                        type = FilterType.CHECK,
                        options = listOf(FilterOption("1", "Tamamlanmış seri")),
                    ),
                )
                add(FilterGroup(id = FILTER_SCORE, name = "Minimum Puan (0-100)", type = FilterType.TEXT))
                add(FilterGroup(id = FILTER_DATE, name = "Minimum Çıkış Yılı (Örn: 2020)", type = FilterType.TEXT))
            },
        )
    }

    private suspend fun fetchGenres(ctx: EngineContext): List<FilterOption> {
        val response = ctx.http.get(
            "${ctx.baseUrl.trimEnd('/')}/api/genres",
            headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "${ctx.baseUrl}/",
            ),
        )
        if (!response.ok) return emptyList()
        val root = Json.parseToJsonElement(response.body)
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> root[FILTER_GENRES] as? JsonArray
            else -> null
        } ?: return emptyList()
        return array.mapNotNull { element ->
            val name = when (element) {
                is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                is JsonObject -> element.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            } ?: return@mapNotNull null
            FilterOption(name, name)
        }
    }

    private fun genreOptionsFromParams(ctx: EngineContext): List<FilterOption> {
        val raw = listOf("filters.genreOptions", "filters.genre_options", "genreOptions")
            .firstNotNullOfOrNull { key -> ctx.param(key)?.trim()?.takeIf { it.isNotEmpty() } }
            ?: return emptyList()
        return raw.split(',').mapNotNull { entry ->
            val parts = entry.split('|')
            val value = parts.getOrNull(0)?.trim().orEmpty()
            if (value.isEmpty()) return@mapNotNull null
            val label = parts.getOrNull(1)?.trim().orEmpty().ifEmpty { value }
            FilterOption(value, label)
        }
    }

    private fun filterValue(filters: FilterState, key: String): String? =
        filters[key]?.firstOrNull { it.isNotBlank() }?.trim()

    private fun flagChecked(filters: FilterState, key: String): Boolean =
        filters[key].orEmpty().any { value ->
            val v = value.trim()
            v.isNotEmpty() && v != "0" && !v.equals("false", ignoreCase = true)
        }

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val slug = slugOf(ref.url)
        val root = apiJson(ctx, "${ctx.baseUrl}/api/manga/$slug", "details")
        val title = root.str("title") ?: slug
        val altTitles = listOfNotNull(
            root.str("romaji"),
            root.str("english"),
            root.str("native"),
        ).filter { it.isNotBlank() && it != title }.distinct()
        return MangaDetails(
            ref = MangaRef(url = "${ctx.baseUrl}/manga/$slug", nativeId = slug),
            title = title,
            coverUrl = root.str("coverImage"),
            description = root.str("description"),
            author = null,
            artist = null,
            status = statusOf(root.str("status")),
            genres = (root["genres"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.str("name") }
                ?.filter { it.isNotBlank() }
                ?: emptyList(),
            altTitles = altTitles,
        )
    }

    // ------------------------------------------------------------------ bölümler

    /**
     * API bölümleri artan sırada verir; sıra olduğu gibi korunur.
     * `next`, ham bölüm sayısı ve `total` üzerinden hesaplanır.
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val slug = ref.nativeId?.takeIf { it.isNotBlank() } ?: slugOf(ref.url)
        val current = pageNumber(page)
        val skip = (current - 1) * PAGE_SIZE
        val root = apiJson(
            ctx,
            "${ctx.baseUrl}/api/manga/$slug/chapters?skip=$skip&take=$PAGE_SIZE&order=desc",
            "chapters",
        )
        val chapters = root.array("chapters", "chapters")
        val items = chapters.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val number = obj.double("chapter") ?: return@mapNotNull null
            val chapterSlug = formatNumber(number)
            ChapterRef(
                url = "${ctx.baseUrl}/manga/$slug/$chapterSlug",
                name = "Bölüm $chapterSlug",
                number = number,
                manga = ref,
                nativeId = chapterSlug,
            )
        }
        val total = root.int("total")
        val next = if (total != null && skip + chapters.size < total) {
            PageKey.Number(current + 1)
        } else {
            null
        }
        return ChapterPage(items, next, total = total)
    }

    // ------------------------------------------------------------------ sayfalar

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val mangaSlug = mangaSlugOfChapter(chapter.url)
            ?: chapter.manga.nativeId?.takeIf { it.isNotBlank() }
            ?: slugOf(chapter.manga.url)
        val chapterSlug = chapter.nativeId?.takeIf { it.isNotBlank() } ?: slugOf(chapter.url)
        val root = apiJson(
            ctx,
            "${ctx.baseUrl}/api/manga/$mangaSlug/$chapterSlug",
            "pages",
        )
        val cdn = root.str("cdn")?.trimEnd('/')
            ?: throw ParseFailure(id, "pages", "cdn yok")
        val uploads = root.array("uploads", "pages")
        val upload = uploads.firstOrNull() as? JsonObject
            ?: throw ParseFailure(id, "pages", "uploads boş")
        val fansubId = upload.str("fansubId")
            ?: throw ParseFailure(id, "pages", "fansubId yok")
        val fileLength = upload.int("fileLength")
            ?: throw ParseFailure(id, "pages", "fileLength yok")
        if (fileLength <= 0) throw ParseFailure(id, "pages", "fileLength=$fileLength")
        return (1..fileLength).map { pageNumber ->
            PageRef(
                index = pageNumber - 1,
                url = "$cdn/manga/$mangaSlug/$chapterSlug/$pageNumber-$fansubId.webp",
                decode = ImageDecode.NONE,
                referer = chapter.url,
            )
        }
    }

    // ------------------------------------------------------------------ görsel

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = emptyMap(),
        decode = page.decode,
    )

    // ------------------------------------------------------------------ yardımcılar

    private suspend fun apiJson(ctx: EngineContext, url: String, step: String): JsonObject {
        val response = ctx.http.get(
            url,
            headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "${ctx.baseUrl}/",
            ),
        )
        if (!response.ok) {
            when (response.status) {
                404 -> throw NotFound(id, url)
                403 -> throw Blocked(id, 403, BlockKind.CLOUDFLARE)
                else -> throw ParseFailure(id, step, "HTTP ${response.status}: $url")
            }
        }
        return try {
            Json.parseToJsonElement(response.body) as? JsonObject
                ?: throw ParseFailure(id, step, "kök nesne değil")
        } catch (e: ParseFailure) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, step, "JSON çözülemedi", e)
        }
    }

    private fun summaryOf(ctx: EngineContext, obj: JsonObject): MangaSummary? {
        val slug = obj.str("slug")?.takeIf { it.isNotBlank() } ?: return null
        return MangaSummary(
            url = "${ctx.baseUrl}/manga/$slug",
            title = obj.str("title")?.takeIf { it.isNotBlank() } ?: slug,
            coverUrl = obj.str("coverImage"),
        )
    }

    /** Türkçe diyakritikleri ASCII'ye indirir ("mühendis" -> "muhendis"). */
    private fun fold(text: String): String {
        val decomposed = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        val out = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            when {
                ch == 'ı' -> out.append('i')
                ch == 'İ' -> out.append('i')
                Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                else -> out.append(ch)
            }
        }
        return out.toString().lowercase()
    }

    private fun nextPage(skip: Int, total: Int?, current: Int): PageKey? =
        if (total != null && skip < total) PageKey.Number(current + 1) else null

    private fun pageNumber(page: PageKey): Int = when (page) {
        is PageKey.Number -> page.value
        is PageKey.Offset -> page.value + 1
        else -> 1
    }

    /** /manga/<slug>/<chapter> yolundan seri slug değerini çıkarır. */
    private fun mangaSlugOfChapter(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
            .substringAfter("://").substringAfter('/', "")
        val parts = path.split('/')
        val index = parts.indexOf("manga")
        return parts.getOrNull(index + 1)?.takeIf { it.isNotBlank() }
    }

    private fun slugOf(url: String): String {
        val withoutQuery = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return withoutQuery.substringAfterLast('/')
    }

    private fun formatNumber(n: Double): String =
        if (n == n.toLong().toDouble()) n.toLong().toString()
        else n.toString().trimEnd('0').trimEnd('.')

    private fun statusOf(raw: String?): PublicationStatus = when (raw?.uppercase()) {
        "FINISHED" -> PublicationStatus.COMPLETED
        "RELEASING" -> PublicationStatus.ONGOING
        "HIATUS" -> PublicationStatus.HIATUS
        "CANCELLED" -> PublicationStatus.CANCELLED
        else -> PublicationStatus.UNKNOWN
    }

    private fun JsonObject.array(key: String, step: String): JsonArray =
        this[key] as? JsonArray ?: throw ParseFailure(id, step, "$key yok")

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

    companion object {
        private const val PAGE_SIZE = 50
        private const val SEARCH_PAGE_SIZE = 42

        private const val FILTER_GENRES = "genres"
        private const val FILTER_ADULT = "adult"
        private const val FILTER_COMPLETED = "completed"
        private const val FILTER_SCORE = "score"
        private const val FILTER_DATE = "date"
    }
}
