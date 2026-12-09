/*
 * Hattori Manga motoru — hattorimanga.net (Laravel + özel tema).
 *
 * Upstream kaynak: `keiyoushi/extensions-source` `src/tr/hattorimanga`
 * (`HattoriManga.kt` + `Dto.kt`, commit 5582de79). Canlı ölçüm 2026-12-09:
 * - Liste (POPULAR/CATALOG): GET /manga?page=N -> HTML, kart `div.product-card.grow-box`,
 *   başlık `h5`, kapak `.img-con[data-setbg]`, URL `h5 a[href]` / onclick.
 * - Güncel (LATEST): GET /latest-chapters?page=N (XHR) -> JSON
 *   `{chapters:[{title, chapter_slug, manga:{title, slug, cover_image}}], hasMorePages}`.
 * - Detay: GET /manga/{slug} -> `h3`, `.anime-details-pic[data-setbg]`,
 *   `.anime-details-text p`, `.anime-details-widget li`.
 * - Bölümler: GET /load-more-chapters/{slug}?page=N (XHR) -> JSON
 *   `{chapters:[{title, chapter_slug, number, formattedUploadTime}], currentPage, lastPage}`.
 * - Sayfalar: GET /manga/{slug}/{chapter_slug} -> `.image-wrapper img[data-src]`.
 *
 * ÖNEMLİ: Bölüm okuyucu oturum ister. Anonim istek `/giris`e 302 döner; motor bunu
 * `Locked` olarak sınıflar (boş sayfa listesi değil). Site Cloudflare Managed
 * Challenge arkasında; çerez/UA runtime `NetworkProfile`/`HARNESS_*` üzerinden gelir,
 * motor sabit UA veya çerez taşımaz.
 */
package tr.pulsar.v3.engines.hattorimanga

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.AuthRequired
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineId
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.HttpResponse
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
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.Unsupported
import java.net.URI
import java.net.URLEncoder

class HattoriMangaEngine : SourceEngine {

    override val id: EngineId = "hattorimanga"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.NONE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        // Okuyucu bölüm sayfası oturum çerezi ister.
        auth = AuthKind.COOKIE,
        cloudflare = true,
        challenge = tr.pulsar.v3.core.ChallengePolicy.NONE,
        lockedChapters = true,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ------------------------------------------------------------------ liste

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val n = pageNumber(page)
        return when (kind) {
            ListKind.LATEST -> latest(ctx, n)
            ListKind.POPULAR, ListKind.CATALOG -> catalogue(ctx, n)
        }
    }

    private suspend fun catalogue(ctx: EngineContext, n: Int): MangaPage {
        val base = base(ctx)
        val url = "$base/manga?page=$n"
        val doc = fetchDocument(ctx, url, "list")
        val cards = doc.select(CARD_SELECTOR)
        if (cards.isEmpty()) {
            if (n > 1) return MangaPage(items = emptyList(), next = null)
            throw ParseFailure(id, "list", "kart yok: $url")
        }
        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>(cards.size)
        for (card in cards) {
            val href = card.selectFirst("h5 a[href]")?.attr("href")?.trim()?.takeIf { it.isNotEmpty() }
                ?: ONCLICK_URL.find(card.attr("onclick"))?.groupValues?.get(1)
                ?: continue
            val mangaUrl = absolute(base, href) ?: continue
            if (!seen.add(mangaUrl)) continue
            val title = card.selectFirst("h5")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: card.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            items += MangaSummary(
                url = mangaUrl,
                title = title,
                coverUrl = card.selectFirst(".img-con[data-setbg]")?.attr("data-setbg")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { absolute(base, it) },
            )
        }
        if (items.isEmpty()) throw ParseFailure(id, "list", "kartlar süzüldü: $url")
        val maxPage = doc.select("a.page-link[href]")
            .mapNotNull { PAGE_NUMBER.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull()
        val next = if (maxPage != null && n < maxPage) PageKey.Number(n + 1) else null
        return MangaPage(items = items, next = next)
    }

    private suspend fun latest(ctx: EngineContext, n: Int): MangaPage {
        val base = base(ctx)
        val url = "$base/latest-chapters?page=$n"
        val response = xhrGet(ctx, url, "list:latest")
        val root = jsonObject(response.body, "list:latest")
        val chapters = root.array("chapters") ?: throw ParseFailure(id, "list:latest", "chapters yok")
        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>()
        for (element in chapters) {
            val chapter = element as? JsonObject ?: continue
            val manga = chapter.obj("manga") ?: continue
            val slug = manga.str("slug") ?: continue
            val mangaUrl = "$base/manga/$slug"
            if (!seen.add(mangaUrl)) continue
            val cover = manga.str("cover_image")?.takeIf { it.isNotBlank() }
                ?.let { if (it.startsWith("http")) it else "$base/storage/${it.trimStart('/')}" }
            items += MangaSummary(
                url = mangaUrl,
                title = manga.str("title") ?: slug,
                coverUrl = cover,
            )
        }
        if (items.isEmpty() && n == 1) throw ParseFailure(id, "list:latest", "güncel liste boş: $url")
        val hasMore = root.bool("hasMorePages") ?: (items.isNotEmpty())
        val next = if (hasMore && items.isNotEmpty()) PageKey.Number(n + 1) else null
        return MangaPage(items = items, next = next)
    }

    // ------------------------------------------------------------------ arama

    /**
     * Site araması `POST /manga/search` (`_token` + `query`, XHR) JSON döner:
     * `[{slug, title, cover_image}]`. Boş sorgu `/manga` kataloğuna düşer.
     * CSRF token ana sayfadaki `meta[name=csrf-token]`ten okunur; 419'da bir kez yenilenir.
     */
    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val text = query.text.trim()
        val n = pageNumber(page)
        if (text.isEmpty()) return catalogue(ctx, n)
        var response = searchPost(ctx, text)
        if (response.status == 419) response = searchPost(ctx, text)
        if (response.status == 403) throw cfOrWaf(response)
        if (!response.ok) throw ParseFailure(id, "search", "HTTP ${response.status}")
        val array = runCatching { JSON.parseToJsonElement(response.body) as? JsonArray }.getOrNull()
            ?: throw ParseFailure(id, "search", "JSON dizi değil")
        val base = base(ctx)
        val items = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.str("slug") ?: return@mapNotNull null
            MangaSummary(
                url = "$base/manga/$slug",
                title = obj.str("title") ?: slug,
                coverUrl = obj.str("cover_image")?.takeIf { it.isNotBlank() }
                    ?.let { if (it.startsWith("http")) it else "$base/storage/${it.trimStart('/')}" },
            )
        }.distinctBy { it.url }
        return MangaPage(items = items, next = null)
    }

    private suspend fun searchPost(ctx: EngineContext, text: String): HttpResponse {
        val base = base(ctx)
        val home = ctx.http.get(base + "/", mapOf("Accept" to "text/html,application/xhtml+xml"))
        if (home.status == 403) throw cfOrWaf(home)
        val token = Jsoup.parse(home.body, home.url)
            .selectFirst("meta[name=csrf-token]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: throw ParseFailure(id, "search", "csrf-token yok")
        val body = "_token=" + encode(token) + "&query=" + encode(text)
        return ctx.http.post(
            "$base/manga/search",
            body,
            mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Accept" to "application/json, text/javascript, */*; q=0.01",
                "Referer" to "$base/manga",
            ),
        )
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(emptyList())

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = ref.url.trim()
        val doc = fetchDocument(ctx, url, "details")
        val title = doc.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "başlık yok: $url")
        val info = metaRows(doc)
        val genres = genreList(doc)
        return MangaDetails(
            ref = MangaRef(url = url, nativeId = ref.nativeId ?: slugOf(url)),
            title = title,
            coverUrl = (doc.selectFirst(".anime-details-pic[data-setbg]")?.attr("data-setbg")
                ?: doc.selectFirst(".set-bg[data-setbg]")?.attr("data-setbg"))
                ?.takeIf { it.isNotBlank() }
                ?.let { absolute(url, it) },
            description = doc.selectFirst(".anime-details-text p")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() },
            author = info["Yazar"],
            artist = info["Çizer"] ?: info["Sanatçı"],
            status = parseStatus(info["Durum"]),
            genres = genres,
        )
    }

    private fun metaRows(doc: Document): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (row in doc.select(".anime-details-widget li")) {
            val span = row.selectFirst("span") ?: continue
            val label = span.text().trim().removeSuffix(":").trim()
            if (label.isEmpty()) continue
            val value = row.clone()
                .also { it.selectFirst("span")?.remove() }
                .text().trim()
            if (value.isEmpty()) continue
            out.putIfAbsent(label, value)
        }
        return out
    }

    private fun genreList(doc: Document): List<String> {
        val row = doc.selectFirst(".anime-details-widget li:has(span:contains(Etiketler))")
            ?: return emptyList()
        val anchors = row.select("a").mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
        if (anchors.isNotEmpty()) return anchors.distinct()
        return row.text().substringAfter(":", "").split(",")
            .mapNotNull { it.trim().takeIf { t -> t.isNotEmpty() } }
            .distinct()
    }

    private fun parseStatus(raw: String?): PublicationStatus {
        val v = raw?.lowercase().orEmpty()
        return when {
            v.contains("devam") -> PublicationStatus.ONGOING
            v.contains("tamam") -> PublicationStatus.COMPLETED
            v.contains("ara") || v.contains("hiatus") -> PublicationStatus.HIATUS
            v.contains("iptal") -> PublicationStatus.CANCELLED
            else -> PublicationStatus.UNKNOWN
        }
    }

    // ------------------------------------------------------------------ bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val n = pageNumber(page)
        val slug = ref.nativeId?.takeIf { it.isNotBlank() } ?: slugOf(ref.url)
            ?: throw ParseFailure(id, "chapters", "slug yok: ${ref.url}")
        val base = base(ctx)
        val manga = MangaRef(url = ref.url, nativeId = slug)
        val response = xhrGet(ctx, "$base/load-more-chapters/$slug?page=$n", "chapters")
        if (response.status == 403) throw cfOrWaf(response)
        if (response.status == 404) throw NotFound(id, response.url)
        if (!response.ok) throw ParseFailure(id, "chapters", "HTTP ${response.status}: ${response.url}")
        val root = jsonObject(response.body, "chapters")
        val chapters = root.array("chapters")
            ?: throw ParseFailure(id, "chapters", "chapters yok: ${response.url}")
        val current = root.int("currentPage") ?: n
        val last = root.int("lastPage") ?: current
        val items = chapters.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val chapterSlug = obj.str("chapter_slug") ?: return@mapNotNull null
            val title = obj.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: chapterSlug
            val number = obj.str("number")?.toDoubleOrNull()
                ?: NUMBER.find(title)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: NUMBER.find(chapterSlug)?.groupValues?.get(1)?.toDoubleOrNull()
            ChapterRef(
                url = "${ref.url.trimEnd('/')}/$chapterSlug",
                name = title,
                number = number,
                manga = manga,
                nativeId = chapterSlug,
            )
        }
        val next = if (current < last && items.isNotEmpty()) PageKey.Number(n + 1) else null
        return ChapterPage(items = items, next = next)
    }

    // ------------------------------------------------------------------ sayfalar

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val chapterUrl = chapter.url.trim()
        val response = ctx.http.get(
            chapterUrl,
            mapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"),
        )
        if (response.status == 403) throw cfOrWaf(response)
        if (response.status == 404) throw NotFound(id, chapterUrl)
        if (!response.ok) throw ParseFailure(id, "pages", "HTTP ${response.status}: $chapterUrl")
        if (isLoginPage(response)) throw AuthRequired(id)

        val doc = Jsoup.parse(response.body, response.url)
        val images = doc.select(".image-wrapper img[data-src]")
        if (images.isEmpty()) {
            // Oturum çerezi yoksa sayfa /giris'e düşer; burada yapı yoksa oturum iste.
            if (isLoginPage(response) || doc.selectFirst("form[action*=/giris]") != null) {
                throw AuthRequired(id)
            }
            throw ParseFailure(id, "pages", "image-wrapper yok: $chapterUrl")
        }
        return images.mapIndexedNotNull { index, img ->
            val src = img.attr("data-src").trim().takeIf { it.isNotEmpty() }
                ?: img.attr("abs:data-src").trim().takeIf { it.isNotEmpty() }
                ?: return@mapIndexedNotNull null
            val url = absolute(chapterUrl, src) ?: return@mapIndexedNotNull null
            PageRef(index = index, url = url, referer = chapterUrl)
        }.let { list ->
            // Filtreleme sonrası index'ler bitişik kalsın.
            list.mapIndexed { index, page -> page.copy(index = index) }
        }.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "pages", "sayfa URL yok: $chapterUrl")
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest =
        ImageRequest(
            url = page.url,
            headers = buildMap {
                put("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                (page.referer ?: page.headers["Referer"])?.takeIf { it.isNotBlank() }
                    ?.let { put("Referer", it) }
            },
            decode = page.decode,
            expectedMime = null,
        )

    // ------------------------------------------------------------------ yardımcı

    private suspend fun fetchDocument(ctx: EngineContext, url: String, step: String): Document {
        val response = ctx.http.get(
            url,
            mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Referer" to (base(ctx) + "/"),
            ),
        )
        if (response.status == 403) throw cfOrWaf(response)
        if (response.status == 404) throw NotFound(id, url)
        if (!response.ok) throw ParseFailure(id, step, "HTTP ${response.status}: $url")
        return Jsoup.parse(response.body, response.url)
    }

    /** JSON uçları XHR başlığı ister; aksi hâlde HTML iskelet döner. */
    private suspend fun xhrGet(ctx: EngineContext, url: String, step: String): HttpResponse {
        val response = ctx.http.get(
            url,
            mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Accept" to "application/json, text/javascript, */*; q=0.01",
                "Referer" to (base(ctx) + "/"),
            ),
        )
        if (response.status == 403) throw cfOrWaf(response)
        if (response.status == 404) throw NotFound(id, url)
        if (!response.ok) throw ParseFailure(id, step, "HTTP ${response.status}: $url")
        return response
    }

    private fun cfOrWaf(response: HttpResponse): Blocked {
        val server = response.headers.entries
            .firstOrNull { it.key.equals("Server", ignoreCase = true) }
            ?.value.orEmpty()
        return if (server.contains("cloudflare", ignoreCase = true) ||
            response.body.contains("Just a moment", ignoreCase = true) ||
            response.headers.entries.any { it.key.equals("Cf-Mitigated", ignoreCase = true) }
        ) {
            Blocked(id, response.status, BlockKind.CLOUDFLARE)
        } else {
            Blocked(id, response.status, BlockKind.WAF)
        }
    }

    private fun isLoginPage(response: HttpResponse): Boolean {
        val finalUrl = response.url.lowercase()
        if (finalUrl.contains("/giris")) return true
        if (response.body.contains("action=\"/giris\"") &&
            response.body.contains("name=\"password\"")
        ) return true
        val title = LOGIN_TITLE.find(response.body)?.groupValues?.get(1).orEmpty()
        return title.contains("Giriş Yap", ignoreCase = true) &&
            response.body.contains("name=\"password\"")
    }

    private fun jsonObject(body: String, step: String): JsonObject =
        runCatching { JSON.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw ParseFailure(id, step, "JSON nesne değil")

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun pageNumber(page: PageKey): Int = when (page) {
        is PageKey.Number -> page.value.coerceAtLeast(1)
        PageKey.Start -> 1
        else -> throw ParseFailure(id, "page", "PAGE modu bekleniyordu: $page")
    }

    private fun base(ctx: EngineContext): String = ctx.baseUrl.trimEnd('/')

    private fun absolute(base: String, value: String): String? = runCatching {
        URI(base).resolve(value).toString()
    }.getOrNull()

    private fun slugOf(url: String): String? =
        uriPath(url)?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

    private fun uriPath(url: String): String? = runCatching { URI(url).path }.getOrNull()

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
        const val CARD_SELECTOR = "div.product-card.grow-box"
        val ONCLICK_URL = Regex("""location\.href='([^']+)'""")
        val PAGE_NUMBER = Regex("""[?&]page=(\d+)""")
        val NUMBER = Regex("""(\d+(?:\.\d+)?)""")
        val LOGIN_TITLE = Regex("""<title>([^<]*)</title>""", RegexOption.IGNORE_CASE)
    }
}
