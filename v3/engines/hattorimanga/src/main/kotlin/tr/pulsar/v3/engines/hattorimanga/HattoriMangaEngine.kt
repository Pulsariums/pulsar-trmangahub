/*
 * Hattori Manga motoru — hattorimanga.net (Next.js App Router).
 *
 * 2027-01-01 yeni yapı kanıtları (`.work/v3/tamir/hattori-*`):
 * - Liste/arama (POPULAR/CATALOG/SEARCH): GET /manga?page=N (arama: &q=...) -> HTML,
 *   kart `article.uzeri-kart`, link `a[href^="/manga/"]`, başlık `h3`, kapak
 *   `img.kapak-resim` (`/_next/image?url=...` → decode edilip `/api/files/...`).
 *   Sayfalama `a[href*="page="]`; toplam 40 seri tek sayfada ise bağlantı yoktur.
 * - Güncel (LATEST): GET /latest-chapters?page=N -> HTML, satır `a.uzeri-satir`,
 *   başlık `h3`, kapak `img.kapak-resim`, sayfalama aynı.
 * - Detay: GET /manga/{slug} -> `h1`, `meta[property=og:image]`,
 *   `p.whitespace-pre-line`, yazar/çizer `p` içindeki `/people/` anchor'ları,
 *   türler `a[href^="/manga?genre="]`. 18+ serilerde sunucu `gate-title` yaş kapısı
 *   döner; PUT /api/content-preferences `{"confirmAdult":true}` sonrası detay bir kez
 *   yeniden GET edilir (çerez istemcide kalır).
 * - Bölümler: GET /api/manga/{slug}/chapters (Accept: application/json) ->
 *   `{"chapters":[{slug,title,chapterNumber,...}]}`; tüm liste tek yanıtta gelir.
 *   API 403/HTML/boş dönerse detay HTML'i yaş kapısından geçirilip
 *   `a[href^="/manga/{slug}/"]` bölüm linklerinden liste kurulur.
 * - Sayfalar: GET /manga/{slug}/{chapter} -> üyelere özel; gövde yalnız üyelere
 *   açık duvarı (`yalnız üyeler okuyabilir` / `/giris?donus=`) içerirse `AuthRequired`.
 *   Girişli oturumda bölüm önce reklam kapısıdır (`/api/ouo/start?chapter=<id>`);
 *   kapı sayfası `AuthRequired(webViewUrl=<start>)` fırlatır, runtime görünür WebView'da
 *   kullanıcının reklam adımını geçmesini bekler. Geçilmiş sayfada RSC yükündeki
 *   `chapterImages` dizisi (imzalı `/api/files/uploads/chapters/...webp` URL'leri)
 *   sayfa listesini verir; yedek olarak `/api/reader/chapter` JSON'u ve eski
 *   `.image-wrapper img[data-src]` seçicisi denenir.
 * - Sıralama (STATIC): `sort=trend|popular|rating|added` (`/manga?sort=...` linkleri
 *   detay sayfasından doğrulandı); arama filtrelerinde uygulanır.
 *
 * Site Cloudflare Managed Challenge arkasında; çerez/UA runtime `NetworkProfile` /
 * `HARNESS_*` üzerinden gelir, motor sabit UA veya çerez taşımaz.
 */
package tr.pulsar.v3.engines.hattorimanga

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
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
import tr.pulsar.v3.core.FilterGroup
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterOption
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.HttpResponse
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
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

class HattoriMangaEngine : SourceEngine {

    override val id: EngineId = "hattorimanga"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.STATIC,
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

    private suspend fun catalogue(
        ctx: EngineContext,
        n: Int,
        sort: String? = null,
        failOnEmpty: Boolean = true,
    ): MangaPage {
        val base = base(ctx)
        val url = if (sort == null) {
            "$base/manga?page=$n"
        } else {
            "$base/manga?sort=${encode(sort)}&page=$n"
        }
        val doc = fetchDocument(ctx, url, "list")
        return parseCards(base, doc, url, n, failOnEmpty = failOnEmpty)
    }

    private suspend fun latest(ctx: EngineContext, n: Int): MangaPage {
        val base = base(ctx)
        val url = "$base/latest-chapters?page=$n"
        val doc = fetchDocument(ctx, url, "list:latest")
        val rows = doc.select("a.uzeri-satir[href^=\"/manga/\"]")
            .takeIf { it.isNotEmpty() }
            ?: doc.select("a.uzeri-satir")
        if (rows.isEmpty()) throw ParseFailure(id, "list:latest", "satır yok: $url")
        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>(rows.size)
        for (row in rows) {
            val href = row.attr("href").trim().takeIf { it.isNotEmpty() } ?: continue
            val mangaUrl = absolute(base, href) ?: continue
            if (!seen.add(mangaUrl)) continue
            val title = row.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: row.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: slugOf(mangaUrl)
                ?: continue
            val coverImg = row.selectFirst("img.kapak-resim") ?: row.selectFirst("img")
            items += MangaSummary(
                url = mangaUrl,
                title = title,
                coverUrl = coverUrl(base, coverImg),
            )
        }
        if (items.isEmpty()) throw ParseFailure(id, "list:latest", "güncel liste boş: $url")
        return MangaPage(items = items, next = nextPage(doc, n))
    }

    /** `article.uzeri-kart` kartlarını ortak biçimde çözer (liste ve arama). */
    private fun parseCards(
        base: String,
        doc: Document,
        url: String,
        n: Int,
        failOnEmpty: Boolean,
    ): MangaPage {
        val cards = doc.select("article.uzeri-kart")
        if (cards.isEmpty()) {
            if (failOnEmpty) throw ParseFailure(id, "list", "kart yok: $url")
            return MangaPage(items = emptyList(), next = null)
        }
        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>(cards.size)
        for (card in cards) {
            val href = card.selectFirst("a[href^=\"/manga/\"]")?.attr("href")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: card.select("a[href]").firstOrNull { it.attr("href").startsWith("/manga/") }
                    ?.attr("href")?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val mangaUrl = absolute(base, href) ?: continue
            if (!seen.add(mangaUrl)) continue
            val title = card.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: card.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val coverImg = card.selectFirst("img.kapak-resim") ?: card.selectFirst("img")
            items += MangaSummary(
                url = mangaUrl,
                title = title,
                coverUrl = coverUrl(base, coverImg),
            )
        }
        if (items.isEmpty()) {
            if (failOnEmpty) throw ParseFailure(id, "list", "kartlar süzüldü: $url")
            return MangaPage(items = emptyList(), next = null)
        }
        return MangaPage(items = items, next = nextPage(doc, n))
    }

    // ------------------------------------------------------------------ arama

    /** Arama `/manga?q={query}&page=N` HTML listesi; kart yapısı katalogla aynıdır. */
    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val text = query.text.trim()
        val n = pageNumber(page)
        val sort = sortOf(query)
        if (text.isEmpty()) return catalogue(ctx, n, sort, failOnEmpty = false)
        val base = base(ctx)
        val url = buildString {
            append("$base/manga?q=${encode(text)}&page=$n")
            if (sort != null) append("&sort=${encode(sort)}")
        }
        val doc = fetchDocument(ctx, url, "search")
        return parseCards(base, doc, url, n, failOnEmpty = false)
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(
        groups = listOf(
            FilterGroup(
                id = "sort",
                name = "Sıralama",
                type = FilterType.SORT,
                options = listOf(
                    FilterOption("trend", "Trend"),
                    FilterOption("popular", "Popüler"),
                    FilterOption("rating", "Puan"),
                    FilterOption("added", "Yeni Eklenen"),
                ),
            ),
        ),
    )

    /** `query.filters["sort"]` ilk boş olmayan değer; yalnız bilinen değerler geçer. */
    private fun sortOf(query: SearchQuery): String? =
        query.filters["sort"]
            ?.firstOrNull { it.trim().lowercase() in SORTS }
            ?.trim()
            ?.lowercase()

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = ref.url.trim()
        val response = fetchDetailHtml(ctx, url)
        val doc = Jsoup.parse(response.body, response.url)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "başlık yok: $url")

        val people = doc.select("p").firstOrNull { p ->
            p.select("a[href]").any { it.attr("href").startsWith("/people/") }
        }
        var author: String? = null
        var artist: String? = null
        if (people != null) {
            for (span in people.select("span")) {
                val label = span.text().trim()
                val value = span.selectFirst("a[href]")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: continue
                when {
                    label.startsWith("Yazar", ignoreCase = true) -> if (author == null) author = value
                    label.startsWith("Çizer", ignoreCase = true) ||
                        label.startsWith("Sanatçı", ignoreCase = true) -> if (artist == null) artist = value
                }
            }
            if (author == null || artist == null) {
                val names = people.select("a[href]")
                    .filter { it.attr("href").startsWith("/people/") }
                    .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
                if (author == null) author = names.getOrNull(0)
                if (artist == null) artist = names.getOrNull(1)
            }
        }

        val genres = doc.select("a[href]")
            .filter { it.attr("href").startsWith("/manga?genre=") }
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
            .distinct()

        val statusText = doc.select("span")
            .map { it.text().trim() }
            .firstOrNull { it.isNotEmpty() && parseStatus(it) != PublicationStatus.UNKNOWN }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")
                ?.takeIf { it.isNotBlank() }

        return MangaDetails(
            ref = MangaRef(url = url, nativeId = ref.nativeId ?: slugOf(url)),
            title = title,
            coverUrl = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { absolute(url, it) },
            description = doc.selectFirst("p.whitespace-pre-line")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() },
            author = author,
            artist = artist,
            status = parseStatus(statusText),
            genres = genres,
        )
    }

    private fun parseStatus(raw: String?): PublicationStatus {
        val v = raw?.lowercase().orEmpty()
        return when {
            v.contains("devam ediyor") || v.contains("ongoing") -> PublicationStatus.ONGOING
            v.contains("tamamland") || v.contains("completed") -> PublicationStatus.COMPLETED
            v.contains("ara ver") || v.contains("hiatus") -> PublicationStatus.HIATUS
            v.contains("iptal") || v.contains("cancelled") || v.contains("canceled") ->
                PublicationStatus.CANCELLED
            else -> PublicationStatus.UNKNOWN
        }
    }

    /**
     * Detay HTML'ini getirir; 18+ serilerde sunucunun döndürdüğü yaş kapısı
     * (`gate-title`) görülürse `PUT /api/content-preferences {"confirmAdult":true}`
     * yapılır ve detay bir kez daha GET edilir. Çerez runtime bridge'inin cookie
     * jar'ında kalır (JVM: InMemoryCookieJar, eklenti: PulsarCookieJar).
     */
    private suspend fun fetchDetailHtml(ctx: EngineContext, url: String): HttpResponse =
        fetchHtml(ctx, url, "details")

    private fun isAgeGate(body: String): Boolean =
        body.contains("gate-title") ||
            body.contains("18 yaşındayım veya daha büyüğüm") ||
            (body.contains("content-preferences") && body.contains("confirmAdult", ignoreCase = true))

    // ------------------------------------------------------------------ bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        pageNumber(page)
        val slug = ref.nativeId?.takeIf { it.isNotBlank() } ?: slugOf(ref.url)
            ?: throw ParseFailure(id, "chapters", "slug yok: ${ref.url}")
        val base = base(ctx)
        val manga = MangaRef(url = baseSlugUrl(base, ref, slug), nativeId = slug)
        var apiError: Throwable? = null
        try {
            val response = ctx.http.get(
                "$base/api/manga/$slug/chapters",
                mapOf(
                    "Accept" to "application/json",
                    "Referer" to "$base/manga/$slug",
                ),
            )
            if (response.status == 404) throw NotFound(id, response.url)
            if (response.status == 403) throw cfOrWaf(response)
            if (!response.ok) throw ParseFailure(id, "chapters", "HTTP ${response.status}: ${response.url}")
            val items = parseChaptersApi(response, base, slug, manga)
            if (items.isNotEmpty()) return ChapterPage(items = items, next = null)
            apiError = ParseFailure(id, "chapters", "API bölüm listesi boş: ${response.url}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotFound) {
            throw e
        } catch (e: Exception) {
            apiError = e
        }
        // API yoksa/başarısızsa detay HTML'indeki bölüm linklerine düş.
        val html = try {
            fetchDetailHtml(ctx, manga.url).body
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw apiError ?: e
        }
        val items = parseChaptersHtml(html, base, slug, manga)
        if (items.isEmpty()) {
            throw apiError ?: ParseFailure(id, "chapters", "bölüm listesi yok: ${manga.url}")
        }
        return ChapterPage(items = items, next = null)
    }

    private fun baseSlugUrl(base: String, ref: MangaRef, slug: String): String =
        ref.url.trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: "$base/manga/$slug"

    private fun parseChaptersApi(
        response: HttpResponse,
        base: String,
        slug: String,
        manga: MangaRef,
    ): List<ChapterRef> {
        val root = jsonObject(response.body, "chapters")
        val chapters = root.array("chapters")
            ?: throw ParseFailure(id, "chapters", "chapters yok: ${response.url}")
        return chapters.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val chapterSlug = obj.str("slug") ?: return@mapNotNull null
            val title = obj.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: chapterSlug
            val number = chapterNumber(obj, title, chapterSlug)
            ChapterRef(
                url = "$base/manga/$slug/$chapterSlug",
                name = title,
                number = number,
                manga = manga,
                nativeId = chapterSlug,
            )
        }
    }

    /**
     * Detay HTML bölüm listesi: `a[href^="/manga/{slug}/"]` (her biri tek bölüm
     * slug'ı); link metnindeki `Bölüm N` başlık ve numara için kullanılır.
     */
    private fun parseChaptersHtml(
        body: String,
        base: String,
        slug: String,
        manga: MangaRef,
    ): List<ChapterRef> {
        val doc = Jsoup.parse(body, manga.url)
        val prefix = "/manga/$slug/"
        val seen = HashSet<String>()
        val items = ArrayList<ChapterRef>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.attr("href").trim()
            if (!href.startsWith(prefix)) continue
            val chapterSlug = href.removePrefix(prefix)
                .substringBefore('?').substringBefore('#').substringBefore('/').trim()
            if (chapterSlug.isEmpty() || !seen.add(chapterSlug)) continue
            val text = anchor.text().trim()
            val title = CHAPTER_TITLE.find(text)?.value?.trim()?.takeIf { it.isNotEmpty() }
                ?: text.takeIf { it.isNotEmpty() }?.take(80)
                ?: chapterSlug
            val number = NUMBER.find(title)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: NUMBER.find(chapterSlug)?.groupValues?.get(1)?.toDoubleOrNull()
            items += ChapterRef(
                url = "$base/manga/$slug/$chapterSlug",
                name = title,
                number = number,
                manga = manga,
                nativeId = chapterSlug,
            )
        }
        return items
    }

    private fun chapterNumber(obj: JsonObject, title: String, slug: String): Double? {
        val direct = when (val element = obj["chapterNumber"]) {
            is JsonPrimitive -> element.doubleOrNull
                ?: element.contentOrNull?.trim()?.toDoubleOrNull()
            else -> null
        }
        return direct
            ?: NUMBER.find(title)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: NUMBER.find(slug)?.groupValues?.get(1)?.toDoubleOrNull()
    }

    // ------------------------------------------------------------------ sayfalar

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val chapterUrl = chapter.url.trim()
        val response = ctx.http.get(
            chapterUrl,
            mapOf("Accept" to HTML_ACCEPT),
        )
        if (response.status == 401) throw AuthRequired(id)
        if (response.status != 404 && !response.ok) {
            throw if (response.status == 403) cfOrWaf(response) else ParseFailure(id, "pages", "HTTP ${response.status}: $chapterUrl")
        }
        if (response.status == 404) throw NotFound(id, chapterUrl)
        if (isLoginPage(response)) throw AuthRequired(id)

        val baseUrl = base(ctx)
        val gateStart = gateStartUrl(baseUrl, response.body)
        val htmlImages = parseChapterImages(chapterUrl, response.body)
        if (htmlImages.isNotEmpty()) {
            return htmlImages.mapIndexed { index, url ->
                PageRef(index = index, url = url, referer = chapterUrl)
            }
        }

        // Eski `.image-wrapper img[data-src]` sayfası (geriye dönük uyumluluk).
        val doc = Jsoup.parse(response.body, response.url)
        val legacyImages = doc.select(".image-wrapper img[data-src]")
            .takeIf { it.isNotEmpty() }
            ?: doc.select("img[data-src]")
        if (legacyImages.isNotEmpty()) {
            val pages = legacyImages.mapIndexedNotNull { index, img ->
                val src = img.attr("data-src").trim().takeIf { it.isNotEmpty() }
                    ?: img.attr("abs:data-src").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapIndexedNotNull null
                val url = absolute(chapterUrl, src) ?: return@mapIndexedNotNull null
                PageRef(index = index, url = url, referer = chapterUrl)
            }
            if (pages.isNotEmpty()) return pages.mapIndexed { index, page -> page.copy(index = index) }
        }

        if (gateStart != null || isGateHtml(response.body)) {
            throw AuthRequired(id, webViewUrl = gateStart)
        }

        // HTML'de chapterImages yoksa API'den dene (aynı oturum çerezleriyle).
        val apiPages = fetchReaderPages(ctx, chapterUrl, gateStart)
        if (!apiPages.isNullOrEmpty()) return apiPages

        throw ParseFailure(id, "pages", "chapterImages/image-wrapper yok: $chapterUrl")
    }

    /**
     * Açık bölümün sayfaları: `/api/reader/chapter` POST `{manga, chapter}`
     * yanıtındaki `chapter.chapterImages` (imzalı URL'ler). 403 `{"code":"gate"}`
     * reklam kapısıdır; WebView adımı için `AuthRequired` fırlatır.
     */
    private suspend fun fetchReaderPages(
        ctx: EngineContext,
        chapterUrl: String,
        gateStart: String?,
    ): List<PageRef>? {
        val route = routeParts(chapterUrl) ?: return null
        val baseUrl = base(ctx)
        val payload = "{\"manga\":${JsonPrimitive(route.first)},\"chapter\":${JsonPrimitive(route.second)}}"
        val response = ctx.http.post(
            "$baseUrl/api/reader/chapter",
            payload,
            mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "Referer" to chapterUrl,
            ),
        )
        if (response.status == 401) throw AuthRequired(id)
        if (response.status == 404) throw NotFound(id, response.url)
        if (response.status == 403) {
            if (isGateResponse(response.body)) {
                throw AuthRequired(id, webViewUrl = gateStart)
            }
            throw cfOrWaf(response)
        }
        if (!response.ok) {
            throw ParseFailure(id, "pages", "reader HTTP ${response.status}: ${response.url}")
        }
        val root = jsonObject(response.body, "pages")
        val chapterObj = root["chapter"] as? JsonObject ?: return null
        val array = chapterObj.array("chapterImages") ?: return null
        val urls = array.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { absolute(chapterUrl, it) }
        }.distinct()
        if (urls.isEmpty()) return null
        return urls.mapIndexed { index, url ->
            PageRef(index = index, url = url, referer = chapterUrl)
        }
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

    private suspend fun fetchHtml(ctx: EngineContext, url: String, step: String): HttpResponse {
        var response = getHtmlOnce(ctx, url, step)
        // Yaş kapısı yalnız detayda değil, liste/arama/güncel sayfalarında da
        // görülebilir (çerezde onay yokken sunucu kart yerine gate döner).
        if (isAgeGate(response.body)) {
            val base = base(ctx)
            val put = ctx.http.put(
                "$base/api/content-preferences",
                CONFIRM_ADULT_BODY,
                mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "Referer" to url,
                ),
            )
            if (put.status == 403) throw cfOrWaf(put)
            if (!put.ok) throw ParseFailure(id, step, "age-gate PUT HTTP ${put.status}")
            response = getHtmlOnce(ctx, url, step)
            if (isAgeGate(response.body)) {
                throw ParseFailure(id, step, "yaş kapısı açılmadı: $url")
            }
        }
        return response
    }

    private suspend fun getHtmlOnce(ctx: EngineContext, url: String, step: String): HttpResponse {
        val response = ctx.http.get(
            url,
            mapOf(
                "Accept" to HTML_ACCEPT,
                "Referer" to (base(ctx) + "/"),
            ),
        )
        if (response.status == 403) throw cfOrWaf(response)
        if (response.status == 404) throw NotFound(id, url)
        if (!response.ok) throw ParseFailure(id, step, "HTTP ${response.status}: $url")
        return response
    }

    private suspend fun fetchDocument(ctx: EngineContext, url: String, step: String): Document {
        val response = fetchHtml(ctx, url, step)
        return Jsoup.parse(response.body, response.url)
    }

    private fun nextPage(doc: Document, n: Int): PageKey? {
        val maxPage = doc.select("a[href]")
            .mapNotNull {
                PAGE_NUMBER.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
            }
            .maxOrNull()
        return if (maxPage != null && n < maxPage) PageKey.Number(n + 1) else null
    }

    /**
     * Kapak URL'si: Next.js `srcset`inden liste kartına uygun en küçük yeterli
     * genişliği (tercihen 384w) seçer; kaynak `/_next/image?...&w=384` olarak
     * kalır. Eski davranış `w=3840` URL'sini orijinal büyük dosyaya (`/api/files/...`)
     * çeviriyordu ve 40 kartın tamamı için onlarca MB indiriliyordu.
     */
    private fun coverUrl(base: String, img: Element?): String? {
        if (img == null) return null
        val srcset = img.attr("srcset").split(',')
            .mapNotNull { part ->
                val pieces = part.trim().split(Regex("\\s+"))
                val url = pieces.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val width = pieces.getOrNull(1)?.trim()?.removeSuffix("w")?.toIntOrNull()
                url to width
            }
        val picked = srcset.filter { it.second != null }
            .minByOrNull { kotlin.math.abs((it.second ?: 0) - 384) }
            ?.first
        var raw = picked
            ?: img.attr("src").trim().takeIf { it.isNotEmpty() && !it.startsWith("data:") }
            ?: img.attr("data-src").trim().takeIf { it.isNotEmpty() }
            ?: return null
        if (raw.contains("/_next/image")) {
            raw = raw.replace(Regex("([?&]w=)\\d+"), "$1" + "384")
        }
        return absolute(base, raw)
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

    /**
     * Giriş duvarı tespiti. Başlıktaki genel `/giris` linki her sayfada olduğu
     * için tek başına duvar sayılmaz; duvar işaretleri: final URL `/giris`,
     * "yalnız üyeler okuyabilir" metni, bölüme geri dönen `/giris?donus=` linki
     * veya parola alanlı giriş formu.
     */
    private fun isLoginPage(response: HttpResponse): Boolean {
        val finalUrl = response.url.lowercase()
        if (finalUrl.contains("/giris")) return true
        val body = response.body
        if (body.contains("yalnız üyeler okuyabilir", ignoreCase = true)) return true
        if (body.contains("/giris?donus=")) return true
        if (body.contains("action=\"/giris\"") && body.contains("name=\"password\"")) return true
        val title = LOGIN_TITLE.find(body)?.groupValues?.get(1).orEmpty()
        return title.contains("Giriş Yap", ignoreCase = true) &&
            body.contains("name=\"password\"")
    }

    /** HTML'deki açık bölüm sayfaları: RSC yükünde `chapterImages` URL'leri. */
    private fun parseChapterImages(chapterUrl: String, body: String): List<String> {
        val decoded = body
            .replace("""\u0026""", "&")
            .replace("""\/""", "/")
            .replace("&amp;", "&")
        return CHAPTER_IMAGE_URL.findAll(decoded)
            .mapNotNull { match -> absolute(chapterUrl, match.value) }
            .distinct()
            .toList()
    }

    /** Reklam kapısı: `a[href=/api/ouo/start?chapter=...]` (HTML veya RSC). */
    private fun gateStartUrl(base: String, body: String): String? {
        val decoded = body
            .replace("""\u0026""", "&")
            .replace("""\/""", "/")
            .replace("&amp;", "&")
        val href = Jsoup.parse(decoded)
            .selectFirst("a[href*=/api/ouo/start]")
            ?.attr("href")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: GATE_HREF.find(decoded)?.groupValues?.get(1)
        return href?.let { absolute(base, it) }
    }

    private fun isGateHtml(body: String): Boolean =
        body.contains("/api/ouo/start?chapter=") ||
            body.contains("\"gate\":\"ouo\"") ||
            body.contains("\"gate\": \"ouo\"")

    private fun isGateResponse(body: String): Boolean =
        body.contains("\"gate\"") && body.contains("ouo", ignoreCase = true)

    /** `/manga/{mangaSlug}/{chapterSlug}` → (mangaSlug, chapterSlug). */
    private fun routeParts(url: String): Pair<String, String>? {
        val parts = uriPath(url)?.trim('/')?.split('/')?.filter { it.isNotEmpty() } ?: return null
        val index = parts.indexOf("manga")
        if (index < 0 || parts.size <= index + 2) return null
        return parts[index + 1] to parts[index + 2]
    }

    private fun jsonObject(body: String, step: String): JsonObject =
        runCatching { JSON.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw ParseFailure(id, step, "JSON nesne değil")

    private fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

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
        const val HTML_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        const val CONFIRM_ADULT_BODY = "{\"confirmAdult\":true}"
        val SORTS = setOf("trend", "popular", "rating", "added")
        val PAGE_NUMBER = Regex("""[?&]page=(\d+)""")
        val NUMBER = Regex("""(\d+(?:\.\d+)?)""")
        val CHAPTER_TITLE = Regex("""Bölüm\s+\d+(?:\.\d+)?""", RegexOption.IGNORE_CASE)
        val LOGIN_TITLE = Regex("""<title>([^<]*)</title>""", RegexOption.IGNORE_CASE)
        val CHAPTER_IMAGE_URL = Regex("""/api/files/uploads/chapters/[A-Za-z0-9_./?=&%:+-]+""")
        val GATE_HREF = Regex("""(/api/ouo/start\?chapter=[A-Za-z0-9_-]+)""")
    }
}
