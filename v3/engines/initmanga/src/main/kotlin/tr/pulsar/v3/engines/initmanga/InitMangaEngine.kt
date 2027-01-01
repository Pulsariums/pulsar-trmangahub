package tr.pulsar.v3.engines.initmanga

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import tr.pulsar.v3.core.AuthKind
import tr.pulsar.v3.core.BlockKind
import tr.pulsar.v3.core.Blocked
import tr.pulsar.v3.core.ChallengePolicy
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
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
import tr.pulsar.v3.core.Unsupported
import java.io.IOException
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * InitManga ailesi motoru (`engine:initmanga`).
 *
 * Tasarım: v3/docs/INITMANGA-DESIGN.md
 * Davranış kanıtı: v3/docs/PARADOX-BEHAVIOR.md
 * Sözleşme: v3/docs/ENGINE-CONTRACT.md (SourceEngine v1)
 *
 * Uyarlama notları:
 * - `baseUrl` motorda tutulmaz; her çağrıda `EngineContext.baseUrl` kullanılır (sözleşme §2).
 * - Motor durumsuzdur: alan olarak mutable cache yoktur (sözleşme §2 kural 3). Tasarımdaki
 *   chapter-key/tür önbellekleri runtime'a bırakılmıştır.
 * - Tasarımdaki `ChapterReadResult.Locked` yerine `pages()` sözleşmedeki `Locked` istisnasını
 *   fırlatır (sözleşme §4 kural 5).
 *
 * Beklenen core yüzeyi (slot 01; dosya henüz yok):
 *   interface PulsarHttpSource { suspend fun fetch(url, method, headers, body): HttpResponse }
 *   class HttpResponse(val status: Int, val body: String, val contentType: String?)
 * Tek uyarlama noktası [fetch]'tir; core imzası farklıysa yalnız orası değişir.
 */
class InitMangaEngine(
    private val config: InitMangaConfig = InitMangaConfig(),
) : SourceEngine {

    override val id: String = "initmanga"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(
            referer = true,
            decode = setOf(ImageDecode.CANVAS_DATA_ENC),
        ),
        auth = AuthKind.NONE,
        cloudflare = false,
        mirrors = false,
        challenge = ChallengePolicy.CHAPTER_KEY,
        lockedChapters = true,
        // TODO(sözleşme): MangaDetails DTO'sunda `related` alanı yok (ENGINE-CONTRACT §2.2).
        // Alan eklenene kadar bayrak false; tasarımdaki ilgili-manga bloğu döndürülemiyor.
        related = false,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // encodeDefaults: chapter-key gövdesinde `verdict`, `score`, `codes`, `challenge_token`
    // varsayılan değerlerle de gönderilmeli (ölçülen gövde tüm alanları içeriyor).
    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ---------------------------------------------------------------- listeler

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val n = pageNumber(page)
        val slug = when (kind) {
            ListKind.POPULAR -> popularSlug(ctx)
            ListKind.LATEST -> latestSlug(ctx)
            ListKind.CATALOG -> config.catalogSlug
        }
        val url = listUrl(base(ctx), slug, n)
        val doc = fetchDocument(ctx, url, STEP_LIST)
        return parseList(ctx, doc, n)
    }

    /** Tasarım yüzeyi (INITMANGA-DESIGN §3) — sözleşme `list` üzerine ince sarmalayıcı. */
    suspend fun popular(page: Int, ctx: EngineContext): MangaPage =
        list(ctx, ListKind.POPULAR, PageKey.Number(page))

    suspend fun latest(page: Int, ctx: EngineContext): MangaPage =
        list(ctx, ListKind.LATEST, PageKey.Number(page))

    suspend fun catalog(page: Int, ctx: EngineContext): MangaPage =
        list(ctx, ListKind.CATALOG, PageKey.Number(page))

    // ---------------------------------------------------------------- arama

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val n = pageNumber(page)
        val mode = filterMode(ctx)
        val filtersActive = mode != null && mode != "none" &&
            query.filters.any { (_, values) -> values.any { it.isNotBlank() } }
        // Tasarım §5: boş sorguda arama ucu çağrılmaz; filtre varsa filtre yolu, yoksa katalog.
        if (query.text.isBlank()) {
            if (filtersActive) {
                val filtered = filteredListUrl(ctx, mode!!, query.filters, n)
                if (filtered != null) {
                    val doc = fetchDocument(ctx, filtered, STEP_SEARCH)
                    return parseList(ctx, doc, n)
                }
            }
            val selectedPath = query.filters[GENRE_GROUP_ID]?.firstOrNull { it.isNotBlank() }
                ?: query.filters[config.genreFilterName]?.firstOrNull { it.isNotBlank() }
            if (selectedPath != null) return listFromPath(ctx, selectedPath, n)
            return list(ctx, ListKind.CATALOG, PageKey.Number(n))
        }

        val url = base(ctx) + config.searchPath +
            "?term=" + urlEncode(query.text) + "&page=" + n
        val out = fetch(ctx, url, xhrHeaders())
        requireSuccess(out, STEP_SEARCH)
        val contentType = out.contentType
        if (contentType != null && !contentType.contains("json", ignoreCase = true)) {
            throw ParseFailure(id, STEP_SEARCH, "content-type=$contentType")
        }

        val raw: List<SearchHit> = try {
            json.decodeFromString(ListSerializer(SearchHit.serializer()), out.body)
        } catch (e: SerializationException) {
            throw ParseFailure(id, STEP_SEARCH, "json", e)
        }

        val items = ArrayList<MangaSummary>(raw.size)
        for (hit in raw) {
            if (!hit.postType.equals(config.searchPostType, ignoreCase = true)) continue
            val abs = absolute(ctx.baseUrl, hit.url) ?: continue
            val title = Jsoup.parse(hit.title).text().trim()
            if (title.isEmpty()) continue
            items += MangaSummary(
                url = abs,
                title = title,
                coverUrl = absolute(ctx.baseUrl, hit.thumb),
            )
        }

        // Tasarım §5: uç toplam sayı döndürmüyor; ham kayıt sayısı eşiği kullanılır [K].
        val next = if (raw.isNotEmpty() && raw.size == config.searchPageSize) {
            PageKey.Number(n + 1)
        } else {
            null
        }
        return MangaPage(items = items, next = next)
    }

    private suspend fun listFromPath(ctx: EngineContext, path: String, page: Int): MangaPage {
        val root = absolute(base(ctx) + "/", path)
            ?: throw ParseFailure(id, STEP_SEARCH, "filter path=$path")
        val doc = fetchDocument(ctx, pagedUrl(root, page), STEP_SEARCH)
        return parseList(ctx, doc, page)
    }

    // ---------------------------------------------------------------- filtreler

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val genreOpts = parseInitFilterOpts(fparam(ctx, "filters.genreOptions"))
        val sortOpts = parseInitFilterOpts(fparam(ctx, "filters.sortOptions"))
        val statusOpts = parseInitFilterOpts(fparam(ctx, "filters.statusOptions"))
        val typeOpts = parseInitFilterOpts(fparam(ctx, "filters.typeOptions"))
        val hasParamFilters = genreOpts.isNotEmpty() || sortOpts.isNotEmpty() ||
            statusOpts.isNotEmpty() || typeOpts.isNotEmpty() || filterMode(ctx) != null
        if (hasParamFilters) {
            val groups = ArrayList<FilterGroup>()
            if (genreOpts.isNotEmpty()) {
                val options = ArrayList<FilterOption>()
                options += FilterOption(value = "", label = config.allGenresLabel)
                options += genreOpts.map { FilterOption(it.value, it.label) }
                groups += FilterGroup(
                    id = GENRE_GROUP_ID,
                    name = config.genreFilterName,
                    type = FilterType.SELECT,
                    options = options,
                )
            }
            if (statusOpts.isNotEmpty()) {
                groups += FilterGroup(
                    id = "status",
                    name = "Durum",
                    type = FilterType.SELECT,
                    options = listOf(FilterOption("", "Tümü")) + statusOpts.map { FilterOption(it.value, it.label) },
                )
            }
            if (typeOpts.isNotEmpty()) {
                groups += FilterGroup(
                    id = "type",
                    name = "Tür",
                    type = FilterType.SELECT,
                    options = listOf(FilterOption("", "Tümü")) + typeOpts.map { FilterOption(it.value, it.label) },
                )
            }
            if (sortOpts.isNotEmpty()) {
                groups += FilterGroup(
                    id = "sort",
                    name = "Sıralama",
                    type = FilterType.SORT,
                    options = sortOpts.map { FilterOption(it.value, it.label) },
                )
            }
            return FilterSchema(groups)
        }

        val doc = fetchDocument(ctx, listUrl(base(ctx), config.catalogSlug, 1), STEP_FILTERS)
        val anchors = doc.select("ul.uk-list.uk-text-small a[href]")
        if (anchors.isEmpty()) {
            throw ParseFailure(id, STEP_FILTERS, "genre anchors missing")
        }
        val options = ArrayList<FilterOption>()
        options += FilterOption(value = "", label = config.allGenresLabel)
        val seen = HashSet<String>()
        for (anchor in anchors) {
            // Fixture: <a>Aksiyon <span>(1.085)</span></a>; sayaç etikete girmemeli.
            val label = anchor.ownText().trim().ifEmpty { anchor.text().trim() }
            if (label.isEmpty()) continue
            val abs = absolute(ctx.baseUrl, anchor.attr("href")) ?: continue
            val path = uriPath(abs) ?: continue
            if (path.isBlank() || !seen.add(path)) continue
            options += FilterOption(value = path, label = label)
        }
        return FilterSchema(
            groups = listOf(
                FilterGroup(
                    id = GENRE_GROUP_ID,
                    name = config.genreFilterName,
                    type = FilterType.SELECT,
                    options = options,
                ),
            ),
        )
    }

    // ---------------------------------------------------------------- detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = ref.url.trim()
        val doc = fetchDocument(ctx, url, STEP_DETAILS)

        val postId = POST_ID_REGEX.find(doc.body()?.className().orEmpty())?.groupValues?.getOrNull(1)
            ?: throw ParseFailure(id, STEP_DETAILS, "postid missing")
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        if (title.isEmpty()) throw ParseFailure(id, STEP_DETAILS, "h1 missing")

        val coverRaw = doc.selectFirst("meta[property=\"og:image\"]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("a.story-cover img")?.let { imgAttr(it) }
        val cover = absolute(url, coverRaw)

        val description = doc.selectFirst("#manga-description")?.let { el ->
            val parts = el.select("p, h1, h2, h3, h4, h5, h6, li")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
            if (parts.isEmpty()) el.text().trim().ifEmpty { null } else parts.joinToString("\n\n")
        }

        val altTitle = doc.selectFirst("span#comic-othername")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }

        val info = doc.selectFirst("div.manga-info-details")
        val author = info?.let { labelledValue(it, config.authorLabel) }
        val artist = info?.let { labelledValue(it, config.artistLabel) }

        val genres = doc.select("div#genre-tags a:not(.uk-disabled)")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }

        return MangaDetails(
            ref = MangaRef(url = url, nativeId = postId),
            title = title,
            coverUrl = cover,
            description = description,
            author = author,
            artist = artist,
            status = statusOf(doc),
            genres = genres,
            altTitles = listOfNotNull(altTitle),
        )
    }

    // ---------------------------------------------------------------- bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val n = pageNumber(page)
        val mangaId = mangaIdOf(ctx, ref)
        val feed = fetchChapterFeed(ctx, ref, n, mangaId)
        val items = feed.items.map { toChapterRef(ref.url, it, zone(ctx)) }
        // Sözleşme §3 kural 2: PAGE modunda next.value > istenen sayfa olmalı.
        val next = if (items.isNotEmpty() && n < feed.totalPages) {
            PageKey.Number(n + 1)
        } else {
            null
        }
        return ChapterPage(items = items, next = next, total = feed.totalPages)
    }

    suspend fun chaptersAll(ctx: EngineContext, ref: MangaRef): List<ChapterRef> {
        val mangaId = mangaIdOf(ctx, ref)
        val siteZone = zone(ctx)
        val first = fetchChapterFeed(ctx, ref, 1, mangaId)
        if (first.items.isEmpty()) return emptyList()
        if (first.totalPages <= 1) {
            return first.items.map { toChapterRef(ref.url, it, siteZone) }
        }

        val rest: List<ChapterFeed> = coroutineScope {
            val gate = Semaphore(CHAPTER_FETCH_CONCURRENCY)
            (2..first.totalPages).map { p ->
                async { gate.withPermit { fetchChapterFeed(ctx, ref, p, mangaId) } }
            }.awaitAll()
        }

        val seen = HashSet<String>()
        val out = ArrayList<ChapterRef>()
        for (feed in listOf(first) + rest) {
            for (item in feed.items) {
                val mapped = toChapterRef(ref.url, item, siteZone)
                val key = mapped.nativeId ?: mapped.url
                if (seen.add(key)) out += mapped
            }
        }
        return out
    }

    private fun toChapterRef(mangaUrl: String, item: ChapterItem, zone: ZoneId): ChapterRef {
        val slug = item.slug.trim().trim('/')
        val chapterUrl = mangaUrl.trimEnd('/') + "/" + slug + "/"
        val locked = !item.lockType.equals("none", ignoreCase = true) && !item.isPurchased
        val number = item.number.toDouble()
        return ChapterRef(
            url = chapterUrl,
            name = chapterName(number, item.title, locked),
            number = number,
            manga = MangaRef(url = mangaUrl),
            nativeId = item.id?.toString(),
            uploadedAt = parseDate(item.createdAt, zone),
            locked = locked,
        )
    }

    private fun chapterName(number: Double, title: String?, locked: Boolean): String {
        val n = formatNumber(number)
        val raw = title?.trim().orEmpty()
        val lower = raw.lowercase()
        val body = when {
            raw.isEmpty() -> "${config.chapterPrefix} $n"
            lower.startsWith("bölüm") || lower.startsWith("bolum") || lower.startsWith("chapter") -> raw
            else -> "${config.chapterPrefix} $n - $raw"
        }
        return if (locked) "[K] $body" else body
    }

    private suspend fun mangaIdOf(ctx: EngineContext, ref: MangaRef): String {
        val native = ref.nativeId?.trim()
        if (!native.isNullOrEmpty()) return native
        // TODO: detay isteği ek maliyet; MangaRef.nativeId çağıran tarafından doldurulmalı.
        val detail = details(ctx, ref)
        return detail.ref.nativeId ?: throw ParseFailure(id, STEP_CHAPTERS, "manga id missing")
    }

    private suspend fun fetchChapterFeed(
        ctx: EngineContext,
        ref: MangaRef,
        page: Int,
        mangaId: String,
    ): ChapterFeed {
        val url = base(ctx) + config.chapterApiPath +
            "?manga_id=" + urlEncode(mangaId) +
            "&per_page=" + config.chaptersPerPage +
            "&paged=" + page
        val headers = LinkedHashMap<String, String>(xhrHeaders())
        headers["Referer"] = ref.url

        var attempt = 0
        while (true) {
            try {
                val out = fetch(ctx, url, headers)
                if (out.status in 200..299) {
                    val feed = try {
                        json.decodeFromString(ChapterFeed.serializer(), out.body)
                    } catch (e: SerializationException) {
                        throw ParseFailure(id, STEP_CHAPTERS, "json", e)
                    }
                    if (feed.totalPages > MAX_CHAPTER_PAGES) {
                        throw ParseFailure(id, STEP_CHAPTERS, "total_pages=${feed.totalPages}")
                    }
                    return feed
                }
                // Tasarım §7: 5xx/timeout için 1 kez yeniden dene.
                if (out.status in 500..599 && attempt == 0) {
                    attempt++
                    continue
                }
                throw httpError(out.status, STEP_CHAPTERS, url)
            } catch (e: IOException) {
                if (attempt >= 1) throw e
                attempt++
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    // ---------------------------------------------------------------- okuyucu

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        // Liste kaydı kilitliyse ağa çıkmadan tip döndür (INITMANGA-DESIGN §9).
        if (chapter.locked) throw Locked(id, chapter.url)

        val chapterUrl = chapter.url
        val doc = fetchDocument(ctx, chapterUrl, STEP_PAGES)
        if (isReaderLock(doc)) throw Locked(id, chapterUrl)

        val scripts = scriptBodies(doc)
        doc.selectFirst("div.imip-protected-gallery")?.let {
            return vaultPages(ctx, it, scripts, chapterUrl)
        }

        val payload = findPayload(scripts) ?: return plainPages(doc, chapterUrl)

        val mode = payload.mode
        if (!mode.isNullOrBlank() && mode != "gated") {
            // Bilinmeyen modda yanlış çözücü denenmez (tasarım §8.1).
            throw ParseFailure(id, STEP_PAGES, "mode=$mode")
        }
        val cid = payload.cid
        val epoch = payload.e
        val grant = payload.g
        if (cid == null || epoch == null || grant.isNullOrBlank()) {
            throw ParseFailure(id, STEP_PAGES, "gated fields")
        }

        val reader = findReaderData(scripts)
        val decryptionKey = reader?.decryptionKey?.trim().orEmpty()
        val salt = payload.salt?.takeIf { it.isNotBlank() }

        val key: ByteArray
        val viaChallenge: Boolean
        when {
            salt != null -> {
                // TODO(doğrulanmadı): PBKDF2 dalı; decryption_key örnek bölümde boştu.
                if (decryptionKey.isEmpty()) {
                    throw ParseFailure(id, STEP_PAGES, "decryption_key missing")
                }
                key = cryptoOrFail { InitMangaCrypto.passphraseKey(decryptionKey, salt) }
                viaChallenge = false
            }
            decryptionKey.isNotEmpty() -> {
                // Tasarım §8.2: decryption_key dolu ama salt yok -> protokol hatası.
                throw ParseFailure(id, STEP_PAGES, "salt missing")
            }
            else -> {
                key = resolveChapterKey(ctx, cid, epoch, grant, reader?.nonce, chapterUrl)
                viaChallenge = true
            }
        }

        val cipher = cryptoOrFail { InitMangaCrypto.base64Decode(payload.ciphertext) }
        val iv = cryptoOrFail { InitMangaCrypto.hexToBytes(payload.iv) }
        val html = try {
            InitMangaCrypto.decryptCbc(cipher, key, iv)
        } catch (e: InitMangaCrypto.CryptoFailure) {
            if (!viaChallenge) throw ParseFailure(id, STEP_PAGES, "crypto: ${e.message}", e)
            // TODO(doğrulanmadı): tasarım anahtarı önbellekten silip token tazeliyor. Motor
            // durumsuz olduğu için anahtar aynı payload/nonce ile yeniden çözülür.
            val retryKey = resolveChapterKey(ctx, cid, epoch, grant, reader?.nonce, chapterUrl)
            try {
                InitMangaCrypto.decryptCbc(cipher, retryKey, iv)
            } catch (e2: InitMangaCrypto.CryptoFailure) {
                throw ParseFailure(id, STEP_PAGES, "crypto: ${e2.message}", e2)
            }
        }

        return extractPages(html, chapterUrl)
    }

    /**
     * `div.imip-protected-gallery` okuyucusu (Keiyoushi InitManga `getProtectedPages`).
     *
     * Sayfa listesi HTML'de yok: `imipVault` içindeki `admin-ajax.php` ucuna
     * `imip_gate_unlock` multipart isteği atılır. Sunucu `k`/`s`/`u` döner; `k` ve `u`
     * `tok + "_" + cid (+ "_" + s)` tohumlu akışla maskelenmiştir. `u` açılınca JSON URL
     * dizisi olur. Kanıt: merlintoon.net bölüm 212, 15 URL.
     */
    private suspend fun vaultPages(
        ctx: EngineContext,
        gallery: Element,
        scripts: List<String>,
        chapterUrl: String,
    ): List<PageRef> {
        val cidText = gallery.attr("data-cid").trim()
        if (cidText.isEmpty()) throw ParseFailure(id, STEP_PAGES, "imip data-cid")
        val cidInt = cidText.toIntOrNull()
            ?: throw ParseFailure(id, STEP_PAGES, "imip cid range: $cidText")
        val grant = gallery.attr("data-g").trim()
        if (grant.isEmpty()) throw ParseFailure(id, STEP_PAGES, "imip data-g")
        val epoch = gallery.attr("data-e").trim().ifEmpty { "0" }

        val vaultRaw = scripts.firstNotNullOfOrNull { body ->
            if (body.contains("imipVault")) jsonObjectAfter(body, "imipVault") else null
        } ?: throw ParseFailure(id, STEP_PAGES, "imipVault missing")
        val vault = try {
            json.decodeFromString(ImipVault.serializer(), vaultRaw)
        } catch (e: SerializationException) {
            throw ParseFailure(id, STEP_PAGES, "imipVault json", e)
        }
        if (vault.url.isBlank() || vault.nonce.isBlank() || vault.tok.isBlank()) {
            throw ParseFailure(id, STEP_PAGES, "imipVault fields")
        }

        val boundary = "----pulsarImip" + System.nanoTime().toString(16)
        val body = multipartBody(
            boundary,
            listOf(
                "action" to "imip_gate_unlock",
                "cid" to cidText,
                "nonce" to vault.nonce,
                "tok" to vault.tok,
                "p" to imipProof(vault.tok, cidText, cidInt),
                "e" to epoch,
                "g" to grant,
            ),
        )
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "multipart/form-data; boundary=$boundary"
        headers["X-Requested-With"] = "XMLHttpRequest"
        headers["Referer"] = chapterUrl

        val out = fetch(ctx, vault.url, headers, method = "POST", body = body)
        requireSuccess(out, STEP_PAGES)
        val gate = try {
            json.decodeFromString(ImipGateResponse.serializer(), out.body)
        } catch (e: SerializationException) {
            throw ParseFailure(id, STEP_PAGES, "imip gate json", e)
        }
        if (!gate.success) throw ParseFailure(id, STEP_PAGES, "imip gate rejected")
        val data = gate.data ?: throw ParseFailure(id, STEP_PAGES, "imip gate data")
        val (_, urls) = imipUnlock(data, vault.tok, cidText)
        if (urls.isEmpty()) throw ParseFailure(id, STEP_PAGES, "imip gate urls empty")

        val pages = ArrayList<PageRef>(urls.size)
        for (raw in urls) {
            val abs = absolute(chapterUrl, raw)
                ?: throw ParseFailure(id, STEP_PAGES, "imip page url: $raw")
            pages += PageRef(index = pages.size, url = abs, referer = chapterUrl)
        }
        return pages
    }

    /**
     * `ImageProtector.proof`: `hash("$token:$cid:imip_v24", cid.toInt())` işaretsiz
     * ondalık. Kotlin Int taşması JS `>>> 0` ile aynı sonucu verir.
     */
    private fun imipProof(token: String, chapterId: String, chapterIdInt: Int): String {
        val raw = imipHash("$token:$chapterId:imip_v24", chapterIdInt)
        return (raw.toLong() and 0xFFFF_FFFFL).toString()
    }

    /** `ImageProtector.unlock`: akış anahtarıyla maskelenmiş `k` ve `u` alanlarını açar. */
    private fun imipUnlock(
        gate: ImipGateData,
        token: String,
        chapterId: String,
    ): Pair<String, List<String>> {
        val seed = if (gate.s.isNullOrEmpty()) {
            "${token}_$chapterId"
        } else {
            "${token}_${chapterId}_${gate.s}"
        }
        val random = imipRandom(imipHash(seed, 32))
        val maskedKey = cryptoOrFail { InitMangaCrypto.base64Decode(gate.k) }
        if (maskedKey.size < 32) {
            throw ParseFailure(id, STEP_PAGES, "imip key length ${maskedKey.size}")
        }
        val key = CharArray(32) { i ->
            ((maskedKey[i].toInt() and 0xFF) xor (random.next() and 0xFF)).toChar()
        }.concatToString()
        val maskedUrls = cryptoOrFail { InitMangaCrypto.base64Decode(gate.u) }
        val plain = ByteArray(maskedUrls.size) { i ->
            ((maskedUrls[i].toInt() and 0xFF) xor
                (random.next() and 0xFF) xor
                key[i % 32].code).toByte()
        }
        val urls = try {
            json.decodeFromString(ListSerializer(String.serializer()), String(plain, Charsets.UTF_8))
        } catch (e: SerializationException) {
            throw ParseFailure(id, STEP_PAGES, "imip urls json", e)
        }
        return key to urls
    }

    /** djb2 benzeri Int hash; upstream `ImageProtector.hash` ile aynı taşma davranışı. */
    private fun imipHash(text: String, length: Int): Int {
        var hash = 5381
        for (ch in text) hash = hash * 33 + ch.code
        val out = hash * 33 + (length and 0xFFFF)
        return if (out != 0) out else 1
    }

    /** xorshift32; ilk üretilen değer tohumun bir adım sonrasıdır. */
    private fun imipRandom(seed: Int): Iterator<Int> = generateSequence(seed) { x ->
        var next = x xor (x shl 13)
        next = next xor (next ushr 17)
        next xor (next shl 5)
    }.drop(1).iterator()

    private fun multipartBody(boundary: String, fields: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        for ((name, value) in fields) {
            sb.append("--").append(boundary).append("\r\n")
            sb.append("Content-Disposition: form-data; name=\"").append(name)
                .append("\"\r\n\r\n")
            sb.append(value).append("\r\n")
        }
        sb.append("--").append(boundary).append("--\r\n")
        return sb.toString()
    }

    /**
     * Chapter-key durum makinesi (tasarım §8.3).
     * POST gövdesi snake_case zorunludur; camelCase 400 `imc_bad_request` döner [G].
     */
    private suspend fun resolveChapterKey(
        ctx: EngineContext,
        cid: Long,
        epoch: Long,
        grant: String,
        nonce: String?,
        chapterUrl: String,
    ): ByteArray {
        val url = base(ctx) + config.chapterKeyPath
        var token = ""
        var currentNonce = nonce?.takeIf { it.isNotBlank() }
        var nonceRetried = false
        var posts = 0
        val deadline = System.nanoTime() + KEY_GUARD_NANOS

        while (true) {
            if (posts >= KEY_MAX_POSTS || System.nanoTime() > deadline) {
                throw ParseFailure(id, STEP_KEY, "guard: posts=$posts")
            }
            posts++

            val request = ChapterKeyRequest(
                chapterId = cid,
                epoch = epoch,
                grant = grant,
                challengeToken = token,
            )
            val body = json.encodeToString(ChapterKeyRequest.serializer(), request)
            val headers = LinkedHashMap<String, String>()
            headers["X-Requested-With"] = "XMLHttpRequest"
            headers["Content-Type"] = "application/json"
            currentNonce?.let { headers["X-WP-Nonce"] = it }
            headers["Referer"] = chapterUrl

            val out = fetch(ctx, url, headers, method = "POST", body = body)
            val parsed = try {
                json.decodeFromString(ChapterKeyResponse.serializer(), out.body)
            } catch (_: SerializationException) {
                null
            }
            val keyHex = parsed?.key
            if (out.status in 200..299 && keyHex != null) {
                return try {
                    InitMangaCrypto.keyFromHex(keyHex)
                } catch (e: InitMangaCrypto.CryptoFailure) {
                    throw ParseFailure(id, STEP_KEY, "key length", e)
                }
            }

            val code = parsed?.code
            when {
                code == "imc_challenge_required" -> {
                    val nextToken = parsed?.data?.token
                    if (nextToken.isNullOrBlank() || nextToken == token) {
                        // TODO: tasarım `KeyChallengeFailed` döner; sözleşmede karşılığı yok,
                        // sözleşme §8.1 gereği Blocked(WAF) kullanılıyor.
                        throw Blocked(id, out.status, BlockKind.WAF)
                    }
                    token = nextToken
                    // Tasarım §8.3: sitenin buton gecikmesini taklit eden 500 ms.
                    delay(CHALLENGE_DELAY_MS)
                }
                code == "rest_cookie_invalid_nonce" -> {
                    if (currentNonce == null || nonceRetried) {
                        throw ParseFailure(id, STEP_KEY, "nonce retry exhausted")
                    }
                    nonceRetried = true
                    currentNonce = null
                }
                code == "imc_rate_limited" -> throw RateLimited(id, RATE_LIMIT_RETRY_MS)
                code == "imc_bad_request" -> throw ParseFailure(id, STEP_KEY, "bad request")
                parsed == null -> {
                    if (out.status !in 200..299) throw httpError(out.status, STEP_KEY, url)
                    throw ParseFailure(id, STEP_KEY, "json")
                }
                out.status !in 200..299 -> throw httpError(out.status, STEP_KEY, url)
                else -> throw ParseFailure(id, STEP_KEY, "code=$code")
            }
        }
    }

    private fun extractPages(html: String, chapterUrl: String): List<PageRef> {
        val part = Jsoup.parse(html, chapterUrl)
        val out = ArrayList<PageRef>()
        for (el in part.select("img, canvas[data-enc]")) {
            val rawUrl: String?
            val decode: ImageDecode
            if (el.tagName() == "canvas") {
                val encoded = el.attr("data-enc").trim()
                if (encoded.isEmpty()) continue
                rawUrl = cryptoOrFail {
                    InitMangaCrypto.canvasDecode(encoded)
                }
                // URL motor içinde çözülmüş olsa da sözleşme §8.1 bayrağı korunur.
                decode = ImageDecode.CANVAS_DATA_ENC
            } else {
                rawUrl = imgAttr(el)
                decode = ImageDecode.NONE
            }
            val abs = absolute(chapterUrl, rawUrl) ?: continue
            out += PageRef(
                index = out.size,
                url = abs,
                decode = decode,
                referer = chapterUrl,
            )
        }
        if (out.isEmpty()) {
            // "0 sayfa" sessiz başarı sayılmaz (tasarım §11).
            throw ParseFailure(id, STEP_PAGES, "no pages: $chapterUrl")
        }
        return out
    }

    /**
     * Okuyucu kapsayıcısındaki üyelik/kilit duvarı (ruhmanga: `Kilitli Bölüm`).
     * Kilit modalı bazı temalarda her sayfada gömülü durabilir; bu yüzden yalnız
     * içerik kapsayıcısında aranır ve gerçek okuyucu içeriği (görsel veya şifreli
     * payload) yoksa kilit sayılır.
     */
    private fun isReaderLock(doc: Document): Boolean {
        val reader = doc.selectFirst(READER_CONTAINER_SELECTOR) ?: return false
        val marker = reader.selectFirst(LOCK_MARKER_SELECTOR) != null
        val textMarker = LOCK_TEXTS.any { reader.text().contains(it, ignoreCase = true) }
        if (!marker && !textMarker) return false
        if (reader.select("img").isNotEmpty()) return false
        if (findPayload(scriptBodies(doc)) != null) return false
        return true
    }

    private fun plainPages(doc: Document, chapterUrl: String): List<PageRef> {
        // TODO(doğrulanmadı): düz okuyucu dalı Paradox'ta görülmedi (tasarım §8.7).
        val imgs = doc.select("div#chapter-content img")
        if (imgs.isEmpty()) {
            throw ParseFailure(id, STEP_PAGES, "ciphertext and plain images missing")
        }
        val out = ArrayList<PageRef>(imgs.size)
        for (img in imgs) {
            val abs = absolute(chapterUrl, imgAttr(img)) ?: continue
            out += PageRef(index = out.size, url = abs, referer = chapterUrl)
        }
        if (out.isEmpty()) throw ParseFailure(id, STEP_PAGES, "plain reader no urls")
        return out
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest =
        ImageRequest(
            url = page.url,
            headers = mapOf("Accept" to "image/*"),
            decode = page.decode,
            expectedMime = null,
        )

    // ---------------------------------------------------------------- yardımcılar

    private fun filterMode(ctx: EngineContext): String? =
        fparam(ctx, "filters.mode")?.lowercase(Locale.ROOT)

    private fun fparam(ctx: EngineContext, key: String): String? {
        val snake = key.split('.').joinToString(".") { part ->
            part.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase(Locale.ROOT)
        }
        val candidates = listOf(key, key.replace('.', '_'), snake, snake.replace('.', '_')).distinct()
        return candidates.firstNotNullOfOrNull { candidate ->
            ctx.param(candidate)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun firstFilterValue(filters: Map<String, Set<String>>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            filters[key]?.firstOrNull { it.isNotBlank() }?.trim()
        }

    private fun filteredListUrl(
        ctx: EngineContext,
        mode: String,
        filters: Map<String, Set<String>>,
        page: Int,
    ): String? {
        val genres = filters[GENRE_GROUP_ID].orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        val sortValue = firstFilterValue(filters, "sort", "sirala")
        val sortOpt = parseInitFilterOpts(fparam(ctx, "filters.sortOptions"))
            .firstOrNull { it.value == sortValue }
        val genrePattern = fparam(ctx, "filters.genreUrlPattern")
        if (mode == "links") {
            if (sortOpt?.target != null) {
                val url = absolute(base(ctx) + "/", sortOpt.target.replace("{page}", page.toString()))
                    ?: return null
                return if (sortOpt.target.contains("{page}")) url else pagedUrl(url, page)
            }
            if (genres.isNotEmpty()) {
                if (genrePattern != null && genrePattern.contains("{genre}")) {
                    val url = absolute(base(ctx) + "/", genrePattern.replace("{genre}", urlEncode(genres.first())))
                        ?: return null
                    return pagedUrl(url, page)
                }
                if (genres.first().startsWith("/")) {
                    val url = absolute(base(ctx) + "/", genres.first()) ?: return null
                    return pagedUrl(url, page)
                }
            }
            val action = fparam(ctx, "filters.actionPath") ?: fparam(ctx, "filters.listPath")
            if (action != null) {
                val url = absolute(base(ctx) + "/", action) ?: return null
                return pagedUrl(url, page)
            }
            return null
        }
        val pairs = ArrayList<Pair<String, String>>()
        if (genres.isNotEmpty()) {
            val genreParam = fparam(ctx, "filters.genreParam")
            if (genreParam != null) {
                val multi = fparam(ctx, "filters.genreMulti")?.lowercase(Locale.ROOT) ?: "repeat"
                when (multi) {
                    "comma" -> pairs += genreParam to genres.joinToString(",")
                    "single" -> pairs += genreParam to genres.first()
                    else -> genres.forEach { pairs += genreParam to it }
                }
            } else if (genrePattern != null && genrePattern.contains("{genre}")) {
                val target = absolute(base(ctx) + "/", genrePattern.replace("{genre}", urlEncode(genres.first())))
                    ?: return null
                return appendInitQuery(target, pairs, page)
            } else {
                pairs += "genre" to genres.first()
            }
        }
        firstFilterValue(filters, "status")?.let {
            pairs += (fparam(ctx, "filters.statusParam") ?: "status") to it
        }
        firstFilterValue(filters, "type")?.let {
            pairs += (fparam(ctx, "filters.typeParam") ?: "type") to it
        }
        if (!sortValue.isNullOrBlank()) {
            val target = sortOpt?.target
            if (target != null && target.startsWith("?")) {
                target.removePrefix("?").split("&").forEach { part ->
                    val i = part.indexOf('=')
                    if (i > 0) pairs += part.substring(0, i) to part.substring(i + 1)
                }
            } else if (target != null) {
                return appendInitQuery(absolute(base(ctx) + "/", target) ?: return null, pairs, page)
            } else {
                pairs += (fparam(ctx, "filters.sortParam") ?: "sort") to sortValue
            }
        }
        val action = fparam(ctx, "filters.actionPath")
            ?: fparam(ctx, "filters.listPath")
            ?: ("/" + config.mangaDir.trim('/') + "/")
        val target = absolute(base(ctx) + "/", action) ?: return null
        return appendInitQuery(target, pairs, page)
    }

    private fun appendInitQuery(base: String, pairs: List<Pair<String, String>>, page: Int): String {
        val all = ArrayList(pairs)
        if (page > 1 && all.none { it.first == "page" }) all += "page" to page.toString()
        if (all.isEmpty()) return base
        val query = all.joinToString("&") { (k, v) -> urlEncode(k) + "=" + urlEncode(v) }
        return base + (if (base.contains("?")) "&" else "?") + query
    }

    private fun popularSlug(ctx: EngineContext): String =
        ctx.param("popularUrlSlug") ?: ctx.param("popularSlug") ?: config.popularSlug

    private fun latestSlug(ctx: EngineContext): String =
        ctx.param("latestUrlSlug") ?: ctx.param("latestSlug") ?: config.latestSlug

    private fun base(ctx: EngineContext): String = ctx.baseUrl.trimEnd('/')

    private fun pageNumber(page: PageKey): Int = when (page) {
        is PageKey.Number -> {
            if (page.value < 1) throw ContractViolation(id, "page<1")
            page.value
        }
        PageKey.Start -> 1
        is PageKey.Cursor -> throw Unsupported(id, "page:cursor")
        is PageKey.Offset -> throw Unsupported(id, "page:offset")
    }

    private fun listUrl(baseUrl: String, slug: String, page: Int): String {
        val root = baseUrl.trimEnd('/') + "/" + slug.trim('/') + "/"
        return pagedUrl(root, page)
    }

    private fun pagedUrl(root: String, page: Int): String {
        val clean = root.trimEnd('/') + "/"
        return if (page <= 1) clean else clean + "page/$page/"
    }

    /**
     * Tek HTTP kapısı. Core `PulsarHttpSource.fetch(url, method, headers, body)` beklenir;
     * dönen nesneden `status`, `body`, `contentType` okunur.
     *
     * ZORUNLU: `fetch`, 2xx dışı durumda da gövdeyi döndürmeli ve HTTP durumu için istisna
     * fırlatmamalıdır. Chapter-key 403 gövdesi (`imc_challenge_required`, `data.token`)
     * bu yolla okunur; `ensureSuccess=false` davranışı gerekir.
     */
    private suspend fun fetch(
        ctx: EngineContext,
        url: String,
        headers: Map<String, String>,
        method: String = "GET",
        body: String? = null,
    ): HttpOutcome {
        var attempt = 0
        while (true) {
            if (config.requestDelayMs > 0) delay(config.requestDelayMs)
            val out = fetchOnce(ctx, url, headers, method, body)
            val budget = retryBudget(out)
            if (attempt >= budget) return out
            attempt++
            delay(
                if (out.status == 429) RATE_LIMIT_RETRY_MS
                else config.retryBackoffMs * attempt,
            )
        }
    }

    /**
     * 403 chapter-key protokolünün normal ilk adımıdır (`imc_challenge_required`);
     * transport katmanında tekrarlanmaz. JSON challenge olmayan 403 WAF sayılır.
     * 429 gövdesi `imc_rate_limited` ise site 30 sn bekleme istiyor demektir.
     */
    private fun retryBudget(out: HttpOutcome): Int = when {
        out.status == 403 &&
            !out.body.contains("imc_challenge_required") &&
            !out.body.contains("rest_cookie_invalid_nonce") -> config.retryOn403
        out.status == 429 && out.body.contains("imc_rate_limited") -> config.retryOn429
        out.status == 503 -> config.retryOn503
        else -> 0
    }

    private suspend fun fetchOnce(
        ctx: EngineContext,
        url: String,
        headers: Map<String, String>,
        method: String,
        body: String?,
    ): HttpOutcome {
        // ENGINE-CONTRACT §2.3: tek HTTP kapısı `get`/`post`; `fetch` adı motor
        // tasarımından gelir, core yüzeyinde karşılığı yoktur.
        val response = if (method.equals("POST", ignoreCase = true)) {
            ctx.http.post(url, body.orEmpty(), headers)
        } else {
            ctx.http.get(url, headers)
        }
        return HttpOutcome(
            status = response.status,
            body = response.body,
            contentType = response.headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value,
            url = url,
        )
    }

    private suspend fun fetchDocument(ctx: EngineContext, url: String, step: String): Document {
        val out = fetch(ctx, url, emptyMap())
        requireSuccess(out, step)
        if (out.body.isBlank()) throw ParseFailure(id, step, "empty body: $url")
        return Jsoup.parse(out.body, url)
    }

    private fun requireSuccess(out: HttpOutcome, step: String) {
        if (out.status !in 200..299) throw httpError(out.status, step, out.url)
    }

    /** Sözleşme §5'teki tipli hata sınıflarına eşleme. */
    private fun httpError(status: Int, step: String, url: String): EngineException = when {
        status == 404 -> NotFound(id, url)
        status == 403 -> Blocked(id, status, BlockKind.WAF)
        status == 429 -> RateLimited(id, RATE_LIMIT_RETRY_MS)
        else -> Blocked(id, status, BlockKind.UNKNOWN)
    }

    private fun parseList(ctx: EngineContext, doc: Document, page: Int): MangaPage {
        val cards = selectCards(doc)
        if (cards.isEmpty()) throw ParseFailure(id, STEP_LIST, "no cards")

        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>(cards.size)
        for (card in cards) {
            val link = card.selectFirst("h2 a[href], h3 a[href]")
                ?: card.selectFirst("a[href]")
                ?: continue
            val url = absolute(ctx.baseUrl, link.attr("href")) ?: continue

            // Reklam/öneri panelleri: yol /<mangaDir>/ ile başlamıyorsa at.
            val path = uriPath(url) ?: continue
            if (!path.startsWith("/" + config.mangaDir.trim('/') + "/")) continue
            if (!seen.add(url)) continue

            val title = link.text().trim()
                .ifBlank { card.selectFirst("h2, h3")?.text()?.trim().orEmpty() }
                .ifBlank { card.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            if (title.isEmpty()) continue

            val cover = card.selectFirst("img")?.let { imgAttr(it) }
            items += MangaSummary(
                url = url,
                title = title,
                coverUrl = absolute(ctx.baseUrl, cover),
            )
        }
        if (items.isEmpty()) {
            // Tasarım §4: son sayfa 200 + boş liste dönebilir -> hata değil, akış sonu.
            // İlk sayfada boşluk seçici kaymasıdır -> tipli hata (§11).
            if (page > 1) return MangaPage(items = emptyList(), next = null)
            throw ParseFailure(id, STEP_LIST, "all cards filtered")
        }

        // Tasarım §4: hasNext yalnız DOM'dan okunur, sayımdan türetilmez.
        val next = if (hasNextPage(doc, page)) PageKey.Number(page + 1) else null
        return MangaPage(items = items, next = next)
    }

    private fun selectCards(doc: Document): List<Element> {
        for (selector in config.cardSelectors) {
            val found = doc.select(selector)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    private fun hasNextPage(doc: Document, page: Int): Boolean {
        val pagination = doc.selectFirst(config.listPaginationSelector) ?: return false
        val marker = "/page/${page + 1}/"
        val byLink = pagination.select("a[href]").any { a ->
            val href = a.attr("href")
            href.contains(marker) || (absolute(doc.baseUri(), href)?.contains(marker) == true)
        }
        if (byLink) return true
        return pagination.select("a").any { a ->
            val isNext = a.selectFirst("[uk-pagination-next]") != null ||
                a.attr("rel").equals("next", ignoreCase = true)
            isNext && a.parents().none { it.hasClass("uk-disabled") }
        }
    }

    private fun statusOf(doc: Document): PublicationStatus =
        statusFromRibbon(doc)
            ?: statusFromJsonLd(doc)
            ?: mapStatusText(doc.selectFirst("#manga-status")?.text())
            ?: PublicationStatus.UNKNOWN

    private fun statusFromRibbon(doc: Document): PublicationStatus? {
        // PARADOX-BEHAVIOR §3: ana durum rozeti story-cover-wrap içinde; ilk ribbon yedek.
        val ribbon = doc.selectFirst("div.story-cover-wrap span.manga-status-ribbon")
            ?: doc.selectFirst("span.manga-status-ribbon")
            ?: return null
        val key = ribbon.classNames()
            .firstOrNull { it.startsWith("ribbon-") }
            ?.removePrefix("ribbon-")
            ?: return null
        return mapStatusText(key)
    }

    private fun statusFromJsonLd(doc: Document): PublicationStatus? {
        // TODO(doğrulanmadı): JSON-LD biçimi kırılgan; ribbon bulunamazsa yedek.
        val regex = Regex("\"name\"\\s*:\\s*\"status\"[^}]*?\"value\"\\s*:\\s*\"([^\"]+)\"")
        for (script in doc.select("script[type=application/ld+json]")) {
            val value = regex.find(script.data())?.groupValues?.getOrNull(1) ?: continue
            mapStatusText(value)?.let { return it }
        }
        return null
    }

    private fun mapStatusText(raw: String?): PublicationStatus? {
        val value = raw?.trim()?.lowercase() ?: return null
        if (value.isEmpty()) return null
        return when {
            value == "ongoing" || value == "caught_up" ||
                value.contains("devam") || value.contains("güncel") -> PublicationStatus.ONGOING
            value == "completed" || value.contains("tamam") -> PublicationStatus.COMPLETED
            value in setOf("season_end", "source_hiatus") ||
                value.contains("hiatus") || value.contains("ara ver") -> PublicationStatus.HIATUS
            value == "dropped" || value.contains("iptal") ||
                value.contains("cancel") -> PublicationStatus.CANCELLED
            else -> null
        }
    }

    private fun labelledValue(root: Element, label: String): String? {
        val wanted = label.trim().trimEnd(':').lowercase()
        if (wanted.isEmpty()) return null

        // Fixture'da etiket düz metin düğümüdür: "Yazar: <a>...</a>".
        for (node in root.childNodes()) {
            if (node !is TextNode) continue
            val text = node.text().trim()
            if (!text.endsWith(':') || text.trimEnd(':').trim().lowercase() != wanted) continue
            val valueNode = nextElement(node) ?: continue
            val value = valueNode.text().trim()
            if (value.isNotEmpty()) return value
        }

        // Yedek: etiket kendi elemanında olabilir.
        for (el in root.select("*")) {
            val own = el.ownText().trim()
            if (!own.endsWith(':') || own.trimEnd(':').trim().lowercase() != wanted) continue
            val valueNode = nextElement(el) ?: continue
            val value = valueNode.text().trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun nextElement(node: Node): Element? {
        var sibling: Node? = node.nextSibling()
        while (sibling != null && sibling !is Element) sibling = sibling.nextSibling()
        return sibling as? Element
    }

    private fun parseDate(raw: String?, zone: ZoneId): Long? {
        if (raw.isNullOrBlank()) return null
        return try {
            LocalDateTime.parse(raw.trim(), DateTimeFormatter.ofPattern(config.chapterDatePattern))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun zone(ctx: EngineContext): ZoneId {
        val raw = ctx.param("siteZone")?.trim()
        if (raw.isNullOrEmpty()) return config.siteZone
        return try {
            ZoneId.of(raw)
        } catch (_: DateTimeException) {
            config.siteZone
        }
    }

    private fun formatNumber(value: Double): String =
        BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    private fun imgAttr(img: Element): String? {
        for (name in IMG_ATTRS) {
            val value = img.attr(name).trim()
            if (value.isNotEmpty() && !value.startsWith("data:", ignoreCase = true)) return value
        }
        return null
    }

    private fun absolute(baseUrl: String, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true)) return null
        return try {
            val base = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            val resolved = URI(base).resolve(value)
            if (resolved.isAbsolute) resolved.toString() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun uriPath(url: String): String? = try {
        URI(url).path
    } catch (_: Exception) {
        null
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun xhrHeaders(): Map<String, String> =
        mapOf("X-Requested-With" to "XMLHttpRequest")

    // ---------------------------------------------------------------- script / payload

    private fun scriptBodies(doc: Document): List<String> {
        val out = ArrayList<String>()
        for (script in doc.select("script")) {
            val src = script.attr("src").trim()
            if (src.startsWith(DATA_JS_PREFIX, ignoreCase = true)) {
                val encoded = src.substring(DATA_JS_PREFIX.length)
                try {
                    out += InitMangaCrypto.base64Decode(encoded).toString(Charsets.UTF_8)
                } catch (_: InitMangaCrypto.CryptoFailure) {
                    // Bozuk gömülü script atlanır; payload bulunamazsa düz okuyucu dalına düşer.
                    // TODO: bozuk payload ile düz okuyucuyu karıştırmamak için ayrım gerekebilir.
                }
            } else if (src.isEmpty()) {
                val data = script.data()
                if (data.isNotBlank()) out += data
            }
        }
        return out
    }

    private fun findPayload(scripts: List<String>): EncryptedChapterPayload? {
        // Önce doğrulanmış literal adı ara; aynı belgede başka bir script "ciphertext"
        // kelimesini içerebilir, bu yüzden fallback ikinci geçişte.
        for (body in scripts) {
            if (!body.contains("InitMangaEncryptedChapter")) continue
            val raw = jsonObjectAfter(body, "InitMangaEncryptedChapter") ?: continue
            return decodePayload(raw)
        }
        for (body in scripts) {
            if (!body.contains("\"ciphertext\"")) continue
            val raw = enclosingObject(body, "ciphertext") ?: continue
            return decodePayload(raw)
        }
        return null
    }

    private fun decodePayload(raw: String): EncryptedChapterPayload = try {
        json.decodeFromString(EncryptedChapterPayload.serializer(), raw)
    } catch (e: SerializationException) {
        throw ParseFailure(id, STEP_READER, "payload json", e)
    }

    private fun findReaderData(scripts: List<String>): ReaderData? {
        for (body in scripts) {
            if (!body.contains("InitMangaData")) continue
            val raw = jsonObjectAfter(body, "InitMangaData") ?: continue
            return try {
                json.decodeFromString(ReaderData.serializer(), raw)
            } catch (_: SerializationException) {
                null
            }
        }
        return null
    }

    private fun jsonObjectAfter(text: String, key: String): String? {
        val at = text.indexOf(key)
        if (at < 0) return null
        var start = at + key.length
        while (start < text.length && text[start] != '{') start++
        if (start >= text.length) return null
        return readBalancedObject(text, start)
    }

    private fun enclosingObject(text: String, key: String): String? {
        val at = text.indexOf("\"$key\"")
        if (at < 0) return null
        var start = at
        while (start >= 0 && text[start] != '{') start--
        if (start < 0) return null
        return readBalancedObject(text, start)
    }

    /**
     * Süslü parantez dengesiyle JSON nesnesini keser. InitManga payload alanları (base64,
     * hex, URL) süslü parantez içermediği için string durumu ayrıca izlenmez.
     * JS string'i içine gömülü payload'larda `\"` kaçışı bir kez açılır.
     */
    private fun readBalancedObject(text: String, start: Int): String? {
        var depth = 0
        for (i in start until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        val raw = text.substring(start, i + 1)
                        return if (raw.contains("\\\"")) raw.replace("\\\"", "\"") else raw
                    }
                }
            }
        }
        return null
    }

    private inline fun <T> cryptoOrFail(block: () -> T): T = try {
        block()
    } catch (e: InitMangaCrypto.CryptoFailure) {
        throw ParseFailure(id, STEP_PAGES, "crypto: ${e.message}", e)
    }

    // ---------------------------------------------------------------- modeller

    private data class HttpOutcome(
        val status: Int,
        val body: String,
        val contentType: String?,
        val url: String,
    )

    /** Tasarım `resolveMangaUrl` (§6): /seri/<slug>/... -> /seri/<slug>/. */
    fun resolveMangaUrl(url: String, expectedHost: String? = null): String? {
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        val host = uri.host ?: return null
        if (expectedHost != null && !host.equals(expectedHost, ignoreCase = true)) return null
        val dir = config.mangaDir.trim('/')
        val segments = (uri.path ?: return null).trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size < 2) return null
        if (!segments[0].equals(dir, ignoreCase = true)) return null
        return "/$dir/${segments[1]}/"
    }

    private companion object {
        const val GENRE_GROUP_ID = "genres"

        const val STEP_LIST = "list"
        const val STEP_SEARCH = "search"
        const val STEP_FILTERS = "filters"
        const val STEP_DETAILS = "details"
        const val STEP_CHAPTERS = "chapters"
        const val STEP_PAGES = "pages"
        const val STEP_KEY = "key"
        const val STEP_READER = "reader"

        const val MAX_CHAPTER_PAGES = 100
        const val CHAPTER_FETCH_CONCURRENCY = 4
        const val KEY_MAX_POSTS = 3
        const val KEY_GUARD_NANOS = 15_000_000_000L
        const val CHALLENGE_DELAY_MS = 500L
        const val RATE_LIMIT_RETRY_MS = 30_000L

        const val DATA_JS_PREFIX = "data:text/javascript;base64,"

        /** Okuyucu içerik kapsayıcıları (kilit işareti yalnız burada aranır). */
        const val READER_CONTAINER_SELECTOR =
            "#chapter-content, .chapter-body, .reading-content, #readerarea, .entry-content"

        /** Üyelik/kilit duvarı işaretleri. */
        const val LOCK_MARKER_SELECTOR =
            "div.lock-card, .content-blocked.login-required, .members-access-error, " +
                ".tuhaf-lock__card, .message-login"

        /** Metin olarak gelen kilit işaretleri (okuyucu kapsayıcısı içinde). */
        val LOCK_TEXTS = listOf("Premium Chapter", "Bu bölüm üyelere özel", "Kilitli Bölüm")

        val POST_ID_REGEX = Regex("""(?:^|\s)postid-(\d+)(?:\s|$)""")
        val IMG_ATTRS = listOf("data-original-src", "data-src", "src")
    }
}

/**
 * InitManga site parametreleri. Yeni bir InitManga sitesi = yeni config satırı;
 * motor kodu değişmez (v3/docs/INITMANGA-DESIGN.md §1).
 *
 * `baseUrl` burada yoktur: sözleşme gereği adres `EngineContext.baseUrl`'den gelir.
 * Site verisindeki `params` değerleri `popularUrlSlug`, `latestUrlSlug`, `siteZone` ile
 * config'i çağrı anında geçersiz kılar.
 */
data class InitMangaConfig(
    val popularSlug: String = "manga-ranking",
    val latestSlug: String = "recently-updated",
    val catalogSlug: String = "seri",
    val mangaDir: String = "seri",
    val siteZone: ZoneId = ZoneId.of("Europe/Istanbul"),
    val chapterDatePattern: String = "yyyy-MM-dd HH:mm:ss",
    val chapterPrefix: String = "Bölüm",
    val authorLabel: String = "Yazar",
    val artistLabel: String = "İllüstratör",
    val altTitleLabel: String = "Alternatif Başlık",
    val genreFilterName: String = "Kategoriler",
    val allGenresLabel: String = "Tümü",
    val searchPath: String = "/wp-json/initlise/v1/search",
    val searchPageSize: Int = 10,
    val searchPostType: String = "manga",
    val chapterApiPath: String = "/wp-json/initmanga/v1/chapters",
    val chapterKeyPath: String = "/wp-json/initmanga/v1/chapter-key",
    val chaptersPerPage: Int = 50,
    val cardSelectors: List<String> = listOf("div.uk-panel"),
    val listPaginationSelector: String = "ul.uk-pagination",
    /** Runtime politikası; motor kilitli bölümü gizlemez, `locked` bayrağıyla döner. */
    val hideLockedDefault: Boolean = false,
    /** Her HTTP isteğinden önce beklenecek süre (ms); 0 = kapalı. */
    val requestDelayMs: Long = 0L,
    /** JSON challenge olmayan 403/WAF için tekrar sayısı. */
    val retryOn403: Int = 0,
    /** 503 için tekrar sayısı. */
    val retryOn503: Int = 1,
    /** 429 `imc_rate_limited` için tekrar sayısı. */
    val retryOn429: Int = 0,
    /** Artan bekleme tabanı: n. tekrar öncesi n * retryBackoffMs. */
    val retryBackoffMs: Long = 1500L,
)

// -------------------------------------------------------------------- tel DTO'ları (snake_case)

@Serializable
private data class SearchHit(
    val title: String,
    val url: String,
    val thumb: String? = null,
    @SerialName("post_type") val postType: String = "",
)

@Serializable
private data class ChapterFeed(
    val items: List<ChapterItem> = emptyList(),
    @SerialName("total_pages") val totalPages: Int,
    @SerialName("current_page") val currentPage: Int? = null,
)

@Serializable
private data class ChapterItem(
    val slug: String,
    val number: Float,
    val title: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("lock_type") val lockType: String,
    @SerialName("is_purchased") val isPurchased: Boolean,
    val id: Long? = null,
)

@Serializable
private data class EncryptedChapterPayload(
    val v: Int? = null,
    val mode: String? = null,
    val cid: Long? = null,
    val e: Long? = null,
    val g: String? = null,
    val iv: String,
    val ciphertext: String,
    val salt: String? = null,
)

/** `imipVault = {...}` inline script; `admin-ajax.php` el sıkışma adresi. */
@Serializable
private data class ImipVault(
    val url: String,
    val nonce: String,
    val tok: String,
)

@Serializable
private data class ImipGateResponse(
    val success: Boolean = false,
    val data: ImipGateData? = null,
)

/** `k`: maskeli akış anahtarı, `s`: tuz (opsiyonel), `u`: maskeli URL dizisi. */
@Serializable
private data class ImipGateData(
    val k: String,
    val s: String? = null,
    val u: String,
)

@Serializable
private data class ReaderData(
    @SerialName("decryption_key") val decryptionKey: String = "",
    val nonce: String? = null,
)

@Serializable
private data class ChapterKeyRequest(
    @SerialName("chapter_id") val chapterId: Long,
    val epoch: Long,
    val grant: String,
    val verdict: String = "pass",
    val score: Int = 0,
    val codes: List<String> = emptyList(),
    @SerialName("challenge_token") val challengeToken: String = "",
)

@Serializable
private data class ChapterKeyResponse(
    val key: String? = null,
    val code: String? = null,
    val data: ChallengeData? = null,
)

@Serializable
private data class ChallengeData(val token: String? = null)

private data class InitFilterOpt(val value: String, val label: String, val target: String?)

/** `value|Label` veya `value|Label|hedef` biçimini virgülle ayrılmış listeden çözer. */
private fun parseInitFilterOpts(raw: String?): List<InitFilterOpt> {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    return text.split(',').mapNotNull { entry ->
        val parts = entry.split('|')
        val value = parts.getOrNull(0)?.trim().orEmpty()
        if (value.isEmpty()) return@mapNotNull null
        val label = parts.getOrNull(1)?.trim().orEmpty().ifEmpty { value }
        val target = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        InitFilterOpt(value, label, target)
    }
}
