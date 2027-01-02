/*
 * HentaiTurk motoru — hentaiturk.com (PHP/CodeIgniter, HTML).
 *
 * 2027-01-02 canlı HTML gözlemi (Chrome mobil UA, HTTP 200):
 * - Manga arşivi (bu motorun kapsamı): anasayfa `/`, sayfa N `/sayfa/{N}`
 *   (sayfa 1 = `/`). Kart `article.manga-card`, link `a[href^="/galeri/"]`,
 *   başlık `.manga-card-title`, kapak `canvas[data-ht-src]`. Sayfalama
 *   `.pagination` + `link[rel=next]` (`/sayfa/N`).
 *   Not: `/galeriler` ayrı bir "resim seti" bölümüdür (`/galeriler/{id}`,
 *   okuyucu `/galeriler/{id}/oku/...`); `/galeri/{id}` ve `/g/{id}/{page}`
 *   akışıyla uyumsuzdur, bu yüzden liste için kullanılmaz.
 * - Arama: `/search?q={q}&tur=manga` (form alanı `q`, `tur=manga` manga
 *   sekmesi). Sonuçlar `section[aria-labelledby=sr-g-manga] article.manga-card`.
 *   Canlıda sayfalama parametresi yoktur (`page=2` aynı sonucu döndürür);
 *   tüm sonuç tek sayfadır. Boş sonuç 200 + "Sonuç bulunamadı" gövdesidir.
 * - Detay: `/galeri/{id}`. Başlık `h1.md-title`, kapak `.md-cover
 *   canvas[data-ht-src]` (`data-ht-variants` son parça en büyük), kategoriler
 *   `.md-attrs a.md-tag`, açıklama/türler JSON-LD `ComicStory`, sayfa sayısı
 *   `.md-pages-grid .md-page-card` / `const allThumbs = [...]`.
 *   Yazar/çizer JSON-LD'de yoktur; "Göster" düğmesi robots.txt'de disallow
 *   `/hentai/credits/{id}` API'sini çağırır, bu yüzden `author`/`artist` null.
 * - Okuyucu: `/g/{id}/{page}` (1 tabanlı); sayfa görseli `#reader-img[src]`
 *   ve script içindeki `const images = [...]` dizisi (`https://cdn.hentaiturk.com/
 *   uploads/mangas/{id}/images/{n}.webp?v=...`). `images` dizisi tüm bölümü
 *   tek istekte verir; `pages()` tek seferde `/g/{id}/1` çeker.
 * - Tek bölüm: galeri başlığı altında tek resim seti; `chapters()` `Bölüm 1`
 *   üretir, `url` detay sayfasıdır, `nativeId` sayısal id'dir.
 * - 404: NotFound; 403/503 + CF işareti: Blocked(CLOUDFLARE), diğer 403: WAF,
 *   diğer 503/5xx: Blocked(UNKNOWN); 429: RateLimited.
 * - UA/çerez/DPI ayarları veri satırındaki `network` alanından runtime uygular;
 *   motor sabit UA/çerez taşımaz, yalnız işe özel `Referer` başlığı geçirir.
 */
package tr.pulsar.v3.engines.hentaiturk

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class HentaiTurkEngine : SourceEngine {

    override val id: EngineId = "hentaiturk"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.NONE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        auth = AuthKind.NONE,
        // Public HTML'de CF challenge görülmedi; görülürse ensureOk Blocked(CLOUDFLARE) atar.
        cloudflare = false,
        lockedChapters = false,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ============================== Liste ==============================

    /**
     * POPULAR/LATEST/CATALOG aynı manga arşivini kullanır: sayfa 1 `/`,
     * sayfa N `/sayfa/{N}`. Canlı sitede manga arşivi için ayrı popüler
     * sıralaması yoktur; `/galeriler?sirala=popular` farklı bölümdür.
     */
    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val n = pageNumber(page, "list:$kind")
        val url = if (n == 1) "${base(ctx)}/" else "${base(ctx)}/sayfa/$n"
        val response = try {
            ctx.http.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "list:$kind", "istek hatası: $url: ${e.message}", e)
        }
        if (response.status == 404 && n > 1) {
            return MangaPage(items = emptyList(), next = null)
        }
        ensureOk(response, "list:$kind")
        ensureHtml(response, "list:$kind")
        val doc = Jsoup.parse(response.body, response.url)
        val cards = doc.select(LIST_CARD_SELECTOR).takeIf { it.isNotEmpty() }
            ?: doc.select(CARD_FALLBACK_SELECTOR)
        val items = cards.mapNotNull { parseCard(ctx, it) }.distinctBy { it.url }
        if (items.isEmpty()) {
            throw ParseFailure(
                id,
                "list:$kind",
                "kart yok: $url (${doc.title().take(80)})",
            )
        }
        return MangaPage(items = items, next = nextPage(doc, n))
    }

    // ============================== Arama ==============================

    /**
     * `/search?q={q}&tur=manga`; manga sonuçları tek sayfada gelir (`page=2`
     * aynı listeyi döndürdüğü için `n > 1` boş sayfa döner).
     */
    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val n = pageNumber(page, "search")
        if (n > 1) return MangaPage(items = emptyList(), next = null)
        val text = query.text.trim()
        if (text.isEmpty()) return MangaPage(items = emptyList(), next = null, total = 0)

        val url = "${base(ctx)}/search?q=${encode(text)}&tur=manga"
        val response = try {
            ctx.http.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "search", "istek hatası: $url: ${e.message}", e)
        }
        if (response.status == 404) return MangaPage(items = emptyList(), next = null, total = 0)
        ensureOk(response, "search")
        ensureHtml(response, "search")
        val doc = Jsoup.parse(response.body, response.url)
        val scoped = doc.select(SEARCH_CARD_SELECTOR)
        val cards = if (scoped.isNotEmpty()) scoped else doc.select(CARD_FALLBACK_SELECTOR)
        val items = cards.mapNotNull { parseCard(ctx, it) }.distinctBy { it.url }
        return MangaPage(items = items, next = null, total = items.size)
    }

    private fun parseCard(ctx: EngineContext, card: Element): MangaSummary? {
        var url: String? = null
        for (anchor in card.select("a[href]")) {
            val resolved = absolute(ctx, anchor.attr("href")) ?: continue
            if (mangaIdFromUrl(ctx, resolved) != null) {
                url = detailUrl(ctx, mangaIdFromUrl(ctx, resolved)!!)
                break
            }
        }
        if (url == null) return null
        val titleEl = card.selectFirst(".manga-card-title")
            ?: card.selectFirst("h3, h2")
        val title = titleEl?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: titleEl?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: card.selectFirst("canvas[aria-label], img[alt]")?.let {
                val raw = it.attr("aria-label").ifEmpty { it.attr("alt") }.trim()
                raw.removeSuffix(SUFFIX_COVER_LABEL).trim().takeIf { v -> v.isNotEmpty() }
            }
            ?: return null
        val coverEl = card.selectFirst("canvas[data-ht-src]")
            ?: card.selectFirst("img[data-ht-src]")
            ?: card.selectFirst("img[src]")
        return MangaSummary(
            url = url,
            title = title,
            coverUrl = coverEl?.let { coverFrom(ctx, it) },
        )
    }

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val id = mangaIdFromUrl(ctx, ref.url) ?: nativeDigits(ref.nativeId)
            ?: throw ParseFailure(this.id, "details", "id yok: ${ref.url}")
        val url = detailUrl(ctx, id)
        val response = fetchHtml(ctx, url, "details")
        val doc = Jsoup.parse(response.body, response.url)
        val comic = findComicStory(doc)

        val title = doc.selectFirst("h1.md-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: comic?.let { jsonString(it, "name") }
            ?: throw ParseFailure(this.id, "details", "başlık yok: $url")

        val coverEl = doc.selectFirst(".md-cover canvas[data-ht-src]")
            ?: doc.selectFirst(".md-cover img[data-ht-src]")
            ?: doc.selectFirst(".md-cover img[src]")
            ?: doc.selectFirst("canvas[data-ht-src]")
        val cover = coverEl?.let { coverFrom(ctx, it) }

        val description = comic?.let { jsonString(it, "description") }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }

        val docGenres = doc.select(".md-attrs a.md-tag")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val genres = if (docGenres.isNotEmpty()) {
            docGenres
        } else {
            stringArray(comic?.get("genre"))
        }

        return MangaDetails(
            ref = MangaRef(url = url, nativeId = id),
            title = title,
            coverUrl = cover,
            description = description,
            // Yazar/çizer sayfada gizli; /hentai/credits/{id} robots.txt'de disallow.
            author = null,
            artist = null,
            status = PublicationStatus.UNKNOWN,
            genres = genres,
            altTitles = emptyList(),
        )
    }

    // ============================== Bölümler ==============================

    /** Tek resim seti = tek bölüm; `ChapterRef.url` detay sayfasıdır. */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val n = pageNumber(page, "chapters")
        if (n > 1) return ChapterPage(items = emptyList(), next = null)
        val id = mangaIdFromUrl(ctx, ref.url) ?: nativeDigits(ref.nativeId)
            ?: throw ParseFailure(this.id, "chapters", "id yok: ${ref.url}")
        val detail = detailUrl(ctx, id)
        val manga = MangaRef(url = detail, nativeId = id)
        val chapter = ChapterRef(
            url = detail,
            name = "Bölüm 1",
            number = 1.0,
            manga = manga,
            nativeId = id,
            uploadedAt = null,
            locked = false,
        )
        return ChapterPage(items = listOf(chapter), next = null, total = 1)
    }

    // ============================== Sayfalar ==============================

    /**
     * `/g/{id}/1` okuyucu sayfasındaki `const images = [...]` dizisi tüm
     * sayfa URL'lerini verir. Dizi bulunamazsa detaydaki `allThumbs`
     * dizisinden sayı/uzantı/`v` türetilip `/images/{n}.webp` kurulur.
     */
    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val id = mangaIdFromUrl(ctx, chapter.url)
            ?: nativeDigits(chapter.nativeId)
            ?: mangaIdFromUrl(ctx, chapter.manga.url)
            ?: nativeDigits(chapter.manga.nativeId)
            ?: throw ParseFailure(this.id, "pages", "id yok: ${chapter.url}")
        val base = base(ctx)
        val readerUrl = "$base/g/$id/1"
        val readerResponse = fetchHtml(ctx, readerUrl, "pages")
        val images = parseImagesArray(ctx, readerResponse.body)
            .ifEmpty { fallbackImagesFromDetail(ctx, id) }
            .map { absolute(ctx, it) ?: it }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
        if (images.isEmpty()) {
            throw ParseFailure(this.id, "pages", "görsel listesi boş: $readerUrl")
        }
        return images.mapIndexed { index, url ->
            PageRef(
                index = index,
                url = url,
                decode = ImageDecode.NONE,
                referer = "$base/g/$id/${index + 1}",
            )
        }
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest {
        val referer = (page.referer ?: page.headers["Referer"] ?: ctx.baseUrl).substringBefore('#')
        return ImageRequest(
            url = page.url,
            headers = page.headers + mapOf("Referer" to referer),
            decode = page.decode,
            expectedMime = null,
        )
    }

    private fun parseImagesArray(ctx: EngineContext, html: String): List<String> {
        val match = IMAGES_ARRAY.find(html) ?: return emptyList()
        val parsed = runCatching {
            json.parseToJsonElement(match.groupValues[1]) as? JsonArray
        }.getOrNull() ?: return emptyList()
        return parsed.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { absolute(ctx, it) }
        }
    }

    /**
     * Detaydaki `allThumbs = ["https://cdn.../uploads/mangas/{id}/thumbs/<hash>.webp?v=..."]`
     * dizisinden tam sayfa URL'si üretir: `/thumbs/<hash>.webp` → `/images/{n}.webp`.
     */
    private suspend fun fallbackImagesFromDetail(ctx: EngineContext, id: String): List<String> {
        val detailHtml = try {
            fetchHtml(ctx, detailUrl(ctx, id), "pages").body
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotFound) {
            return emptyList()
        } catch (e: Exception) {
            return emptyList()
        }
        val match = ALL_THUMBS_ARRAY.find(detailHtml) ?: return emptyList()
        val parsed = runCatching {
            json.parseToJsonElement(match.groupValues[1]) as? JsonArray
        }.getOrNull() ?: return emptyList()
        val thumbs = parsed.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
        return thumbs.mapIndexedNotNull { index, thumb ->
            val uri = runCatching { URI(thumb) }.getOrNull() ?: return@mapIndexedNotNull null
            val scheme = uri.scheme ?: return@mapIndexedNotNull null
            val host = uri.rawAuthority ?: return@mapIndexedNotNull null
            val path = uri.rawPath ?: return@mapIndexedNotNull null
            val prefix = path.substringBefore("/thumbs/", "")
            if (prefix.isEmpty()) return@mapIndexedNotNull null
            val ext = path.substringAfterLast('/').substringBefore('?').substringAfterLast('.', "webp")
                .ifEmpty { "webp" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            "$scheme://$host$prefix/images/${index + 1}.$ext$query"
        }
    }

    // ============================== Ağ / hata ==============================

    private suspend fun fetchHtml(ctx: EngineContext, url: String, step: String): HttpResponse {
        val response = try {
            ctx.http.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, step, "istek hatası: $url: ${e.message}", e)
        }
        ensureOk(response, step)
        ensureHtml(response, step)
        return response
    }

    private fun ensureHtml(response: HttpResponse, step: String) {
        if (looksLikeChallenge(response)) {
            throw Blocked(id, response.status.coerceAtLeast(403), BlockKind.CLOUDFLARE)
        }
    }

    private fun looksLikeChallenge(response: HttpResponse): Boolean {
        val mitigated = response.headers.entries
            .firstOrNull { it.key.equals("cf-mitigated", ignoreCase = true) }
            ?.value
            ?.lowercase()
        if (mitigated?.contains("challenge") == true) return true
        val body = response.body.take(100_000).lowercase()
        return CHALLENGE_MARKERS.any { body.contains(it) }
    }

    private fun ensureOk(response: HttpResponse, step: String) {
        if (response.ok) return
        when (response.status) {
            404 -> throw NotFound(id, response.url)
            403 -> {
                val kind = if (looksLikeChallenge(response)) BlockKind.CLOUDFLARE else BlockKind.WAF
                throw Blocked(id, response.status, kind)
            }
            503 -> {
                val kind = if (looksLikeChallenge(response)) BlockKind.CLOUDFLARE else BlockKind.UNKNOWN
                throw Blocked(id, response.status, kind)
            }
            429 -> throw RateLimited(id, RATE_LIMIT_RETRY_MS)
            in 500..599 -> throw Blocked(id, response.status, BlockKind.UNKNOWN)
            else -> throw ParseFailure(id, step, "HTTP ${response.status}: ${response.url}")
        }
    }

    // ============================== JSON-LD ==============================

    private fun findComicStory(doc: Document): JsonObject? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val root = runCatching { json.parseToJsonElement(script.data()) }.getOrNull() ?: continue
            findComicStory(root)?.let { return it }
        }
        return null
    }

    private fun findComicStory(element: JsonElement): JsonObject? = when (element) {
        is JsonObject -> {
            val type = (element["@type"] as? JsonPrimitive)?.contentOrNull
            if (type == "ComicStory") {
                element
            } else {
                element.values.firstNotNullOfOrNull { findComicStory(it) }
            }
        }
        is JsonArray -> element.firstNotNullOfOrNull { findComicStory(it) }
        else -> null
    }

    private fun jsonString(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun stringArray(element: JsonElement?): List<String> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { v -> v.isNotEmpty() } }
            .distinct()
    }

    // ============================== Genel yardımcılar ==============================

    private fun base(ctx: EngineContext): String = ctx.baseUrl.trimEnd('/')

    private fun detailUrl(ctx: EngineContext, id: String): String = "${base(ctx)}/galeri/$id"

    private fun mangaIdFromUrl(ctx: EngineContext, raw: String?): String? {
        val value = absolute(ctx, raw) ?: return null
        val path = runCatching { URI(value).path }.getOrNull() ?: return null
        DETAIL_PATH.find(path)?.groupValues?.get(1)?.let { return it }
        READER_PATH.find(path)?.groupValues?.get(1)?.let { return it }
        return null
    }

    private fun nativeDigits(raw: String?): String? =
        raw?.trim()?.takeIf { it.matches(NUMBER_ONLY) }

    private fun coverFrom(ctx: EngineContext, element: Element): String? {
        val variants = element.attr("data-ht-variants").trim()
        if (variants.isNotEmpty()) {
            val largest = variants.split(',').map { it.trim().substringBefore(' ') }
                .lastOrNull { it.isNotEmpty() }
            if (largest != null) {
                absolute(ctx, largest)?.let { return it }
            }
        }
        val raw = element.attr("data-ht-src").trim().ifEmpty { element.attr("src").trim() }
        return absolute(ctx, raw)
    }

    private fun nextPage(doc: Document, current: Int): PageKey? {
        val nextHref = doc.selectFirst("link[rel=next]")?.attr("href")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".pagination a[rel=next]")?.attr("href")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val page = PAGE_PATH.find(nextHref)?.groupValues?.get(1)?.toIntOrNull()
            ?: nextHref.substringAfter("page=", "").substringBefore('&').toIntOrNull()
            ?: return null
        return if (page > current) PageKey.Number(page) else null
    }

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")
        PageKey.Start -> 1
        is PageKey.Offset -> page.value + 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun absolute(ctx: EngineContext, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) return null
        return try {
            if (URI(value).isAbsolute) {
                value
            } else {
                URI(base(ctx) + "/").resolve(value).toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val root = base(ctx)
            if (value.startsWith("//")) "https:$value" else "$root/${value.trimStart('/')}"
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }

        const val RATE_LIMIT_RETRY_MS = 30_000L

        const val LIST_CARD_SELECTOR = "article.manga-card"
        const val SEARCH_CARD_SELECTOR = "section[aria-labelledby=sr-g-manga] article.manga-card"
        const val CARD_FALLBACK_SELECTOR = "article.manga-card"

        const val SUFFIX_COVER_LABEL = " – manga kapağı"

        val DETAIL_PATH = Regex("^/galeri/(\\d+)/?$")
        val READER_PATH = Regex("^/g/(\\d+)/(\\d+)/?$")
        val PAGE_PATH = Regex("/sayfa/(\\d+)")
        val NUMBER_ONLY = Regex("^\\d+$")

        val IMAGES_ARRAY = Regex("""(?:const|let|var)\s+images\s*=\s*(\[[\s\S]*?\])\s*;""")
        val ALL_THUMBS_ARRAY = Regex("""(?:const|let|var)\s+allThumbs\s*=\s*(\[[\s\S]*?\])\s*;""")

        val CHALLENGE_MARKERS = listOf(
            "just a moment",
            "cf-chl",
            "__cf_chl",
            "cf-browser-verification",
            "attention required",
            "checking your browser",
        )
    }
}
