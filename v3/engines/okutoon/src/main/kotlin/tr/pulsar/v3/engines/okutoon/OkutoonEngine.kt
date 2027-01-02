/**
 * OKUTOON — yeni motor TASLAĞI (derlenmedi, staging).
 *
 * Kanıtlanan yol (2026-12-05, curl + ADB; tarayıcı/APK yok):
 *   1) GET /api/v1/series?page=1                                  -> 200 JSON (24 kayıt, meta.total_pages=98)
 *   2) GET /api/v1/series?query={slug}                            -> 200 JSON; data[].id = seri kimliği
 *   3) GET /{slug}                                                -> 200 HTML (CF yok); bölüm listesi
 *      div.chapter-item[data-chapter-id][data-chapter-number] içinde gelir (chapter id buradan)
 *   4) GET https://cdn.okutoon.net/chapters/{sid}/{cid}/{slug}_bolum-{n}_{page:03d}.webp
 *      -> 200 image/webp; sayfa numarası 001'den başlar (000 -> 403)
 *   5) Sayfa sayısı: üstel arama (1,2,4,8,...) + ikili arama; her yoklama
 *      `Range: bytes=0-0` ile 1 bayt çeker (206 = var, 403 = yok). Bölüm 1 için 16 istekte 202.
 *
 * Kapalı yollar (kanıt: v3/tamir/11/okutoon/report.md):
 * - /api/v1/series/{id} ve alt uçları 403 app_required; chapter sayfası HTML'i CF challenge.
 * - CDN dizin listesi 403 AccessDenied; sayfa sayısı niteliği seri HTML'inde YOK
 *   (data-page-count/data-pages/data-total-pages/page_count/totalPages arandı, bulunamadı).
 * - Bölüm 12-14 için aynı dosya kalıbı 403; yeni şema çözülemedi (risk).
 *
 * Sözleşme notu: engine-core'da HEAD yok; yoklama GET + Range ile yapılır.
 */
package tr.pulsar.v3.engines.okutoon

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document as JsoupDocument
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
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.filterSearchRelevant
import java.net.URLEncoder
import java.util.Locale

class OkutoonEngine : SourceEngine {

    override val id: EngineId = "okutoon"

    /**
     * Liste ucu açık (200) ve varsayılan sıralama "newest"; POPULAR sıralaması
     * doğrulanmadığı için beyan edilmez. CATALOG aynı uçtan tüm kataloğu sayfalar.
     */
    override val capabilities = EngineCapabilities(
        lists = setOf(ListKind.LATEST, ListKind.CATALOG),
        search = true,
        // Tür listesi /api/v1/categories'tan çekilir; ağ başarısızsa params fallback kullanılır.
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        cloudflare = true,
    )

    override val paging = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ------------------------------------------------------------------ liste / arama

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val n = pageNumber(page)
        return seriesPage(ctx, "${ctx.baseUrl}/api/v1/series?page=$n", n)
    }

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val text = query.text.trim()
        val filters = query.filters
        val hasFilters = filters.values.any { values -> values.any { it.isNotBlank() } }
        if (text.isBlank() && !hasFilters) return MangaPage(emptyList(), null)
        val n = pageNumber(page)
        val queryParams = mutableListOf<String>()
        queryParams += "page=$n"
        if (text.isNotBlank()) queryParams += "q=${URLEncoder.encode(text, "UTF-8")}"
        filterValue(filters, FILTER_SORT)?.takeIf { it in SORT_VALUES }
            ?.let { queryParams += "sort=${encode(it)}" }
        filterValue(filters, FILTER_PERIOD)?.takeIf { it in PERIOD_VALUES }
            ?.let { queryParams += "period=${encode(it)}" }
        filterValue(filters, FILTER_STATUS)?.takeIf { it in STATUS_VALUES }
            ?.let { queryParams += "status=${encode(it)}" }
        filterValue(filters, FILTER_TYPE)?.takeIf { it in TYPE_VALUES }
            ?.let { queryParams += "type=${encode(it)}" }
        if (flagChecked(filters, FILTER_ONE_SHOT)) queryParams += "one_shot=1"
        if (flagChecked(filters, FILTER_DOUJINSHI)) queryParams += "doujinshi=1"
        if (flagChecked(filters, FILTER_HIDE_AI)) queryParams += "hide_ai=1"
        filterValue(filters, FILTER_MIN_CHAPTERS)?.toIntOrNull()
            ?.let { queryParams += "min_chapters=$it" }
        filterValue(filters, FILTER_MAX_CHAPTERS)?.toIntOrNull()
            ?.let { queryParams += "max_chapters=$it" }
        filters[FILTER_CATEGORIES].orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { queryParams += "categories%5B%5D=${encode(it)}" }

        val url = "${ctx.baseUrl.trimEnd('/')}/api/v1/series?${queryParams.joinToString("&")}"
        val result = seriesPage(ctx, url, n)
        if (text.isBlank()) return result
        // Site sorguya eşleşme bulamayınca popüler/katalog kayıtlarını döndürüyor
        // ("deli mühendis" -> "The Greatest Estate Developer"). Başlık alaka
        // süzgeci olmadan bu kartlar aramaya sızıyor.
        val items = filterSearchRelevant(result.items, text)
        return result.copy(items = items, total = items.size)
    }

    // ------------------------------------------------------------------ filtreler

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val paramCategories = genreOptionsFromParams(ctx)
        val categories = if (paramCategories.isNotEmpty()) {
            paramCategories
        } else {
            try {
                fetchCategories(ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }

        return FilterSchema(
            groups = buildList {
                add(
                    FilterGroup(
                        id = FILTER_SORT,
                        name = "Sıralama",
                        type = FilterType.SORT,
                        options = listOf(
                            FilterOption("newest", "En yeni"),
                            FilterOption("updated", "Son güncellenen"),
                            FilterOption("popular", "En popüler"),
                            FilterOption("rating", "En yüksek puan"),
                            FilterOption("az", "A-Z"),
                        ),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_PERIOD,
                        name = "Popülerlik dönemi",
                        type = FilterType.SELECT,
                        options = listOf(
                            FilterOption("daily", "Bugün"),
                            FilterOption("weekly", "Haftalık"),
                            FilterOption("monthly", "Aylık"),
                            FilterOption("all_time", "Tüm zamanlar"),
                        ),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_STATUS,
                        name = "Durum",
                        type = FilterType.SELECT,
                        options = listOf(
                            FilterOption("ongoing", "Devam ediyor"),
                            FilterOption("completed", "Tamamlandı"),
                            FilterOption("hiatus", "Ara verildi"),
                        ),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_TYPE,
                        name = "Tip",
                        type = FilterType.SELECT,
                        options = listOf(
                            FilterOption("manga", "Manga"),
                            FilterOption("webtoon", "Webtoon"),
                        ),
                    ),
                )
                add(flagGroup(FILTER_ONE_SHOT, "One-shot"))
                add(flagGroup(FILTER_DOUJINSHI, "Doujinshi"))
                add(flagGroup(FILTER_HIDE_AI, "AI çevirilerini gizle"))
                add(FilterGroup(id = FILTER_MIN_CHAPTERS, name = "En az bölüm", type = FilterType.TEXT))
                add(FilterGroup(id = FILTER_MAX_CHAPTERS, name = "En fazla bölüm", type = FilterType.TEXT))
                if (categories.isNotEmpty()) {
                    add(
                        FilterGroup(
                            id = FILTER_CATEGORIES,
                            name = "Türler",
                            type = FilterType.CHECK,
                            options = categories,
                        ),
                    )
                }
            },
        )
    }

    private fun flagGroup(id: String, label: String): FilterGroup = FilterGroup(
        id = id,
        name = label,
        type = FilterType.CHECK,
        options = listOf(FilterOption("1", label)),
    )

    private suspend fun fetchCategories(ctx: EngineContext): List<FilterOption> {
        val url = "${ctx.baseUrl.trimEnd('/')}/api/v1/categories"
        val response = ctx.http.get(url, headers = jsonHeaders(ctx))
        if (!response.ok) return emptyList()
        val root = Json.parseToJsonElement(response.body) as? JsonObject ?: return emptyList()
        val data = root["data"] as? JsonArray ?: return emptyList()
        return data.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.str("slug")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = obj.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: slug
            FilterOption(slug, name)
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

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private suspend fun seriesPage(ctx: EngineContext, url: String, current: Int): MangaPage {
        val response = ctx.http.get(url, headers = jsonHeaders(ctx))
        if (!response.ok) failHttp(response, url)
        val root = parseJson(response.body, "list")
        val data = root["data"] as? JsonArray ?: throw ParseFailure(id, "list", "data yok")
        val meta = root["meta"] as? JsonObject
        val totalPages = meta?.int("total_pages")
        val items = data.mapNotNull { element ->
            val s = element as? JsonObject ?: return@mapNotNull null
            val slug = s.str("slug") ?: return@mapNotNull null
            MangaSummary(
                url = "${ctx.baseUrl}/$slug",
                title = s.str("title") ?: slug,
                coverUrl = s.str("cover_url") ?: s.str("headline_url"),
            )
        }
        val next = if (totalPages != null && current < totalPages) PageKey.Number(current + 1) else null
        return MangaPage(items, next, total = meta?.int("total"))
    }

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val doc = html(ctx, ref.url)
        val title = doc.selectFirst("h1.series-detail-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: throw ParseFailure(id, "details", "başlık yok")
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".series-detail-cover")?.attr("data-full")?.takeIf { it.isNotBlank() }
        val alt = doc.selectFirst(".series-detail-alt-title")?.text()
            ?.split('·')?.map { it.trim() }?.filter { it.isNotBlank() }
            ?: emptyList()
        val genres = doc.select(".series-detail-genres a").map { it.text().trim() }.filter { it.isNotBlank() }
        val resolvedRef = ref.copy(nativeId = ref.nativeId ?: slugOf(ref.url))
        return MangaDetails(
            ref = resolvedRef,
            title = title,
            coverUrl = cover,
            description = doc.selectFirst(".series-detail-desc")?.text()?.trim()?.takeIf { it.isNotBlank() },
            author = doc.selectFirst(".series-detail-author")?.text()?.trim()?.takeIf { it.isNotBlank() },
            artist = null,
            status = statusOf(doc.body().text()),
            genres = genres,
            altTitles = alt,
        )
    }

    // ------------------------------------------------------------------ bölümler

    /**
     * Bölümler seri HTML'inde tek seferde gelir (sayfalama yok). Sıra sitedeki gibidir
     * (yeniden eskiye). `uploadedAt` verilmez: kaynak yalnız Türkçe tarih metni basıyor,
     * saat dilimi belirsiz; uydurma epoch yazılmaz.
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val doc = html(ctx, ref.url)
        val items = doc.select("div.chapter-item").mapNotNull { el ->
            val anchor = el.selectFirst("a.chapter-item-link") ?: return@mapNotNull null
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val chapterId = el.attr("data-chapter-id").takeIf { it.isNotBlank() }
            val number = el.attr("data-chapter-number-label").ifBlank { el.attr("data-chapter-number") }
                .toDoubleOrNull()
            val name = el.selectFirst(".chapter-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: href.substringAfterLast('/')
            ChapterRef(
                url = href,
                name = name,
                number = number,
                manga = ref,
                nativeId = chapterId,
            )
        }
        return ChapterPage(items, next = null, total = items.size)
    }

    // ------------------------------------------------------------------ sayfalar

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        // Bölüm HTML'i CF challenge arkasında; runtime WebView çözücüsü çerezi
        // aldıktan sonra HTML tüm sayfa URL'lerini (hash son ekli) taşır.
        // CDN yolu seri/bölüm başına hash içerdiği için kalıpla üretilemez.
        val doc = html(ctx, chapter.url)
        // 2026-12-05 ölçümü (bolum-1/13/14): her sayfa görseli hem `src` hem
        // `data-original-src` taşır; `data-src`, `srcset`, `<source>`, CSS
        // background-image ve script JSON bu üç bölümde 0 eşleşme verdi.
        val urls = LinkedHashSet<String>()
        for (img in doc.select("img")) {
            for (attr in PAGE_IMAGE_ATTRS) {
                val raw = img.attr(attr).trim()
                if (raw.isEmpty()) continue
                if (!raw.contains("cdn.okutoon.net/chapters/")) continue
                urls.add(absoluteUrl(ctx, raw))
            }
        }
        if (urls.isEmpty()) throw ParseFailure(id, "pages", "bölüm HTML'inde sayfa görseli yok")
        return urls.toList().mapIndexed { index, url ->
            PageRef(
                index = index,
                url = url,
                decode = ImageDecode.NONE,
                referer = chapter.url,
                // CDN hostu Android'de TLS/DPI nedeniyle bağlantı sıfırlıyor;
                // host görselini motorun TLS parçalı istemcisine köprüle.
                headers = mapOf("X-Pulsar-Proxy" to "1"),
            )
        }
    }

    /**
     * Host `SChapter` yalnız URL/ad/numara taşır; `nativeId` kaybolur. Bölüm
     * kimliğini seri HTML'indeki `data-chapter-id` alanından yeniden çöz.
     */
    private suspend fun resolveChapterMeta(
        ctx: EngineContext,
        slug: String,
        chapter: ChapterRef,
    ): Pair<String, Double>? {
        val directId = chapter.nativeId?.takeIf { it.isNotBlank() }
        val directNumber = chapter.number
        if (directId != null && directNumber != null) return directId to directNumber

        val doc = html(ctx, "${ctx.baseUrl}/$slug")
        val wanted = chapter.url.substringBefore('#').trimEnd('/').substringAfterLast('/')
        for (el in doc.select("div.chapter-item")) {
            val anchor = el.selectFirst("a[href]") ?: continue
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val tail = href.substringBefore('#').trimEnd('/').substringAfterLast('/')
            if (tail != wanted && el.attr("data-chapter-number") != wanted) continue
            val id = el.attr("data-chapter-id").takeIf { it.isNotBlank() } ?: continue
            val num = el.attr("data-chapter-number-label").ifBlank { el.attr("data-chapter-number") }
                .toDoubleOrNull()
                ?: Regex("""bolum-(\d+(?:[.-]\d+)?)""")
                    .find(wanted)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: continue
            return id to num
        }
        // URL'den numara çıkarılabiliyorsa kimlik yine HTML'den gerekir.
        return null
    }

    /**
     * Üstel + ikili arama: 1,2,4,... 200/206 dönerken iki katla, ilk 403'te dur;
     * sonra [lo, hi] aralığında ikili arama. Bölüm 1 için 16 istekte 202 bulundu.
     */
    private suspend fun probePageCount(
        ctx: EngineContext,
        urlFor: (Int) -> String,
        referer: String,
    ): Int {
        var hi = 1
        while (true) {
            val status = probe(ctx, urlFor(hi), referer)
            if (!existsStatus(status)) break
            if (hi >= MAX_PAGE_PROBE) throw ParseFailure(id, "pages", "sayfa sayısı sınırı aşıldı")
            hi *= 2
        }
        if (hi == 1) throw ParseFailure(id, "pages", "ilk sayfa yok (403)")
        var lo = hi / 2
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (existsStatus(probe(ctx, urlFor(mid), referer))) lo = mid else hi = mid
        }
        return lo
    }

    /** HEAD yok; Range ile 1 bayt çekilir: 206/200 = var, 403 = yok. */
    private suspend fun probe(ctx: EngineContext, url: String, referer: String): Int =
        ctx.http.get(
            url,
            headers = mapOf(
                "Range" to "bytes=0-0",
                "Accept" to "image/webp,image/*,*/*;q=0.8",
                "Referer" to referer,
            ),
        ).status

    private fun existsStatus(status: Int): Boolean = status in 200..299

    /** `/api/v1/series?query={slug}` içinden tam slug eşleşmesinin `id` değeri. */
    private suspend fun resolveSeriesId(ctx: EngineContext, slug: String): String? {
        val url = "${ctx.baseUrl}/api/v1/series?query=" + URLEncoder.encode(slug, "UTF-8")
        val response = ctx.http.get(url, headers = jsonHeaders(ctx))
        if (!response.ok) return null
        val data = runCatching { parseJson(response.body, "pages")["data"] as? JsonArray }.getOrNull()
            ?: return null
        return data.mapNotNull { it as? JsonObject }
            .firstOrNull { it.str("slug") == slug }
            ?.str("id")
    }

    // ------------------------------------------------------------------ görsel

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers + buildMap {
            put("Referer", page.referer ?: ctx.baseUrl)
            put("Accept", "image/webp,image/*,*/*;q=0.8")
        },
        decode = page.decode,
        expectedMime = null,
    )

    // ------------------------------------------------------------------ yardımcılar

    private fun absoluteUrl(ctx: EngineContext, raw: String): String = when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
        raw.startsWith("//") -> "https:$raw"
        else -> ctx.baseUrl + raw
    }

    private suspend fun html(ctx: EngineContext, url: String): JsoupDocument {
        val response = ctx.http.get(
            url,
            headers = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Referer" to ctx.baseUrl,
            ),
        )
        if (!response.ok) failHttp(response, url)
        return Jsoup.parse(response.body, response.url)
    }

    private fun jsonHeaders(ctx: EngineContext): Map<String, String> = mapOf(
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "${ctx.baseUrl}/",
    )

    private fun parseJson(body: String, step: String): JsonObject = try {
        Json.parseToJsonElement(body) as? JsonObject
            ?: throw ParseFailure(id, step, "kök nesne değil")
    } catch (e: ParseFailure) {
        throw e
    } catch (e: Exception) {
        throw ParseFailure(id, step, "JSON çözülemedi", e)
    }

    private fun failHttp(response: HttpResponse, url: String): Nothing = when (response.status) {
        404 -> throw NotFound(id, url)
        403 -> throw Blocked(id, 403, BlockKind.WAF)
        else -> throw ParseFailure(id, "http", "HTTP ${response.status}: $url")
    }

    private fun pageNumber(page: PageKey): Int = when (page) {
        is PageKey.Number -> page.value
        is PageKey.Offset -> page.value + 1
        else -> 1
    }

    private fun slugOf(url: String): String {
        val path = url.substringAfter("://", url).substringAfter('/', "")
        return path.split('/').filter { it.isNotBlank() }.firstOrNull()
            ?: url.trimEnd('/').substringAfterLast('/')
    }

    private fun formatNumber(n: Double): String =
        if (n == n.toLong().toDouble()) n.toLong().toString()
        else n.toString().trimEnd('0').trimEnd('.')

    private fun statusOf(text: String): PublicationStatus {
        val t = text.lowercase(Locale.ROOT)
        return when {
            "tamamland" in t -> PublicationStatus.COMPLETED
            "ara verildi" in t || "hiatus" in t -> PublicationStatus.HIATUS
            "iptal" in t || "cancelled" in t || "canceled" in t -> PublicationStatus.CANCELLED
            "devam ediyor" in t || "ongoing" in t -> PublicationStatus.ONGOING
            else -> PublicationStatus.UNKNOWN
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    companion object {
        private const val CDN_BASE = "https://cdn.okutoon.net"

        private const val FILTER_SORT = "sort"
        private const val FILTER_PERIOD = "period"
        private const val FILTER_STATUS = "status"
        private const val FILTER_TYPE = "type"
        private const val FILTER_ONE_SHOT = "one_shot"
        private const val FILTER_DOUJINSHI = "doujinshi"
        private const val FILTER_HIDE_AI = "hide_ai"
        private const val FILTER_MIN_CHAPTERS = "min_chapters"
        private const val FILTER_MAX_CHAPTERS = "max_chapters"
        private const val FILTER_CATEGORIES = "categories"

        private val SORT_VALUES = setOf("newest", "updated", "popular", "rating", "az")
        private val PERIOD_VALUES = setOf("daily", "weekly", "monthly", "all_time")
        private val STATUS_VALUES = setOf("ongoing", "completed", "hiatus")
        private val TYPE_VALUES = setOf("manga", "webtoon")

        /** Bölüm HTML'inde ölçülen sayfa görseli alanları (src + lazy kopyası). */
        private val PAGE_IMAGE_ATTRS = listOf("src", "data-src", "data-original-src")

        /** Emniyet tavanı: üstel arama bu değeri aşarsa motor hata verir. */
        private const val MAX_PAGE_PROBE = 8192
    }
}
