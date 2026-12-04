/*
 * WebtoonOku motoru — webtoonoku.org (WordPress/manhwa teması).
 *
 * Seçiciler ve URL kuralları ölçülmüş site davranışına dayanır:
 * - Liste: s.1 `/manhwa/`, s.n `/manhwa/page/n/`; kart `article.manga-item`,
 *   başlık `h3.manga-title > a`, kapak `img[data-src]` (yoksa `src`).
 * - Arama: `/?s=<q>&post_type=manhwa`, tek sayfa.
 * - Detay: `/manhwa/<slug>/`; `h1`, og:title, og:image, `.manga-summary`/`.description`/
 *   meta description, `.status-badge`.
 * - Bölümler: `a.chapter-box`, ad `.chapter-num` (yoksa link metni), tarih `.chapter-date`.
 * - Okuyucu: `div.reader-images-wrap img[data-src]` (yoksa `img[data-src]`), referer bölüm URL'i.
 *
 * Tüm göreli URL'ler `java.net.URI(baseUrl).resolve(href)` ile mutlaklaştırılır.
 * Bu dosyadaki seçiciler `params` ile override EDİLMEZ; site tek yapı kullanıyor.
 */
package tr.pulsar.v3.engines.webtoonoku

import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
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
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.jsoup.nodes.Document as JsoupDocument

class WebtoonOkuEngine : SourceEngine {

    override val id: EngineId = "webtoonoku"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        filters = FilterLevel.NONE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(),
        auth = AuthKind.NONE,
    )

    // ============================== Liste ==============================

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage =
        when (kind) {
            ListKind.POPULAR, ListKind.LATEST -> listPage(ctx, pageNumber(page, "list:$kind"))

            // Sitede ayrı bir katalog akışı ölçülmedi.
            ListKind.CATALOG -> throw Unsupported(id, "list:catalog")
        }

    /**
     * Sayfa 1 `/manhwa/`, sayfa n `/manhwa/page/n/`.
     *
     * Devam kuralı sezgiseldir: dolu sayfada `next = page + 1`, boş sayfada `null`.
     * Son sayfa numarası ölçülmedi (HAYIR: site toplam sayfa sayısını vermiyor).
     */
    private suspend fun listPage(ctx: EngineContext, page: Int): MangaPage {
        val document = getDocument(ctx, listUrl(ctx, page), "list")
        val items = parseCards(ctx, document)
        if (items.isEmpty() && page <= 1) {
            throw ParseFailure(id, "list", "$CARD_SELECTOR boş")
        }
        return MangaPage(
            items = items,
            next = if (items.isNotEmpty()) PageKey.Number(page + 1) else null,
        )
    }

    private fun listUrl(ctx: EngineContext, page: Int): String {
        val base = ctx.baseUrl.trimEnd('/')
        return if (page <= 1) "$base/manhwa/" else "$base/manhwa/page/$page/"
    }

    private fun parseCards(ctx: EngineContext, document: JsoupDocument): List<MangaSummary> =
        document.select(CARD_SELECTOR).mapNotNull { card ->
            val anchor = card.selectFirst(TITLE_SELECTOR) ?: return@mapNotNull null
            val title = anchor.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val url = absolute(ctx, anchor.attr("href")) ?: return@mapNotNull null
            val cover = card.selectFirst("img")?.let { image ->
                absolute(ctx, image.attr("data-src").ifBlank { image.attr("src") })
            }
            MangaSummary(url = url, title = title, coverUrl = cover)
        }.distinctBy { it.url }

    // ============================== Arama ==============================

    /** `GET {base}/?s=<urlencode>&post_type=manhwa`; yalnız ilk sayfa, `next = null`. */
    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        if (requested > 1) return MangaPage(items = emptyList(), next = null)

        val base = ctx.baseUrl.trimEnd('/')
        val url = "$base/?s=${encode(query.text)}&post_type=manhwa"
        val document = getDocument(ctx, url, "search")
        val items = parseCards(ctx, document)
        return MangaPage(items = items, next = null, total = items.size)
    }

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = absolute(ctx, ref.url)
            ?: throw ParseFailure(id, "details", "geçersiz URL: ${ref.url}")
        val document = getDocument(ctx, url, "details")

        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "başlık yok")

        val cover = absolute(
            ctx,
            document.selectFirst("meta[property=og:image]")?.attr("content"),
        )

        val description = document.selectFirst(".manga-summary")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst(".description")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() }

        val statusText = document.selectFirst(".status-badge")?.text()?.trim().orEmpty()
        val status = when {
            statusText.contains("devam", ignoreCase = true) -> PublicationStatus.ONGOING
            statusText.contains("tamam", ignoreCase = true) -> PublicationStatus.COMPLETED
            else -> PublicationStatus.UNKNOWN
        }

        val canonical = url.substringBefore('?').substringBefore('#')
        val nativeId = canonical.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() }
        return MangaDetails(
            ref = MangaRef(url = canonical, nativeId = nativeId),
            title = title,
            coverUrl = cover,
            description = description,
            author = null,
            artist = null,
            status = status,
            genres = emptyList(),
            altTitles = emptyList(),
        )
    }

    // ============================== Bölümler ==============================

    /**
     * Bölümler seri sayfasında tek listedir (`a.chapter-box`); ayrı bölüm sayfalama
     * akışı ölçülmedi. Sayfa 1 tüm listeyi döner, `next = null`.
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        if (requested > 1) return ChapterPage(items = emptyList(), next = null)

        val url = absolute(ctx, ref.url)
            ?: throw ParseFailure(id, "chapters", "geçersiz URL: ${ref.url}")
        val document = getDocument(ctx, url, "chapters")

        val items = document.select(CHAPTER_SELECTOR).mapNotNull { element ->
            val chapterUrl = absolute(ctx, element.attr("href")) ?: return@mapNotNull null
            val name = element.selectFirst(".chapter-num")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: element.text().trim().takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val number = CHAPTER_NUMBER.find(name)
                ?.groupValues?.get(1)
                ?.replace(',', '.')
                ?.toDoubleOrNull()
            val date = element.selectFirst(".chapter-date")?.text()?.trim()
            ChapterRef(
                url = chapterUrl,
                name = name,
                number = number,
                manga = ref,
                uploadedAt = parseDateMs(date),
                locked = false,
            )
        }.distinctBy { it.url }

        return ChapterPage(items = items, next = null, total = items.size)
    }

    // ============================== Sayfalar ==============================

    /**
     * Önce `.reader-images-wrap` kapsamı, yoksa belgedeki tüm `img[data-src]`.
     * Görseller bölüm URL'ini referer olarak taşır.
     */
    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val url = absolute(ctx, chapter.url)
            ?: throw ParseFailure(id, "pages", "geçersiz URL: ${chapter.url}")
        val document = getDocument(ctx, url, "pages")

        var images = document.select("div.reader-images-wrap img[data-src]")
        if (images.isEmpty()) images = document.select("img[data-src]")

        val resolved = images.mapNotNull { image ->
            absolute(ctx, image.attr("data-src"))
        }.distinct()
        if (resolved.isEmpty()) throw ParseFailure(id, "pages", "sayfa görseli yok")

        return resolved.mapIndexed { index, imageUrl ->
            PageRef(
                index = index,
                url = imageUrl,
                decode = ImageDecode.NONE,
                referer = chapter.url,
            )
        }
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers,
        decode = page.decode,
        expectedMime = null,
    )

    // ============================== Yardımcılar ==============================

    /**
     * Göreli URL'yi `URI(baseUrl).resolve(href)` ile mutlaklaştırır.
     * `data:`/`javascript:` ve boş değerler `null` döner.
     */
    private fun absolute(ctx: EngineContext, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) {
            return null
        }
        return try {
            if (URI(value).isAbsolute) {
                value
            } else {
                URI(ctx.baseUrl.trimEnd('/') + "/").resolve(value).toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val base = ctx.baseUrl.trimEnd('/')
            if (value.startsWith("//")) "https:$value" else "$base/${value.trimStart('/')}"
        }
    }

    private suspend fun getDocument(ctx: EngineContext, url: String, step: String): JsoupDocument {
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

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")

        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    /**
     * Tarih formatı sitede ölçülmedi. ISO biçimleri ve yaygın TR/EN desenleri denenir;
     * hiçbiri eşleşmezse sözleşme gereği `null` döner (tahmin yazılmaz).
     */
    private fun parseDateMs(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        parseOrNull { Instant.parse(value) }?.let { return it.toEpochMilli() }
        parseOrNull { OffsetDateTime.parse(value).toInstant() }?.let { return it.toEpochMilli() }
        DATE_FORMATS.forEach { format ->
            parseOrNull { LocalDate.parse(value, format) }?.let { date ->
                return date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }
        }
        return null
    }

    private inline fun <T> parseOrNull(block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    private companion object {
        const val CARD_SELECTOR = "article.manga-item"
        const val TITLE_SELECTOR = "h3.manga-title > a"
        const val CHAPTER_SELECTOR = "a.chapter-box"

        val CHAPTER_NUMBER = Regex("""(\d+(?:\.\d+)?)""")

        val DATE_FORMATS = listOf(
            DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("tr")),
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.forLanguageTag("tr")),
            DateTimeFormatter.ofPattern("dd.MM.yyyy"),
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH),
        )
    }
}
