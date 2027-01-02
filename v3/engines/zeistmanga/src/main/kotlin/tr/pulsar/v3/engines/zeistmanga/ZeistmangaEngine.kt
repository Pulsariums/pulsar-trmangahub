package tr.pulsar.v3.engines.zeistmanga

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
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
import tr.pulsar.v3.core.RateLimited
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.Unsupported
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import org.jsoup.nodes.Document as JsoupDocument

/**
 * ZeistManga motoru — Blogger feed (`/feeds/posts/default/...?alt=json`) tabanlı 3 TR site.
 *
 * Davranış kaynağı: `.work/v3/team/17/report.md` §2/§3 (yerel Keiyoushi klonu, HEAD 5582de79).
 * Keiyoushi kodu kopyalanmadı; yalnız feed parametreleri, seçiciler ve sayfalama kuralları
 * yeniden yazıldı.
 *
 * Sayfalama sabitleri: manga listesi 20 (istek 21), bölüm feed'i 150. Siteye göre değişen
 * seçiciler/davranışlar `params`'tan okunur; `siteVariant` = `default|aesir|kaze|shadow`.
 *
 * i18n notu: Keiyoushi `Intl` setinde `tr` yoktur (ar/en/es/id/pt-BR). Filtre etiketleri
 * İngilizce kalır; TODO(1).
 *
 * TODO(4): AesirScans `getMangaByUrl` (bölüm linki → seri etiketi) sözleşmede yüzeyi
 * olmadığı için uygulanmadı; `SourceEngine` yalnız `MangaRef` alır.
 */
class ZeistmangaEngine : SourceEngine {

    override val id: EngineId = "zeistmanga"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        // TODO(2): Blogger CDN görsellerinin Referer gerektirdiği görülmedi; false bırakıldı.
        images = ImageHandling(referer = false),
        auth = AuthKind.NONE,
        related = true,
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
        return when (kind) {
            ListKind.POPULAR ->
                // AesirScans'ta popüler widget bozuk; popüler = son güncellemeler.
                if (supportsLatest(ctx)) popularPage(ctx, requested) else latestPage(ctx, requested)

            ListKind.LATEST -> latestPage(ctx, requested)

            // ZeistManga'nın ayrı bir katalog akışı yok.
            ListKind.CATALOG -> throw Unsupported(id, "list:catalog")
        }
    }

    /**
     * `popularMangaUrl(page) = baseUrl`; sayfa parametresi yok sayılır, `next = null`.
     * Seçiciler: `div.PopularPosts div.grid > figure` / `figcaption > a`.
     */
    private suspend fun popularPage(ctx: EngineContext, page: Int): MangaPage {
        if (page > 1) return MangaPage(items = emptyList(), next = null)
        val document = getDocument(ctx, ctx.baseUrl.trimEnd('/'), "list:popular")
        val items = document.select(popularItemSelector(ctx)).mapNotNull { element ->
            toPopularSummary(element, ctx)
        }.distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "list:popular", "popüler seçici boş")
        return MangaPage(items = items, next = null, total = items.size)
    }

    private fun toPopularSummary(element: Element, ctx: EngineContext): MangaSummary? {
        val title = element.selectFirst(popularTitleSelector(ctx))?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val urlSelector = popularUrlSelector(ctx)
        val anchor = if (urlSelector.isBlank()) element else element.selectFirst(urlSelector) ?: element
        val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
        val url = absoluteOrNull(href, ctx) ?: return null
        val cover = element.selectFirst("img")?.let { image ->
            absoluteOrNull(image.absUrl("src").ifBlank { image.attr("src") }, ctx)
        }
        return MangaSummary(url = url, title = title, coverUrl = cover)
    }

    /**
     * `GET {base}/feeds/posts/default/?orderby=published&max-results=21&start-index=20*(page-1)+1&q=...`
     * Devam kuralı: 21 kayıt geldiyse son kayıt atılır ve `next = Number(page+1)`.
     */
    private suspend fun latestPage(ctx: EngineContext, page: Int): MangaPage {
        val max = paramInt(ctx, "maxMangaResults", MAX_MANGA_RESULTS)
        val url = withQuery(
            apiUrl(ctx),
            linkedMapOf(
                "orderby" to "published",
                "max-results" to (max + 1).toString(),
                "start-index" to (max * (page - 1) + 1).toString(),
                "q" to categoryQuery(ctx, text = "", filters = emptyMap()),
            ),
        )
        val feed = fetchFeed(ctx, url, "list:latest")
        // AesirScans: bölümü olmayan boş seri sayfaları da `Series` etiketi taşıdığı için
        // liste akışına düşüyor; tek ek istekle bölümü olan serilerin etiketleri alınır.
        val allowed = if (paramBool(ctx, "requireChapterFeed", false)) {
            chapterLabelIndex(ctx)
        } else {
            null
        }
        // Son sayfadan sonra feed boş döner; bu hata değil, sayfalama sonudur.
        return feedPage(feed, page, max, ctx, allowEmpty = page > 1, allowedLabels = allowed)
    }

    /**
     * Bölüm postlarının `summary` feed'i tek istekte tüm seri etiketlerini döndürür.
     * `default` feed'i her postun `content` alanını da taşıdığı için 4 kat büyük;
     * `summary` kategori listesini korur ve 95 kayıtta ~185 KB.
     */
    private suspend fun chapterLabelIndex(ctx: EngineContext): Set<String> {
        val url = withQuery(
            summaryFeedUrl(ctx, chapterCategory(ctx)),
            linkedMapOf("max-results" to "500", "start-index" to "1"),
        )
        val feed = fetchFeed(ctx, url, "list:chapter-index")
        return feed.entries
            .flatMap { entry -> entry.arr("category").mapNotNull { it.str("term") } }
            .map { labelKey(it) }
            .toSet()
    }

    // ============================== Arama ==============================

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        val max = paramInt(ctx, "maxMangaResults", MAX_MANGA_RESULTS)

        suspend fun fetch(text: String): MangaPage {
            val url = withQuery(
                apiUrl(ctx),
                linkedMapOf(
                    "max-results" to (max + 1).toString(),
                    "start-index" to (max * (requested - 1) + 1).toString(),
                    "q" to categoryQuery(ctx, text, query.filters),
                ),
            )
            return feedPage(fetchFeed(ctx, url, "search"), requested, max, ctx, allowEmpty = true)
        }

        val exact = fetch(query.text)
        val term = query.text.trim()
        if (exact.items.isNotEmpty() || term.length <= 1) return exact

        // Blogger `q` tam sözcük eşler; küçük kataloglarda iki harflik terim boş döner.
        // Boş sonuçta ilk harfe (önek) düşülür; yine boşsa boş liste korunur.
        val prefix = fetch(term.take(1))
        return if (prefix.items.isNotEmpty()) prefix else exact
    }

    private fun feedPage(
        feed: Feed,
        page: Int,
        max: Int,
        ctx: EngineContext,
        allowEmpty: Boolean,
        allowedLabels: Set<String>? = null,
    ): MangaPage {
        val startIndex = max * (page - 1) + 1
        val hasNext = feed.entries.size == max + 1 &&
            (feed.total == null || startIndex + feed.entries.size <= feed.total)
        val visible = if (hasNext) feed.entries.dropLast(1) else feed.entries
        val summaries = visible.mapNotNull { toSummary(it, ctx) }
        val items = if (allowedLabels == null) {
            summaries
        } else {
            summaries.filter { labelKey(it.title) in allowedLabels }
        }
        if (summaries.isEmpty() && !allowEmpty) {
            throw ParseFailure(id, "list", "feed boş")
        }
        return MangaPage(
            items = items,
            next = if (hasNext) PageKey.Number(page + 1) else null,
            total = feed.total,
        )
    }

    private fun toSummary(entry: JsonObject, ctx: EngineContext): MangaSummary? {
        val title = entry.strOf("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val href = entry.alternateHref() ?: return null
        val url = absoluteOrNull(href, ctx) ?: return null
        val cover = entry.thumbnailUrl()?.let { absoluteOrNull(it, ctx) }
            ?: entry.strOf("content")?.let { firstImage(it, ctx) }
        return MangaSummary(url = url, title = title, coverUrl = cover)
    }

    // ============================== Filtreler ==============================

    /**
     * Varsayılan `hasFilters = false` → boş şema. Site `hasFilters=true` verirse statik
     * Status/Type/Language/Genre grupları döner. Etiketler İngilizce (TODO(1)).
     *
     * `filters.statusOptions`, `filters.typeOptions`, `filters.genreOptions`
     * (ve istenirse `filters.languageOptions`) `value|Label,...` biçiminde
     * verilirse varsayılan listenin yerine kullanılır (ör. NgamenKomik).
     */
    override suspend fun filters(ctx: EngineContext): FilterSchema {
        if (!paramBool(ctx, "hasFilters", false)) return FilterSchema(emptyList())

        val groups = mutableListOf<FilterGroup>()
        if (paramBool(ctx, "hasStatusFilter", true)) {
            val options = filterOptionParam(ctx, "statusOptions")
                ?.let { raw -> parseFilterOptions(raw) }
                ?: STATUS_OPTIONS
            groups += FilterGroup("status", "Status", FilterType.SELECT, options)
        }
        if (paramBool(ctx, "hasTypeFilter", true)) {
            val options = filterOptionParam(ctx, "typeOptions")
                ?.let { raw -> parseFilterOptions(raw) }
                ?: TYPE_OPTIONS
            groups += FilterGroup("type", "Type", FilterType.SELECT, options)
        }
        if (paramBool(ctx, "hasLanguageFilter", true)) {
            val options = filterOptionParam(ctx, "languageOptions")
                ?.let { raw -> parseFilterOptions(raw) }
                ?: LANGUAGE_OPTIONS
            groups += FilterGroup("language", "Language", FilterType.SELECT, options)
        }
        if (paramBool(ctx, "hasGenreFilter", true)) {
            val options = filterOptionParam(ctx, "genreOptions")
                ?.let { raw -> parseFilterOptions(raw) }
                ?: GENRES.map { FilterOption(it, it) }
            groups += FilterGroup("genre", "Genres", FilterType.CHECK, options)
        }
        return FilterSchema(groups)
    }

    /** `filters.<ad>Options` öncelikli; snake_case ve kısa `<ad>Options` varyantları da okunur. */
    private fun filterOptionParam(ctx: EngineContext, key: String): String? {
        val snakeKey = key.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase(Locale.ROOT)
        val camelFromSnake = snakeKey.split('_').joinToString("") { part ->
            part.replaceFirstChar { c -> c.uppercase() }
        }
        val candidates = listOf(
            "filters.$key",
            "filters_$key",
            "filters.$snakeKey",
            "filters_$snakeKey",
            "filters${key.replaceFirstChar { it.uppercase() }}",
            "filters$camelFromSnake",
            key,
            snakeKey,
        ).distinct()
        return candidates.firstNotNullOfOrNull { candidate ->
            ctx.param(candidate)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    /** `value|Label,...` listesini çözer; boşsa `null` döner. */
    private fun parseFilterOptions(raw: String): List<FilterOption>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val options = text.split(',').mapNotNull { entry ->
            val parts = entry.split('|')
            val value = parts.getOrNull(0)?.trim().orEmpty()
            if (value.isEmpty()) return@mapNotNull null
            val label = parts.getOrNull(1)?.trim().orEmpty().ifEmpty { value }
            FilterOption(value, label)
        }
        return options.takeIf { it.isNotEmpty() }
    }

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = absolute(ref.url, ctx)
        val document = getDocument(ctx, url, "details")
        val selectors = selectors(ctx)
        val root = document.selectFirst(selectors.details)
            ?: throw ParseFailure(id, "details", "detay kapsayıcısı yok: ${selectors.details}")

        val title = document.selectFirst(selectors.title)?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.title().trim()
        if (title.isEmpty()) throw ParseFailure(id, "details", "başlık yok")

        val description = root.select(selectors.description)
            .joinToString("\n\n") { it.text().trim() }
            .trim()
            .ifBlank { null }

        val genres = root.select(selectors.genres)
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        var author = selectors.author?.let { root.selectFirst(it)?.text()?.trim()?.ifBlank { null } }
        var artist = selectors.artist?.let { root.selectFirst(it)?.text()?.trim()?.ifBlank { null } }
        var status = parseStatus(selectors.status?.let { root.selectFirst(it)?.text() }.orEmpty())
        val altName = selectors.altName?.let {
            root.selectFirst(it)?.text()?.trim()?.ifBlank { null }
        }

        // `.y6x11p` / `.meta-item` / `.infotable .fmed` bilgi satırları.
        selectors.info?.let { infoSelector ->
            root.select(infoSelector).forEach { element ->
                val infoText = element.ownText().trim().ifEmpty {
                    selectors.infoTitle?.let { element.selectFirst(it)?.text()?.trim() }.orEmpty()
                }
                val value = selectors.infoDescription
                    ?.let { element.select(it)?.text()?.trim() }
                    .orEmpty()
                when {
                    status == PublicationStatus.UNKNOWN && matchesAny(infoText, STATUS_LABELS) ->
                        status = parseStatus(value)

                    author == null && matchesAny(infoText, AUTHOR_LABELS) ->
                        author = value.ifBlank { null }

                    artist == null && matchesAny(infoText, ARTIST_LABELS) ->
                        artist = value.ifBlank { null }
                }
            }
        }

        // KazeScans: "Yazar" satırı hem yazar hem çizer kabul edilir.
        if (variant(ctx) == VARIANT_KAZE && artist == null) artist = author

        val canonical = url.substringBefore('?').substringBefore('#')
        // Blogger gönderi kimliği (`article#post-<id>`); yoksa kanonik yol kullanılır.
        val nativeId = root.id().trim().removePrefix("post-").takeIf { it.isNotEmpty() }
            ?: canonical.removePrefix(ctx.baseUrl.trimEnd('/')).trim('/').ifEmpty { null }
        return MangaDetails(
            ref = MangaRef(url = canonical, nativeId = nativeId),
            title = title,
            coverUrl = root.selectFirst(selectors.thumbnail)?.let { image ->
                absoluteOrNull(image.absUrl("src").ifBlank { image.attr("src") }, ctx)
            },
            description = description,
            author = author,
            artist = artist,
            status = status,
            genres = genres,
            altTitles = listOfNotNull(altName).filterNot { it.equals(title, ignoreCase = true) },
        )
    }

    // ============================== Bölümler ==============================

    /**
     * Bölüm feed'i her çağrıda manga sayfasından yeniden çözülür.
     * TODO(3): Keiyoushi feed URL'ini `memo["feedUrl"]`de saklıyor; motor durumsuz olduğu
     * için bu önbellek yok, detay+bölüm açılışında sayfa iki kez istenir.
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        val max = paramInt(ctx, "maxChapterResults", MAX_CHAPTER_RESULTS)
        val mangaUrl = absolute(ref.url, ctx)
        val document = getDocument(ctx, mangaUrl, "chapters")
        val feedUrl = chapterFeedUrl(ctx, document)

        val startIndex = max * (requested - 1) + 1
        val pagedUrl = withQuery(
            feedUrl,
            linkedMapOf(
                "start-index" to startIndex.toString(),
                "max-results" to max.toString(),
            ),
        )
        val feed = fetchFeed(ctx, pagedUrl, "chapters")
        val category = chapterCategory(ctx)
        val entries = feed.entries.filter { entry ->
            entry.arr("category").any { it.str("term") == category }
        }
        // Blogger feed'i aynı gönderiyi iki kez döndürebilir; URL'ye göre tekilleştir.
        val items = entries.mapNotNull { toChapter(it, ref, ctx) }.distinctBy { it.url }

        val total = feed.total
        val next = when {
            total != null && startIndex + feed.entries.size <= total ->
                PageKey.Number(requested + 1)

            total == null && feed.entries.size == max ->
                PageKey.Number(requested + 1)

            else -> null
        }
        return ChapterPage(items = items, next = next, total = total)
    }

    private fun toChapter(entry: JsonObject, ref: MangaRef, ctx: EngineContext): ChapterRef? {
        val title = entry.strOf("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val href = entry.alternateHref() ?: return null
        val url = absoluteOrNull(href, ctx) ?: return null
        val published = entry.strOf("published")
        val updated = entry.strOf("updated")
        val date = if (paramBool(ctx, "preferChapterUpdatedDate", false)) {
            updated ?: published
        } else {
            published ?: updated
        }
        return ChapterRef(
            url = url,
            name = title,
            // Blogger feed ayrı alan vermez; numara başlıktaki "Bölüm 25" ifadesinden
            // doğrudan okunur (tahmin değil). Bulunamazsa null kalır (sözleşme §2.2).
            number = chapterNumber(title),
            manga = ref,
            nativeId = null,
            uploadedAt = parseDateMs(date),
            locked = false,
        )
    }

    // ============================== Sayfalar ==============================

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val images = when (variant(ctx)) {
            // AesirScans: okuyucu sayfası içeriği script'ten yazdığı için sayfalar feed'deki
            // post `content` alanından alınır.
            VARIANT_AESIR -> aesirPageImages(ctx, chapter)

            else -> {
                val document = getDocument(ctx, chapter.url, "pages")
                document.select(pageListImageSelector(ctx)).mapNotNull { image ->
                    image.absUrl("src").ifBlank { image.attr("src") }.takeIf { it.isNotBlank() }
                }
            }
        }

        val filtered = if (paramBool(ctx, "skipPreviewImages", variant(ctx) == VARIANT_KAZE)) {
            images.filterNot { it.contains(PREVIEW_TOKEN) }
        } else {
            images
        }

        val resolved = filtered.mapNotNull { absoluteOrNull(it, ctx) }.distinct()
        if (resolved.isEmpty()) throw ParseFailure(id, "pages", "sayfa görseli yok")
        return resolved.mapIndexed { index, url ->
            PageRef(index = index, url = url, decode = ImageDecode.NONE, referer = null)
        }
    }

    private suspend fun aesirPageImages(ctx: EngineContext, chapter: ChapterRef): List<String> {
        val url = withQuery(
            apiUrl(ctx),
            linkedMapOf("path" to uriPath(chapter.url)),
        )
        val feed = fetchFeed(ctx, url, "pages")
        val entry = feed.entries.firstOrNull()
            ?: throw ParseFailure(id, "pages", "bölüm postu feed'de yok")
        val html = entry.strOf("content")
            ?: throw ParseFailure(id, "pages", "post content yok")
        return Jsoup.parseBodyFragment(html, ctx.baseUrl)
            .select("img[src]")
            .map { it.absUrl("src").ifBlank { it.attr("src") } }
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers,
        decode = page.decode,
        expectedMime = null,
    )

    // ============================== Feed / URL akışı ==============================

    private suspend fun fetchFeed(ctx: EngineContext, url: String, step: String): Feed {
        val response = ctx.http.get(url, mapOf("X-Requested-With" to "XMLHttpRequest"))
        ensureOk(response, step)
        val root = parseObject(response.body, step)
        return Feed.parse(root) ?: throw ParseFailure(id, step, "feed nesnesi yok")
    }

    private suspend fun getDocument(ctx: EngineContext, url: String, step: String): JsoupDocument {
        val response = ctx.http.get(url)
        ensureOk(response, step)
        return Jsoup.parse(response.body, response.url)
    }

    private suspend fun chapterFeedUrl(ctx: EngineContext, document: JsoupDocument): String {
        val category = chapterCategory(ctx)
        return when (variant(ctx)) {
            VARIANT_AESIR -> {
                // "#chapterlist" `data-label`; `[',]` karakterleri silinir.
                val label = document.selectFirst("#chapterlist")?.attr("data-label")
                    ?.replace(LABEL_STRIP_REGEX, "")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw ParseFailure(id, "chapters", "#chapterlist data-label yok")
                apiUrl(ctx, category, label)
            }

            VARIANT_KAZE -> {
                val script = document.selectFirst(scriptSelector(ctx))
                    ?: throw ParseFailure(id, "chapters", "bölüm script'i yok")
                val feed = chapterFeedRegex(ctx).find(script.html())
                    ?.groupValues?.get(1)
                    ?.takeIf { it.isNotBlank() }
                    ?: throw ParseFailure(id, "chapters", "bölüm feed etiketi yok")
                apiUrl(ctx, category, feed)
            }

            else -> defaultChapterFeedUrl(ctx, document, category)
        }
    }

    private suspend fun defaultChapterFeedUrl(
        ctx: EngineContext,
        document: JsoupDocument,
        category: String,
    ): String {
        val script = document.selectFirst(scriptSelector(ctx))
        if (script == null) {
            return try {
                oldChapterFeedUrl(ctx, document)
            } catch (e: ParseFailure) {
                newChapterFeedUrl(ctx, document)
            }
        }
        val feed = chapterFeedRegex(ctx).find(script.html())
            ?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?: document.title().trim()
        if (feed.isEmpty()) throw ParseFailure(id, "chapters", "bölüm feed adı yok")
        return apiUrl(ctx, category, feed)
    }

    /** Eski düzen: `#myUL > script[src]` içindeki `...?...` yolu. */
    private fun oldChapterFeedUrl(ctx: EngineContext, document: JsoupDocument): String {
        val script = document.selectFirst("#myUL > script")
            ?: throw ParseFailure(id, "chapters", "#myUL script yok")
        val feed = OLD_FEED_REGEX.find(script.attr("src"))
            ?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?: throw ParseFailure(id, "chapters", "eski feed yolu yok")
        return ctx.baseUrl.trimEnd('/') + feed + "?alt=json"
    }

    /** Yeni düzen: `#latest > script` içindeki `label = '...'`. */
    private fun newChapterFeedUrl(ctx: EngineContext, document: JsoupDocument): String {
        var regex = chapterFeedRegex(ctx)
        var script = document.selectFirst(scriptSelector(ctx))
        if (script == null) {
            script = document.selectFirst("#latest > script")
                ?: throw ParseFailure(id, "chapters", "#latest script yok")
            regex = NEW_FEED_REGEX
        }
        val feed = regex.find(script.html())
            ?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?: throw ParseFailure(id, "chapters", "yeni feed etiketi yok")
        return withQuery(
            apiUrl(ctx, feed),
            linkedMapOf("start-index" to "1", "max-results" to "999999"),
        )
    }

    /**
     * `{base}/feeds/posts/default/` kökü. `feed` verilirse `-/{feed}`; `label` verilirse
     * `-/{feed}/{label}` eklenir (AesirScans seri etiketi).
     */
    private fun apiUrl(ctx: EngineContext, feed: String = "", label: String? = null): String {
        val base = ctx.baseUrl.trimEnd('/')
        return when {
            label != null ->
                "$base/feeds/posts/default/-/${encodePathSegments(feed)}/${encodePathSegments(label)}?alt=json"

            feed.isNotBlank() ->
                "$base/feeds/posts/default/-/${encodePathSegments(feed)}?alt=json"

            else -> "$base/feeds/posts/default/?alt=json"
        }
    }

    /** `summary` feed: `content` yerine `summary` taşır, `category` listesi aynıdır. */
    private fun summaryFeedUrl(ctx: EngineContext, feed: String): String {
        val base = ctx.baseUrl.trimEnd('/')
        return "$base/feeds/posts/summary/-/${encodePathSegments(feed)}?alt=json"
    }

    /**
     * Etiket/başlık karşılaştırma anahtarı. Site etiketi post başlığından üretiyor ama
     * noktalama farkı olabiliyor ("Erkek Tanrı; İmajım…" etiketi, başlıkta virgül);
     * harf/rakam dışını atınca iki biçim eşleşir.
     */
    private fun labelKey(value: String): String =
        value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    /**
     * `q` ifadesi (Keiyoushi `addCategoryLabels`):
     * `{label:"Series" ...}` + `-label:"Anime" ...` + sorgu **veya** filtre etiketleri.
     */
    private fun categoryQuery(ctx: EngineContext, text: String, filters: FilterState): String {
        val included = paramList(ctx, "includedCategories") ?: DEFAULT_INCLUDED_CATEGORIES
        val excluded = paramList(ctx, "excludedCategories")
            ?: DEFAULT_EXCLUDED_CATEGORIES + chapterCategory(ctx)

        return buildString {
            append("{")
            included.forEach { append("label:\"$it\" ") }
            append("}")
            excluded.forEach { append("-label:\"${it.trim()}\" ") }
            if (text.isNotBlank()) {
                append(text.trim())
            } else {
                listOf("status", "type", "language", "genre").forEach { key ->
                    filters[key]?.sorted()?.filter { it.isNotBlank() }?.forEach { value ->
                        append("label:\"$value\" ")
                    }
                }
            }
        }.trim()
    }

    private fun withQuery(url: String, params: Map<String, String>): String {
        val withoutFragment = url.substringBefore('#')
        val base = withoutFragment.substringBefore('?')
        val existing = withoutFragment.substringAfter('?', "")
        val query = LinkedHashMap<String, String>()

        if (existing.isNotBlank()) {
            existing.split('&').forEach { pair ->
                val key = pair.substringBefore('=')
                if (key.isNotBlank()) {
                    query[key] = URLDecoder.decode(pair.substringAfter('=', ""), StandardCharsets.UTF_8)
                }
            }
        }
        query.putAll(params)
        if (query.isEmpty()) return base
        return base + "?" + query.entries.joinToString("&") { (key, value) ->
            "${enc(key)}=${enc(value)}"
        }
    }

    // ============================== Seçiciler (site verisi) ==============================

    /**
     * `siteVariant` parametresi yoksa host'tan türetilir. Veri setlerinde parametre
     * boş bırakıldığı için (merged.json) türetme zorunlu: aksi halde Aesir/Kaze
     * varsayılan seçicilerle okunur ve popüler/detay seçicileri boş döner.
     */
    private fun variant(ctx: EngineContext): String {
        ctx.param("siteVariant")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { return it.lowercase(Locale.ROOT) }
        val host = try {
            URI(ctx.baseUrl).host.orEmpty().lowercase(Locale.ROOT)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
        return when {
            host.contains("aesirscans") -> VARIANT_AESIR
            host.contains("kazescans") -> VARIANT_KAZE
            host.contains("shadow") -> VARIANT_SHADOW
            else -> VARIANT_DEFAULT
        }
    }

    private fun supportsLatest(ctx: EngineContext): Boolean =
        ctx.param("supportsLatest")?.toBooleanStrictOrNull() ?: (variant(ctx) != VARIANT_AESIR)

    private fun chapterCategory(ctx: EngineContext): String =
        ctx.param("chapterCategory") ?: when (variant(ctx)) {
            VARIANT_KAZE -> "Bölüm"
            else -> "Chapter"
        }

    private fun popularItemSelector(ctx: EngineContext): String =
        ctx.param("popularItemSelector") ?: when (variant(ctx)) {
            VARIANT_KAZE -> "div.PopularPosts a.pick-card"
            VARIANT_SHADOW -> ".PopularPosts article"
            else -> "div.PopularPosts div.grid > figure"
        }

    private fun popularTitleSelector(ctx: EngineContext): String =
        ctx.param("popularTitleSelector") ?: when (variant(ctx)) {
            VARIANT_KAZE -> ".pick-title"
            VARIANT_SHADOW -> ".post-title a"
            else -> "figcaption > a"
        }

    private fun popularUrlSelector(ctx: EngineContext): String =
        ctx.param("popularUrlSelector") ?: when (variant(ctx)) {
            VARIANT_KAZE -> ""
            VARIANT_SHADOW -> ".item-thumbnail > a"
            else -> "figcaption > a"
        }

    private fun scriptSelector(ctx: EngineContext): String =
        ctx.param("scriptSelector") ?: when (variant(ctx)) {
            VARIANT_KAZE -> "script:containsData(loadChapterGrid)"
            else -> "#clwd > script"
        }

    private fun chapterFeedRegex(ctx: EngineContext): Regex {
        ctx.param("chapterFeedRegex")?.takeIf { it.isNotBlank() }?.let { return Regex(it) }
        return when (variant(ctx)) {
            VARIANT_KAZE -> KAZE_FEED_REGEX
            else -> DEFAULT_FEED_REGEX
        }
    }

    private fun pageListImageSelector(ctx: EngineContext): String =
        ctx.param("pageListSelector") ?: when (variant(ctx)) {
            VARIANT_KAZE -> "div.reader-content img[src]"
            VARIANT_SHADOW -> "div.separator img[src]"
            else -> "div.check-box div.separator img[src]"
        }

    private fun selectors(ctx: EngineContext): Selectors {
        val base = Selectors(
            details = ctx.param("detailsSelector") ?: ".grid.gtc-235fr",
            thumbnail = ctx.param("thumbnailSelector") ?: "img",
            description = ctx.param("descriptionSelector") ?: "#synopsis",
            genres = ctx.param("genresSelector") ?: "div.mt-15 > a[rel=tag]",
            author = ctx.param("authorSelector") ?: "span#author",
            artist = ctx.param("artistSelector") ?: "span#artist",
            altName = ctx.param("altNameSelector") ?: "header > p",
            status = ctx.param("statusSelector") ?: "span[data-status]",
            title = ctx.param("titleSelector") ?: "h1.entry-title",
            info = ctx.param("infoSelector") ?: ".y6x11p",
            infoTitle = ctx.param("infoTitleSelector") ?: "strong",
            infoDescription = ctx.param("infoDescriptionSelector") ?: "span.dt",
        )
        return when (variant(ctx)) {
            VARIANT_AESIR -> base.copy(
                details = ctx.param("detailsSelector") ?: "article.hentry",
                thumbnail = ctx.param("thumbnailSelector") ?: ".entry-content .separator img",
                description = ctx.param("descriptionSelector") ?: ".synopsis",
                genres = ctx.param("genresSelector")
                    ?: "h1.entry-title + div > span:first-child, a[rel=tag]",
                status = ctx.param("statusSelector") ?: "h1.entry-title + div > span:last-child",
                altName = ctx.param("altNameSelector")
                    ?: ".infotable .fmed:has(b:matchesOwn(^Orijinal isim\$)) span",
                info = ctx.param("infoSelector") ?: ".infotable .fmed",
                infoTitle = ctx.param("infoTitleSelector") ?: "b",
                infoDescription = ctx.param("infoDescriptionSelector") ?: "span",
            )

            VARIANT_KAZE -> base.copy(
                details = ctx.param("detailsSelector") ?: ".series-container",
                thumbnail = ctx.param("thumbnailSelector") ?: ".series-cover img",
                description = ctx.param("descriptionSelector") ?: ".series-summary p",
                genres = ctx.param("genresSelector") ?: ".series-tags .series-tag",
                author = null,
                artist = null,
                status = null,
                altName = null,
                info = ctx.param("infoSelector") ?: ".meta-item",
                infoTitle = ctx.param("infoTitleSelector") ?: ".meta-label",
                infoDescription = ctx.param("infoDescriptionSelector") ?: ".meta-value",
            )

            VARIANT_SHADOW -> base.copy(
                details = ctx.param("detailsSelector") ?: "#main",
            )

            else -> base
        }
    }

    // ============================== Yardımcılar ==============================

    private fun parseStatus(raw: String): PublicationStatus {
        val value = raw.trim().lowercase(Locale.ROOT)
        return when {
            value in STATUS_ONGOING -> PublicationStatus.ONGOING
            value in STATUS_COMPLETED -> PublicationStatus.COMPLETED
            value in STATUS_HIATUS -> PublicationStatus.HIATUS
            value in STATUS_CANCELLED -> PublicationStatus.CANCELLED
            else -> PublicationStatus.UNKNOWN
        }
    }

    private fun matchesAny(value: String, labels: List<String>): Boolean =
        labels.any { value.contains(it, ignoreCase = true) }

    private fun firstImage(html: String, ctx: EngineContext): String? {
        if (html.isBlank()) return null
        val image = Jsoup.parseBodyFragment(html, ctx.baseUrl).selectFirst("img[src]")
            ?: return null
        return absoluteOrNull(image.absUrl("src").ifBlank { image.attr("src") }, ctx)
    }

    private fun absoluteOrNull(raw: String, ctx: EngineContext): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) {
            return null
        }
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        if (value.startsWith("//")) return "https:$value"
        return "${ctx.baseUrl.trimEnd('/')}/${value.trimStart('/')}"
    }

    private fun absolute(raw: String, ctx: EngineContext): String =
        absoluteOrNull(raw, ctx) ?: throw ParseFailure(id, "url", "geçersiz URL: $raw")

    private fun uriPath(url: String): String =
        try {
            URI(url).rawPath ?: "/"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            url.substringBefore('?').substringBefore('#')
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

    private fun parseObject(body: String, step: String): JsonObject =
        try {
            JSON.parseToJsonElement(body).jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, step, "geçersiz JSON", e)
        }

    private fun paramList(ctx: EngineContext, key: String): List<String>? =
        ctx.param(key)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }

    private fun paramBool(ctx: EngineContext, key: String, default: Boolean): Boolean =
        ctx.param(key)?.toBooleanStrictOrNull() ?: default

    private fun paramInt(ctx: EngineContext, key: String, default: Int): Int =
        ctx.param(key)?.toIntOrNull() ?: default

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")

        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(
            id,
            "$op PAGE bekler, Cursor geldi",
        )
    }

    private fun encodePath(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    /** `addPathSegments` davranışı: `/` ayırıcı kalır, her parça ayrı kodlanır. */
    private fun encodePathSegments(value: String): String =
        value.split('/').joinToString("/") { encodePath(it) }

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun chapterNumber(title: String): Double? {
        // Bölüm işaretçisinden sonraki sayı esastır; "المجلد 37 - الفصل 389" gibi
        // başlıklarda cilt numarası bölüm sanılmaz. Yalnız cilt varsa null kalır.
        val numbers = NUMBER_REGEX.findAll(title).map { it.groupValues[1] }.toList()
        val marked = CHAPTER_NUMBER_REGEX.findAll(title).lastOrNull()
            ?.groupValues?.get(1)
            ?: JAPANESE_CHAPTER_REGEX.find(title)?.groupValues?.get(1)
        if (marked == null && numbers.size == 1 && VOLUME_REGEX.containsMatchIn(title)) {
            return null
        }
        return (marked ?: numbers.lastOrNull())
            ?.replace(',', '.')
            ?.toDoubleOrNull()
    }

    private fun parseDateMs(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            try {
                OffsetDateTime.parse(value).toInstant().toEpochMilli()
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: Exception) {
                null
            }
        }
    }

    private data class Selectors(
        val details: String,
        val thumbnail: String,
        val description: String,
        val genres: String,
        val author: String?,
        val artist: String?,
        val altName: String?,
        val status: String?,
        val title: String,
        val info: String?,
        val infoTitle: String?,
        val infoDescription: String?,
    )

    private class Feed(val entries: List<JsonObject>, val total: Int?) {
        companion object {
            fun parse(root: JsonObject): Feed? {
                val feed = root["feed"] as? JsonObject ?: return null
                val entries = (feed["entry"] as? JsonArray)
                    ?.mapNotNull { it as? JsonObject }
                    .orEmpty()
                val total = (feed["openSearch\$totalResults"] as? JsonObject)
                    ?.t()
                    ?.toIntOrNull()
                return Feed(entries, total)
            }
        }
    }

    private companion object {
        const val VARIANT_DEFAULT = "default"
        const val VARIANT_AESIR = "aesir"
        const val VARIANT_KAZE = "kaze"
        const val VARIANT_SHADOW = "shadow"

        // 20, 18 serilik AesirScans kataloğunda tek sayfa üretiyordu (2. sayfa boş).
        // 12, sitenin görünür "son güncellemeler" sayısıyla aynı ve ikinci sayfayı açar.
        const val MAX_MANGA_RESULTS = 12
        const val MAX_CHAPTER_RESULTS = 150
        const val PREVIEW_TOKEN = "on-izleme"

        val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        val DEFAULT_FEED_REGEX = Regex("""clwd\.run\(["'](.*?)["']\)""")
        val KAZE_FEED_REGEX = Regex("""loadChapterGrid\(["'](.*?)["']\)""")
        val NEW_FEED_REGEX = Regex("""label\s*=\s*'([^']+)'""")
        val OLD_FEED_REGEX = Regex("""([^']+)\?""")
        val LABEL_STRIP_REGEX = Regex("[',]")
        val CHAPTER_NUMBER_REGEX = Regex(
            """(?i)(?<!\p{L})(?:bölüm|bolum|chapter|chap|ch\.?)\s*[:#\-]?\s*(\d+(?:[.,]\d+)?)""",
        )
        val JAPANESE_CHAPTER_REGEX = Regex(
            """第\s*(\d+(?:[.,]\d+)?)\s*[話话章回]""",
        )
        val VOLUME_REGEX = Regex(
            """(?i)(?<!\p{L})(?:المجلد|volume|vol\.?|cilt|巻)""",
        )
        val NUMBER_REGEX = Regex("""(\d+(?:[.,]\d+)?)""")

        val DEFAULT_INCLUDED_CATEGORIES = listOf(
            "Series",
            "Manga",
            "Manhwa",
            "Manhua",
            "Doujinshi",
            "Web Novel (JP)",
            "Web Novel (KR)",
            "Web Novel (CN)",
        )
        val DEFAULT_EXCLUDED_CATEGORIES = listOf("Anime", "Novel", "Novela")

        val STATUS_LABELS = listOf("Status", "Estado", "الحالة", "Durum")
        val AUTHOR_LABELS = listOf("Author", "Autor", "Mangaka", "الكاتب", "Yazar")
        val ARTIST_LABELS = listOf("Artist", "Artista", "الرسام", "Çizer")

        val STATUS_ONGOING = listOf(
            "ongoing",
            "en curso",
            "en emisión",
            "em lançamento",
            "activo",
            "ativo",
            "lançando",
            "مستمر",
            "مستمرة",
            "devam ediyor",
        )
        val STATUS_COMPLETED = listOf(
            "completed",
            "completo",
            "finalizado",
            "مكتمل",
            "مكتملة",
            "tamamlandı",
            "tamamlandi",
        )
        val STATUS_HIATUS = listOf("hiatus", "pausado")
        val STATUS_CANCELLED = listOf(
            "cancelled",
            "dropped",
            "dropado",
            "abandonado",
            "cancelado",
            "bırakıldı",
        )

        val STATUS_OPTIONS = listOf(
            FilterOption("", "All"),
            FilterOption("Ongoing", "Ongoing"),
            FilterOption("Completed", "Completed"),
            FilterOption("Dropped", "Dropped"),
            FilterOption("Upcoming", "Upcoming"),
            FilterOption("Hiatus", "Hiatus"),
            FilterOption("Cancelled", "Cancelled"),
        )

        val TYPE_OPTIONS = listOf(
            FilterOption("", "All"),
            FilterOption("Manga", "Manga"),
            FilterOption("Manhua", "Manhua"),
            FilterOption("Manhwa", "Manhwa"),
            FilterOption("Novel", "Novel"),
            FilterOption("Web Novel (JP)", "Web Novel (JP)"),
            FilterOption("Web Novel (KR)", "Web Novel (KR)"),
            FilterOption("Web Novel (CN)", "Web Novel (CN)"),
            FilterOption("Doujinshi", "Doujinshi"),
        )

        val LANGUAGE_OPTIONS = listOf(
            FilterOption("", "All"),
            FilterOption("Indonesian", "Indonesian"),
            FilterOption("English", "English"),
        )

        val GENRES = listOf(
            "Action", "Adventure", "Comedy", "Crime",
            "Drama", "Ecchi", "Fantasy", "Harem",
            "Historical", "Horror", "Isekai", "Josei",
            "Magic", "Martial Arts", "Medical", "Military",
            "Music", "Mystery", "One Shot", "Police",
            "Psychological", "Reincarnation", "Revenge", "Romance",
            "School Life", "Sci-Fi", "Seinen", "Shounen",
            "Slice of Life", "Sports", "Supernatural", "Survival",
            "Thriller", "Time Travel", "Tragedy", "Vampire",
        )
    }
}

// ============================== JSON okuma yardımcıları ==============================

private fun JsonObject.t(): String? =
    (this["\$t"] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.obj(key: String): JsonObject? =
    this[key] as? JsonObject

private fun JsonObject.arr(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

private fun JsonObject.strOf(key: String): String? =
    obj(key)?.t()

private fun JsonObject.alternateHref(): String? =
    arr("link").firstOrNull { it.str("rel") == "alternate" }?.str("href")

private fun JsonObject.thumbnailUrl(): String? {
    val raw = obj("media\$thumbnail")?.str("url") ?: return null
    return raw
        .replace(Regex("""\/s.+?-c\/"""), "/w600/")
        .replace(Regex("""=s(?!.*=s).+?-c$"""), "=w600")
}
