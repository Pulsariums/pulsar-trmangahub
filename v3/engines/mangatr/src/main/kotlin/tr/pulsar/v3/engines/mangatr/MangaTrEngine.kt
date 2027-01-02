package tr.pulsar.v3.engines.mangatr

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.ChallengePolicy
import tr.pulsar.v3.core.EngineCapabilities
import tr.pulsar.v3.core.EngineContext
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
import tr.pulsar.v3.core.PageKey
import tr.pulsar.v3.core.PageRef
import tr.pulsar.v3.core.PagingMode
import tr.pulsar.v3.core.PagingPlan
import tr.pulsar.v3.core.ParseFailure
import tr.pulsar.v3.core.PublicationStatus
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.Unsupported
import tr.pulsar.v3.core.filterSearchRelevant
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * manga-tr.com motoru (`engine:mangatr`).
 *
 * Site WordPress/Madara değildir; özel PHP uygulamasıdır (`/app/manga/`).
 * Kanıt dosyaları: `.work/v3/tamir/mangatr/records.json`, `plans.json`, `canvas.json`,
 * `docs/OKUYUCU-TEKNIKLERI.md`.
 *
 * Akış:
 * - Liste: ana sayfa `article.media-card` kartları; sayfalama `index-sayfa-N.html`.
 * - Detay: `h1.bento-hero-title`, `img.detail-cover-grid__image`, `.bento-info-row`.
 * - Bölümler: seri HTML'indeki `#results[data-manga]` yalnız kabuktur; liste
 *   `POST /cek/fetch_pages_manga.php` imzalı AJAX ucundan gelir
 *   (`_sig = sha256("<slug>_<seed>_<ts>")`, `seed` = CSS `--mdx-white` + `--mdx-black`).
 *   `id-<chapter>-read-<slug>-chapter-<n>.html` bağlantıları uçtan okunur.
 * - Okuyucu: HTML yalnız `.reader-page-wrap[data-page-index]` yuvaları taşır. URL'ler
 *   `POST /reader/panel/` imzalı ikili isteğinden gelir:
 *   `0x14 + ts LE + sign LE + ticket_len + ticket + sid_len + sid`, 1. bayttan sonra
 *   `XOR (0x5E + i)`. Yanıt `XOR ticket[i % len]`; `count u8`, sayfa başına
 *   `index u16 LE`, `tk u32 LE`, `urlLen u16 LE`, URL UTF-8.
 * - `mtr_sign` / `mtr_plan`: [MtrWasm] portu (WASM ile vektör eşleşmesi kanıtlı).
 *
 * Sözleşme sapmaları (KARAR):
 * 1. `PulsarHttpSource` yalnız `String` gövde taşır. İkili panel gövdesi/yanıtı
 *    ISO-8859-1 (bayt-koruyan) dize olarak taşınır; runtime bu isteği `octet-stream`
 *    olarak ve yanıtı ISO-8859-1 çözerek vermelidir. UTF-8 çözümü baytları bozar.
 * 2. `EngineContext` saat taşımaz; panel `ts` alanı için `System.currentTimeMillis()`
 *    kullanılır. Sözleşmenin "duvar saati okunmaz" kuralına bilinçli tek istisnadır.
 * 3. `mtr_plan` yalnız `(w,h)`'ye bağlı değildir: `idx`, `tk`, `ticket` ve `w` okunur,
 *    `h` okunmaz. Genişlik ancak görsel çözüldükten sonra bilinir; bu yüzden
 *    `PageRef.headers["X-Pulsar-Plan"]` **ham reçeteyi** (`mtrv1:idx:tk:ticket`) taşır.
 *    Görsel hattı çözülen `w` ile `MtrWasm.mtrPlan(idx, tk, ticket, w, h)` çağırır.
 */
class MangaTrEngine : SourceEngine {

    override val id: String = "mangatr"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(
            // Görsel host'u (image.mngtr.site) bot UA + Referer ile 200 döndü.
            referer = true,
            // 12.2026: yeni okuyucu sayfaları ui-sync `panels` ucundan gelir; eski
            // `mtrv1` reçetesi yoktur, bu yüzden zorunlu başlık dayatılmaz.
            requiredHeaders = emptySet(),
            decode = setOf(ImageDecode.NONE),
        ),
        auth = AuthKind.NONE,
        cloudflare = false,
        mirrors = false,
        challenge = ChallengePolicy.NONE,
        lockedChapters = false,
        related = false,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ------------------------------------------------------------------ listeler

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val n = pageNumber(page)
        val url = if (n <= 1) ctx.baseUrl.trimEnd('/') + "/" else "${ctx.baseUrl.trimEnd('/')}/index-sayfa-$n.html"
        val doc = fetchDocument(ctx, url, STEP_LIST)
        val cards = doc.select(CARD_SELECTOR)
        if (cards.isEmpty()) {
            if (n > 1) return MangaPage(items = emptyList(), next = null)
            throw ParseFailure(id, STEP_LIST, "kart yok: $url")
        }

        val items = parseCards(doc, CARD_SELECTOR, ctx.baseUrl, excludeAnime = false)
        if (items.isEmpty()) {
            if (n > 1) return MangaPage(items = emptyList(), next = null)
            throw ParseFailure(id, STEP_LIST, "kartlar süzüldü: $url")
        }

        val maxPage = maxHomePage(doc)
        val next = if (maxPage != null && n < maxPage) PageKey.Number(n + 1) else null
        return MangaPage(items = items, next = next)
    }

    private fun maxHomePage(doc: Document): Int? =
        doc.select("a.pagination-link[href]")
            .mapNotNull { PAGE_NUMBER.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull()

    // ------------------------------------------------------------------ arama

    /**
     * Site araması `/arama.html?view=sayfalama&icerik=<q>&page=<n>`.
     * Sonuç kartları ana sayfadaki `article.media-card` değil `div.arama-card`;
     * novel kartları `arama-badge--novel` rozetiyle ayrılır.
     *
     * Metin boş + filtre doluysa katalog ucu `/manga-list-sayfala.html` kullanılır:
     * `page`, `listType=pagination` ve `sort`, `sort_type`, `tur`, `durum`, `ceviri`,
     * `yas`, `icerik` parametreleri (upstream `getSearchMangaList`). Site metin
     * aramasında filtreleri kabul etmediği için metin doluysa filtre uygulanmaz.
     */
    override suspend fun search(
        ctx: EngineContext,
        query: SearchQuery,
        page: PageKey,
    ): MangaPage {
        val text = query.text.trim()
        if (text.isEmpty()) {
            if (!hasActiveFilter(query.filters)) return MangaPage(items = emptyList(), next = null)
            return filteredSearch(ctx, query.filters, pageNumber(page))
        }
        val n = pageNumber(page)
        val base = ctx.baseUrl.trimEnd('/')
        val url = buildString {
            append(base).append("/arama.html?view=sayfalama&icerik=").append(encode(text))
            if (n > 1) append("&page=").append(n)
        }
        val doc = fetchDocument(ctx, url, STEP_SEARCH)
        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>()
        for (card in doc.select(SEARCH_CARD_SELECTOR)) {
            if (card.selectFirst(".arama-badge--novel") != null) continue
            val link = card.selectFirst("a.arama-card__title")
                ?: card.selectFirst("a[href]")
                ?: continue
            val href = link.attr("href").trim()
            if (!href.contains("manga-") || !href.endsWith(".html")) continue
            val mangaUrl = absolute(ctx.baseUrl, href) ?: continue
            if (!seen.add(mangaUrl)) continue
            val title = link.text().trim().takeIf { it.isNotEmpty() }
                ?: card.selectFirst("img.arama-card__cover")?.attr("alt")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                ?: continue
            items += MangaSummary(
                url = mangaUrl,
                title = title,
                coverUrl = card.selectFirst("img.arama-card__cover")?.attr("src")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { absolute(ctx.baseUrl, it) },
            )
        }
        // Site araması alakasız kart döndürebiliyor ("deli mühendis" → İngilizce
        // "The Greatest Estate Developer"). Ortak politika: sorgu tokenlarından en az
        // biri başlıkta geçmeli; hiçbiri geçmiyorsa sonuç boştur, hata değildir.
        val relevant = filterSearchRelevant(items, text)
        val maxPage = maxSearchPage(doc)
        val next = if (maxPage != null && n < maxPage) PageKey.Number(n + 1) else null
        return MangaPage(items = relevant, next = next)
    }

    private fun maxSearchPage(doc: Document): Int? =
        doc.select("a.pagination-link[href]")
            .mapNotNull { SEARCH_PAGE_NUMBER.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull()

    private fun hasActiveFilter(filters: FilterState): Boolean =
        filters.values.any { values -> values.any { it.isNotBlank() } }

    /** Metin boş + filtre dolu yolu: `/manga-list-sayfala.html` katalog sonuçları. */
    private suspend fun filteredSearch(ctx: EngineContext, filters: FilterState, page: Int): MangaPage {
        val base = ctx.baseUrl.trimEnd('/')
        val sort = filterValue(filters, SORT_KEYS, SORT_VALUES) ?: DEFAULT_SORT
        val direction = filterValue(filters, SORT_DIRECTION_KEYS, SORT_DIRECTION_VALUES)
            ?: DEFAULT_SORT_DIRECTION
        val url = buildString {
            append(base).append(CATALOG_PATH)
                .append("?page=").append(page)
                .append("&listType=").append(encode(LIST_TYPE))
            append("&sort=").append(encode(sort))
            append("&sort_type=").append(encode(direction))
            filterValue(filters, GENRE_KEYS, GENRE_VALUES)?.let { append("&tur=").append(encode(it)) }
            filterValue(filters, STATUS_KEYS, STATUS_VALUES)?.let { append("&durum=").append(encode(it)) }
            filterValue(filters, TRANSLATION_KEYS, TRANSLATION_STATUS_VALUES)
                ?.let { append("&ceviri=").append(encode(it)) }
            filterValue(filters, AGE_KEYS, AGE_VALUES)?.let { append("&yas=").append(encode(it)) }
            filterValue(filters, CONTENT_TYPE_KEYS, CONTENT_TYPE_VALUES)
                ?.let { append("&icerik=").append(encode(it)) }
        }
        val doc = fetchDocument(ctx, url, STEP_SEARCH)
        val items = parseCards(doc, CATALOG_CARD_SELECTOR, ctx.baseUrl, excludeAnime = true)
        if (items.isEmpty()) {
            if (doc.selectFirst(".lp-results") == null) {
                throw ParseFailure(id, STEP_SEARCH, "lp-results yok: $url")
            }
            return MangaPage(items = emptyList(), next = null)
        }
        val maxPage = maxSearchPage(doc)
        val next = if (maxPage != null && page < maxPage) PageKey.Number(page + 1) else null
        return MangaPage(items = items, next = next)
    }

    /** Alias anahtarlarını sırayla dener; değer izinli küme dışındaysa atar. */
    private fun filterValue(filters: FilterState, keys: List<String>, allowed: Set<String>): String? {
        for (key in keys) {
            val raw = filters[key]?.firstOrNull { it.isNotBlank() }?.trim() ?: continue
            if (raw in allowed) return raw
            allowed.firstOrNull { it.equals(raw, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    private fun parseCards(
        doc: Document,
        selector: String,
        baseUrl: String,
        excludeAnime: Boolean,
    ): List<MangaSummary> {
        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>()
        for (card in doc.select(selector)) {
            // Novel kartları manga listesine karışmasın: rozet `.novel-r` veya "Novel".
            if (isNovelCard(card)) continue
            if (excludeAnime && card.select(BADGE_SELECTOR).any { it.text().contains("anime", ignoreCase = true) }) {
                continue
            }
            val link = card.selectFirst("a[href]") ?: continue
            val href = link.attr("href").trim()
            if (!href.contains("manga-") || !href.endsWith(".html")) continue
            val mangaUrl = absolute(baseUrl, href) ?: continue
            if (!seen.add(mangaUrl)) continue

            val title = card.selectFirst("a.media-card__title")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: link.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: card.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            if (title.isEmpty()) continue

            items += MangaSummary(
                url = mangaUrl,
                title = title,
                coverUrl = card.selectFirst("img.media-card__cover")?.attr("src")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { absolute(baseUrl, it) },
            )
        }
        return items
    }

    // ------------------------------------------------------------------ filtreler

    override suspend fun filters(ctx: EngineContext): FilterSchema = FilterSchema(
        groups = listOf(
            FilterGroup(
                id = FILTER_SORT,
                name = "Sıralama",
                type = FilterType.SORT,
                options = listOf(
                    FilterOption("name", "Ada Göre"),
                    FilterOption("views", "Popülerlik"),
                    FilterOption("last_update", "Son Güncelleme"),
                ),
            ),
            FilterGroup(
                id = FILTER_SORT_DIRECTION,
                name = "Yön",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("ASC", "Varsayılan"),
                    FilterOption("DESC", "Ters"),
                ),
            ),
            FilterGroup(
                id = FILTER_GENRE,
                name = "Tür",
                type = FilterType.SELECT,
                options = GENRE_OPTIONS,
            ),
            FilterGroup(
                id = FILTER_STATUS,
                name = "Yayın Durumu",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("", "Hepsi"),
                    FilterOption("1", "Tamamlandı"),
                    FilterOption("2", "Devam Ediyor"),
                ),
            ),
            FilterGroup(
                id = FILTER_TRANSLATION_STATUS,
                name = "Çeviri Durumu",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("", "Hepsi"),
                    FilterOption("1", "Tamamlanan"),
                    FilterOption("4", "Devam Eden"),
                    FilterOption("2", "Bırakılan"),
                    FilterOption("3", "Olmayan"),
                ),
            ),
            FilterGroup(
                id = FILTER_AGE,
                name = "Yaş Sınırlaması",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("", "Hepsi"),
                    FilterOption("16", "+16"),
                    FilterOption("18", "+18"),
                ),
            ),
            FilterGroup(
                id = FILTER_CONTENT_TYPE,
                name = "İçerik",
                type = FilterType.SELECT,
                options = listOf(
                    FilterOption("", "Hepsi"),
                    FilterOption("1", "Manga"),
                    FilterOption("3", "Webtoon"),
                ),
            ),
        ),
    )

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = ref.url.trim()
        val doc = fetchDocument(ctx, url, STEP_DETAILS)
        if (isNovelDocument(doc)) throw Unsupported(id, "novel seri: $url")

        val title = doc.selectFirst("h1.bento-hero-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, STEP_DETAILS, "başlık yok: $url")

        val info = infoRows(doc)
        val genres = doc.select(".bento-hero-genres a").mapNotNull { el ->
            el.text().trim().takeIf { it.isNotEmpty() }
        }

        return MangaDetails(
            ref = MangaRef(url = url, nativeId = ref.nativeId ?: slugOf(url)),
            title = title,
            coverUrl = doc.selectFirst("img.detail-cover-grid__image")?.attr("src")
                ?.takeIf { it.isNotBlank() }
                ?.let { absolute(url, it) }
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { absolute(url, it) },
            description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() },
            author = info["Yazar(lar)"] ?: info["Yazar"],
            artist = info["Sanatçı(lar)"] ?: info["Sanatçı"] ?: info["Çizer"],
            status = parseStatus(info["Durum"]),
            genres = genres.distinct(),
        )
    }

    private fun infoRows(doc: Document): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (row in doc.select(".bento-info-row")) {
            val label = row.selectFirst(".bento-info-label")?.text()?.trim().orEmpty()
            val value = row.selectFirst(".bento-info-value")?.text()?.trim().orEmpty()
            if (label.isNotEmpty() && value.isNotEmpty()) out.putIfAbsent(label, value)
        }
        return out
    }

    private fun parseStatus(raw: String?): PublicationStatus {
        val v = raw?.lowercase().orEmpty()
        return when {
            v.contains("devam") -> PublicationStatus.ONGOING
            v.contains("tamam") || v.contains("bit") -> PublicationStatus.COMPLETED
            v.contains("ara") || v.contains("hiatus") -> PublicationStatus.HIATUS
            v.contains("iptal") -> PublicationStatus.CANCELLED
            else -> PublicationStatus.UNKNOWN
        }
    }

    // ------------------------------------------------------------------ bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page)
        val seriesUrl = ref.url.trim()
        val doc = fetchDocument(ctx, seriesUrl, STEP_CHAPTERS)
        // Novel seri doğrudan çağrılırsa bölüm yok: AJAX ucuna hiç gidilmez.
        // `MTR_BATCH_TICKETS` hatası yalnız manga bölümlerinde anlamlıdır.
        if (isNovelDocument(doc)) return ChapterPage(items = emptyList(), next = null, total = 0)
        val manga = MangaRef(url = seriesUrl, nativeId = ref.nativeId ?: slugOf(seriesUrl))

        // Seri sayfası bölüm listesini JS ile doldurur; statik HTML'de #results boştur ve
        // genelde yalnız ilk bölüm bağlantısı kalır. Tam liste
        // `POST /cek/fetch_pages_manga.php` ucundan gelir:
        // `manga` (slug) + `tur` + `offset` + `_t` (unix sn) +
        // `_sig = sha256("<slug>_<seed>_<ts>")`. `seed`, mtr.min.css içindeki
        // `--mdx-white` + `--mdx-black` sayılarının toplamıdır (12.2026: 111111 + 0).
        // İlk yanıt 20 kart + `#has-more-chapters`, sonraki istekler 100 kart döndürür.
        val shell = doc.selectFirst("#results[data-manga]")
        val slug = shell?.attr("data-manga")?.trim().orEmpty()
        val tur = shell?.attr("data-tur")?.trim().orEmpty()
        if (slug.isNotEmpty()) {
            val seed = cssSeed(ctx, doc, seriesUrl)
            if (seed != null) {
                val batch = chapterBatch(ctx, manga, seriesUrl, slug, tur, seed, chapterOffset(requested))
                if (batch != null) {
                    return ChapterPage(
                        items = batch.items,
                        next = if (batch.hasMore) PageKey.Number(requested + 1) else null,
                        total = batch.items.size.takeIf { requested <= 1 && !batch.hasMore },
                    )
                }
            }
        }

        if (requested > 1) return ChapterPage(items = emptyList(), next = null, total = 0)

        // AJAX ucu okunamazsa statik HTML'de ne varsa o döner (genelde yalnız ilk bölüm).
        val seen = HashSet<String>()
        val items = ArrayList<ChapterRef>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.attr("href").trim()
            if (!CHAPTER_URL.containsMatchIn(href)) continue
            val chapterUrl = absolute(seriesUrl, href)?.substringBefore('?') ?: continue
            if (!seen.add(chapterUrl)) continue
            val name = anchor.text().trim().takeIf { it.isNotEmpty() }
                ?: CHAPTER_NAME.find(href)?.value?.trim()
                ?: continue
            items += ChapterRef(
                url = chapterUrl,
                name = name,
                number = chapterNumber(name, chapterUrl),
                manga = manga,
                nativeId = CHAPTER_ID.find(chapterUrl)?.groupValues?.get(1),
            )
        }

        return ChapterPage(items = items, next = null, total = items.size.takeIf { it > 0 })
    }

    private data class ChapterBatch(val items: List<ChapterRef>, val hasMore: Boolean)

    /** İlk sayfa 20, sonraki "devamını göster" istekleri 100 kart döndürür. */
    private fun chapterOffset(requested: Int): Int =
        if (requested <= 1) 0 else CHAPTER_FIRST_PAGE + (requested - 2) * CHAPTER_MORE_PAGE

    /** `mtr.min.css` içindeki `--mdx-white` + `--mdx-black` sayılarının toplamı. */
    private suspend fun cssSeed(ctx: EngineContext, doc: Document, seriesUrl: String): Int? {
        val href = doc.selectFirst("link[rel=stylesheet][href*=mtr.min.css]")?.attr("href")
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cssUrl = absolute(seriesUrl, href) ?: return null
        val response = httpRequest(ctx, "GET", cssUrl, null, BOT_HEADERS + ("Referer" to seriesUrl))
        if (!response.ok) return null
        val values = SEED.findAll(response.body).distinctBy { it.groupValues[1] }.toList()
        if (values.size != 2) return null
        return values.sumOf { it.groupValues[2].toIntOrNull() ?: 0 }
    }

    private suspend fun chapterBatch(
        ctx: EngineContext,
        manga: MangaRef,
        seriesUrl: String,
        slug: String,
        tur: String,
        seed: Int,
        offset: Int,
    ): ChapterBatch? {
        val ts = System.currentTimeMillis() / 1000L
        val body = buildString {
            append("manga=").append(encode(slug))
            append("&tur=").append(encode(tur))
            append("&offset=").append(offset)
            append("&_t=").append(ts)
            append("&_sig=").append(sha256Hex("${slug}_${seed}_$ts"))
        }
        val response = httpRequest(
            ctx,
            "POST",
            ctx.baseUrl.trimEnd('/') + CHAPTER_LIST_PATH,
            body,
            BOT_HEADERS + mapOf(
                "Accept" to "text/html, */*; q=0.01",
                // Uç yanıtı yanlışlıkla Brotli etiketliyor; sıkıştırmasız iste.
                "Accept-Encoding" to "identity",
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to seriesUrl,
                "Origin" to ctx.baseUrl.trimEnd('/'),
                // DDoS-Guard /cek/ POST'unu bu başlık olmadan 403/0 bayt ile kesiyor
                // (2026-12-09 ölçümü: başlık yok 403, başlıkla 200 + 8 kart).
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin",
            ),
        )
        // Çerez çözümüne rağmen 403: sessizce tek bölüme düşmek yerine net engel.
        if (response.status == 403) throw Blocked(id, 403, BlockKind.WAF)
        if (!response.ok) return null

        val parsed = Jsoup.parse(response.body, response.url)
        val cards = parsed.select(CHAPTER_CARD_SELECTOR)
        val hasMoreAttr = parsed.selectFirst("#has-more-chapters")?.attr("value")
        if (cards.isEmpty() && hasMoreAttr == null && offset == 0) return null
        val hasMore = when {
            hasMoreAttr != null -> hasMoreAttr != "0"
            offset == 0 -> false
            // İlk yanıt dışında `#has-more-chapters` gelmez; tam sayfa geldiyse devam vardır.
            else -> cards.size >= CHAPTER_MORE_PAGE
        }
        return ChapterBatch(cards.mapNotNull { chapterFromCard(it, manga, seriesUrl) }, hasMore)
    }

    private fun chapterFromCard(card: org.jsoup.nodes.Element, manga: MangaRef, seriesUrl: String): ChapterRef? {
        val link = card.selectFirst("a.bento-ep-title-link") ?: card.selectFirst("a[href]") ?: return null
        val href = link.attr("href").trim()
        if (!CHAPTER_URL.containsMatchIn(href)) return null
        val chapterUrl = absolute(seriesUrl, href)?.substringBefore('?') ?: return null
        val num = card.selectFirst(".bento-ep-chapter-num")?.text()?.trim()
            ?.removeSuffix(".")?.trim()?.takeIf { it.isNotEmpty() }
        val subtitle = card.selectFirst(".bento-ep-subtitle")?.text()?.trim().orEmpty()
        val name = when {
            num != null -> if (subtitle.isEmpty()) "Bölüm $num" else "Bölüm $num - $subtitle"
            else -> link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        }
        return ChapterRef(
            url = chapterUrl,
            name = name,
            number = chapterNumber(name, chapterUrl),
            manga = manga,
            nativeId = CHAPTER_ID.find(chapterUrl)?.groupValues?.get(1),
        )
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun chapterNumber(name: String, url: String): Double? =
        NUMBER.find(name)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: CHAPTER_NUMBER.find(url)?.groupValues?.get(1)?.toDoubleOrNull()

    // ------------------------------------------------------------------ sayfalar

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val chapterUrl = chapter.url.trim()
        val doc = fetchDocument(ctx, chapterUrl, STEP_PAGES)
        // Step 3: manga bölümü `MTR_BATCH_TICKETS` taşır; novel HTML taşımaz ve
        // `novel-reader` yükler. Novel bölümünü parse hatası değil, unsupported say.
        if (isNovelDocument(doc)) throw Unsupported(id, "novel bölümü: $chapterUrl")

        val slots = doc.select(SLOT_SELECTOR).size
        if (slots <= 0) throw ParseFailure(id, STEP_PAGES, "reader-page-wrap yok: $chapterUrl")

        // 12.2026: bölüm HTML'inden ticket bloğu kaldırıldı. Okuyucu artık
        // `[data-ui-slot=panels]` kimliğiyle `/app/manga/api/ui-sync.php?m=panels`
        // ucundan AES-GCM şifreli sayfa listesini alır (layout-engine.js ile aynı akış).
        val uiRef = doc.selectFirst("[data-ui-slot=frames][data-ui-ref], [data-ui-slot=panels][data-ui-ref]")
            ?.attr("data-ui-ref")?.trim()?.takeIf { it.isNotEmpty() }
        if (uiRef != null) {
            val uiPages = uiPages(ctx, chapterUrl, uiRef, slots)
            if (uiPages.isNotEmpty()) {
                return uiPages.map { PageRef(index = it.index, url = it.url, referer = chapterUrl) }
            }
        }

        // Eski yol (yedek): HTML'de `MTR*_TICKETS` + `/reader/panel/` ikili akışı.
        val tickets = parseTickets(doc)
            ?: throw ParseFailure(id, STEP_PAGES, "MTR_BATCH_TICKETS yok: $chapterUrl")
        val sid = parseSid(doc)
            ?: throw ParseFailure(id, STEP_PAGES, "MTR_READER_SID yok: $chapterUrl")

        val out = ArrayList<PageRef>(slots)
        var batch = 0
        while (out.size < slots && batch < tickets.size) {
            val ticket = tickets[batch]
            val response = panel(ctx, chapterUrl, ticket, sid, batch)
            val pages = parsePanel(response, ticket, batch, chapterUrl)
            for (p in pages) {
                if (p.index >= slots) continue
                out += PageRef(
                    index = p.index,
                    url = p.url,
                    referer = chapterUrl,
                    headers = mapOf(
                        PLAN_HEADER to MtrWasm.planRecipe(p.index, p.tk, ticket),
                        PLAN_ALGO_HEADER to PLAN_ALGO,
                        PLAN_TICKET_HEADER to ticket,
                    ),
                )
            }
            batch++
        }

        if (out.isEmpty()) throw ParseFailure(id, STEP_PAGES, "panel URL üretmedi: $chapterUrl")
        return out.sortedBy { it.index }
    }

    private data class PanelPage(val index: Int, val tk: UInt, val url: String)

    private suspend fun panel(
        ctx: EngineContext,
        chapterUrl: String,
        ticket: String,
        sid: String,
        batch: Int,
    ): String {
        val ticketBytes = ticket.toByteArray(Charsets.US_ASCII)
        val sidBytes = sid.toByteArray(Charsets.US_ASCII)
        if (ticketBytes.isEmpty() || ticketBytes.size > 255 || sidBytes.size > 255) {
            throw ParseFailure(id, STEP_PAGES, "ticket/sid uzunluğu geçersiz (batch=$batch)")
        }

        val ts = System.currentTimeMillis() / 1000L
        val sign = MtrWasm.mtrSign(ticket, ts)

        val body = ByteArray(1 + 4 + 4 + 1 + ticketBytes.size + 1 + sidBytes.size)
        body[0] = 0x14
        writeUInt32LE(body, 1, ts.toUInt())
        writeUInt32LE(body, 5, sign)
        body[9] = ticketBytes.size.toByte()
        ticketBytes.copyInto(body, 10)
        val o = 10 + ticketBytes.size
        body[o] = sidBytes.size.toByte()
        sidBytes.copyInto(body, o + 1)
        for (i in 1 until body.size) {
            body[i] = (body[i].toInt() xor ((0x5E + i) and 0xFF)).toByte()
        }

        val response = httpRequest(
            ctx,
            "POST",
            ctx.baseUrl.trimEnd('/') + PANEL_PATH,
            String(body, Charsets.ISO_8859_1),
            BOT_HEADERS + mapOf(
                // KARAR 1: gövde bayt-koruyan ISO-8859-1 taşıyıcıdır. `charset` yazılmazsa
                // OkHttp/String yolu gövdeyi UTF-8 kodlar ve panel imzası bozulur.
                "Content-Type" to "application/octet-stream; charset=ISO-8859-1",
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to chapterUrl,
            ),
        )
        when {
            response.status == 403 -> throw Blocked(id, 403, BlockKind.WAF)
            response.status == 404 -> throw tr.pulsar.v3.core.NotFound(id, chapterUrl)
            !response.ok -> throw ParseFailure(id, STEP_PAGES, "panel HTTP ${response.status} (batch=$batch)")
        }
        return response.body
    }

    private fun parsePanel(raw: String, ticket: String, batch: Int, chapterUrl: String): List<PanelPage> {
        val ticketBytes = ticket.toByteArray(Charsets.US_ASCII)
        if (ticketBytes.isEmpty()) throw ParseFailure(id, STEP_PAGES, "ticket boş")
        // Bayt-koruyan taşıyıcı: runtime yanıtı ISO-8859-1 çözmelidir (KARAR 1).
        val bytes = raw.toByteArray(Charsets.ISO_8859_1)
        val dec = ByteArray(bytes.size) { i ->
            (bytes[i].toInt() xor (ticketBytes[i % ticketBytes.size].toInt() and 0xFF)).toByte()
        }
        var p = 0
        fun need(n: Int) {
            if (p + n > dec.size) throw ParseFailure(id, STEP_PAGES, "panel yanıtı kısa (batch=$batch)")
        }
        fun u8(): Int { need(1); return dec[p++].toInt() and 0xFF }
        fun u16(): Int { need(2); val v = (dec[p].toInt() and 0xFF) or ((dec[p + 1].toInt() and 0xFF) shl 8); p += 2; return v }
        fun u32(): UInt {
            need(4)
            val v = (dec[p].toInt() and 0xFF).toUInt() or
                ((dec[p + 1].toInt() and 0xFF).toUInt() shl 8) or
                ((dec[p + 2].toInt() and 0xFF).toUInt() shl 16) or
                ((dec[p + 3].toInt() and 0xFF).toUInt() shl 24)
            p += 4
            return v
        }

        val count = u8()
        if (count == 0) throw ParseFailure(id, STEP_PAGES, "panel count=0 (batch=$batch)")
        val pages = ArrayList<PanelPage>(count)
        repeat(count) {
            val relative = u16()
            val tk = u32()
            val len = u16()
            need(len)
            val url = String(dec, p, len, Charsets.UTF_8)
            p += len
            if (url.startsWith("http")) {
                // Sunucu global sayfa indeksini verir (batch 1 -> 3,4,5); ham değer korunur.
                val index = relative
                pages += PanelPage(index, tk, url)
            }
        }
        if (p > dec.size) throw ParseFailure(id, STEP_PAGES, "panel ayrıştırma taştı (batch=$batch)")
        if (pages.isEmpty()) throw ParseFailure(id, STEP_PAGES, "panel URL yok (batch=$batch, $chapterUrl)")
        return pages
    }

    // ------------------------------------------------------------------ görsel

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest {
        val headers = LinkedHashMap(page.headers)
        page.referer?.let { headers.putIfAbsent("Referer", it) }
        // Görsel host'u (image.mngtr.site) da bot UA'sı istiyor.
        headers.putIfAbsent("User-Agent", UA)
        return ImageRequest(
            url = page.url,
            headers = headers,
            decode = ImageDecode.NONE,
            // CDN bölümden bölüme JPEG/WebP döndürüyor; sabit MIME dayatmak
            // okuyucuyu gereksiz reddetmeye açık bırakır.
            expectedMime = null,
        )
    }

    // ------------------------------------------------------------------ yardımcı

    private suspend fun fetchDocument(ctx: EngineContext, url: String, step: String): Document {
        // DDoS-Guard tarayıcı UA'sını 403 ile kesiyor; arama motoru bot UA'ları 200 alıyor.
        val response = httpRequest(ctx, "GET", url, null, BOT_HEADERS + ("Referer" to ctx.baseUrl))
        when {
            response.status == 403 -> throw Blocked(id, 403, BlockKind.WAF)
            response.status == 404 -> throw tr.pulsar.v3.core.NotFound(id, url)
            !response.ok -> throw ParseFailure(id, step, "HTTP ${response.status}: $url")
        }
        return Jsoup.parse(response.body, response.url)
    }

    // ------------------------------------------------------------------ DDoS-Guard / çerez

    /**
     * Host bazlı çerez sepeti.
     *
     * `PulsarHttpSource` çerez saklamaz; DDoS-Guard clearance (`__ddg2_`), `__ddg1_`
     * ve `PHPSESSID` istekler arasında taşınmalıdır. Aksi hâlde bölüm AJAX'ı
     * (`POST /cek/fetch_pages_manga.php`) clearance olmadan 403/0 bayt döner.
     * Motor örneği durumsuz kalsın diye sepet sınıf düzeyinde, host anahtarıyla tutulur.
     */
    private suspend fun httpRequest(
        ctx: EngineContext,
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): HttpResponse {
        var response = send(ctx, method, url, body, headers)
        rememberCookies(url, response)
        if (ddosChallenge(response) && solveDdosGuard(ctx, url)) {
            // Aynı istek çerezle BİR kez tekrarlanır; ikinci 403 çağırana `Blocked` döner.
            response = send(ctx, method, url, body, headers)
            rememberCookies(url, response)
        }
        return response
    }

    private suspend fun send(
        ctx: EngineContext,
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): HttpResponse {
        val merged = if (headers.keys.any { it.equals("Cookie", ignoreCase = true) }) {
            headers
        } else {
            cookieHeader(url)?.let { headers + ("Cookie" to it) } ?: headers
        }
        return if (method == "POST") {
            ctx.http.post(url, body.orEmpty(), merged)
        } else {
            ctx.http.get(url, merged)
        }
    }

    /** 403 + `Server: ddos-guard` ya da gövdede challenge JS'i var mı. */
    private fun ddosChallenge(response: HttpResponse): Boolean {
        if (response.status == 403) {
            val server = response.headers.entries
                .firstOrNull { it.key.equals("Server", ignoreCase = true) }
                ?.value
                .orEmpty()
            if (server.contains("ddos-guard", ignoreCase = true)) return true
        }
        // Bazı challenge yanıtları 200 gövdesinde JS yükler.
        return response.body.contains("ddos-guard.net/check.js", ignoreCase = true) ||
            response.body.contains("/.well-known/ddos-guard/", ignoreCase = true)
    }

    /**
     * `check.ddos-guard.net/check.js` → `id/<token>` →
     * `/.well-known/ddos-guard/id/<token>` → `__ddg2_` clearance çerezi.
     * Başarı `true`; token yoksa/ağ adımı düşerse `false` (çağıran `Blocked` üretir).
     */
    private suspend fun solveDdosGuard(ctx: EngineContext, originalUrl: String): Boolean {
        val check = send(
            ctx,
            "GET",
            DDG_CHECK_URL,
            null,
            BOT_HEADERS + ("Referer" to ctx.baseUrl.trimEnd('/') + "/"),
        )
        rememberCookies(DDG_CHECK_URL, check)
        if (!check.ok) return false
        val token = DDG_TOKEN.find(check.body)?.groupValues?.get(1) ?: return false

        val wellUrl = ctx.baseUrl.trimEnd('/') + "/.well-known/ddos-guard/id/" + token
        val well = send(
            ctx,
            "GET",
            wellUrl,
            null,
            BOT_HEADERS + mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to originalUrl,
                "Accept" to "image/*",
            ),
        )
        rememberCookies(wellUrl, well)
        return well.ok
    }

    /** `Set-Cookie` başlıklarını ayrıştırıp host sepetine yazar. */
    private fun rememberCookies(url: String, response: HttpResponse) {
        val setCookies = response.headers.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .map { it.value }
        if (setCookies.isEmpty()) return
        val host = hostOf(url) ?: return
        val jar = COOKIES.computeIfAbsent(host) { ConcurrentHashMap() }
        for (header in setCookies) {
            for (match in SET_COOKIE_PAIR.findAll(header)) {
                val name = match.groupValues[1]
                val value = match.groupValues[2].trim()
                if (value.isEmpty()) continue
                if (name.lowercase() in COOKIE_ATTRS) continue
                jar[name] = value
            }
        }
    }

    private fun cookieHeader(url: String): String? {
        val host = hostOf(url) ?: return null
        val jar = COOKIES[host] ?: return null
        if (jar.isEmpty()) return null
        return jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun hostOf(url: String): String? = runCatching {
        URI(url).host?.lowercase()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    // ------------------------------------------------------------------ novel

    private fun isNovelCard(card: org.jsoup.nodes.Element): Boolean {
        if (card.selectFirst(NOVEL_BADGE) != null) return true
        return card.select(BADGE_SELECTOR).any { it.text().contains("novel", ignoreCase = true) }
    }

    /**
     * Novel sayfası: `<title>… Türkçe Novel` veya `novel-reader.css`/`.novel-reader`.
     * Manga seri/bölüm başlığı `Türkçe Manga` taşır.
     */
    private fun isNovelDocument(doc: Document): Boolean {
        if (NOVEL_TITLE.containsMatchIn(doc.title())) return true
        if (doc.selectFirst(NOVEL_READER_SELECTOR) != null) return true
        return doc.html().contains("novel-reader.css", ignoreCase = true)
    }

    private fun pageNumber(page: PageKey): Int = when (page) {
        is PageKey.Number -> page.value.coerceAtLeast(1)
        PageKey.Start -> 1
        else -> throw ParseFailure(id, "page", "PAGE modu bekleniyordu: $page")
    }

    private fun absolute(base: String, value: String): String? = runCatching {
        URI(base).resolve(value).toString()
    }.getOrNull()

    private fun slugOf(url: String): String? =
        SLUG.find(url)?.groupValues?.get(1)

    private fun parseTickets(doc: Document): List<String>? {
        val block = TICKETS.find(doc.html())?.groupValues?.get(1) ?: return null
        return TICKET_VALUE.findAll(block).map { it.groupValues[1] }.toList().takeIf { it.isNotEmpty() }
    }

    private fun parseSid(doc: Document): String? =
        SID.find(doc.html())?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    private fun writeUInt32LE(b: ByteArray, o: Int, v: UInt) {
        b[o] = v.toByte()
        b[o + 1] = (v shr 8).toByte()
        b[o + 2] = (v shr 16).toByte()
        b[o + 3] = (v shr 24).toByte()
    }

    // ------------------------------------------------------------- ui-sync (12.2026)

    private data class UiPage(val index: Int, val url: String)

    /**
     * Yeni okuyucu sayfa listesi — `layout-engine.js` ile aynı el sıkışma:
     *
     * 1. `POST ?m=init` (`has_key=0`) → `{c,s,b}`; `c` küçük bir JS aritmetik ifadesi.
     * 2. Cevap + salt ile SHA-256 PoW (`b` bit sıfır) → nonce.
     * 3. `POST ?m=verify` → `k` (32 bayt maskeli anahtar); anahtar = `k XOR pow`.
     * 4. `POST ?m=panels`; başlık `X-Ui-Sig = HMAC-SHA256(key, "panels:<ref>:<off>:<p>:<ts>")`.
     *    Gövde 12 bayt IV + AES-256-GCM şifreli JSON; `pages[i] = {i,k,u,...}`.
     *
     * Sayfalar 3'lü parti gelir: `off` 0,3,6… olur. Son parti 404 döner.
     */
    private suspend fun uiPages(
        ctx: EngineContext,
        chapterUrl: String,
        ref: String,
        slots: Int,
    ): List<UiPage> {
        val base = ctx.baseUrl.trimEnd('/') + UI_SYNC_PATH
        val headers = UI_HEADERS + ("Referer" to chapterUrl)

        val init = httpRequest(
            ctx, "POST", "$base?m=init", "has_key=0",
            headers + ("Content-Type" to "application/x-www-form-urlencoded"),
        )
        if (!init.ok) return emptyList()
        val code = jsonString(init.body, "c") ?: return emptyList()
        val salt = jsonString(init.body, "s") ?: return emptyList()
        val bits = jsonNumber(init.body, "b")?.toInt() ?: 10
        val answer = evalChallenge(code) ?: return emptyList()

        var nonce = 0L
        var pow: ByteArray
        while (true) {
            pow = sha256Bytes("$salt:$answer:$nonce")
            if (leadingZeroBits(pow, bits)) break
            nonce++
            if (nonce > 2_000_000L) return emptyList()
        }

        val verify = httpRequest(
            ctx, "POST", "$base?m=verify",
            """{"a":"$answer","p":"$nonce","g":"1280x720:8:1"}""",
            headers + ("Content-Type" to "application/json"),
        )
        if (!verify.ok) return emptyList()
        val masked = jsonString(verify.body, "k")?.let {
            runCatching { Base64.getDecoder().decode(it) }.getOrNull()
        } ?: return emptyList()
        if (masked.size < 32) return emptyList()
        val key = ByteArray(32) { (masked[it].toInt() xor pow[it].toInt()).toByte() }
        val skew = (jsonNumber(verify.body, "st") ?: 0L) - System.currentTimeMillis() / 1000L

        val out = LinkedHashMap<Int, UiPage>()
        var off = 0
        while (out.size < slots && off <= slots + 3) {
            val ts = System.currentTimeMillis() / 1000L + skew
            val sig = hmacHex(key, "panels:$ref:$off:1:$ts")
            val res = httpRequest(
                ctx, "POST", "$base?m=panels",
                """{"r":"$ref","o":$off,"p":1}""",
                headers + mapOf(
                    "Content-Type" to "application/json",
                    "X-Ui-Ts" to ts.toString(),
                    "X-Ui-Sig" to sig,
                ),
            )
            if (!res.ok) break
            val blob = res.body.toByteArray(Charsets.ISO_8859_1)
            if (blob.size <= 28) break
            val json = aesGcmOpen(key, blob) ?: break
            val pages = parseUiPages(json)
            if (pages.isEmpty()) break
            for (p in pages) if (p.index < slots) out.putIfAbsent(p.index, p)
            off += 3
        }
        return out.values.sortedBy { it.index }
    }

    private fun jsonString(body: String, key: String): String? =
        Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(body)?.groupValues?.get(1)

    private fun jsonNumber(body: String, key: String): Long? =
        Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull()

    private fun parseUiPages(json: String): List<UiPage> =
        Regex("\"i\"\\s*:\\s*(\\d+)[^{}]*?\"u\"\\s*:\\s*\"([^\"]+)\"")
            .findAll(json)
            .mapNotNull { m ->
                val index = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val url = m.groupValues[2]
                if (!url.startsWith("http")) null else UiPage(index, url)
            }
            .toList()

    private fun aesGcmOpen(key: ByteArray, blob: ByteArray): String? = runCatching {
        val iv = blob.copyOfRange(0, 12)
        val ct = blob.copyOfRange(12, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    private fun hmacHex(key: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun sha256Bytes(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private fun leadingZeroBits(bytes: ByteArray, bits: Int): Boolean {
        val full = bits / 8
        val rem = bits % 8
        for (i in 0 until full) if (bytes[i].toInt() != 0) return false
        if (rem > 0) {
            val mask = (0xFF shl (8 - rem)) and 0xFF
            if ((bytes[full].toInt() and mask) != 0) return false
        }
        return true
    }

    /** `var X=N;X=(X^M)&0x7fffffff;…;return X;` biçimindeki init ifadesini çözer. */
    private fun evalChallenge(code: String): Long? = runCatching {
        var value = 0L
        for (raw in code.split(';')) {
            val stmt = raw.trim()
            if (stmt.isEmpty()) continue
            if (stmt.startsWith("var ")) {
                val eq = stmt.indexOf('=')
                if (eq > 4) value = ExprEval(stmt.substring(eq + 1).trim()).eval(value)
                continue
            }
            if (stmt.startsWith("return ")) return@runCatching value
            val eq = stmt.indexOf('=')
            if (eq <= 0) continue
            value = ExprEval(stmt.substring(eq + 1).trim()).eval(value)
        }
        value
    }.getOrNull()

    private companion object {
        const val STEP_LIST = "list"
        const val STEP_SEARCH = "search"
        const val STEP_DETAILS = "details"
        const val STEP_CHAPTERS = "chapters"
        const val STEP_PAGES = "pages"

        const val UA = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"
        val BOT_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
        )

        const val DDG_CHECK_URL = "https://check.ddos-guard.net/check.js"
        val DDG_TOKEN = Regex("""id/([A-Za-z0-9_-]+)""")
        /** `Expires=Fri, 05-… GMT` virgülü yüzünden çerez değeri virgülde kesilir; adlar süzülür. */
        val SET_COOKIE_PAIR = Regex("""(?:^|[;,]\s*)([A-Za-z0-9_]+)=([^;,]*)""")
        val COOKIE_ATTRS = setOf(
            "domain", "path", "expires", "max-age", "samesite", "secure",
            "httponly", "priority", "partitioned", "version", "comment",
        )
        /** host → (çerez adı → değer); örnek/istek paylaşır, eşzamanlı erişime açıktır. */
        val COOKIES = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

        const val NOVEL_BADGE = ".novel-r"
        const val BADGE_SELECTOR = ".media-card__badge"
        const val NOVEL_READER_SELECTOR =
            "link[href*=novel-reader], script[src*=novel-reader], .novel-reader"
        val NOVEL_TITLE = Regex("""Türkçe\s+Novel""", RegexOption.IGNORE_CASE)

        const val CARD_SELECTOR = "article.media-card"
        const val SEARCH_CARD_SELECTOR = "div.arama-card"
        const val CHAPTER_CARD_SELECTOR = "article.bento-ep-card"
        const val SLOT_SELECTOR = ".reader-webtoon-wrap[data-page-index]"
        const val PANEL_PATH = "/reader/panel/"
        const val CHAPTER_LIST_PATH = "/cek/fetch_pages_manga.php"
        const val CATALOG_PATH = "/manga-list-sayfala.html"
        const val CATALOG_CARD_SELECTOR = "div.media-card"
        const val LIST_TYPE = "pagination"
        const val DEFAULT_SORT = "last_update"
        const val DEFAULT_SORT_DIRECTION = "ASC"

        // Filtre grubu kimlikleri (sıra elle tutulur; parametre adları `*_KEYS` içinde).
        const val FILTER_SORT = "sort"
        const val FILTER_SORT_DIRECTION = "sortDirection"
        const val FILTER_GENRE = "genre"
        const val FILTER_STATUS = "status"
        const val FILTER_TRANSLATION_STATUS = "translationStatus"
        const val FILTER_AGE = "age"
        const val FILTER_CONTENT_TYPE = "contentType"

        val SORT_KEYS = listOf(FILTER_SORT)
        val SORT_DIRECTION_KEYS = listOf(FILTER_SORT_DIRECTION, "sort_type", "sortType")
        val GENRE_KEYS = listOf(FILTER_GENRE, "genres", "tur")
        val STATUS_KEYS = listOf(FILTER_STATUS, "durum")
        val TRANSLATION_KEYS = listOf(FILTER_TRANSLATION_STATUS, "translation_status", "ceviri")
        val AGE_KEYS = listOf(FILTER_AGE, "yas")
        val CONTENT_TYPE_KEYS = listOf(FILTER_CONTENT_TYPE, "content_type", "icerik")

        val SORT_VALUES = setOf("name", "views", "last_update")
        val SORT_DIRECTION_VALUES = setOf("ASC", "DESC")
        val STATUS_VALUES = setOf("1", "2")
        val TRANSLATION_STATUS_VALUES = setOf("1", "2", "3", "4")
        val AGE_VALUES = setOf("16", "18")
        val CONTENT_TYPE_VALUES = setOf("1", "3")

        // Upstream `Filters.kt` `genrePairs` sırası ve wire değerleri (70 tür).
        val GENRE_OPTIONS: List<FilterOption> = listOf(
            FilterOption("", "Hepsi"),
            FilterOption("4_Koma", "4_Koma"),
            FilterOption("Action", "Action"),
            FilterOption("Adventure", "Adventure"),
            FilterOption("Aliens", "Aliens"),
            FilterOption("Art", "Art"),
            FilterOption("Biography", "Biography"),
            FilterOption("Bishoujo", "Bishoujo"),
            FilterOption("Bishounen", "Bishounen"),
            FilterOption("Comedy", "Comedy"),
            FilterOption("Cooking", "Cooking"),
            FilterOption("Crime", "Crime"),
            FilterOption("Cyberpunk", "Cyberpunk"),
            FilterOption("Dark Fantasy", "Dark Fantasy"),
            FilterOption("Demons", "Demons"),
            FilterOption("Doujinshi", "Doujinshi"),
            FilterOption("Drama", "Drama"),
            FilterOption("Ecchi", "Ecchi"),
            FilterOption("Epic", "Epic"),
            FilterOption("Fantasy", "Fantasy"),
            FilterOption("Game", "Game"),
            FilterOption("Gore", "Gore"),
            FilterOption("Harem", "Harem"),
            FilterOption("History", "History"),
            FilterOption("Historical", "Historical"),
            FilterOption("Horror", "Horror"),
            FilterOption("Isekai", "Isekai"),
            FilterOption("Josei", "Josei"),
            FilterOption("Kodomo", "Kodomo"),
            FilterOption("Magic", "Magic"),
            FilterOption("Manhua", "Manhua"),
            FilterOption("Manhwa", "Manhwa"),
            FilterOption("Martial", "Martial"),
            FilterOption("Mecha", "Mecha"),
            FilterOption("Military", "Military"),
            FilterOption("Miscellaneous", "Miscellaneous"),
            FilterOption("Monster", "Monster"),
            FilterOption("Music", "Music"),
            FilterOption("Mystery", "Mystery"),
            FilterOption("Novel", "Novel"),
            FilterOption("Nudity", "Nudity"),
            FilterOption("One_Shot", "One_Shot"),
            FilterOption("Post-Apocalyptic", "Post-Apocalyptic"),
            FilterOption("Psychological", "Psychological"),
            FilterOption("Psychological Thriller", "Psychological Thriller"),
            FilterOption("Romance", "Romance"),
            FilterOption("School", "School"),
            FilterOption("School Life", "School Life"),
            FilterOption("Sci_fi", "Sci_fi"),
            FilterOption("Seinen", "Seinen"),
            FilterOption("Short", "Short"),
            FilterOption("Shoujo", "Shoujo"),
            FilterOption("Shoujo_Ai", "Shoujo_Ai"),
            FilterOption("Shounen", "Shounen"),
            FilterOption("Shounen_Ai", "Shounen_Ai"),
            FilterOption("Slice of life", "Slice of life"),
            FilterOption("Space", "Space"),
            FilterOption("Sports", "Sports"),
            FilterOption("Supernatural", "Supernatural"),
            FilterOption("Superpower", "Superpower"),
            FilterOption("Suspense", "Suspense"),
            FilterOption("Thriller", "Thriller"),
            FilterOption("Tragedy", "Tragedy"),
            FilterOption("Türkçe Novel", "Türkçe Novel"),
            FilterOption("Vampires", "Vampires"),
            FilterOption("Villainess", "Villainess"),
            FilterOption("Violence", "Violence"),
            FilterOption("War", "War"),
            FilterOption("Webtoon", "Webtoon"),
            FilterOption("Western", "Western"),
            FilterOption("Yuri", "Yuri"),
        )
        val GENRE_VALUES: Set<String> = GENRE_OPTIONS.map { it.value }.filter { it.isNotBlank() }.toSet()

        // 12.2026 okuyucusu: layout-engine.js el sıkışması.
        const val UI_SYNC_PATH = "/app/manga/api/ui-sync.php"
        const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        val UI_HEADERS = BOT_HEADERS + mapOf(
            "User-Agent" to CHROME_UA,
            "X-Requested-With" to "XMLHttpRequest",
            "Accept" to "application/json, text/plain, */*",
        )

        // Bölüm listesi sayfalaması: ilk yanıt 20 kart, "devamını göster" 100 kart.
        const val CHAPTER_FIRST_PAGE = 20
        const val CHAPTER_MORE_PAGE = 100

        const val PLAN_HEADER = MtrWasm.HEADER
        const val PLAN_ALGO_HEADER = "X-Pulsar-Plan-Algo"
        const val PLAN_TICKET_HEADER = "X-Pulsar-Plan-Ticket"
        const val PLAN_ALGO = "mtr_plan(idx,tk,ticket,w,h)"

        val PAGE_NUMBER = Regex("""index-sayfa-(\d+)\.html""")
        val SEARCH_PAGE_NUMBER = Regex("""[?&]page=(\d+)""")
        val CHAPTER_URL = Regex("""id-\d+-read-[^"']+""")
        val CHAPTER_ID = Regex("""id-(\d+)-read-""")
        val CHAPTER_NAME = Regex("""(?:/|^)(id-\d+-read-[^/]+\.html)""")
        val CHAPTER_NUMBER = Regex("""chapter-(\d+(?:\.\d+)?)""")
        // Bölüm listesi imza tohumu: mtr.min.css içindeki iki özel değişken.
        val SEED = Regex("""--mdx-(white|black)\s*:\s*(-?\d+)""")
        val NUMBER = Regex("""(\d+(?:\.\d+)?)""")
        val SLUG = Regex("""manga-([^/]+?)\.html""")
        // 12.2026: site küresel adları `MTR15_TICKETS` / `MTR15_SID` yaptı;
        // eski adlar da kabul edilir (sayfa 200 döner, challenge yok).
        val TICKETS = Regex("""MTR(?:_BATCH|15)_TICKETS\s*=\s*\[([^\]]*)]""")
        val TICKET_VALUE = Regex(""""([^"]+)"""")
        val SID = Regex("""MTR(?:15|_READER)_SID\s*=\s*"([^"]+)"""")
    }
}

/**
 * `ui-sync init` cevabındaki küçük JS aritmetik ifadesinin çözücüsü.
 *
 * Desteklenen sözdizimi (site şablonu): `var X=N; X=expr; …; return X;`
 * ve ifadelerde sayı, parantez, `Math.imul(a,b)`, `<<`, `>>>`, `|`, `^`, `&`,
 * `+`, `-`. JS önceliği korunur: `|` < `^` < `&` < kaydırma < toplama.
 */
private class ExprEval(private val src: String) {
    private var p = 0

    fun eval(varValue: Long): Long {
        p = 0
        return parseOr(varValue)
    }

    private fun ws() {
        while (p < src.length && src[p].isWhitespace()) p++
    }

    private fun peek(): Char {
        ws()
        return if (p < src.length) src[p] else '\u0000'
    }

    private fun take(c: Char) {
        ws()
        if (p < src.length && src[p] == c) p++
    }

    private fun parseOr(v: Long): Long {
        var a = parseXor(v)
        while (peek() == '|') {
            p++
            a = a or parseXor(v)
        }
        return a
    }

    private fun parseXor(v: Long): Long {
        var a = parseAnd(v)
        while (peek() == '^') {
            p++
            a = a xor parseAnd(v)
        }
        return a
    }

    private fun parseAnd(v: Long): Long {
        var a = parseShift(v)
        while (peek() == '&') {
            p++
            a = a and parseShift(v)
        }
        return a
    }

    private fun parseShift(v: Long): Long {
        var a = parseAdd(v)
        while (true) {
            ws()
            when {
                src.startsWith(">>>", p) -> {
                    p += 3
                    a = (a.toInt() ushr parseAdd(v).toInt()).toLong() and 0xFFFFFFFFL
                }
                src.startsWith("<<", p) -> {
                    p += 2
                    a = (a.toInt() shl parseAdd(v).toInt()).toLong()
                }
                src.startsWith(">>", p) -> {
                    p += 2
                    a = (a.toInt() shr parseAdd(v).toInt()).toLong()
                }
                else -> return a
            }
        }
    }

    private fun parseAdd(v: Long): Long {
        var a = parseUnary(v)
        while (true) {
            val c = peek()
            when (c) {
                '+' -> {
                    p++
                    a += parseUnary(v)
                }
                '-' -> {
                    p++
                    a -= parseUnary(v)
                }
                else -> return a
            }
        }
    }

    private fun parseUnary(v: Long): Long {
        val c = peek()
        if (c == '(') {
            p++
            val inner = parseOr(v)
            take(')')
            return inner
        }
        if (c == '-') {
            p++
            return -parseUnary(v)
        }
        if (src.startsWith("Math.imul", p)) {
            p += 9
            take('(')
            val a = parseOr(v)
            take(',')
            val b = parseOr(v)
            take(')')
            return (a.toInt() * b.toInt()).toLong()
        }
        if (c.isDigit()) {
            val start = p
            while (p < src.length && (src[p].isLetterOrDigit() || src[p] == '.')) p++
            val token = src.substring(start, p)
            return if (token.startsWith("0x") || token.startsWith("0X")) {
                token.substring(2).toLong(16)
            } else {
                token.toLong()
            }
        }
        // Tek değişken adı; ifade ağacında yalnız bu olabilir.
        val start = p
        while (p < src.length && (src[p].isLetterOrDigit() || src[p] == '_')) p++
        return if (p > start) v else 0L
    }
}
