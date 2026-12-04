package tr.pulsar.v3.engines.mangareader

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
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
import tr.pulsar.v3.core.Unsupported
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.jsoup.nodes.Document as JsoupDocument

/**
 * MangaReader motoru — `manga_list-sbs` / `#ani_detail` şablonlu siteler.
 *
 * Davranış kaynağı:
 * `.work/v3/keiyoushi-source/lib-multisrc/mangareader/src/eu/kanade/tachiyomi/multisrc/mangareader/MangaReader.kt`
 * (HEAD 5582de79). Keiyoushi kodu kopyalanmadı; akış, seçiciler ve URL kuralları yeniden
 * yazıldı.
 *
 * Upstream ile ölçülen farklar (görev metnindeki iki seçici dosyada YOK):
 * - Bölümler: upstream `#en-chapters > li.chapter-item` kullanır (görev metni
 *   `#chapterlist ul li a` diyor). Motor önce upstream seçicisini, sonra görevdeki
 *   `#chapterlist` ailesini dener; seçici `params.chapterItemSelector` ile ezilebilir.
 * - Okuyucu: upstream AJAX `ajax/image/list/<id>?mode=vertical` + `.container-reader-chapter
 *   > div > img` kullanır (görev metni `#chapter-content img` diyor). Motor önce AJAX'ı
 *   dener, boşsa `#chapter-content` ve `.container-reader-chapter` seçicilerine düşer.
 * - Filtre URL'i: upstream `/filter/` (sondaki eğik çizgi), burada görev metnine uyularak
 *   `/filter?` kullanılır.
 *
 * Sayfalama: PAGE; devam kuralı `ul.pagination > li.active + li` varlığı (upstream).
 * Tüm `url` alanları mutlaktır; göreli href'ler `URI(baseUrl).resolve(href)` ile çözülür.
 */
class MangaReaderEngine : SourceEngine {

    override val id: EngineId = "mangareader"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        // Upstream SortFilter sunar; V3 veri satırlarında filtre durumu yok (görev: NONE).
        filters = FilterLevel.NONE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        // Okuyucu görselleri bölüm sayfasına Referer ister (upstream getImageRequest).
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
        val sort = when (kind) {
            ListKind.POPULAR -> param(ctx, "sortPopular", SORT_POPULAR)
            ListKind.LATEST -> param(ctx, "sortLatest", SORT_LATEST)
            // MangaReader'ın ayrı katalog akışı yok.
            ListKind.CATALOG -> throw Unsupported(id, "list:catalog")
        }
        return parseListPage(ctx, filterUrl(ctx, requested, sort), requested, "list:$kind")
    }

    // ============================== Arama ==============================

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        val url = if (query.text.isBlank()) {
            // Upstream: boş sorgu `/filter/` + varsayılan sıralama (filtreler NONE).
            filterUrl(ctx, requested, param(ctx, "sortPopular", SORT_POPULAR))
        } else {
            searchUrl(ctx, requested, query.text)
        }
        return parseListPage(ctx, url, requested, "search")
    }

    /**
     * `$base/search?keyword=<q>&page=<n>` (upstream `searchPathSegment` + `searchKeyword`).
     */
    private fun searchUrl(ctx: EngineContext, page: Int, query: String): String {
        val base = ctx.baseUrl.trimEnd('/')
        val path = param(ctx, "searchPath", "search")
        val keyword = param(ctx, "searchKeyword", "keyword")
        val pageParam = param(ctx, "pageParam", "page")
        return buildString {
            append(base)
            append('/')
            append(path.trim('/'))
            append('?')
            append(enc(keyword))
            append('=')
            append(enc(query.trim()))
            append('&')
            append(enc(pageParam))
            append('=')
            append(page)
        }
    }

    /**
     * Boş sorgu: `$base/filter?<sort>=<most-viewed|latest-updated>&page=<n>`.
     * Upstream `/filter/` + `sort` parametresi; parametre adı `sortParam` ile ezilebilir.
     */
    private fun filterUrl(ctx: EngineContext, page: Int, sort: String): String {
        val base = ctx.baseUrl.trimEnd('/')
        val path = param(ctx, "filterPath", "filter")
        val sortParam = param(ctx, "sortParam", "sort")
        val pageParam = param(ctx, "pageParam", "page")
        return buildString {
            append(base)
            append('/')
            append(path.trim('/'))
            append('?')
            append(enc(sortParam))
            append('=')
            append(enc(sort))
            append('&')
            append(enc(pageParam))
            append('=')
            append(page)
        }
    }

    private suspend fun parseListPage(
        ctx: EngineContext,
        url: String,
        requested: Int,
        step: String,
    ): MangaPage {
        val document = getDocument(ctx, url, step)
        val selector = param(ctx, "listSelector", LIST_SELECTOR)
        val items = document.select(selector).mapNotNull { toSummary(it, ctx) }
        val nextSelector = param(ctx, "nextPageSelector", NEXT_PAGE_SELECTOR)
        val hasNext = document.selectFirst(nextSelector) != null
        return MangaPage(
            items = items,
            next = if (hasNext) PageKey.Number(requested + 1) else null,
            total = null,
        )
    }

    /**
     * Kart: `a` href, `img` alt = başlık, `img` data-src/src = kapak.
     * `.manga-poster` bazı sitelerde `<a>`nın kendisidir; iki biçim de desteklenir.
     */
    private fun toSummary(element: Element, ctx: EngineContext): MangaSummary? {
        val anchor = element.takeIf { it.tagName().equals("a", ignoreCase = true) && it.hasAttr("href") }
            ?: element.selectFirst("a[href]")
            ?: return null
        val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
        val url = resolveOrNull(href, ctx.baseUrl) ?: return null
        val image = anchor.selectFirst("img") ?: element.selectFirst("img")
        val title = image?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: anchor.text().trim().takeIf { it.isNotEmpty() }
            ?: return null
        return MangaSummary(url = url, title = title, coverUrl = image?.let { imageUrl(it, ctx) })
    }

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = absolute(ref.url, ctx).substringBefore('#')
        val document = getDocument(ctx, url, "details")
        val rootSelector = param(ctx, "detailsSelector", "#ani_detail")
        val root = document.selectFirst(rootSelector)
            ?: throw ParseFailure(id, "details", "detay kapsayıcısı yok: $rootSelector")

        val titleSelector = param(ctx, "titleSelector", ".manga-name")
        val title = root.selectFirst(titleSelector)?.let { ownTextOrText(it) }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "başlık yok")

        val cover = root.selectFirst(param(ctx, "coverSelector", "img"))
            ?.let { imageUrl(it, ctx) }

        val genres = root.select(param(ctx, "genresSelector", ".genres > a"))
            .map { ownTextOrText(it) }
            .filter { it.isNotEmpty() }
            .distinct()

        val description = root.selectFirst(param(ctx, "descriptionSelector", ".description"))
            ?.let { ownTextOrText(it) }
            ?.takeIf { it.isNotEmpty() }

        val altTitles = root.selectFirst(param(ctx, "altTitleSelector", ".manga-name-or"))
            ?.let { ownTextOrText(it) }
            ?.takeIf { it.isNotEmpty() && !it.equals(title, ignoreCase = true) }
            ?.let { listOf(it) }
            .orEmpty()

        var author: String? = null
        var artist: String? = null
        var status: PublicationStatus = PublicationStatus.UNKNOWN

        val infoSelector = param(ctx, "infoItemSelector", ".anisc-info > .item")
        val headSelector = param(ctx, "infoHeadSelector", ".item-head")
        root.select(infoSelector).forEach { item ->
            val head = item.selectFirst(headSelector)
                ?.text()?.trim()?.trimEnd(':')?.lowercase(Locale.ROOT)
                .orEmpty()
            when {
                matchesAny(head, AUTHOR_HEADS) -> {
                    val (authors, artists) = readAuthorItem(item)
                    if (authors != null) author = author ?: authors
                    if (artists != null) artist = artist ?: artists
                }

                matchesAny(head, ARTIST_HEADS) -> {
                    if (artist == null) artist = readValue(item)
                }

                matchesAny(head, STATUS_HEADS) -> {
                    if (status == PublicationStatus.UNKNOWN) {
                        status = parseStatus(readValue(item))
                    }
                }
            }
        }

        return MangaDetails(
            ref = MangaRef(url = url, nativeId = ref.nativeId),
            title = title,
            coverUrl = cover,
            description = description,
            author = author,
            artist = artist,
            status = status,
            genres = genres,
            altTitles = altTitles,
        )
    }

    /**
     * Upstream `parseAuthorsTo`: birden çok `a`; `(Art)` işaretli olanlar artist sayılır.
     * Tek `a` varsa yalnız author döner.
     */
    private fun readAuthorItem(item: Element): Pair<String?, String?> {
        val anchors = item.select("a")
        if (anchors.isEmpty()) return readValue(item) to null

        val authors = ArrayList<String>(anchors.size)
        val artists = ArrayList<String>(anchors.size)
        anchors.forEach { anchor ->
            val name = anchor.ownText().replace(",", "").trim()
            if (name.isEmpty()) return@forEach
            val sibling = anchor.nextSibling() as? TextNode
            val suffix = sibling?.wholeText.orEmpty()
            if (suffix.contains("(Art)", ignoreCase = true) ||
                suffix.contains("çizer", ignoreCase = true)
            ) {
                artists += name
            } else {
                authors += name
            }
        }
        return authors.joinToString(", ").ifBlank { null } to
            artists.joinToString(", ").ifBlank { null }
    }

    /** `.item` değeri: upstream status için `.name`, yoksa öğenin kendi metni. */
    private fun readValue(item: Element): String? =
        item.selectFirst(".name")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: item.selectFirst(".item-value")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: item.text()?.trim()?.takeIf { it.isNotEmpty() }

    // ============================== Bölümler ==============================

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        // Upstream bölüm listesini manga sayfasının tamamından tek seferde okur.
        if (requested > 1) return ChapterPage(items = emptyList(), next = null)

        val url = absolute(ref.url, ctx).substringBefore('#')
        val document = getDocument(ctx, url, "chapters")
        val items = chapterItems(ctx, document)
            .mapNotNull { toChapter(it, ref, ctx) }
        return ChapterPage(items = items, next = null, total = items.size)
    }

    /**
     * Seçici önceliği: `params.chapterItemSelector` → upstream `#en-chapters > li.chapter-item`
     * → görev metnindeki `#chapterlist` ailesi. Ölçülen ilk eşleşme kullanılır.
     */
    private fun chapterItems(ctx: EngineContext, document: JsoupDocument): List<Element> {
        val custom = ctx.param("chapterItemSelector")?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) return document.select(custom)
        CHAPTER_ITEM_SELECTORS.forEach { selector ->
            val found = document.select(selector)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    private fun toChapter(element: Element, ref: MangaRef, ctx: EngineContext): ChapterRef? {
        val anchor = element.takeIf { it.tagName().equals("a", ignoreCase = true) && it.hasAttr("href") }
            ?: element.selectFirst("a[href]")
            ?: return null
        val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
        val url = resolveOrNull(href, ctx.baseUrl) ?: return null

        // Upstream `#en-chapters`: her satırın `data-id`si okuyucu AJAX kimliğidir ve
        // URL'nin fragment'ına eklenir (`href#id`).
        val dataId = element.attr("data-id").trim()
            .ifBlank { anchor.attr("data-id").trim() }
        val chapterUrl = if (dataId.isNotEmpty() && !url.contains('#')) "$url#$dataId" else url

        val name = listOf(".chapter-name", ".name", ".chapter-title", ".chapternum")
            .firstNotNullOfOrNull { selector ->
                element.selectFirst(selector)?.text()?.trim()?.takeIf { it.isNotEmpty() }
            }
            ?: anchor.text().trim().takeIf { it.isNotEmpty() }
            ?: return null

        val numberText = listOf(".chapter-number", ".chapternum")
            .firstNotNullOfOrNull { selector ->
                element.selectFirst(selector)?.text()?.trim()?.takeIf { it.isNotEmpty() }
            }
        val number = parseNumber(numberText) ?: chapterNumber(name)

        val dateElement = element.selectFirst(".chapter-date, .chapterdate, .date, time")
        val dateRaw = dateElement?.attr("datetime")?.trim()?.takeIf { it.isNotEmpty() }
            ?: dateElement?.text()?.trim()?.takeIf { it.isNotEmpty() }

        return ChapterRef(
            url = chapterUrl,
            name = name,
            number = number,
            manga = ref,
            nativeId = dataId.ifBlank { null },
            uploadedAt = parseDateMs(dateRaw),
            locked = false,
        )
    }

    // ============================== Sayfalar ==============================

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val chapterUrl = absolute(chapter.url, ctx)
        val referer = chapterUrl.substringBefore('#')
        val document = getDocument(ctx, referer, "pages")

        val fragmentId = chapterUrl.substringAfter('#', "").trim().takeIf { it.isNotEmpty() }
        val readingIdSelector = param(ctx, "readingIdSelector", "div[data-reading-id]")
        val readingId = document.selectFirst(readingIdSelector)
            ?.attr("data-reading-id")?.trim()?.takeIf { it.isNotEmpty() }
        val chapterId = fragmentId ?: readingId

        var images = if (!chapterId.isNullOrBlank()) ajaxImages(ctx, chapterId, referer) else emptyList()
        if (images.isEmpty()) images = documentImages(ctx, document)
        if (images.isEmpty()) {
            throw ParseFailure(id, "pages", "sayfa görseli yok: $referer")
        }
        return images.mapIndexed { index, imageUrl ->
            PageRef(
                index = index,
                url = imageUrl,
                decode = ImageDecode.NONE,
                referer = referer,
            )
        }
    }

    /**
     * Upstream `getPageList`: `$base/ajax/image/list/<id>?mode=vertical` JSON döner,
     * `html` alanı Jsoup ile ayrıştırılır. AJAX yoksa/boşsa `null` yerine boş liste.
     */
    private suspend fun ajaxImages(
        ctx: EngineContext,
        chapterId: String,
        referer: String,
    ): List<String> {
        val base = ctx.baseUrl.trimEnd('/')
        val path = param(ctx, "ajaxPath", "/ajax/image/list/").let { value ->
            if (value.startsWith("/")) value else "/$value"
        }
        val url = "$base${path.trimEnd('/')}/${encPath(chapterId)}?mode=vertical"
        val headers = mapOf(
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to referer,
        )
        val response = ctx.http.get(url, headers)
        if (!response.ok) return emptyList()

        val html = try {
            val root = JSON.parseToJsonElement(response.body).jsonObject
            (root["html"] as? JsonPrimitive)?.contentOrNull
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val document = Jsoup.parseBodyFragment(html, ctx.baseUrl)
        val selector = param(ctx, "ajaxImageSelector", ".container-reader-chapter > div > img")
        val selected = document.select(selector).mapNotNull { imageUrl(it, ctx) }
        if (selected.isNotEmpty()) return selected

        // Bazı siteler aynı JSON'u farklı bir sarmalayıcıyla döner.
        return document.select("img").mapNotNull { imageUrl(it, ctx) }
    }

    /**
     * AJAX'sız okuyucular: görev metnindeki `#chapter-content img`, ardından upstream
     * `.container-reader-chapter` ve ölçülmüş `#readerarea` seçicileri denenir.
     */
    private fun documentImages(ctx: EngineContext, document: JsoupDocument): List<String> {
        val selectors = listOf(
            param(ctx, "pageListSelector", "#chapter-content img"),
            "#chapter-content img",
            ".container-reader-chapter > div > img",
            ".container-reader-chapter img",
            "div#readerarea img",
            "#readerarea img",
        ).distinct()
        selectors.forEach { selector ->
            val images = document.select(selector).mapNotNull { imageUrl(it, ctx) }
            if (images.isNotEmpty()) return images
        }
        return emptyList()
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest {
        val headers = LinkedHashMap(page.headers)
        page.referer?.takeIf { it.isNotBlank() }?.let { referer ->
            if (headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                headers["Referer"] = referer
            }
        }
        return ImageRequest(
            url = page.url,
            headers = headers,
            decode = page.decode,
            expectedMime = null,
        )
    }

    // ============================== Yardımcılar ==============================

    private suspend fun getDocument(ctx: EngineContext, url: String, step: String): JsoupDocument {
        val response = ctx.http.get(url)
        ensureOk(response, step)
        return Jsoup.parse(response.body, response.url)
    }

    /** Öznitelik sırası upstream `imgAttr()`: data-lazy-src, data-src, data-url, src. */
    private fun imageUrl(image: Element, ctx: EngineContext): String? {
        IMAGE_ATTRS.forEach { attribute ->
            val raw = image.absUrl(attribute).ifBlank { image.attr(attribute) }.trim()
            if (raw.isEmpty() || raw.startsWith("data:") || raw.startsWith("javascript:")) {
                return@forEach
            }
            return resolveOrNull(raw, ctx.baseUrl)
        }
        return null
    }

    private fun ownTextOrText(element: Element): String =
        element.ownText().trim().ifEmpty { element.text().trim() }

    private fun parseStatus(raw: String?): PublicationStatus {
        val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (value.isEmpty()) return PublicationStatus.UNKNOWN
        return when {
            STATUS_CANCELLED.any { value.contains(it) } -> PublicationStatus.CANCELLED
            STATUS_HIATUS.any { value.contains(it) } -> PublicationStatus.HIATUS
            STATUS_COMPLETED.any { value.contains(it) } -> PublicationStatus.COMPLETED
            STATUS_ONGOING.any { value.contains(it) } -> PublicationStatus.ONGOING
            else -> PublicationStatus.UNKNOWN
        }
    }

    private fun matchesAny(value: String, needles: List<String>): Boolean =
        value.isNotEmpty() && needles.any { value.contains(it) }

    private fun parseNumber(raw: String?): Double? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.replace(',', '.').toDoubleOrNull()?.let { return it }
        return chapterNumber(value)
    }

    private fun chapterNumber(title: String): Double? =
        CHAPTER_NUMBER_REGEX.findAll(title).lastOrNull()
            ?.groupValues?.get(1)
            ?.replace(',', '.')
            ?.toDoubleOrNull()

    private fun parseDateMs(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        try {
            return Instant.parse(value).toEpochMilli()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // sıradaki biçimler
        }
        try {
            return OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // sıradaki biçimler
        }
        DATE_TIME_FORMATS.forEach { formatter ->
            try {
                return LocalDateTime.parse(value, formatter)
                    .toInstant(ZoneOffset.UTC)
                    .toEpochMilli()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // sıradaki biçim
            }
        }
        DATE_FORMATS.forEach { formatter ->
            try {
                return LocalDate.parse(value, formatter)
                    .atStartOfDay()
                    .toInstant(ZoneOffset.UTC)
                    .toEpochMilli()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // sıradaki biçim
            }
        }
        return null
    }

    private fun resolveOrNull(raw: String, baseUrl: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) {
            return null
        }
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        if (value.startsWith("//")) return "https:$value"
        val base = baseUrl.trimEnd('/') + "/"
        return try {
            URI(base).resolve(value).toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            base + value.trimStart('/')
        }
    }

    private fun absolute(raw: String, ctx: EngineContext): String =
        resolveOrNull(raw, ctx.baseUrl) ?: throw ParseFailure(id, "url", "geçersiz URL: $raw")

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

    private fun param(ctx: EngineContext, key: String, default: String): String =
        ctx.param(key)?.trim()?.takeIf { it.isNotEmpty() } ?: default

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")

        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun encPath(value: String): String =
        value.split('/').joinToString("/") { enc(it) }

    private companion object {
        const val LIST_SELECTOR = ".manga_list-sbs .manga-poster"
        const val NEXT_PAGE_SELECTOR = "ul.pagination > li.active + li"
        const val SORT_POPULAR = "most-viewed"
        const val SORT_LATEST = "latest-updated"

        val CHAPTER_ITEM_SELECTORS = listOf(
            "#en-chapters > li.chapter-item",
            "#chapterlist ul li",
            "#chapterlist > ul > li",
        )

        val IMAGE_ATTRS = listOf("data-lazy-src", "data-src", "data-url", "src")

        val AUTHOR_HEADS = listOf("author", "authors", "yazar", "yazarlar", "mangaka", "senarist")
        val ARTIST_HEADS = listOf("artist", "artists", "çizer", "cizer")
        val STATUS_HEADS = listOf(
            "status",
            "durum",
            "statü",
            "statu",
            "statut",
            "estado",
            "stato",
            "estatus",
        )

        val STATUS_ONGOING = listOf(
            "ongoing",
            "publishing",
            "releasing",
            "devam ediyor",
            "devam ediyor",
            "güncel",
            "guncel",
            "en curso",
            "en cours",
            "em lançamento",
            "em andamento",
            "ativo",
            "lançando",
            "مستمر",
        )
        val STATUS_COMPLETED = listOf(
            "completed",
            "finished",
            "tamamlandı",
            "tamamlandi",
            "bitti",
            "completo",
            "finalizado",
            "completado",
            "concluído",
            "مكتمل",
        )
        val STATUS_HIATUS = listOf(
            "on-hold",
            "on hold",
            "on_hiatus",
            "hiatus",
            "pausado",
            "en espera",
            "en pause",
            "ara verdi",
        )
        val STATUS_CANCELLED = listOf(
            "canceled",
            "cancelled",
            "cancelado",
            "discontinued",
            "dropped",
            "bırakıldı",
            "iptal",
        )

        val CHAPTER_NUMBER_REGEX = Regex(
            """(?i)(?:bölüm|bolum|chapter|ch\.?|episode)\s*#?\s*(\d+(?:[.,]\d+)?)""",
        )

        val DATE_TIME_FORMATS: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT),
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale.ROOT),
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.ROOT),
        )

        val DATE_FORMATS: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.ROOT),
            DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT),
            DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("tr")),
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.forLanguageTag("tr")),
            DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH),
        )

        val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }
    }
}
