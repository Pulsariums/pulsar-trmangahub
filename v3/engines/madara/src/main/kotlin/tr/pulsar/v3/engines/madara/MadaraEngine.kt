package tr.pulsar.v3.engines.madara

import tr.pulsar.v3.core.AuthRequired
import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ChallengePolicy
import tr.pulsar.v3.core.ContractViolation
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EngineException
import tr.pulsar.v3.core.FilterGroup
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterOption
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.ImageDecode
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
import tr.pulsar.v3.core.RateLimited
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.filterSearchRelevant
import tr.pulsar.v3.core.hasReaderLock
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/**
 * Madara motoru (27 TR site) — ENGINE-CONTRACT v1 uyarlaması.
 *
 * Davranış kaynağı: `.work/v3/team/14/report.md` (Keiyoushi `lib-multisrc/madara/` okuması,
 * canlı doğrulama yok). Bu dosya tasarım aşamasıdır; derleme yapılmadı.
 *
 * Etiketler: [K] = Keiyoushi kaynağından okunan davranış, [?] = doğrulanmadı/varsayım.
 *
 * ## Varsayılan, sözleşmede imzası olmayan HTTP yüzeyi
 * `ENGINE-CONTRACT.md` §2 yalnız `ctx.http: PulsarHttpSource` tipini verir; metot imzası
 * vermez. Aşağıdaki tek nokta (`EngineContext.load`) şu yüzeyi varsayar:
 *
 *     suspend fun PulsarHttpSource.get(url: String, headers: Map<String, String> = emptyMap())
 *     suspend fun PulsarHttpSource.post(url: String, form: List<Pair<String, String>>,
 *                                       headers: Map<String, String> = emptyMap())
 *     // dönüş: url, code, body, headers, retryAfterMs alanları
 *
 * TODO(contract): imzalar netleşince yalnız bu dosyanın `load`/`MadaraDoc` kısmı uyarlanır.
 *
 * ## Durum
 * Motor durumsuzdur: örnek başına mutable alan yoktur. Tüm site farkları `ctx.endpoint.params`
 * üzerinden `MadaraConfig`'e çözülür ("motor kod, site veri").
 *
 * ## Kapsam dışı
 * Rate limit uygulaması (NetworkProfile/runtime işi), görsel indirme/çözme (ImagePipeline),
 * HTML->CF challenge çözümü (runtime). `challenge` bayrağı NONE'dır; 27 sitede
 * `answerWebShield()` çağrısı yok [K].
 */
open class MadaraEngine : SourceEngine {

    override val id: String = "madara"

    /**
     * ENGINE-CONTRACT §4: auth = NONE.
     *
     * `filters = REMOTE`: tür listesi params yoksa `filters()` içinde arşiv sayfasından
     * keşfedilir (ve isteğe bağlı tag sitemap çekilir). Sözleşme §4 kural 3 gereği yalnız
     * REMOTE motorların `filters()` içinde ağa çıkmasına izin verilir; params'lı kaynaklarda
     * `filters()` yine ağsızdır. Giriş duvarı `AuthRequired` fırlatır ve runtime bunu
     * `auth` bayrağı yok diye `Unsupported`'a çevirir.
     */
    override val capabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        auth = AuthKind.NONE,
        cloudflare = false,
        mirrors = false,
        challenge = ChallengePolicy.NONE,
        lockedChapters = true,
        related = true,
    )

    override val paging = PagingPlan() // tüm alanlar PAGE

    override val version: Int = 1

    // ------------------------------------------------------------------ config

    protected open fun config(ctx: EngineContext): MadaraConfig = MadaraConfig.from(ctx)

    // ------------------------------------------------------------------ liste

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val cfg = config(ctx)
        val n = pageNumber(page)
        return when (cfg.mode) {
            MadaraListMode.AJAX -> ajaxList(ctx, cfg, kind, n, query = null)
            MadaraListMode.HTML -> htmlList(ctx, cfg, kind, n)
        }
    }

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val cfg = config(ctx)
        val n = pageNumber(page)
        val tagSelected = query.filters[FILTER_TAGS]?.any { it.isNotBlank() } == true
        // Özel form modu (ör. diamondfansub `/gelismis-arama/` mmt_*) HTML form URL'si kurar;
        // standart AJAX yolu yalnız bu mod seçiliyken devre dışı kalır.
        val customForm = cfg.filterMode == "form" &&
            (query.text.isNotBlank() || query.filters.values.any { values -> values.any { it.isNotBlank() } })
        if (cfg.mode == MadaraListMode.HTML || tagSelected || customForm) {
            return htmlSearch(ctx, cfg, query, n)
        }
        if (query.text.isBlank() && query.filters.isEmpty()) {
            // report.md §2: boş sorgu arşiv listesine düşer.
            return ajaxList(ctx, cfg, ListKind.CATALOG, n, query = null)
        }
        return ajaxSearch(ctx, cfg, query, n)
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val cfg = config(ctx)
        val groups = mutableListOf<FilterGroup>()

        groups += FilterGroup(
            id = FILTER_AUTHOR,
            name = "Yazar",
            type = FilterType.TEXT,
        )
        groups += FilterGroup(
            id = FILTER_ARTIST,
            name = "Çizer",
            type = FilterType.TEXT,
        )
        groups += FilterGroup(
            id = FILTER_YEAR,
            name = "Yıl",
            type = FilterType.TEXT,
        )
        groups += FilterGroup(
            id = FILTER_STATUS,
            name = "Durum",
            type = FilterType.SELECT,
            options = cfg.statusOptions.map { (value, label) -> FilterOption(value, label) },
        )
        groups += FilterGroup(
            id = FILTER_SORT,
            name = "Sıralama",
            type = FilterType.SORT,
            options = cfg.sortOptions.map { (value, label) -> FilterOption(value, label) },
        )
        groups += FilterGroup(
            id = FILTER_ADULT,
            name = "Yetişkin",
            type = FilterType.TRI_STATE,
            options = listOf(
                FilterOption("", "Tümü"),
                FilterOption("0", "Yok"),
                FilterOption("1", "Sadece"),
            ),
        )
        groups += FilterGroup(
            id = FILTER_GENRE_MODE,
            name = "Tür koşulu",
            type = FilterType.SELECT,
            options = listOf(FilterOption("", "VEYA"), FilterOption("1", "VE")),
        )
        val genreOptions = when {
            cfg.genreOptions.isNotEmpty() -> cfg.genreOptions
            cfg.discoverGenres -> discoverGenres(ctx, cfg)
            else -> emptyList()
        }
        if (genreOptions.isNotEmpty()) {
            groups += FilterGroup(
                id = FILTER_GENRES,
                name = "Türler",
                type = FilterType.CHECK,
                options = genreOptions.map { (value, label) -> FilterOption(value, label) },
            )
        }
        val tagOptions = when {
            cfg.tagOptions.isNotEmpty() -> cfg.tagOptions
            cfg.tagSitemap -> discoverTags(ctx, cfg)
            else -> emptyList()
        }
        if (tagOptions.isNotEmpty()) {
            groups += FilterGroup(
                id = FILTER_TAGS,
                name = "Etiket",
                type = FilterType.SELECT,
                options = listOf(FilterOption("", "Tümü")) +
                    tagOptions.map { (value, label) -> FilterOption(value, label) },
            )
        }
        if (cfg.typeOptions.isNotEmpty()) {
            groups += FilterGroup(
                id = "type",
                name = "Tür",
                type = FilterType.SELECT,
                options = cfg.typeOptions.map { (value, label) -> FilterOption(value, label) },
            )
        }
        return FilterSchema(groups)
    }

    /**
     * Dinamik tür keşfi: params'ta `filters.genreOptions` yoksa arşiv/liste sayfasındaki
     * `/{paths.genre}/{slug}/` bağlantılarından tür listesi çıkarılır. Ağ çağrısı yalnızca
     * `filters()` çağrıldığında ve params yokken yapılır; hata durumunda tür grubu olmadan
     * sabit şema döner. Motor durumsuz kalır (önbellek runtime'ın işi).
     */
    private suspend fun discoverGenres(ctx: EngineContext, cfg: MadaraConfig): List<Pair<String, String>> {
        val rawPath = cfg.genreDiscoveryPath
        val url = if (!rawPath.isNullOrBlank()) {
            if (rawPath.startsWith("http://", ignoreCase = true) ||
                rawPath.startsWith("https://", ignoreCase = true)
            ) {
                rawPath
            } else {
                ctx.baseUrl.trimEnd('/') + "/" + rawPath.trimStart('/')
            }
        } else {
            htmlArchiveUrl(ctx.baseUrl, cfg, ListKind.CATALOG, 1)
        }
        val doc = try {
            load(ctx, cfg, url).document()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        return parseGenreLinks(doc, ctx.baseUrl, cfg.genrePath)
    }

    private fun parseGenreLinks(
        doc: Document,
        baseUrl: String,
        genrePath: String,
    ): List<Pair<String, String>> {
        val segmentName = genrePath.trim('/').ifEmpty { "manga-genre" }
        val baseHost = runCatching { URI(baseUrl).host.lowercase(Locale.ROOT).removePrefix("www.") }.getOrNull()
        val out = LinkedHashMap<String, String>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.attr("href").trim()
            if (href.isBlank()) continue
            val abs = resolveUrl(baseUrl, href) ?: continue
            val uri = try {
                URI(abs)
            } catch (_: Exception) {
                continue
            }
            val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
            if (baseHost != null && host != null && host != baseHost) continue
            val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
            val index = segments.indexOfFirst { it.equals(segmentName, ignoreCase = true) }
            if (index < 0 || index + 1 >= segments.size) continue
            val slug = segments[index + 1].trim()
            if (slug.isBlank() || slug.equals("page", ignoreCase = true)) continue
            val label = anchor.text().trim()
                .ifBlank { anchor.attr("title").trim() }
                .ifBlank { slug }
            out.putIfAbsent(slug, label)
        }
        return out.map { (value, label) -> value to label }
    }

    /**
     * İsteğe bağlı tag keşfi (`filters.tagSitemap=1`): `wp-manga-tag-sitemap.xml` içindeki
     * `/tag/{slug}/` adreslerinden etiket listesi. Varsayılan kapalıdır; canlı kanıt
     * olmadan Toonily'ye otomatik açılmaz. Hata durumunda boş liste döner.
     */
    private suspend fun discoverTags(ctx: EngineContext, cfg: MadaraConfig): List<Pair<String, String>> {
        val rawPath = cfg.tagSitemapPath
        val url = if (rawPath.startsWith("http://", ignoreCase = true) ||
            rawPath.startsWith("https://", ignoreCase = true)
        ) {
            rawPath
        } else {
            ctx.baseUrl.trimEnd('/') + "/" + rawPath.trimStart('/')
        }
        val body = try {
            load(ctx, cfg, url).body
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        val doc = try {
            Jsoup.parse(body, url, Parser.xmlParser())
        } catch (_: Exception) {
            return emptyList()
        }
        val tagSegment = cfg.tagPath.trim('/').ifEmpty { "tag" }
        val out = LinkedHashMap<String, String>()
        for (loc in doc.select("loc")) {
            val href = loc.text().trim()
            if (href.isBlank()) continue
            val uri = try {
                URI(href)
            } catch (_: Exception) {
                continue
            }
            val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
            val index = segments.indexOfFirst { it.equals(tagSegment, ignoreCase = true) }
            if (index < 0 || index + 1 >= segments.size) continue
            val slug = segments[index + 1].trim()
            if (slug.isBlank()) continue
            val label = slug.split('-')
                .filter { it.isNotBlank() }
                .joinToString(" ") { part ->
                    part.replaceFirstChar { ch -> ch.toString().uppercase(Locale.ROOT) }
                }
                .ifBlank { slug }
            out.putIfAbsent(slug, label)
        }
        return out.toSortedMap().map { (value, label) -> value to label }
    }

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val cfg = config(ctx)
        val loaded = load(ctx, cfg, ref.url)
        val doc = loaded.document()

        if (isLoginWall(doc, cfg)) throw AuthRequired(id)

        val canonical = canonicalRef(loaded.finalUrl, cfg)
        val nativeId = resolvePostId(doc) ?: ref.nativeId

        val title = textOf(doc, cfg.selectors.title)
            ?: throw ParseFailure(id, "details", "başlık seçicisi boş: ${cfg.selectors.title}")

        val statusText = textOf(doc, cfg.selectors.status)
        val genres = elementsText(doc, cfg.selectors.genres)
        val altTitles = elementsText(doc, cfg.selectors.altName)
            .filter { it.isNotBlank() && it != title }

        return MangaDetails(
            ref = MangaRef(url = canonical, nativeId = nativeId),
            title = title,
            coverUrl = coverOf(doc, cfg),
            description = textOf(doc, cfg.selectors.description),
            author = textOf(doc, cfg.selectors.author),
            artist = textOf(doc, cfg.selectors.artist),
            status = parseStatus(statusText),
            genres = genres,
            altTitles = altTitles.distinct(),
        )
    }

    // ------------------------------------------------------------------ bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val cfg = config(ctx)
        val n = pageNumber(page)

        if (cfg.chapterMode == MadaraChapterMode.MANGA_AJAX_PAGINATED) {
            val url = "${ref.url.trimEnd('/')}/ajax/chapters/?t=$n"
            val loaded = try {
                load(ctx, cfg, url = url, form = emptyList())
            } catch (_: NotFound) {
                return ChapterPage(items = emptyList(), next = null)
            }
            val parsed = parseChapters(loaded.document(), ref, cfg)
            // TODO: son sayfa 200 + aynı bölümleri dönebilir; motor durumsuz olduğu için
            //  önceki sayfa URL'leriyle karşılaştırma yapılamıyor. Boş sayfa bitirir,
            //  kalan tekrar runtime'ın 500 sayfa bekçisine bırakılır [K].
            return ChapterPage(
                items = parsed,
                next = if (parsed.isEmpty()) null else PageKey.Number(n + 1),
            )
        }

        // MangaAjax / MangaPage tek istekte tüm listeyi verir; 2+ sayfa anlamsızdır.
        if (n > 1) {
            return ChapterPage(items = emptyList(), next = null)
        }

        val items: List<ChapterRef> = when (cfg.chapterMode) {
            MadaraChapterMode.MANGA_PAGE -> {
                val doc = load(ctx, cfg, ref.url).document()
                if (isLoginWall(doc, cfg)) throw AuthRequired(id)
                parseChapters(doc, ref, cfg)
            }

            MadaraChapterMode.ADMIN_AJAX -> {
                val postId = ref.nativeId
                    ?: resolvePostId(load(ctx, cfg, ref.url).document())
                    ?: throw ParseFailure(id, "chapters", "admin-ajax için post ID çözülemedi")
                val doc = load(
                    ctx, cfg,
                    url = "${ctx.baseUrl}/wp-admin/admin-ajax.php",
                    form = listOf(
                        "action" to "manga_get_chapters",
                        "manga" to postId,
                    ),
                ).document()
                parseChapters(doc, ref, cfg)
            }

            MadaraChapterMode.MANGA_AJAX -> {
                val doc = load(
                    ctx, cfg,
                    url = "${ref.url.trimEnd('/')}/ajax/chapters/",
                    form = emptyList(),
                ).document()
                parseChapters(doc, ref, cfg)
            }

            MadaraChapterMode.MANGA_AJAX_QUERY -> {
                val slug = ref.url.trimEnd('/').substringAfterLast('/')
                val doc = load(
                    ctx, cfg,
                    url = "${ctx.baseUrl}/index.php",
                    form = listOf(
                        "manga-core" to slug,
                        "manga_ajax" to "1",
                        "maction" to "get_chapters",
                    ),
                ).document()
                parseChapters(doc, ref, cfg)
            }

            // Yukarıda erken dönüş yapıldı; burada yalnız derleyici bütünlüğü için var.
            MadaraChapterMode.MANGA_AJAX_PAGINATED -> emptyList()
        }

        return ChapterPage(items = items, next = null)
    }

    // ------------------------------------------------------------------ sayfalar

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val cfg = config(ctx)
        if (chapter.locked) throw Locked(id, chapter.url)

        var loaded = load(
            ctx,
            cfg,
            chapter.url,
            form = cfg.chapterFetchPostBody,
        )
        var doc = loaded.document()

        // Üyelik/kilit duvarı sayfa gövdesinde olabilir; kilit kararı sayfa görselleri
        // ayrıştırıldıktan sonra verilir (`isReaderLock`). Serbest bölümde kilit modalı
        // gizli dursa bile gerçek sayfa görseli varken içerik okunur.

        // report.md §2: `#single-pager` varsa `?style=list` ile tekrar çekilir [K].
        if (doc.selectFirst("#single-pager") != null && !chapter.url.contains("style=list")) {
            val listUrl = if (chapter.url.contains('?')) {
                "${chapter.url}&style=list"
            } else {
                "${chapter.url}?style=list"
            }
            loaded = load(ctx, cfg, listUrl)
            doc = loaded.document()
        }

        // WP Manga bölüm koruması: base64 JS -> nonce + şifreli veri -> AES-CBC/PKCS7 [K].
        val protectedHtml = decryptProtectedChapter(doc)
        val pageDoc = if (protectedHtml != null) Jsoup.parse(protectedHtml, loaded.finalUrl) else doc

        val urls = mutableListOf<String>()
        for (element in selectAll(pageDoc, cfg.selectors.pages)) {
            val img = when {
                element.tagName() == "img" -> element
                element.tagName() == "source" -> null
                else -> element.selectFirst("img")
            } ?: continue
            val url = lazyImageUrl(img, cfg, loaded.finalUrl) ?: continue
            if (cfg.skipPageUrlPatterns.any { it.isNotBlank() && url.contains(it, ignoreCase = true) }) continue
            urls += url
        }

        if (urls.isEmpty()) {
            // ghostoon/tonizu/outcatscans: `.content-blocked.login-required`, tuhafscans:
            // `.tuhaf-lock__card`. Sayfa görseli yoksa ParseFailure değil, kilitli bölüm.
            // Şifresi çözülmüş bölüm gövdesi (payload) varsa içerik erişilebilir sayılır.
            if (isReaderLock(doc, cfg, hasPayload = protectedHtml != null)) throw Locked(id, chapter.url)
            throw ParseFailure(id, "pages", "sayfa görseli bulunamadı: ${chapter.url}")
        }

        // anikiga: bölümün son görseli ilk sayfanın bayt-eş kopyası. Yalnız son sayfa
        // düşürülür; karşılaştırma ImagePipeline üzerinden yapılır (motor kendi
        // HTTP istemcisini kurmaz).
        if (cfg.dropTrailingDuplicateImage) dropTrailingDuplicatePage(ctx, urls)

        // Görüntülenme sayacı en iyi çaba; hata bölümü düşürmez [K].
        registerView(ctx, cfg, doc)

        return urls.mapIndexed { index, url ->
            PageRef(
                index = index,
                url = url,
                decode = ImageDecode.NONE,
                referer = chapter.url,
                headers = buildMap {
                    cfg.accept?.let { put("Accept", it) }
                },
            )
        }
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest {
        val cfg = config(ctx)
        val headers = LinkedHashMap<String, String>()
        page.referer?.let { headers["Referer"] = it }
        page.headers.forEach { (k, v) -> headers[k] = v }
        if (cfg.accept != null) headers.putIfAbsent("Accept", cfg.accept!!)
        return ImageRequest(url = page.url, headers = headers, decode = page.decode)
    }

    /**
     * İlk ve son sayfa aynıysa son sayfayı düşürür. URL eşitse ağa çıkılmaz;
     * değilse iki görsel [ImagePipeline] ile yüklenip baytları karşılaştırılır.
     * Hata durumunda liste korunur (en az değişiklik).
     */
    private suspend fun dropTrailingDuplicatePage(ctx: EngineContext, urls: MutableList<String>) {
        if (urls.size < 3) return
        if (urls.first() == urls.last()) {
            urls.removeAt(urls.lastIndex)
            return
        }
        val same = try {
            val firstImage = ctx.images.load(ImageRequest(url = urls.first()))
            val lastImage = ctx.images.load(ImageRequest(url = urls.last()))
            firstImage.bytes.contentEquals(lastImage.bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (same) urls.removeAt(urls.lastIndex)
    }

    // ==================================================================== AJAX liste

    private suspend fun ajaxList(
        ctx: EngineContext,
        cfg: MadaraConfig,
        kind: ListKind,
        page: Int,
        query: SearchQuery?,
    ): MangaPage {
        requirePage(page)
        // 2+ sayfalarda bazı siteler meta_query ile veya varsayılan sayfa boyuyla boş döner
        // (anikiga, diamondfansub). Sayfa 2'yi uyarlamalı dene; ilk sayfa yolu değişmez.
        if (page > 1) {
            val ajax = ajaxListBeyondFirst(ctx, cfg, kind, page, query)
            return if (ajax.items.isEmpty()) htmlFallbackList(ctx, cfg, kind, page, ajax) else ajax
        }

        val items = ajaxArchivePage(ctx, cfg, kind, page - 1, query, altSearch = false)
        val ajax = MangaPage(
            items = items,
            // Sunucu boş gövde döndürünce biter; sayfa boyu sezgisi AJAX'ta site
            // ayarına bağlı olduğu için kullanılmaz.
            next = if (items.isEmpty()) null else PageKey.Number(page + 1),
        )
        return if (items.isEmpty()) htmlFallbackList(ctx, cfg, kind, page, ajax) else ajax
    }

    /**
     * AJAX liste sayfa 2+ uyarlaması.
     *
     * Kanıt (2026-12-03, canlı):
     * - anikiga.com: `vars[meta_query]` gönderilince page>=1 her zaman boş; ayrıca
     *   `vars[posts_per_page]` offset olarak kullanılıyor (25 > toplam 19 → boş).
     *   Sayfa 1'de 14 kart döndüğü için `posts_per_page=14` ile sayfa 2 dolu gelir.
     * - diamondfansub.com: aynı meta_query sorunu; sayfa boyu 6, `posts_per_page=25`
     *   ile sayfa 2 boş, 6 ile 3 kart gelir.
     *
     * Sıra: normal istek → filtre (meta_query) kaldırılmış istek → sayfa 1'i ölçüp
     * dönen kart sayısını `posts_per_page` yaparak istek. Hepsi boşsa boş döner.
     */
    private suspend fun ajaxListBeyondFirst(
        ctx: EngineContext,
        cfg: MadaraConfig,
        kind: ListKind,
        page: Int,
        query: SearchQuery?,
    ): MangaPage {
        val index = page - 1

        suspend fun fetch(targetIndex: Int, filterNonManga: Boolean, size: Int): List<MangaSummary> {
            val doc = load(
                ctx, cfg,
                url = "${ctx.baseUrl}/wp-admin/admin-ajax.php",
                form = buildAjaxForm(
                    cfg, kind, targetIndex, query,
                    altSearch = false,
                    filterNonManga = filterNonManga,
                    pageSize = size,
                ),
            ).document()
            return parseArchiveCards(doc, cfg, ctx.baseUrl)
        }

        var items = fetch(index, cfg.filterNonManga, cfg.pageSize)

        if (items.isEmpty() && cfg.filterNonManga) {
            items = fetch(index, filterNonManga = false, size = cfg.pageSize)
        }

        if (items.isEmpty()) {
            // Sayfa boyu ölçümü: sayfa 1'in normal isteği (site filtresi + pageSize)
            // sitenin gerçek sayfa boyunu verir. Filtresiz ölçüm tüm arşivi (offset'ten
            // büyük) döndürüp sayfa 2'yi yine boşaltabilir.
            val firstSize = fetch(0, filterNonManga = cfg.filterNonManga, size = cfg.pageSize).size
            if (firstSize > 0) {
                items = fetch(index, filterNonManga = false, size = firstSize)
            }
        }

        return MangaPage(
            items = items,
            next = if (items.isEmpty()) null else PageKey.Number(page + 1),
        )
    }

    private suspend fun ajaxArchivePage(
        ctx: EngineContext,
        cfg: MadaraConfig,
        kind: ListKind,
        pageIndex: Int,
        query: SearchQuery?,
        altSearch: Boolean,
    ): List<MangaSummary> {
        val doc = load(
            ctx, cfg,
            url = "${ctx.baseUrl}/wp-admin/admin-ajax.php",
            form = buildAjaxForm(cfg, kind, pageIndex, query, altSearch),
        ).document()
        return parseArchiveCards(doc, cfg, ctx.baseUrl)
    }

    /**
     * report.md §2: dolu sorguda iki paralel istek — normal `vars[s]` + alternatif ad
     * `_wp_manga_alternative LIKE`; sonuçlar URL'e göre tekilleştirilir [K].
     */
    private suspend fun ajaxSearch(
        ctx: EngineContext,
        cfg: MadaraConfig,
        query: SearchQuery,
        page: Int,
    ): MangaPage {
        requirePage(page)
        val index = page - 1

        val primaryForm = buildAjaxForm(cfg, ListKind.CATALOG, index, query, altSearch = false)
        val altForm = if (cfg.searchAltName && query.text.isNotBlank()) {
            buildAjaxForm(cfg, ListKind.CATALOG, index, query, altSearch = true)
        } else {
            null
        }

        val primary = coroutineScope {
            val a = async {
                load(
                    ctx, cfg,
                    url = "${ctx.baseUrl}/wp-admin/admin-ajax.php",
                    form = primaryForm,
                ).document()
            }
            val b = altForm?.let {
                async {
                    try {
                        load(
                            ctx, cfg,
                            url = "${ctx.baseUrl}/wp-admin/admin-ajax.php",
                            form = it,
                        ).document()
                    } catch (_: EngineException) {
                        // Alternatif ad araması ikincil; ana sonuç varsa hata yutulur.
                        null
                    }
                }
            }
            val first = a.await()
            val second = b?.await()
            first to second
        }

        val primaryItems = parseArchiveCards(primary.first, cfg, ctx.baseUrl)
        val altItems = primary.second?.let { parseArchiveCards(it, cfg, ctx.baseUrl) }.orEmpty()

        val merged = filterSearchRelevant((primaryItems + altItems).dedupeByUrl(), query.text)
        val hasNext = primaryItems.size >= cfg.pageSize || altItems.size >= cfg.pageSize

        val result = MangaPage(
            items = merged,
            next = if (hasNext) PageKey.Number(page + 1) else null,
        )
        if (merged.isNotEmpty()) return result

        // AJAX 200 + boş gövde döndüğünde (tuhafscans: bot kontrol sayfası) HTML aramasına düş.
        val html = htmlSearch(ctx, cfg, query, page)
        return if (html.items.isNotEmpty()) html else result
    }

    /**
     * AJAX liste boş dönerse HTML arşivine düşer. tuhafscans.com (2026-12-05): admin-ajax
     * POST 200 ile "Checking your browser" gövdesi veriyor, GET /manga/?m_orderby=latest
     * 12 kart döndürüyor. Yalnız boş sonuçta bir GET ekler; AJAX sağlam siteler etkilenmez.
     */
    private suspend fun htmlFallbackList(
        ctx: EngineContext,
        cfg: MadaraConfig,
        kind: ListKind,
        page: Int,
        ajax: MangaPage,
    ): MangaPage {
        val html = try {
            htmlList(ctx, cfg, kind, page)
        } catch (_: NotFound) {
            // HTML arşiv sayfası yoksa (404) AJAX sonucunu döndür; ParseFailure gizlenmez.
            return ajax
        }
        return if (html.items.isNotEmpty()) html else ajax
    }

    /**
     * admin-ajax `madara_load_more` formu.
     * Doğrulanmış anahtarlar: action, page (0 tabanlı), template, post_type, post_status,
     * posts_per_page, manga_archives_item_layout, `_wp_manga_views`, `_latest_update`,
     * `_wp_manga_chapter_type` [K].
     * TODO: rating / trending / new-manga sıralama anahtarları raporda yok; aşağıdaki
     *  eşleme [?] işaretlidir.
     */
    private fun buildAjaxForm(
        cfg: MadaraConfig,
        kind: ListKind,
        pageIndex: Int,
        query: SearchQuery?,
        altSearch: Boolean,
        filterNonManga: Boolean = cfg.filterNonManga,
        pageSize: Int = cfg.pageSize,
    ): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        out += "action" to "madara_load_more"
        out += "page" to pageIndex.toString()
        out += "template" to cfg.ajaxTemplate
        // TODO: `vars[post_type]`/`vars[post_status]` anahtar biçimi raporda `vars[...]`
        //  olarak yazılmadı; Keiyoushi davranışından `vars[post_type]` kabul edildi [K].
        out += "vars[post_type]" to "wp-manga"
        out += "vars[post_status]" to "publish"
        out += "vars[posts_per_page]" to pageSize.toString()
        out += "vars[manga_archives_item_layout]" to "big_thumbnail"

        when (kind) {
            ListKind.POPULAR -> {
                out += "vars[meta_key]" to "_wp_manga_views"
                out += "vars[orderby]" to "meta_value_num"
                out += "vars[order]" to "desc"
            }
            ListKind.LATEST -> {
                out += "vars[meta_key]" to "_latest_update"
                out += "vars[orderby]" to "meta_value_num"
                out += "vars[order]" to "desc"
            }
            ListKind.CATALOG -> Unit
        }

        val meta = mutableListOf<List<Pair<String, String>>>()
        val tax = mutableListOf<List<Pair<String, String>>>()

        if (filterNonManga) {
            meta += listOf(
                "key" to "_wp_manga_chapter_type",
                "value" to "manga",
                "compare" to "=",
            )
        }

        if (query != null) {
            if (query.text.isNotBlank()) {
                if (altSearch) {
                    meta += listOf(
                        "key" to "_wp_manga_alternative",
                        "value" to query.text,
                        "compare" to "LIKE",
                    )
                } else {
                    out += "vars[s]" to query.text
                }
            }

            val filters = query.filters

            filters[FILTER_AUTHOR]?.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                tax += listOf(
                    "taxonomy" to "wp-manga-author",
                    "field" to "name",
                    "terms" to it,
                )
            }
            filters[FILTER_ARTIST]?.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                tax += listOf(
                    "taxonomy" to "wp-manga-artist",
                    "field" to "name",
                    "terms" to it,
                )
            }
            filters[FILTER_YEAR]?.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                tax += listOf(
                    "taxonomy" to "wp-manga-release",
                    "field" to "name",
                    "terms" to it,
                )
            }

            val statuses = filters[FILTER_STATUS].orEmpty().filter { it.isNotBlank() }
            if (statuses.isNotEmpty()) {
                val entry = mutableListOf("key" to "_wp_manga_status")
                statuses.forEach { entry += "value[]" to it }
                meta += entry
            }

            val genres = filters[FILTER_GENRES].orEmpty().filter { it.isNotBlank() }
            if (genres.isNotEmpty()) {
                val entry = mutableListOf(
                    "taxonomy" to "wp-manga-genre",
                    "field" to "slug",
                )
                genres.forEach { entry += "terms[]" to it }
                entry += "operator" to if (filters[FILTER_GENRE_MODE]?.contains("1") == true) "AND" else "IN"
                tax += entry
            }

            when (filters[FILTER_ADULT]?.firstOrNull()) {
                "0" -> meta += listOf(
                    "key" to "manga_adult_content",
                    "compare" to "NOT EXISTS",
                )
                "1" -> meta += listOf(
                    "key" to "manga_adult_content",
                    "compare" to "EXISTS",
                )
            }

            val sortRaw = filters[FILTER_SORT]?.firstOrNull()
            val sort = sortRaw?.let { raw -> cfg.sortValueMap.toMap()[raw] ?: raw }
            if (!sort.isNullOrBlank() && kind == ListKind.CATALOG) {
                out.removeAll { (k, _) -> k == "vars[meta_key]" || k == "vars[orderby]" || k == "vars[order]" }
                when (sort) {
                    "latest" -> {
                        out += "vars[meta_key]" to "_latest_update"
                        out += "vars[orderby]" to "meta_value_num"
                        out += "vars[order]" to "desc"
                    }
                    "alphabet" -> {
                        out += "vars[orderby]" to "post_title"
                        out += "vars[order]" to "asc"
                    }
                    "views" -> {
                        out += "vars[meta_key]" to "_wp_manga_views"
                        out += "vars[orderby]" to "meta_value_num"
                        out += "vars[order]" to "desc"
                    }
                    // TODO: doğrulanmadı — Keiyoushi'de meta anahtarı rapora yansımadı.
                    "rating" -> {
                        out += "vars[meta_key]" to "_wp_manga_rating"
                        out += "vars[orderby]" to "meta_value_num"
                        out += "vars[order]" to "desc"
                    }
                    "trending" -> {
                        out += "vars[meta_key]" to "_wp_manga_views"
                        out += "vars[orderby]" to "meta_value_num"
                        out += "vars[order]" to "desc"
                    }
                    "new-manga" -> {
                        out += "vars[orderby]" to "date"
                        out += "vars[order]" to "desc"
                    }
                }
            }
        }

        meta.forEachIndexed { index, entry ->
            out += "vars[meta_query][$index][key]" to entry.first { it.first == "key" }.second
            entry.firstOrNull { it.first == "value" }?.let {
                out += "vars[meta_query][$index][value]" to it.second
            }
            entry.filter { it.first == "value[]" }.forEach {
                out += "vars[meta_query][$index][value][]" to it.second
            }
            entry.firstOrNull { it.first == "compare" }?.let {
                out += "vars[meta_query][$index][compare]" to it.second
            }
        }

        tax.forEachIndexed { index, entry ->
            out += "vars[tax_query][$index][taxonomy]" to entry.first { it.first == "taxonomy" }.second
            entry.firstOrNull { it.first == "field" }?.let {
                out += "vars[tax_query][$index][field]" to it.second
            }
            entry.firstOrNull { it.first == "terms" }?.let {
                out += "vars[tax_query][$index][terms][]" to it.second
            }
            entry.filter { it.first == "terms[]" }.forEach {
                out += "vars[tax_query][$index][terms][]" to it.second
            }
            entry.firstOrNull { it.first == "operator" }?.let {
                out += "vars[tax_query][$index][operator]" to it.second
            }
        }

        return out
    }

    // ==================================================================== HTML liste (MadaraNoAjax)

    private suspend fun htmlList(
        ctx: EngineContext,
        cfg: MadaraConfig,
        kind: ListKind,
        page: Int,
    ): MangaPage {
        requirePage(page)
        val doc = load(ctx, cfg, htmlArchiveUrl(ctx.baseUrl, cfg, kind, page)).document()
        val items = parseArchiveCards(doc, cfg, ctx.baseUrl)
        val hasNextLink = exists(doc, cfg.selectors.nextPage)
        return MangaPage(
            items = items,
            next = nextPage(page, items.size, cfg.pageSize, hasNextLink),
        )
    }

    /**
     * report.md §2 (MadaraNoAjax): tür seçiliyse tür yolu, boşsa arşiv, doluysa `?s=`
     * HTML araması. HTML kart döndürmezse RSS (`feed?post_type=wp-manga&s=...&paged=N`)
     * ile çözülür [K].
     */
    private suspend fun htmlSearch(
        ctx: EngineContext,
        cfg: MadaraConfig,
        query: SearchQuery,
        page: Int,
    ): MangaPage {
        requirePage(page)

        val genre = query.filters[FILTER_GENRES]?.firstOrNull()?.takeIf { it.isNotBlank() }
        val tag = query.filters[FILTER_TAGS]?.firstOrNull { it.isNotBlank() }?.trim()
        val filterMode = cfg.filterMode
        val filtersActive = filterMode != null && filterMode != "none" &&
            query.filters.any { (_, values) -> values.any { it.isNotBlank() } }
        // Özel form modu: metin de `filters.searchParam` (ör. mmt_q) alanına yazılır.
        val formRequest = filterMode == "form" && (filtersActive || query.text.isNotBlank())
        val filteredUrl = when {
            formRequest -> buildFilteredHtmlUrl(ctx, cfg, query.filters, filterMode!!, page, query.text)
            filtersActive && query.text.isBlank() ->
                buildFilteredHtmlUrl(ctx, cfg, query.filters, filterMode!!, page)
            else -> null
        }
        val url = when {
            tag != null -> buildTagHtmlUrl(ctx, cfg, tag, query.filters, page)
            filteredUrl != null -> filteredUrl
            query.text.isNotBlank() ->
                // report.md §2: doluysa `?s=` HTML araması [K].
                "${ctx.baseUrl}/?s=${encode(query.text)}&post_type=wp-manga&paged=$page"
            genre != null ->
                "${ctx.baseUrl}/${cfg.genrePath}/$genre/" + (if (page > 1) "page/$page/" else "")
            else -> htmlArchiveUrl(ctx.baseUrl, cfg, ListKind.CATALOG, page)
        }

        val rawItems = parseArchiveCards(load(ctx, cfg, url).document(), cfg, ctx.baseUrl)
        // Tag rotası upstream gibi metni ve diğer filtreleri yok sayar (sıralama hariç).
        val items = if (tag != null) rawItems else filterSearchRelevant(rawItems, query.text)
        if (items.isNotEmpty()) {
            // Sayfa boyu ham kart sayısından; süzgeç sayfalamayı durdurmasın.
            return MangaPage(items = items, next = nextPage(page, rawItems.size, cfg.pageSize, hasNextLink = false))
        }

        if (tag != null || query.text.isBlank()) {
            return MangaPage(items = emptyList(), next = null)
        }

        return rssSearch(ctx, cfg, query.text, page)
    }

    private fun buildFilteredHtmlUrl(
        ctx: EngineContext,
        cfg: MadaraConfig,
        filters: Map<String, Set<String>>,
        mode: String,
        page: Int,
        text: String = "",
    ): String? {
        val genre = filters[FILTER_GENRES]?.firstOrNull { it.isNotBlank() }?.trim()
        val sortValue = filters[FILTER_SORT]?.firstOrNull { it.isNotBlank() }?.trim()
        val sortOpt = cfg.sortOptions.firstOrNull { it.first == sortValue }
        val sortTarget = sortOpt?.second?.takeIf { it.startsWith("/") }
        if (mode == "links") {
            if (sortTarget != null) {
                return ctx.baseUrl.trimEnd('/') + sortTarget + (if (page > 1) "?page=$page" else "")
            }
            if (genre != null) {
                return "${ctx.baseUrl}/${cfg.genrePath}/$genre/" + (if (page > 1) "page/$page/" else "")
            }
            return null
        }
        val pairs = ArrayList<Pair<String, String>>()
        if (genre != null) {
            val genreParam = cfg.genreParam ?: "genre"
            pairs += genreParam to genre
        }
        val statusValue = filters[FILTER_STATUS]?.firstOrNull { it.isNotBlank() }
            ?: filters["status"]?.firstOrNull { it.isNotBlank() }
        statusValue?.let {
            pairs += (cfg.statusParam ?: "status") to it
        }
        filters["type"]?.firstOrNull { it.isNotBlank() }?.let {
            pairs += (cfg.typeParam ?: "type") to it
        }
        filters[FILTER_AUTHOR]?.firstOrNull { it.isNotBlank() }?.trim()?.let {
            pairs += (cfg.authorParam ?: "author") to it
        }
        filters[FILTER_ARTIST]?.firstOrNull { it.isNotBlank() }?.trim()?.let {
            pairs += (cfg.artistParam ?: "artist") to it
        }
        filters[FILTER_YEAR]?.firstOrNull { it.isNotBlank() }?.trim()?.let {
            pairs += (cfg.yearParam ?: "release") to it
        }
        if (text.isNotBlank()) {
            pairs += (cfg.searchParam ?: "s") to text.trim()
        }
        if (!sortValue.isNullOrBlank()) {
            val mapped = cfg.sortValueMap.toMap()[sortValue] ?: sortValue
            if (sortTarget == null) pairs += (cfg.sortParam ?: "sort") to mapped
        }
        if (page > 1) pairs += "page" to page.toString()
        val action = cfg.actionPath ?: "/"
        val base = if (action.startsWith("http")) action
        else ctx.baseUrl.trimEnd('/') + "/" + action.trimStart('/')
        if (pairs.isEmpty()) return base
        val query = pairs.joinToString("&") { (k, v) -> encode(k) + "=" + encode(v) }
        return base + (if (base.contains("?")) "&" else "?") + query
    }

    /**
     * Tag rotası: upstream Toonily `/tag/{slug}/` (sayfa: `/tag/{slug}/page/N/`).
     * `filters.tagParam` verilirse arşiv URL'sine sorgu parametresi olarak eklenir.
     */
    private fun buildTagHtmlUrl(
        ctx: EngineContext,
        cfg: MadaraConfig,
        tag: String,
        filters: Map<String, Set<String>>,
        page: Int,
    ): String {
        val sortValue = filters[FILTER_SORT]?.firstOrNull { it.isNotBlank() }?.trim()
        val sortParam = cfg.sortParam ?: "m_orderby"
        val mappedSort = sortValue?.let { cfg.sortValueMap.toMap()[it] ?: it }
        val tagParam = cfg.tagParam
        if (!tagParam.isNullOrBlank()) {
            val archive = htmlArchiveUrl(ctx.baseUrl, cfg, ListKind.CATALOG, page)
            val separator = if (archive.contains('?')) "&" else "?"
            val suffix = buildString {
                append(encode(tagParam)).append('=').append(encode(tag))
                if (!mappedSort.isNullOrBlank()) {
                    append('&').append(encode(sortParam)).append('=').append(encode(mappedSort))
                }
            }
            return archive + separator + suffix
        }
        val tagPath = cfg.tagPath.trim('/').ifEmpty { "tag" }
        val url = StringBuilder("${ctx.baseUrl.trimEnd('/')}/$tagPath/${encode(tag)}/")
        if (page > 1) url.append("page/$page/")
        if (!mappedSort.isNullOrBlank()) {
            url.append('?').append(encode(sortParam)).append('=').append(encode(mappedSort))
        }
        return url.toString()
    }

    /** RSS yedeği: başlık + bağlantı yeterli; kapak yok (null) — detay çağrısı çözer. */
    private suspend fun rssSearch(
        ctx: EngineContext,
        cfg: MadaraConfig,
        text: String,
        page: Int,
    ): MangaPage {
        val url = "${ctx.baseUrl}/feed/?post_type=wp-manga&s=${encode(text)}&paged=$page"
        val doc = load(ctx, cfg, url).document()
        val rawItems = doc.select("item").mapNotNull { item ->
            val link = item.selectFirst("link")?.text()?.trim().orEmpty()
            val title = item.selectFirst("title")?.text()?.trim().orEmpty()
            if (link.isBlank() || title.isBlank()) return@mapNotNull null
            MangaSummary(url = link, title = title, coverUrl = null)
        }.dedupeByUrl()
        val items = filterSearchRelevant(rawItems, text)

        // TODO: RSS sayfa boyu raporda yok; WordPress varsayılanı 10 kabul edildi [?].
        val next = if (items.isNotEmpty() && rawItems.size >= RSS_PAGE_SIZE) PageKey.Number(page + 1) else null
        return MangaPage(items = items, next = next)
    }

    // ==================================================================== arşiv kartı

    private fun parseArchiveCards(doc: Document, cfg: MadaraConfig, baseUrl: String): List<MangaSummary> {
        val cards = selectAll(doc, cfg.selectors.archiveCards)
        val out = mutableListOf<MangaSummary>()

        for (card in cards) {
            val anchor = selectFirst(card, cfg.selectors.archiveUrl) ?: card.selectFirst("a[href]") ?: continue
            val url = resolveUrl(baseUrl, anchor.attr("href")) ?: continue
            if (!url.startsWith("http", ignoreCase = true)) continue

            val title = textOf(card, cfg.selectors.archiveTitle)
                ?: anchor.text().trim().takeIf { it.isNotBlank() }
                ?: card.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: continue

            val cover = selectFirst(card, cfg.selectors.archiveCover)
                ?.takeIf { it.tagName() == "img" }
                ?.let { lazyImageUrl(it, cfg, baseUrl) }
                ?: card.selectFirst("img")?.let { lazyImageUrl(it, cfg, baseUrl) }

            out += MangaSummary(url = url, title = title, coverUrl = cover)
        }

        return out.dedupeByUrl()
    }

    // ==================================================================== bölüm ayrıştırma

    private fun parseChapters(doc: Document, ref: MangaRef, cfg: MadaraConfig): List<ChapterRef> {
        val elements = selectAll(doc, cfg.selectors.chapterList)
        val out = mutableListOf<ChapterRef>()

        for (element in elements) {
            val anchor = when {
                element.tagName() == "a" -> element
                else -> selectFirst(element, cfg.selectors.chapterUrl)
            } ?: continue

            val href = anchor.attr("href")
            val url = resolveUrl(ref.url, href) ?: continue
            if (!url.startsWith("http", ignoreCase = true)) continue

            val rawName = selectFirst(element, cfg.selectors.chapterName)?.text()?.trim()
                ?: anchor.text().trim()
            val name = rawName.ifBlank { "Bölüm ?" }

            val dateText = chapterDateText(element, cfg)
            val number = parseChapterNumber(name) ?: parseChapterNumber(url.substringAfterLast('/'))

            val locked = isLockedChapter(element, anchor, cfg)

            out += ChapterRef(
                url = url,
                name = name,
                number = number,
                manga = ref,
                nativeId = chapterNativeId(element, anchor),
                uploadedAt = parseChapterDate(dateText, cfg),
                locked = locked,
            )
        }

        var chapters = out.dedupeByUrl()

        // Bazı siteler bölüm listesine numarasız duyuru ("DUYURU") satırı ekliyor
        // (tilkiscans). Numaralı satır varsa numarasızları düşür; hepsi numarasızsa
        // liste olduğu gibi kalır (site "chapters" sayılır).
        if (cfg.dropUnnumberedChapters && chapters.any { it.number != null }) {
            chapters = chapters.filter { it.number != null }
        }

        // anikiga: AJAX listesi 11 -> 8 -> 10 -> 9 gibi tek yerel sıra sapması
        // döndürüyor. Yalnız sıra ne artan ne azalan ise numaraya göre azalan sırala;
        // monoton listeler site sırasını korur.
        if (cfg.sortMixedChapters && chapters.size > 1 && chapters.all { it.number != null }) {
            val numbers = chapters.map { it.number!! }
            val desc = numbers.zipWithNext().all { (a, b) -> a >= b }
            val asc = numbers.zipWithNext().all { (a, b) -> a <= b }
            if (!desc && !asc) chapters = chapters.sortedByDescending { it.number }
        }

        return chapters
    }

    private fun chapterDateText(element: Element, cfg: MadaraConfig): String? {
        // report.md §2 sırası: img[alt] -> span a[title] -> span.chapter-release-date [K].
        element.selectFirst("img[alt]")
            ?.attr("alt")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        selectFirst(element, cfg.selectors.chapterDate)?.let { el ->
            if (el.tagName() == "img") {
                el.attr("alt").takeIf { it.isNotBlank() }?.let { return it }
            }
            el.text().trim().takeIf { it.isNotBlank() }?.let { return it }
        }

        return element.selectFirst("span a[title]")
            ?.attr("title")
            ?.takeIf { it.isNotBlank() }
            ?: element.selectFirst("span.chapter-release-date")
                ?.text()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
    }

    private fun isLockedChapter(element: Element, anchor: Element, cfg: MadaraConfig): Boolean {
        if (element.text().contains("🔒")) return true
        if (anchor.selectFirst("img[alt]")?.attr("alt")?.contains("kilit", ignoreCase = true) == true) return true
        return hasAny(element, cfg.lockedChapterSelectors)
    }

    private fun chapterNativeId(element: Element, anchor: Element): String? {
        element.attr("data-chapter-id").takeIf { it.isNotBlank() }?.let { return it }
        anchor.attr("data-id").takeIf { it.isNotBlank() }?.let { return it }
        return Regex("""/(?:chapter|bolum|bölüm)[-/]?([\w-]+)/?$""", RegexOption.IGNORE_CASE)
            .find(anchor.attr("href"))
            ?.groupValues?.get(1)
    }

    // ==================================================================== sayfa ayrıştırma

    /**
     * WP Manga bölüm koruması (`#chapter-protector-data`).
     * report.md: "base64 JS'ten nonce + şifreli veri alınır, AES-CBC/PKCS7 ile çözülür" [K].
     *
     * TODO: Keiyoushi kodu kopyalanmadı; JS değişken düzeni raporda yok. Aşağıdaki çıkarım
     *  `Base64.parse('...')` / `atob('...')` sırasını (key, iv, ciphertext) varsayar [?].
     *  Alan adlı JSON biçimi (`"key"/"iv"/"data"`) ikinci yol olarak denenir.
     */
    private fun decryptProtectedChapter(doc: Document): String? {
        val holder = doc.selectFirst("#chapter-protector-data") ?: return null
        val script = holder.selectFirst("script")?.data() ?: holder.data()

        val literals = BASE64_LITERAL.findAll(script)
            .map { it.groupValues[1].replace(WHITESPACE, "") }
            .filter { it.length >= 16 }
            .toList()

        val blobs = if (literals.size >= 3) {
            literals
        } else {
            JSON_BLOB.findAll(script)
                .map { it.groupValues[1].replace(WHITESPACE, "") }
                .filter { it.length >= 16 }
                .toList()
        }

        if (blobs.size < 3) {
            throw ParseFailure(id, "pages", "korunan bölüm verisi çözülemedi (base64 parça < 3)")
        }

        return try {
            val key = Base64.getDecoder().decode(blobs[0])
            val iv = Base64.getDecoder().decode(blobs[1])
            val ciphertext = Base64.getDecoder().decode(blobs[2])

            if (key.size !in setOf(16, 24, 32)) {
                throw ParseFailure(id, "pages", "AES anahtar uzunluğu geçersiz: ${key.size}")
            }
            if (iv.size != 16) {
                throw ParseFailure(id, "pages", "AES IV uzunluğu geçersiz: ${iv.size}")
            }

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(iv),
            )
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (e: ParseFailure) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "AES çözme hatası: ${e.message}", e)
        }
    }

    private fun lazyImageUrl(img: Element, cfg: MadaraConfig, baseUrl: String): String? {
        for (attribute in cfg.lazyImageAttributes) {
            val value = img.attr(attribute).trim()
            if (isUsableImageValue(value)) return normalizeImageUrl(value, cfg, baseUrl)
        }

        val srcset = img.attr("srcset").trim().ifBlank { img.attr("data-srcset").trim() }
        if (srcset.isNotBlank()) {
            val best = srcset.split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .maxByOrNull { candidate ->
                    val descriptor = candidate.substringAfterLast(' ', "").trim()
                    when {
                        descriptor.endsWith("w", ignoreCase = true) ->
                            descriptor.dropLast(1).toIntOrNull() ?: 0
                        descriptor.endsWith("x", ignoreCase = true) ->
                            ((descriptor.dropLast(1).toDoubleOrNull() ?: 0.0) * 10_000).toInt()
                        else -> 0
                    }
                }
            val url = best?.substringBefore(' ')?.trim()
            if (url != null && isUsableImageValue(url)) {
                return normalizeImageUrl(url, cfg, baseUrl)
            }
        }

        val src = img.attr("src").trim()
        if (isUsableImageValue(src)) return normalizeImageUrl(src, cfg, baseUrl)
        return null
    }

    private fun isUsableImageValue(value: String): Boolean =
        value.isNotBlank() &&
            !value.startsWith("data:", ignoreCase = true) &&
            !value.startsWith("javascript:", ignoreCase = true) &&
            value != "#"

    private fun normalizeImageUrl(value: String, cfg: MadaraConfig, baseUrl: String): String? {
        var url = resolveUrl(baseUrl, value) ?: return null
        for ((from, to) in cfg.imageHostMap) {
            url = url
                .replace("://$from/", "://$to/", ignoreCase = true)
                .replace("://$from:", "://$to:", ignoreCase = true)
        }
        if (cfg.stripWordPressSize) url = url.replace(WORDPRESS_SIZE, "")
        // TODO: ruyamanga WP.com Photon 403 fallback (`w=175` <-> `w=193`) ImagePipeline'ın
        //  istek düzeyinde yeniden denemesini gerektirir; motor tek URL üretir. Bu yüzden
        //  yalnız `Accept` başlığı (`cfg.accept`) verilebiliyor [?].
        return url
    }

    // ==================================================================== görüntülenme

    /**
     * report.md §2: `script#wp-manga-js-extra` içindeki `var manga = {...}` ayrıştırılır;
     * `enable_manga_view=1` ise `POST action=manga_views` (`manga`, `chapter`, `nonce`) [K].
     * TODO: alan adları raporda özet; aşağıdaki anahtarlar [?].
     */
    private suspend fun registerView(
        ctx: EngineContext,
        cfg: MadaraConfig,
        doc: Document,
    ) {
        if (!cfg.viewCount) return
        val raw = doc.selectFirst("script#wp-manga-js-extra")?.data() ?: return
        if (!Regex("""enable_manga_view"?\s*:\s*"?1""").containsMatchIn(raw)) return

        val nonce = jsonField(raw, "nonce") ?: return
        val manga = jsonField(raw, "manga") ?: return
        val chapter = jsonField(raw, "chapter") ?: return

        try {
            load(
                ctx, cfg,
                url = "${ctx.baseUrl}/wp-admin/admin-ajax.php",
                form = listOf(
                    "action" to "manga_views",
                    "manga" to manga,
                    "chapter" to chapter,
                    "nonce" to nonce,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Sayaç en iyi çaba; bölüm okumayı düşürmez.
        }
    }

    private fun jsonField(raw: String, key: String): String? =
        Regex(""""$key"?\s*:\s*"?(\d+|[A-Za-z0-9]+)"""").find(raw)?.groupValues?.get(1)

    // ==================================================================== HTTP kapısı

    /**
     * Tek HTTP noktası. Sözleşme: motor yalnız `ctx.http` üzerinden çıkar.
     * TODO(contract): `PulsarHttpSource.get/post` imzaları sözleşmede yok; yukarıdaki
     *  dosya başlığındaki varsayım geçerlidir.
     */
    private suspend fun load(
        ctx: EngineContext,
        cfg: MadaraConfig,
        url: String,
        form: List<Pair<String, String>>? = null,
        headers: Map<String, String> = emptyMap(),
    ): MadaraDoc {
        val effectiveHeaders = LinkedHashMap<String, String>()
        if (form != null) {
            effectiveHeaders["Referer"] = "${ctx.baseUrl}/${cfg.mangaPath}/"
            effectiveHeaders["Content-Type"] = "application/x-www-form-urlencoded; charset=UTF-8"
        }
        if (cfg.accept != null) effectiveHeaders.putIfAbsent("Accept", cfg.accept!!)
        effectiveHeaders.putAll(headers)

        val response = if (form == null) {
            ctx.http.get(url, effectiveHeaders)
        } else {
            ctx.http.post(url, encodeForm(form), effectiveHeaders)
        }

        val doc = MadaraDoc(
            finalUrl = response.url,
            code = response.status,
            body = response.body,
            headers = response.headers,
            retryAfterMs = retryAfter(response.headers),
        )

        checkLoginPath(cfg, doc.finalUrl)
        ensureStatus(doc)
        return doc
    }

    private fun encodeForm(form: List<Pair<String, String>>): String =
        form.joinToString("&") { (key, value) ->
            URLEncoder.encode(key, StandardCharsets.UTF_8) + "=" +
                URLEncoder.encode(value, StandardCharsets.UTF_8)
        }

    /** `Retry-After` başlığı saniye cinsindendir; yoksa `null` döner. */
    private fun retryAfter(headers: Map<String, String>): Long? =
        headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value?.trim()?.toLongOrNull()?.times(1_000L)

    private fun checkLoginPath(cfg: MadaraConfig, url: String) {
        if (cfg.loginPaths.isEmpty()) return
        val path = try {
            URI(url).path.orEmpty()
        } catch (_: Exception) {
            url
        }
        if (cfg.loginPaths.any { marker -> path.contains(marker, ignoreCase = true) }) {
            throw AuthRequired(id)
        }
    }

    private fun ensureStatus(doc: MadaraDoc) {
        when (doc.code) {
            in 200..299 -> Unit
            401 -> throw AuthRequired(id)
            404 -> throw NotFound(id, doc.finalUrl)
            429 -> throw RateLimited(id, doc.retryAfterMs ?: 1_000L)
            in 400..499 -> throw Blocked(id, doc.code, BlockKind.WAF)
            in 500..599 -> throw Blocked(id, doc.code, BlockKind.UNKNOWN)
            else -> throw ParseFailure(id, "http", "beklenmeyen durum kodu: ${doc.code}")
        }
    }

    // ==================================================================== yardımcılar

    private fun pageNumber(key: PageKey): Int = when (key) {
        PageKey.Start -> 1
        is PageKey.Number -> key.value
        is PageKey.Cursor -> throw ContractViolation(id, "madara PAGE modu; Cursor anahtarı geldi")
        is PageKey.Offset -> throw ContractViolation(id, "madara PAGE modu; Offset anahtarı geldi")
    }

    private fun requirePage(page: Int) {
        if (page < 1) throw ContractViolation(id, "sayfa 1 tabanlı olmalı: $page")
    }

    private fun nextPage(page: Int, size: Int, pageSize: Int, hasNextLink: Boolean = false): PageKey? {
        // report.md §2: dönen kart sayısı pageSize ise devam var (sezgisel) [K].
        // HTML modunda ek olarak `next` bağlantısı yoksa durulur.
        return when {
            size == 0 -> null
            hasNextLink -> PageKey.Number(page + 1)
            size >= pageSize -> PageKey.Number(page + 1)
            else -> null
        }
    }

    private fun htmlArchiveUrl(baseUrl: String, cfg: MadaraConfig, kind: ListKind, page: Int): String {
        val orderValue = when (kind) {
            ListKind.POPULAR -> "views"
            ListKind.LATEST -> "latest"
            ListKind.CATALOG -> ""
        }
        val template = cfg.htmlPageUrlPattern
        if (!template.isNullOrBlank() && page > 1) {
            var url = template
                .replace("{base}", baseUrl.trimEnd('/'))
                .replace("{mangaPath}", cfg.mangaPath.trim('/'))
                .replace("{page}", page.toString())
                .replace("{order}", orderValue)
            if (orderValue.isEmpty()) {
                url = url.replace("&m_orderby=", "").replace("?m_orderby=", "")
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = baseUrl.trimEnd('/') + "/" + url.trimStart('/')
            }
            return url
        }
        val order = when (kind) {
            ListKind.POPULAR -> "?m_orderby=views"
            ListKind.LATEST -> "?m_orderby=latest"
            ListKind.CATALOG -> ""
        }
        val paged = if (page > 1) "page/$page/" else ""
        return "$baseUrl/${cfg.mangaPath}/$paged$order"
    }

    private fun coverOf(doc: Document, cfg: MadaraConfig): String? {
        val element = selectFirst(doc, cfg.selectors.thumbnail) ?: return null
        val img = if (element.tagName() == "img") {
            element
        } else {
            element.selectFirst("img") ?: return null
        }
        return lazyImageUrl(img, cfg, doc.location())
    }

    private fun resolvePostId(doc: Document): String? {
        doc.selectFirst("[id^=manga-chapters-holder][data-id]")
            ?.attr("data-id")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        doc.selectFirst("input.rating-post-id[value]")
            ?.attr("value")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        doc.selectFirst("a[data-post]")
            ?.attr("data-post")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        doc.selectFirst("link[rel=shortlink]")
            ?.attr("href")
            ?.let { href ->
                Regex("""[?&]p=(\d+)""").find(href)?.groupValues?.get(1)?.let { return it }
            }

        return null
    }

    private fun canonicalRef(url: String, cfg: MadaraConfig): String {
        var normalized = url
        if (cfg.normalizeWww) normalized = normalized.replace("://www.", "://")

        if (cfg.mangaUrlSegments > 0) {
            try {
                val uri = URI(normalized)
                val segments = uri.path.split('/').filter { it.isNotBlank() }
                val keep = segments.take(cfg.mangaUrlSegments)
                if (keep.size == cfg.mangaUrlSegments) {
                    return "${uri.scheme}://${uri.host}/${keep.joinToString("/")}/"
                }
            } catch (_: Exception) {
                // Ayrıştırılamadıysa normalize edilmiş URL döner.
            }
        }
        return normalized
    }

    private fun isLoginWall(doc: Document, cfg: MadaraConfig): Boolean {
        if (cfg.loginRequiredSelectors.isEmpty()) return false
        return doc.selectFirst(cfg.loginRequiredSelectors.joinToString(",")) != null
    }

    /**
     * Okuyucu içerik alanındaki üyelik/kilit duvarı.
     *
     * `Premium Chapter` / `message-login` bazı Madara temalarında her sayfada gömülü
     * abonelik modalı olarak durur (ghostoon, tonizu, outcatscans). Bu yüzden işaret
     * yalnız okuyucu kapsayıcısında aranır; nihai kilit kararı `pages()` içinde gerçek
     * sayfa görseli yokken verilir.
     */
    private fun isReaderLock(
        doc: Document,
        cfg: MadaraConfig,
        hasPayload: Boolean = false,
    ): Boolean {
        val root = doc.selectFirst(READER_CONTAINER_SELECTOR) ?: doc
        if (hasAny(root, cfg.chapterLockedSelectors)) return true
        if (root.selectFirst(LOCK_MARKER_SELECTOR) != null) return true
        // Metin işaretleri ortak politikada: Premium Chapter, message-login,
        // members-access-error, login-required, "Bu bölüm üyelere özel", "Kilitli Bölüm",
        // content-blocked, ACCESS_DENIED, "Satın Al", "giriş yap" + `isLocked: true`.
        return hasReaderLock(root.text(), hasImages = false, hasPayload = hasPayload)
    }

    private fun hasAny(root: Element, selectors: List<String>): Boolean {
        if (selectors.isEmpty()) return false
        return root.selectFirst(selectors.joinToString(",")) != null
    }

    /** Boş selector listesinde Jsoup istisnası atmadan var/yok kontrolü. */
    private fun exists(root: Element, selectors: List<String>): Boolean {
        for (selector in selectors) {
            if (selector.isBlank()) continue
            if (root.selectFirst(selector) != null) return true
        }
        return false
    }

    private fun textOf(root: Element, selectors: List<String>): String? {
        val element = selectFirst(root, selectors) ?: return null
        return element.text().trim().takeIf { it.isNotBlank() }
    }

    private fun elementsText(root: Element, selectors: List<String>): List<String> {
        if (selectors.isEmpty()) return emptyList()
        return selectAll(root, selectors)
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
    }

    /** Sırayla dener; ilk eşleşen selektörün ilk elemanını döner. */
    private fun selectFirst(root: Element, selectors: List<String>): Element? {
        for (selector in selectors) {
            if (selector.isBlank()) continue
            root.selectFirst(selector)?.let { return it }
        }
        return null
    }

    private fun selectAll(root: Element, selectors: List<String>): List<Element> {
        val out = mutableListOf<Element>()
        for (selector in selectors) {
            if (selector.isBlank()) continue
            out.addAll(root.select(selector))
        }
        // Jsoup Element eşitliği kimliktir; aynı eleman iki selektörle de eşleşirse tekilleşir.
        return out.distinct()
    }

    private fun resolveUrl(baseUrl: String, href: String): String? {
        val value = href.trim()
        if (value.isBlank()) return null
        if (value.startsWith("data:", ignoreCase = true)) return null
        if (value.startsWith("javascript:", ignoreCase = true)) return null
        if (value == "#") return null
        if (value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true)
        ) {
            return value
        }
        if (value.startsWith("//")) {
            val scheme = if (baseUrl.startsWith("https", ignoreCase = true)) "https:" else "http:"
            return scheme + value
        }
        return try {
            URI(baseUrl).resolve(value).toString()
        } catch (_: Exception) {
            baseUrl.trimEnd('/') + "/" + value.trimStart('/')
        }
    }

    @JvmName("dedupeSummariesByUrl")
    private fun List<MangaSummary>.dedupeByUrl(): List<MangaSummary> {
        val seen = LinkedHashSet<String>()
        return filter { it.url.isNotBlank() && seen.add(it.url) }
    }

    @JvmName("dedupeChaptersByUrl")
    private fun List<ChapterRef>.dedupeByUrl(): List<ChapterRef> {
        val seen = LinkedHashSet<String>()
        return filter { it.url.isNotBlank() && seen.add(it.url) }
    }

    // ==================================================================== durum / tarih

    private fun parseStatus(raw: String?): PublicationStatus {
        if (raw.isNullOrBlank()) return PublicationStatus.UNKNOWN
        val text = raw.lowercase(Locale.ROOT)
        // report.md §2: çok dilli diziler [K]; eşleme sırası raporda açık değil [?].
        return when {
            containsAny(text, "tamamlandı", "tamamlanan", "completed", "finished", "complete") ->
                PublicationStatus.COMPLETED
            containsAny(text, "iptal", "cancelled", "canceled", "dropped", "discontinued") ->
                PublicationStatus.CANCELLED
            containsAny(text, "durduruldu", "on hold", "beklemede", "hiatus", "paused") ->
                PublicationStatus.HIATUS
            containsAny(text, "devam ediyor", "devam eden", "ongoing", "on going", "publishing") ->
                PublicationStatus.ONGOING
            else -> PublicationStatus.UNKNOWN
        }
    }

    private fun containsAny(text: String, vararg needles: String): Boolean =
        needles.any { text.contains(it) }

    private fun parseChapterNumber(raw: String): Double? {
        val match = CHAPTER_NUMBER.find(raw) ?: NUMBER.find(raw)
        val value = match?.groupValues?.getOrNull(1) ?: return null
        return value.replace(',', '.').toDoubleOrNull()
    }

    /**
     * report.md §2: göreli ifadeler (today/hoje/hoy, yesterday/ontem/ayer, N yıl/ay/hafta/
     * gün/saat/dakika/saniye) ve `chapterDateFormat` [K].
     *
     * Sözleşme §2.3 kural 5: motor duvar saatini okumaz. Göreli ifadeyi epoch'a çevirmek
     * için çapa gerekir; yoksa `null` döner (uydurma zaman yazılmaz). Çapa
     * `params["nowMs"]` ile runtime'dan verilebilir [?].
     */
    private fun parseChapterDate(raw: String?, cfg: MadaraConfig): Long? {
        if (raw.isNullOrBlank()) return null
        if (cfg.ignoreChapterDate) return null

        val text = raw.trim().lowercase(Locale.forLanguageTag(cfg.dateLocale))
        val zone = runCatching { ZoneId.of(cfg.zone) }.getOrDefault(ZoneId.of("UTC"))
        val now = cfg.nowMs

        if (now != null) {
            when {
                containsAny(text, "az önce", "just now", "şimdi") -> return now
                containsAny(text, "bugün", "today", "hoje", "hoy") ->
                    return Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                        .atStartOfDay(zone).toInstant().toEpochMilli()
                containsAny(text, "dün", "yesterday", "ontem", "ayer") ->
                    return Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                        .minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            }

            RELATIVE_DATE.find(text)?.let { match ->
                val amount = match.groupValues[1].toLongOrNull() ?: return@let
                val unit = relativeUnit(match.groupValues[2]) ?: return@let
                val base = Instant.ofEpochMilli(now).atZone(zone)
                val shifted = when (unit) {
                    "year" -> base.minusYears(amount)
                    "month" -> base.minusMonths(amount)
                    "week" -> base.minusWeeks(amount)
                    "day" -> base.minusDays(amount)
                    "hour" -> base.minusHours(amount)
                    "minute" -> base.minusMinutes(amount)
                    "second" -> base.minusSeconds(amount)
                    else -> return@let
                }
                return shifted.toInstant().toEpochMilli()
            }
        }

        return parseAbsoluteDate(text, cfg, zone, now)
    }

    private fun parseAbsoluteDate(
        text: String,
        cfg: MadaraConfig,
        zone: ZoneId,
        now: Long?,
    ): Long? {
        val locale = Locale.forLanguageTag(cfg.dateLocale)
        val pattern = cfg.dateFormat
        val formatter = try {
            DateTimeFormatter.ofPattern(pattern, locale)
        } catch (_: IllegalArgumentException) {
            return null
        }

        // Yıl içermeyen desen (ör. "d MMMM"): yıl runtime çapasından alınır.
        if (!pattern.contains('y') && now != null) {
            val monthDay = try {
                MonthDay.parse(text, formatter)
            } catch (_: Exception) {
                null
            }
            if (monthDay != null) {
                val year = Instant.ofEpochMilli(now).atZone(zone).year
                return LocalDate.of(year, monthDay.month, monthDay.dayOfMonth)
                    .atStartOfDay(zone).toInstant().toEpochMilli()
            }
        }

        val date = try {
            LocalDate.parse(text, formatter)
        } catch (_: Exception) {
            try {
                LocalDateTime.parse(text, formatter).toLocalDate()
            } catch (_: Exception) {
                null
            }
        } ?: return null

        return date.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    private fun relativeUnit(raw: String): String? = when (raw.trim()) {
        "yıl", "yil", "year", "years" -> "year"
        "ay", "month", "months" -> "month"
        "hafta", "week", "weeks" -> "week"
        "gün", "gun", "day", "days" -> "day"
        "saat", "hour", "hours" -> "hour"
        "dakika", "minute", "minutes" -> "minute"
        "saniye", "second", "seconds" -> "second"
        else -> null
    }

    // ==================================================================== yardımcı tipler

    private data class MadaraDoc(
        val finalUrl: String,
        val code: Int,
        val body: String,
        val headers: Map<String, String>,
        val retryAfterMs: Long? = null,
    ) {
        fun document(): Document {
            // admin-ajax JSON gövdesi: `{"html": "..."}` [K].
            val html = unwrapJsonHtml(body)
            return Jsoup.parse(html, finalUrl)
        }
    }

    private companion object {
        const val FILTER_AUTHOR = "yazar"
        const val FILTER_ARTIST = "cizer"
        const val FILTER_YEAR = "yil"
        const val FILTER_STATUS = "durum"
        const val FILTER_SORT = "sirala"
        const val FILTER_ADULT = "yetiskin"
        const val FILTER_GENRE_MODE = "tur_kosulu"
        const val FILTER_GENRES = "turler"
        const val FILTER_TAGS = "etiketler"

        const val RSS_PAGE_SIZE = 10

        /** Okuyucu içerik kapsayıcıları (kilit işareti yalnız burada aranır). */
        const val READER_CONTAINER_SELECTOR =
            "#readerarea, .reading-content, .entry-content, #chapter-content, .chapter-body"

        /** Üyelik/kilit duvarı seçicileri (metin işaretleri ortak `hasReaderLock`'ta). */
        const val LOCK_MARKER_SELECTOR =
            ".content-blocked.login-required, .members-access-error, .tuhaf-lock__card, " +
                ".tuhaf-lock, .message-login, div.lock-card"

        val CHAPTER_NUMBER = Regex(
            """(?i)\b(?:b(?:ö|o)l(?:ü|u)m|chapter|ch\.?|episode|ep\.?)\s*#?\s*(\d+(?:[.,]\d+)?)""",
        )
        val NUMBER = Regex("""(\d+(?:[.,]\d+)?)""")

        val RELATIVE_DATE = Regex(
            """(\d+)\s*(yıl|yil|year|years|ay|month|months|hafta|week|weeks|gün|gun|day|days|saat|hour|hours|dakika|minute|minutes|saniye|second|seconds)""",
        )

        val BASE64_LITERAL = Regex(
            """(?:Base64\.parse|atob)\s*\(\s*['"]([A-Za-z0-9+/=\s]{16,})['"]\s*\)""",
        )
        val JSON_BLOB = Regex(
            """"(?:key|iv|data)"\s*:\s*"([A-Za-z0-9+/=\s]{16,})"""",
        )
        val WHITESPACE = Regex("""\s+""")
        val WORDPRESS_SIZE = Regex("""-\d+x\d+(?=\.[A-Za-z0-9]{2,5}(?:\?|$))""")
    }
}

// ======================================================================== JSON / metin yardımcıları

/**
 * admin-ajax yanıtı düz HTML de olabilir, `{"page":N,"html":"..."}` de [K].
 * TODO: gerçek yanıt zarfı canlı ölçülmedi; `html` anahtarı yoksa gövde HTML sayılır [?].
 */
private fun unwrapJsonHtml(body: String): String {
    val trimmed = body.trim()
    if (!trimmed.startsWith("{")) return body
    val keyIndex = trimmed.indexOf("\"html\"")
    if (keyIndex < 0) return body
    val colon = trimmed.indexOf(':', keyIndex + 6)
    if (colon < 0) return body
    var quote = colon + 1
    while (quote < trimmed.length && trimmed[quote].isWhitespace()) quote++
    if (quote >= trimmed.length || trimmed[quote] != '"') return body
    return readJsonString(trimmed, quote)
}

/** Minimal JSON string çözücü (kaçış dizileri). Tam JSON ayrıştırıcı değildir. */
private fun readJsonString(source: String, quoteIndex: Int): String {
    val out = StringBuilder()
    var i = quoteIndex + 1
    while (i < source.length) {
        when (val c = source[i]) {
            '\\' -> {
                i++
                when (val escaped = source.getOrNull(i)) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        val hex = source.substring(i + 1, minOf(i + 5, source.length))
                        out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                        i += 4
                    }
                    null -> return out.toString()
                    else -> out.append(escaped)
                }
            }
            '"' -> return out.toString()
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}

private fun encode(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.name())

/**
 * `MadaraNoAjax` varyantı (5 TR site): admin-ajax arşivi boş dönen siteler için HTML arşiv
 * + RSS arama yedeği. Rapor §1: lunascans, ghosthentai, outcatsscans, hayalistic,
 * webtoonhatti.
 *
 * Bölüm modları ve detay/sayfa ayrıştırma ortaktır; yalnız liste/arama yolu değişir.
 * Parametreler `TR_PROFILES` içinde örneklenmiştir; üretimde `sources.json` üretir.
 */
class MadaraNoAjaxEngine : MadaraEngine() {

    override val id: String = "madara-noajax"

    protected override fun config(ctx: EngineContext): MadaraConfig =
        super.config(ctx).copy(mode = MadaraListMode.HTML)

    companion object {
        /**
         * 5 site için motor parametreleri. Anahtarlar `MadaraConfig.from` ile aynıdır.
         * Veri örneğidir; gerçek kaynak `v3/data/sources.json` olacaktır.
         */
        val TR_PROFILES: Map<String, Map<String, String>> = mapOf(
            "lunascans" to mapOf(
                "mode" to "html",
                "selectors.chapterList" to "#tuhaf-chapter-grid a.tuhaf-ch-item||li.wp-manga-chapter",
                "selectors.chapterName" to ".tuhaf-ch-name",
                "selectors.chapterDate" to ".tuhaf-ch-date",
                "chapter.lockedSelectors" to ".tuhaf-lock",
                "dates.format" to "dd.MM.yyyy",
                "dates.locale" to "tr",
            ),
            "ghosthentai" to mapOf(
                "mode" to "html",
                "selectors.pages" to "div.page-break img.wp-manga-chapter-img",
                "dates.ignore" to "1",
            ),
            "outcatsscans" to mapOf(
                "mode" to "html",
            ),
            "hayalistic" to mapOf(
                "mode" to "html",
                "dates.format" to "dd/MM/yyyy",
                "dates.locale" to "tr",
            ),
            "webtoonhatti" to mapOf(
                "mode" to "html",
                "paths.manga" to "webtoon",
                "selectors.pages" to
                    "div.page-break:not([style*=display:]):not([style*=visibility:])",
                "dates.format" to "dd/MM/yyyy",
                "dates.locale" to "tr",
            ),
        )
    }
}

// ======================================================================== yapılandırma

enum class MadaraListMode { AJAX, HTML }

enum class MadaraChapterMode {
    MANGA_PAGE,
    ADMIN_AJAX,
    MANGA_AJAX,
    MANGA_AJAX_PAGINATED,
    MANGA_AJAX_QUERY,
}

enum class MadaraContentWarning { SAFE, MIXED, NSFW }

data class MadaraSelectors(
    val archiveCards: List<String> = listOf(
        "div.page-item-detail",
        ".manga__item",
        ".c-tabs-item__content",
    ),
    val archiveTitle: List<String> = listOf(
        ".post-title a",
        ".manga__item_title a",
        "h3 a",
        "h4 a",
    ),
    val archiveCover: List<String> = listOf("img"),
    val archiveUrl: List<String> = listOf(".post-title a", "a[href]"),
    val title: List<String> = listOf(
        "div.post-title h3",
        "div.post-title h1",
        "#manga-title > h1",
        // mgcr-modern (madara-graphcomment-reactions) temasi: sacguzellik, tilkiscans,
        // birçok TR sitesi başlığı div.post-title içine koymuyor.
        "h1#mgcr-series-title",
        ".mgcr-modern-manga__mobile-title",
    ),
    val author: List<String> = listOf(
        "div.author-content > a",
        "div.manga-authors > a",
    ),
    val artist: List<String> = listOf("div.artist-content > a"),
    val status: List<String> = listOf(
        "div.summary-content",
        "div.summary-heading:contains(Status) + div",
    ),
    val description: List<String> = listOf(
        "div.description-summary div.summary__content",
        "div.summary__content",
        ".description-summary",
    ),
    val thumbnail: List<String> = listOf(
        "div.summary_image img",
        "div.mgcr-modern-card__cover img",
        ".mgcr-modern-card__cover img",
    ),
    val genres: List<String> = listOf("div.genres-content a"),
    val altName: List<String> = listOf(
        ".post-content_item:contains(Alt) .summary-content",
        ".post-content_item:contains(Diğer isimler) .summary-content",
    ),
    val genreCloud: List<String> = listOf("div.genres"),
    val chapterList: List<String> = listOf(
        "li.wp-manga-chapter",
        // Tuhaf teması (tuhafscans.com, 2026-12-05): bölümler li değil ızgara bağları.
        "#tuhaf-chapter-grid a.tuhaf-ch-item",
    ),
    val chapterName: List<String> = listOf(".tuhaf-ch-name"),
    val chapterUrl: List<String> = listOf("a"),
    val chapterDate: List<String> = listOf(
        "span.chapter-release-date",
        "span a[title]",
        ".tuhaf-ch-date",
    ),
    val pages: List<String> = listOf(
        "div.page-break",
        "li.blocks-gallery-item",
        ".reading-content .text-left:not(:has(.blocks-gallery-item))",
    ),
    val nextPage: List<String> = listOf(
        "div.nav-previous",
        "a.nextpostslink",
        "#navigation-ajax",
    ),
    /** TODO: MangaDetails'te `type` alanı yok; seçici yalnız veri eşlemesi için tutuluyor. */
    val type: List<String> = listOf(".post-content_item:contains(Type) .summary-content"),
)

/**
 * Site farkları — hepsi `ctx.endpoint.params` (düz anahtar) üzerinden gelir.
 * Rapor §4'teki JSON şemasının düzleştirilmiş karşılığı.
 */
data class MadaraConfig(
    val mode: MadaraListMode = MadaraListMode.AJAX,
    val mangaPath: String = "manga",
    /** HTML arşiv sayfalama URL şablonu (`{base}`, `{mangaPath}`, `{page}`, `{order}`). */
    val htmlPageUrlPattern: String? = null,
    val genrePath: String = "manga-genre",
    val pageSize: Int = 25,
    val ajaxTemplate: String = "madara-core/content/content-archive",
    val filterNonManga: Boolean = true,
    val searchAltName: Boolean = true,
    val chapterMode: MadaraChapterMode = MadaraChapterMode.MANGA_PAGE,
    /** Numaralı bölüm varken numarasız satırları (duyuru) listeyi düşür. */
    val dropUnnumberedChapters: Boolean = false,
    /** Sıra ne artan ne azalan ise bölümleri numaraya göre azalan sırala. */
    val sortMixedChapters: Boolean = false,
    /** İlk ve son sayfa bayt-eş ise son sayfayı düşür (anikiga). */
    val dropTrailingDuplicateImage: Boolean = false,
    /** Sayfa URL'sinde bu parçalardan biri geçen img'leri atla (promo/ads; ör. toonily 999.png). */
    val skipPageUrlPatterns: List<String> = emptyList(),
    val selectors: MadaraSelectors = MadaraSelectors(),
    val dateFormat: String = "MMMM d, yyyy",
    val dateLocale: String = "en",
    val zone: String = "Europe/Istanbul",
    val ignoreChapterDate: Boolean = false,
    val nowMs: Long? = null,
    val stripWordPressSize: Boolean = false,
    val lazyImageAttributes: List<String> = listOf(
        "data-src",
        "data-lazy-src",
        "data-lzl-src",
        "data-cfsrc",
        "data-manga-src",
    ),
    val accept: String? = null,
    /** Görsel host eşlemesi (ör. `medium1.aramang.nom.za=medium1xr.aramang.nom.za`). */
    val imageHostMap: List<Pair<String, String>> = emptyList(),
    /** Bölüm belgesi POST gövdesi (`verified=1` gibi form çiftleri). */
    val chapterFetchPostBody: List<Pair<String, String>>? = null,
    val loginPaths: List<String> = emptyList(),
    val loginRequiredSelectors: List<String> = listOf(".content-blocked.login-required"),
    val chapterLockedSelectors: List<String> = listOf(".tuhaf-lock"), // Tuhaf teması: üyelere özel bölüm duvarı (2026-12-05 canlı)
    val lockedChapterSelectors: List<String> = emptyList(),
    val viewCount: Boolean = true,
    val normalizeWww: Boolean = false,
    val mangaUrlSegments: Int = 0,
    val contentWarning: MadaraContentWarning = MadaraContentWarning.SAFE,
    val genreOptions: List<Pair<String, String>> = emptyList(),
    val typeOptions: List<Pair<String, String>> = emptyList(),
    /** Params'ta tür listesi yoksa `filters()` içinde arşiv sayfasından tür keşfi. */
    val discoverGenres: Boolean = false,
    /** Tür keşfi için taranacak yol; null ise arşiv URL'si (`paths.manga`). */
    val genreDiscoveryPath: String? = null,
    /** Statik etiket listesi (`filters.tagOptions`, slug|Ad,...). */
    val tagOptions: List<Pair<String, String>> = emptyList(),
    /** `wp-manga-tag-sitemap.xml` üzerinden etiket keşfi (varsayılan kapalı). */
    val tagSitemap: Boolean = false,
    val tagSitemapPath: String = "/wp-manga-tag-sitemap.xml",
    val tagPath: String = "tag",
    /** Verilirse tag arşiv URL'sine sorgu parametresi olarak eklenir; yoksa `/tag/{slug}/`. */
    val tagParam: String? = null,
    val filterMode: String? = null,
    val actionPath: String? = null,
    val genreParam: String? = null,
    val statusParam: String? = null,
    val typeParam: String? = null,
    val sortParam: String? = null,
    val authorParam: String? = null,
    val artistParam: String? = null,
    val yearParam: String? = null,
    /** Özel formlarda metin arama alanı (ör. diamond `mmt_q`). */
    val searchParam: String? = null,
    val sortValueMap: List<Pair<String, String>> = emptyList(),
    val statusOptions: List<Pair<String, String>> = listOf(
        "end" to "Tamamlandı",
        "on-going" to "Devam Ediyor",
        "canceled" to "İptal",
        "on-hold" to "Beklemede",
        "upcoming" to "Yakında",
    ),
    val sortOptions: List<Pair<String, String>> = listOf(
        "" to "İlgi",
        "latest" to "Güncel",
        "alphabet" to "A-Z",
        "rating" to "Puan",
        "trending" to "Trend",
        "views" to "Görüntülenme",
        "new-manga" to "Yeni",
    ),
    /** TODO: report.md §5'te yaoiflix `rateLimit(3)` var; uygulama NetworkProfile işi. */
    val rateLimitPerSecond: Int? = null,
) {
    companion object {
        fun from(ctx: EngineContext): MadaraConfig {
            val defaults = MadaraConfig()

            fun flag(key: String, fallback: Boolean): Boolean {
                val raw = ctx.param(key) ?: return fallback
                return raw == "1" || raw.equals("true", ignoreCase = true) ||
                    raw.equals("yes", ignoreCase = true)
            }

            fun int(key: String, fallback: Int): Int =
                ctx.param(key)?.trim()?.toIntOrNull() ?: fallback

            fun list(key: String, fallback: List<String>): List<String> {
                val raw = ctx.param(key) ?: return fallback
                return raw.split("||").map { it.trim() }.filter { it.isNotEmpty() }
            }

            val selectors = defaults.selectors.copy(
                archiveCards = list("selectors.archiveCards", defaults.selectors.archiveCards),
                archiveTitle = list("selectors.archiveTitle", defaults.selectors.archiveTitle),
                archiveCover = list("selectors.archiveCover", defaults.selectors.archiveCover),
                archiveUrl = list("selectors.archiveUrl", defaults.selectors.archiveUrl),
                title = list("selectors.title", defaults.selectors.title),
                author = list("selectors.author", defaults.selectors.author),
                artist = list("selectors.artist", defaults.selectors.artist),
                status = list("selectors.status", defaults.selectors.status),
                description = list("selectors.description", defaults.selectors.description),
                thumbnail = list("selectors.thumbnail", defaults.selectors.thumbnail),
                genres = list("selectors.genres", defaults.selectors.genres),
                altName = list("selectors.altName", defaults.selectors.altName),
                genreCloud = list("selectors.genreCloud", defaults.selectors.genreCloud),
                chapterList = list("selectors.chapterList", defaults.selectors.chapterList),
                chapterName = list("selectors.chapterName", defaults.selectors.chapterName),
                chapterUrl = list("selectors.chapterUrl", defaults.selectors.chapterUrl),
                chapterDate = list("selectors.chapterDate", defaults.selectors.chapterDate),
                pages = list("selectors.pages", defaults.selectors.pages),
                nextPage = list("selectors.nextPage", defaults.selectors.nextPage),
                type = list("selectors.type", defaults.selectors.type),
            )

            val mode = when (ctx.param("mode")?.lowercase(Locale.ROOT)) {
                "html" -> MadaraListMode.HTML
                else -> MadaraListMode.AJAX
            }

            val chapterMode = when (ctx.param("chapterMode")?.lowercase(Locale.ROOT)) {
                "adminajax", "admin_ajax", "admin-ajax" -> MadaraChapterMode.ADMIN_AJAX
                "mangaajax", "manga_ajax", "manga-ajax" -> MadaraChapterMode.MANGA_AJAX
                "mangaajaxpaginated", "manga_ajax_paginated" -> MadaraChapterMode.MANGA_AJAX_PAGINATED
                "mangaajaxquery", "manga_ajax_query" -> MadaraChapterMode.MANGA_AJAX_QUERY
                else -> MadaraChapterMode.MANGA_PAGE
            }

            val warning = when (ctx.param("contentWarning")?.lowercase(Locale.ROOT)) {
                "mixed" -> MadaraContentWarning.MIXED
                "nsfw" -> MadaraContentWarning.NSFW
                else -> MadaraContentWarning.SAFE
            }

            fun pairsOf(raw: String?): List<Pair<String, String>>? =
                raw?.split(',')
                    ?.mapNotNull { entry ->
                        val parts = entry.split('|')
                        val value = parts.getOrNull(0)?.trim().orEmpty()
                        val label = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: value
                        if (value.isBlank()) null else value to label
                    }
                    ?.takeIf { it.isNotEmpty() }

            val genres = pairsOf(ctx.param("filters.genreOptions"))
                ?: pairsOf(ctx.param("genres"))
                ?: emptyList()
            val statusOptions = pairsOf(ctx.param("filters.statusOptions")) ?: defaults.statusOptions
            val sortOptions = pairsOf(ctx.param("filters.sortOptions")) ?: defaults.sortOptions
            val typeOptions = pairsOf(ctx.param("filters.typeOptions")) ?: defaults.typeOptions
            val sortValueMap = ctx.param("filters.sortValueMap")
                ?.split(',', '&')
                ?.mapNotNull { part ->
                    val i = part.indexOf('=')
                    if (i > 0) part.substring(0, i).trim() to part.substring(i + 1).trim() else null
                }
                ?.filter { it.first.isNotEmpty() }
                .orEmpty()

            return MadaraConfig(
                mode = mode,
                mangaPath = ctx.param("paths.manga") ?: defaults.mangaPath,
                htmlPageUrlPattern = ctx.param("list.htmlPageUrlPattern")
                    ?: ctx.param("list.html_page_url_pattern"),
                genrePath = ctx.param("paths.genre") ?: defaults.genrePath,
                pageSize = int("list.pageSize", defaults.pageSize),
                ajaxTemplate = ctx.param("list.ajaxTemplate") ?: defaults.ajaxTemplate,
                filterNonManga = flag("list.filterNonManga", defaults.filterNonManga),
                searchAltName = flag("list.searchAltName", defaults.searchAltName),
                chapterMode = chapterMode,
                dropUnnumberedChapters = flag("chapters.dropUnnumbered", defaults.dropUnnumberedChapters),
                sortMixedChapters = flag("chapters.sortMixed", defaults.sortMixedChapters),
                dropTrailingDuplicateImage = flag(
                    "image.dropTrailingDuplicate",
                    defaults.dropTrailingDuplicateImage,
                ),
                skipPageUrlPatterns = list("pages.skipUrlPatterns", defaults.skipPageUrlPatterns),
                selectors = selectors,
                dateFormat = ctx.param("dates.format") ?: defaults.dateFormat,
                dateLocale = ctx.param("dates.locale") ?: defaults.dateLocale,
                zone = ctx.param("dates.zone") ?: defaults.zone,
                ignoreChapterDate = flag("dates.ignore", false),
                nowMs = ctx.param("nowMs")?.toLongOrNull(),
                stripWordPressSize = flag("image.stripWordPressSize", false),
                lazyImageAttributes = list("image.lazyAttrs", defaults.lazyImageAttributes),
                accept = ctx.param("image.accept")?.takeIf { it.isNotBlank() },
                imageHostMap = hostMap(ctx.param("image.hostMap") ?: ctx.param("imageHostMap")),
                chapterFetchPostBody = parseForm(
                    ctx.param("chapter.fetchPostBody")
                        ?: ctx.param("chapterFetchPostBody")
                        ?: ctx.param("chapter_fetch_post_body"),
                ),
                loginPaths = list("http.loginPaths", emptyList()),
                loginRequiredSelectors = list(
                    "auth.loginRequiredSelectors",
                    defaults.loginRequiredSelectors,
                ),
                chapterLockedSelectors = list("chapter.lockedSelectors", defaults.chapterLockedSelectors),
                lockedChapterSelectors = list("chapter.lockedChapterSelectors", emptyList()),
                viewCount = flag("features.viewCount", defaults.viewCount),
                normalizeWww = flag("http.normalizeWww", false),
                mangaUrlSegments = int("http.mangaUrlSegments", 0),
                contentWarning = warning,
                genreOptions = genres,
                typeOptions = typeOptions,
                discoverGenres = flag("filters.discoverGenres", defaults.discoverGenres),
                genreDiscoveryPath = (
                    ctx.param("filters.genreDiscoveryPath")
                        ?: ctx.param("filters.genreListPath")
                    )?.trim()?.takeIf { it.isNotEmpty() },
                tagOptions = pairsOf(ctx.param("filters.tagOptions")) ?: emptyList(),
                tagSitemap = flag("filters.tagSitemap", defaults.tagSitemap),
                tagSitemapPath = ctx.param("filters.tagSitemapPath")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaults.tagSitemapPath,
                tagPath = ctx.param("filters.tagPath")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: ctx.param("paths.tag")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaults.tagPath,
                tagParam = ctx.param("filters.tagParam")?.trim()?.takeIf { it.isNotEmpty() },
                filterMode = ctx.param("filters.mode")?.trim()?.takeIf { it.isNotEmpty() },
                actionPath = ctx.param("filters.actionPath")?.trim()?.takeIf { it.isNotEmpty() },
                genreParam = ctx.param("filters.genreParam")?.trim()?.takeIf { it.isNotEmpty() },
                statusParam = ctx.param("filters.statusParam")?.trim()?.takeIf { it.isNotEmpty() },
                typeParam = ctx.param("filters.typeParam")?.trim()?.takeIf { it.isNotEmpty() },
                sortParam = ctx.param("filters.sortParam")?.trim()?.takeIf { it.isNotEmpty() },
                authorParam = ctx.param("filters.authorParam")?.trim()?.takeIf { it.isNotEmpty() },
                artistParam = ctx.param("filters.artistParam")?.trim()?.takeIf { it.isNotEmpty() },
                yearParam = ctx.param("filters.yearParam")?.trim()?.takeIf { it.isNotEmpty() },
                searchParam = (
                    ctx.param("filters.searchParam")
                        ?: ctx.param("filters.queryParam")
                    )?.trim()?.takeIf { it.isNotEmpty() },
                sortValueMap = sortValueMap,
                statusOptions = statusOptions,
                sortOptions = sortOptions,
                rateLimitPerSecond = ctx.param("http.rateLimit")?.toIntOrNull(),
            )
        }

        /** `a=b,c=d` ya da `a=b||c=d` → çift listesi; boşsa `null`. */
        private fun parseForm(raw: String?): List<Pair<String, String>>? {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return null
            return value.split('&', ';', '\n')
                .flatMap { it.split("||") }
                .mapNotNull { part ->
                    val index = part.indexOf('=')
                    if (index <= 0) return@mapNotNull null
                    part.substring(0, index).trim() to part.substring(index + 1).trim()
                }
                .takeIf { it.isNotEmpty() }
        }

        /** `from=to` çiftleri; boş/bozuk parçalar atlanır. */
        private fun hostMap(raw: String?): List<Pair<String, String>> {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return emptyList()
            return value.split("||", ",", ";")
                .mapNotNull { part ->
                    val index = part.indexOf('=')
                    if (index <= 0) return@mapNotNull null
                    part.substring(0, index).trim() to part.substring(index + 1).trim()
                }
                .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
        }
    }
}
