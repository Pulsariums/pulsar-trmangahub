package tr.pulsar.v3.engines.generichtml

import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ContractViolation
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineId
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.HttpResponse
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
import tr.pulsar.v3.core.RateLimited
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.jsoup.nodes.Document as JsoupDocument

/**
 * Yapılandırılabilir HTML motoru — TR özel siteler için seçici tabanlı genel akış.
 *
 * Siteye özel hiçbir değer kodda taşınmaz; hepsi `EndpointConfig.params` içinden
 * `ctx.param` ile okunur. Motor durumsuzdur ve eşzamanlı çağrı alabilir.
 *
 * Tanınan parametreler (camelCase; snake_case veri anahtarları da kabul edilir):
 * - `listPath` (varsayılan `/`)
 * - `searchPath` (varsayılan `/?s={query}`; `{page}` destekler)
 * - `itemSelector` (zorunlu)
 * - `titleSelector` (varsayılan `a`)
 * - `coverSelector` (varsayılan `img`)
 * - `chapterSelector` (zorunlu)
 * - `readerSelector` (zorunlu)
 * - `paginationPattern` (isteğe bağlı, ör. `/page/{page}/`)
 * - `pageApiUrl` (isteğe bağlı; doluysa `readerSelector` yerine JSON API kullanılır)
 * - `pageApiIdPattern`, `pageApiItems`, `pageApiFieldUrl` (API modu yardımcıları)
 * - `readerJsonPattern` (isteğe bağlı; doluysa sayfa URL'leri HTML içindeki JSON'dan regex ile çıkarılır)
 *
 * Zorunlu seçici yoksa `ParseFailure` fırlatılır; varsayılan uydurulmaz.
 */
class GenericHtmlEngine : SourceEngine {

    override val id: EngineId = ID

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        filters = FilterLevel.NONE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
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

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val requested = pageNumber(page, "list:$kind")
        val listPath = param(ctx, "listPath", "list_path") ?: DEFAULT_LIST_PATH
        val pattern = param(ctx, "paginationPattern", "pagination_pattern")

        // Sayfalama deseni yoksa ikinci sayfa yoktur; istenirse boş sayfa döner.
        if (requested > 1 && pattern.isNullOrBlank()) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }
        val path = if (requested <= 1) {
            listPath
        } else {
            pattern!!.replace(PAGE_TOKEN, requested.toString())
        }
        val url = resolve(ctx, path)
        val selector = requireSelector(ctx, "itemSelector", "item_selector")
        val document = fetch(ctx, url, "list:$kind")
        val items = document.select(selector)
            .mapNotNull { toSummary(it, ctx) }
            .distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "list:$kind", "seçici boş: $selector")

        return MangaPage(
            items = items,
            next = if (pattern.isNullOrBlank()) null else PageKey.Number(requested + 1),
            total = items.size,
        )
    }

    private fun toSummary(item: Element, ctx: EngineContext): MangaSummary? {
        val titleElement = item.selectFirst(param(ctx, "titleSelector", "title_selector") ?: DEFAULT_TITLE_SELECTOR)
            ?: return null
        val title = titleElement.text().trim().takeIf { it.isNotEmpty() }
            ?: titleElement.attr("alt").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val href = item.selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: item.attr("href").takeIf { it.isNotBlank() }
            ?: return null
        val url = absoluteOrNull(href, ctx) ?: return null

        val coverElement = item.selectFirst(param(ctx, "coverSelector", "cover_selector") ?: DEFAULT_COVER_SELECTOR)
        val cover = coverElement?.let { element ->
            val raw = element.attr("data-src")
                .ifBlank { element.attr("src") }
                .ifBlank {
                    // `srcset` (HTML'de `srcSet` de olabilir; jsoup küçük harfe indirir):
                    // ilk aday URL alınır — "url 480w, url 800w" biçiminin başı.
                    element.attr("srcset").split(',').firstOrNull()
                        ?.trim()?.substringBefore(' ')?.trim().orEmpty()
                }
            absoluteOrNull(raw, ctx)
        }
        return MangaSummary(url = url, title = title, coverUrl = cover)
    }

    // ============================== Arama ==============================

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        val searchPath = param(ctx, "searchPath", "search_path") ?: DEFAULT_SEARCH_PATH
        val hasPageToken = searchPath.contains(PAGE_TOKEN)
        if (requested > 1 && !hasPageToken) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }
        val encoded = URLEncoder.encode(query.text, StandardCharsets.UTF_8).replace("+", "%20")
        val replaced = searchPath.replace(QUERY_TOKEN, encoded)
        val path = if (hasPageToken) replaced.replace(PAGE_TOKEN, requested.toString()) else replaced
        val url = resolve(ctx, path)
        val selector = requireSelector(ctx, "itemSelector", "item_selector")
        val document = fetch(ctx, url, "search")
        val items = document.select(selector)
            .mapNotNull { toSummary(it, ctx) }
            .distinctBy { it.url }
        // Arama sonucunun boş olması geçerli bir sonuçtur (eşleşme yok); hata değildir.
        return MangaPage(
            items = items,
            next = if (hasPageToken) PageKey.Number(requested + 1) else null,
            total = items.size,
        )
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(emptyList())

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = absolute(ref.url, ctx)
        val document = fetch(ctx, url, "details")
        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "başlık yok (h1 / og:title)")

        val cover = document.selectFirst("meta[property=og:image]")
            ?.attr("content")
            ?.let { absoluteOrNull(it, ctx) }
        val description = document.selectFirst("meta[name=description]")
            ?.attr("content")
            ?.trim()
            ?.ifBlank { null }

        return MangaDetails(
            ref = MangaRef(url = url),
            title = title,
            coverUrl = cover,
            description = description,
            author = null,
            artist = null,
            status = PublicationStatus.UNKNOWN,
        )
    }

    // ============================== Bölümler ==============================

    /**
     * Bölüm listesi tek sayfadır; `paginationPattern` yalnız manga listesi içindir.
     * Sayfa 2 istenirse boş sayfa döner (yeniden istek atılmaz).
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        if (requested > 1) return ChapterPage(items = emptyList(), next = null, total = 0)

        val url = absolute(ref.url, ctx)
        val selector = requireSelector(ctx, "chapterSelector", "chapter_selector")
        val document = fetch(ctx, url, "chapters")
        val items = document.select(selector).mapNotNull { element ->
            val href = element.selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
                ?: element.attr("href").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val chapterUrl = absoluteOrNull(href, ctx) ?: return@mapNotNull null
            val name = element.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            ChapterRef(
                url = chapterUrl,
                name = name,
                number = chapterNumber(name),
                manga = ref,
                locked = false,
            )
        }.distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "chapters", "seçici boş: $selector")
        return ChapterPage(items = items, next = null, total = items.size)
    }

    // ============================== Sayfalar ==============================

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val apiTemplate = param(ctx, "pageApiUrl", "page_api_url")
        if (apiTemplate != null) return pagesFromApi(ctx, chapter, apiTemplate)

        val jsonPattern = param(ctx, "readerJsonPattern", "reader_json_pattern")
        if (jsonPattern != null) return pagesFromHtmlJson(ctx, chapter, jsonPattern)

        val selector = requireSelector(ctx, "readerSelector", "reader_selector")
        val url = absolute(chapter.url, ctx)
        val document = fetch(ctx, url, "pages")
        val urls = document.select(selector).mapNotNull { element ->
            val raw = element.attr("data-src").ifBlank { element.attr("src") }
            absoluteOrNull(raw, ctx)
        }.distinct()
        if (urls.isEmpty()) throw ParseFailure(id, "pages", "seçici boş: $selector")
        return urls.mapIndexed { index, pageUrl ->
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = url,
            )
        }
    }

    /**
     * Sayfa URL'lerini bölüm HTML'ine gömülü JSON'dan regex ile çıkarır.
     * `readerJsonPattern` ilk grubu URL olmalıdır. HTML'deki kaçışlı tırnaklar
     * (`\"`) düz tırnağa çevrilerek ikinci kez denenir.
     */
    private suspend fun pagesFromHtmlJson(
        ctx: EngineContext,
        chapter: ChapterRef,
        pattern: String,
    ): List<PageRef> {
        val chapterUrl = absolute(chapter.url, ctx)
        val response = ctx.http.get(chapterUrl)
        ensureOk(response, "pages")
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "geçersiz readerJsonPattern")
        }
        val decoded = response.body
            .replace("\\\"", "\"")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
        val texts = listOf(response.body, decoded)
        val urls = texts.asSequence()
            .flatMap { text ->
                regex.findAll(text).mapNotNull { match ->
                    match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                }
            }
            .mapNotNull { absoluteOrNull(it, ctx) }
            .distinct()
            .toList()
        if (urls.isEmpty()) throw ParseFailure(id, "pages", "readerJsonPattern eşleşmedi")
        return urls.mapIndexed { index, pageUrl ->
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = chapterUrl,
            )
        }
    }

    /**
     * Sayfa listesini JSON API'sinden okur. `pageApiUrl` şablonundaki `{1}` ve
     * `{2}` yer tutucuları `pageApiIdPattern` regex'inin ilk iki grubuyla
     * doldurulur. Dizi yolu `pageApiItems` (varsayılan `data.pages`), görsel
     * alanı `pageApiFieldUrl` (varsayılan `image_url`) ile belirtilir.
     */
    private suspend fun pagesFromApi(
        ctx: EngineContext,
        chapter: ChapterRef,
        template: String,
    ): List<PageRef> {
        val pattern = param(ctx, "pageApiIdPattern", "page_api_id_pattern")
            ?: throw ParseFailure(id, "pages", "pageApiUrl için pageApiIdPattern yok")
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "geçersiz pageApiIdPattern: $pattern")
        }
        val chapterUrl = absolute(chapter.url, ctx)
        val path = try {
            URI(chapterUrl).path
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: throw ParseFailure(id, "pages", "bölüm yolu okunamadı: $chapterUrl")
        val match = regex.find(path)
            ?: throw ParseFailure(id, "pages", "pageApiIdPattern eşleşmedi: $path")
        if (match.groupValues.size < 3) {
            throw ParseFailure(id, "pages", "pageApiIdPattern en az 2 grup içermeli")
        }
        val apiUrl = template
            .replace("{1}", match.groupValues[1])
            .replace("{2}", match.groupValues[2])
        val response = ctx.http.get(apiUrl)
        ensureOk(response, "pages")
        val root = try {
            Json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "API JSON çözülemedi")
        }
        val itemsPath = param(ctx, "pageApiItems", "page_api_items") ?: DEFAULT_PAGE_API_ITEMS
        val field = param(ctx, "pageApiFieldUrl", "page_api_field_url") ?: DEFAULT_PAGE_API_FIELD
        val array = jsonArrayAt(root, itemsPath)
            ?: throw ParseFailure(id, "pages", "API yolunda dizi yok: $itemsPath")
        val urls = array.mapNotNull { element ->
            val value = (element as? JsonObject)?.get(field)?.jsonPrimitive?.contentOrNull
            value?.let { absoluteOrNull(it, ctx) }
        }.distinct()
        if (urls.isEmpty()) {
            throw ParseFailure(id, "pages", "API görsel listesi boş: $itemsPath.$field")
        }
        return urls.mapIndexed { index, pageUrl ->
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = chapterUrl,
            )
        }
    }

    /** `a.b.c` yolunu JSON ağacında gezer; dizi yoksa `null`. */
    private fun jsonArrayAt(root: JsonElement, path: String): JsonArray? {
        var current: JsonElement = root
        for (segment in path.split('.')) {
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current as? JsonArray
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers + (page.referer?.let { mapOf("Referer" to it) } ?: emptyMap()),
        decode = page.decode,
        expectedMime = null,
    )

    // ============================== Ağ / URL ==============================

    private suspend fun fetch(ctx: EngineContext, url: String, step: String): JsoupDocument {
        val response = ctx.http.get(url)
        ensureOk(response, step)
        return Jsoup.parse(response.body, response.url)
    }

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

    /** Göreli URL'yi `URI(baseUrl).resolve(href)` ile çözer; çözülemezse `null`. */
    private fun absoluteOrNull(raw: String, ctx: EngineContext): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) {
            return null
        }
        return try {
            val uri = URI(value)
            if (uri.isAbsolute) uri.toString() else URI(ctx.baseUrl).resolve(uri).toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun absolute(raw: String, ctx: EngineContext): String =
        absoluteOrNull(raw, ctx) ?: throw ParseFailure(id, "url", "geçersiz URL: $raw")

    private fun resolve(ctx: EngineContext, path: String): String =
        absoluteOrNull(path, ctx) ?: throw ParseFailure(id, "url", "geçersiz yol: $path")

    // ============================== Parametre / yardımcılar ==============================

    /** camelCase anahtar öncelikli; veri satırındaki snake_case anahtar yedek olarak okunur. */
    private fun param(ctx: EngineContext, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            ctx.param(key)?.trim()?.takeIf { it.isNotEmpty() }
        }

    private fun requireSelector(ctx: EngineContext, vararg keys: String): String =
        param(ctx, *keys)
            ?: throw ParseFailure(
                id,
                "param:${keys.first()}",
                "zorunlu seçici parametresi yok",
            )

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")

        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    /** Başlıktaki son sayı; "Vol.2 Chapter 12" gibi öneklerde bölüm numarasını verir. */
    private fun chapterNumber(name: String): Double? =
        CHAPTER_NUMBER_REGEX.findAll(name).lastOrNull()
            ?.groupValues?.get(1)
            ?.toDoubleOrNull()

    companion object {
        const val ID: String = "generic-html"

        private const val DEFAULT_LIST_PATH = "/"
        private const val DEFAULT_SEARCH_PATH = "/?s={query}"
        private const val DEFAULT_TITLE_SELECTOR = "a"
        private const val DEFAULT_COVER_SELECTOR = "img"
        private const val PAGE_TOKEN = "{page}"
        private const val QUERY_TOKEN = "{query}"
        private const val DEFAULT_PAGE_API_ITEMS = "data.pages"
        private const val DEFAULT_PAGE_API_FIELD = "image_url"
        private val CHAPTER_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")
    }
}
