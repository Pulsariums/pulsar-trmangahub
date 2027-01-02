/*
 * Hattori Scans motoru — hattoriscans.com (özel Next.js + JSON API).
 *
 * Durum notu: hattoriscans.com tüm dinamik yollarda Cloudflare Managed Challenge
 * döndürüyor; canlı API yanıtı bu ortamda GÖRÜLEMEDİ (BULUNAMADI). Aşağıdaki alan
 * adları upstream `keiyoushi/extensions-source` parser'ından alındı:
 * `src/tr/hattoriscans` @5582de79 (2026-12-03), `HattoriScans.kt` + `Dto.kt`.
 *
 * Ölçülen/kanıtlanan uçlar (upstream kod):
 * - Liste:   GET /api/manga?limit=50            → [{_id, slug, title, coverImage, ...}]
 * - Arama:   GET /api/manga/search?q=<q>        → [{_id}]
 * - Detay:   GET /api/manga/{slug}              → {slug, title, coverImage, description,
 *                                                   alternativeTitles[], author, artist,
 *                                                   authors[], artists[], type, status, genres[]}
 * - Bölüm:   GET /api/manga/{slug}/chapters     → {chapters:[{slug,title,subtitle,
 *                                                   chapterNumber,releaseDate}]}
 * - Güncel:  GET /latest                        → HTML, kart `.latest-poster:has(h3)`,
 *                                                   kapak `a[style]` içindeki `url(...)`
 * - Sayfalar: bölüm HTML'indeki Next.js payload'ında `chapterImages: string[]`
 *
 * Görsel URL'leri imzalıdır ve saatler içinde süresi dolar. Sözleşmede `imageRequest`
 * IO yapamadığı için yeniden imzalama `pages()` içinde, bayat imza işareti taşıyan ilk
 * görselin 403'ü üzerine bölüm sayfası yeniden çekilerek ve path eşlemesiyle yapılır.
 * `pages()` döndükten sonra oluşan görsel 403'ü runtime'ın `pages()` çağrısını
 * yenilemesini gerektirir; bu motorun sınırıdır.
 *
 * UA, çerez ve Cloudflare bayrakları motorda tutulmaz; `NetworkProfile`/veri satırı
 * `network` alanından runtime uygular. Motor yalnız işe özel XHR başlıklarını geçirir.
 */
package tr.pulsar.v3.engines.hattori

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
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
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Collator
import java.util.Locale
import okio.ByteString.Companion.decodeBase64
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

class HattoriEngine : SourceEngine {

    override val id: EngineId = "hattori"

    /**
     * Site Cloudflare arkasında; `cloudflare = true` runtime'ın CF çözücü yolunu
     * işaretler. Challenge motor içinde çözülmez (`ChallengePolicy.NONE`).
     */
    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        // Tür listesi /api/genres'tan çekilir; ağ başarısızsa params fallback kullanılır.
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        auth = AuthKind.NONE,
        cloudflare = true,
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
     * POPULAR/CATALOG: `/api/manga?limit=50` tek istekte tüm kataloğu döner;
     * sunucu sayfalaması yoktur (`next = null`). LATEST: `/latest` HTML kartları.
     */
    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val requested = pageNumber(page, "list:$kind")
        if (requested > 1) return MangaPage(items = emptyList(), next = null)
        return when (kind) {
            ListKind.LATEST -> latest(ctx)
            ListKind.POPULAR, ListKind.CATALOG -> {
                val items = fetchCatalogue(ctx, "list:$kind").mapNotNull { it.toSummary(ctx) }
                if (items.isEmpty()) throw ParseFailure(id, "list:$kind", "API listesi boş")
                MangaPage(items = items, next = null, total = items.size)
            }
        }
    }

    private suspend fun latest(ctx: EngineContext): MangaPage {
        val body = getText(ctx, "${base(ctx)}/latest", "list:latest")
        val document = Jsoup.parse(body)
        var cards = document.select(LATEST_CARD_SELECTOR)
        if (cards.isEmpty()) cards = document.select(LATEST_CARD_FALLBACK)
        val items = cards.mapNotNull { card ->
            val anchor = card.selectFirst("a[style]") ?: card.selectFirst("a[href]")
                ?: return@mapNotNull null
            val title = card.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val url = absolute(ctx, anchor.attr("href")) ?: return@mapNotNull null
            val cover = COVER_URL_REGEX.find(anchor.attr("style"))
                ?.groupValues?.get(1)
                ?.let { absolute(ctx, it) }
            MangaSummary(url = url, title = title, coverUrl = cover)
        }.distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "list:latest", "$LATEST_CARD_SELECTOR boş")
        return MangaPage(items = items, next = null, total = items.size)
    }

    // ============================== Arama ==============================

    /**
     * `/api/manga/search?q=` yalnız `_id` listesi döner; upstream gibi tam katalog
     * (`/api/manga?limit=50`) çekilip id kümesiyle yerel eşleşme yapılır.
     * 50 kayıt sınırı upstream'in de kabul ettiği kısıttır.
     */
    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        if (requested > 1) return MangaPage(items = emptyList(), next = null)

        val text = query.text.trim()
        val matchedIds = if (text.isBlank()) null else searchIds(ctx, text)
        if (matchedIds != null && matchedIds.isEmpty()) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }

        val catalogue = fetchCatalogue(ctx, "search")
        val matched = if (matchedIds == null) {
            catalogue
        } else {
            catalogue.filter { it.id != null && it.id in matchedIds }
        }
        val items = applyFilters(matched, query.filters).mapNotNull { it.toSummary(ctx) }
        return MangaPage(items = items, next = null, total = items.size)
    }

    // ============================== Filtreler ==============================

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val paramGenres = genreOptionsFromParams(ctx)
        val genres = if (paramGenres.isNotEmpty()) {
            paramGenres
        } else {
            try {
                fetchGenres(ctx)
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
                            FilterOption("newest", "Son Eklenen"),
                            FilterOption("rating", "En Yüksek Puan"),
                            FilterOption("oldest", "İlk Eklenen"),
                            FilterOption("az", "A → Z"),
                            FilterOption("za", "Z → A"),
                        ),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_TYPE,
                        name = "Tür",
                        type = FilterType.SELECT,
                        options = listOf(
                            FilterOption("manga", "Manga"),
                            FilterOption("manhwa", "Manhwa"),
                            FilterOption("manhua", "Manhua"),
                            FilterOption("webtoon", "Webtoon"),
                        ),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_STATUS,
                        name = "Durum",
                        type = FilterType.SELECT,
                        options = listOf(
                            FilterOption("ongoing", "Devam Ediyor"),
                            FilterOption("current", "Güncel"),
                            FilterOption("completed", "Tamamlandı"),
                            FilterOption("hiatus", "Ara Verildi"),
                            FilterOption("cancelled", "İptal Edildi"),
                        ),
                    ),
                )
                add(
                    FilterGroup(
                        id = FILTER_GENRE_MODE,
                        name = "Kategori eşleşmesi",
                        type = FilterType.SELECT,
                        options = listOf(
                            FilterOption("all", "Hepsi"),
                            FilterOption("any", "Herhangi biri"),
                        ),
                    ),
                )
                if (genres.isNotEmpty()) {
                    add(
                        FilterGroup(
                            id = FILTER_GENRES,
                            name = "Kategoriler",
                            type = FilterType.CHECK,
                            options = genres,
                        ),
                    )
                }
            },
        )
    }

    private suspend fun fetchGenres(ctx: EngineContext): List<FilterOption> {
        val root = getJson(ctx, "${base(ctx)}/api/genres", "filters")
        val array = root as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val name = when (element) {
                is JsonObject -> string(element, "name")
                is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            } ?: return@mapNotNull null
            FilterOption(name, name)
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

    /**
     * Site list API'si filtre kabul etmediği için upstream'de olduğu gibi katalog
     * istemci tarafında süzülür ve sıralanır.
     */
    private fun applyFilters(list: List<ApiManga>, filters: FilterState): List<ApiManga> {
        val type = singleFilter(filters, FILTER_TYPE)?.lowercase(Locale.ROOT)
            ?.takeIf { it in TYPE_VALUES }
        val status = singleFilter(filters, FILTER_STATUS)?.lowercase(Locale.ROOT)
            ?.takeIf { it in STATUS_VALUES }
        val genres = (filters[FILTER_GENRES].orEmpty() + filters["genre"].orEmpty())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val genreMode = singleFilter(filters, FILTER_GENRE_MODE)?.lowercase(Locale.ROOT)
            ?: singleFilter(filters, "genreMode")?.lowercase(Locale.ROOT)
            ?: "all"
        val sort = singleFilter(filters, FILTER_SORT)?.lowercase(Locale.ROOT)
            ?.takeIf { it in SORT_VALUES }
            ?: "newest"

        val filtered = list.filter { manga ->
            (type == null || manga.type.equals(type, ignoreCase = true)) &&
                (status == null || manga.status.equals(status, ignoreCase = true)) &&
                (genres.isEmpty() || run {
                    val names = manga.genres
                    if (genreMode == "any") genres.any { it in names } else genres.all { it in names }
                })
        }
        return when (sort) {
            "rating" -> filtered.sortedByDescending { it.rating ?: 0.0 }
            "oldest" -> filtered.sortedBy { parseDateMs(it.createdAt) ?: Long.MAX_VALUE }
            "az" -> {
                val collator = Collator.getInstance(Locale.forLanguageTag("tr"))
                filtered.sortedWith { a, b -> collator.compare(a.title, b.title) }
            }
            "za" -> {
                val collator = Collator.getInstance(Locale.forLanguageTag("tr"))
                filtered.sortedWith { a, b -> collator.compare(b.title, a.title) }
            }
            else -> filtered.sortedByDescending { parseDateMs(it.createdAt) ?: Long.MIN_VALUE }
        }
    }

    private fun singleFilter(filters: FilterState, key: String): String? =
        filters[key]?.firstOrNull { it.isNotBlank() }?.trim()

    private suspend fun searchIds(ctx: EngineContext, text: String): Set<String> {
        val url = "${base(ctx)}/api/manga/search?q=${encode(text)}"
        val root = getJson(ctx, url, "search")
        val array = root as? JsonArray ?: throw ParseFailure(id, "search", "JSON dizisi bekleniyordu")
        return array.mapNotNull { element ->
            when (element) {
                is JsonObject -> string(element, "_id")
                is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            }
        }.toSet()
    }

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val slug = slugOf(ctx, ref.url)
            ?: ref.nativeId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "slug yok: ${ref.url}")
        val root = getJsonObject(ctx, "${base(ctx)}/api/manga/$slug", "details")

        val title = string(root, "title")
            ?: throw ParseFailure(id, "details", "title yok: $slug")
        val cover = string(root, "coverImage")?.let { absolute(ctx, it) }
        val description = string(root, "description")
        val author = names(root["authors"]) ?: string(root, "author")
        val artist = names(root["artists"]) ?: string(root, "artist")
        val status = statusOf(string(root, "status"))

        val type = string(root, "type")?.replaceFirstChar { it.titlecase() }
        val genreNames = (root["genres"] as? JsonArray)
            ?.mapNotNull { element -> (element as? JsonObject)?.let { string(it, "name") } }
            .orEmpty()
        val genres = buildList {
            type?.let { add(it) }
            addAll(genreNames)
        }

        return MangaDetails(
            ref = mangaRef(ctx, slug),
            title = title,
            coverUrl = cover,
            description = description,
            author = author,
            artist = artist,
            status = status,
            genres = genres,
            altTitles = strings(root["alternativeTitles"]),
        )
    }

    // ============================== Bölümler ==============================

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        if (requested > 1) return ChapterPage(items = emptyList(), next = null)

        val slug = slugOf(ctx, ref.url)
            ?: ref.nativeId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "chapters", "slug yok: ${ref.url}")
        val root = getJsonObject(ctx, "${base(ctx)}/api/manga/$slug/chapters", "chapters")
        val array = root["chapters"] as? JsonArray
            ?: throw ParseFailure(id, "chapters", "chapters dizisi yok: $slug")

        val manga = mangaRef(ctx, slug)
        val items = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val chapterSlug = string(obj, "slug") ?: return@mapNotNull null
            val chapterId = string(obj, "_id")
            val title = string(obj, "title") ?: chapterSlug
            val subtitle = string(obj, "subtitle")
            val name = if (subtitle.isNullOrBlank()) title else "$title - $subtitle"
            val pageUrl = "${base(ctx)}/manga/$slug/$chapterSlug" +
                (chapterId?.let { "#pulsar-chapter-id=$it" } ?: "")
            ChapterRef(
                url = pageUrl,
                name = name.ifBlank { chapterSlug },
                number = numberOf(obj, "chapterNumber"),
                manga = manga,
                nativeId = chapterId,
                uploadedAt = parseDateMs(string(obj, "releaseDate")),
            )
        }
        return ChapterPage(items = items, next = null, total = items.size)
    }

    // ============================== Sayfalar ==============================

    /**
     * Bölüm HTML'indeki Next.js payload'ından `chapterImages[]` çıkarılır.
     * İmzalı görselin süresi dolmuşsa (ilk görselde 403) bölüm sayfası yeniden
     * çekilir ve URL'ler path'e göre eşlenir; süre dolmadan çağrıda ek istek yoktur.
     */
    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        val chapterUrl = absolute(ctx, chapter.url)
            ?: throw ParseFailure(id, "pages", "geçersiz URL: ${chapter.url}")
        val html = getText(ctx, chapterUrl, "pages")
        val chapterId = chapterIdFrom(chapterUrl, html)
        var images = extractChapterImages(ctx, html, chapterId)
        if (images.isEmpty()) {
            throw ParseFailure(id, "pages", "chapterImages yok: $chapterUrl")
        }
        images = resignIfExpired(ctx, chapterUrl, images, chapterId)

        return images.mapIndexed { index, url ->
            PageRef(
                index = index,
                url = url,
                decode = ImageDecode.NONE,
                referer = chapterUrl.substringBefore('#'),
            )
        }
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers + buildMap {
            put("Referer", (page.referer ?: ctx.baseUrl).substringBefore('#'))
        },
        decode = page.decode,
        expectedMime = null,
    )

    // ============================== Sayfa çıkarma / yeniden imzalama ==============================

    /**
     * Next.js payload iki biçimde gelebilir: `__NEXT_DATA__` düz JSON'u veya
     * `self.__next_f.push([1,"..."])` flight parçaları. Düz adayda marker doğrudan,
     * flight adayında `\"chapterImages\"` çözüldükten sonra bulunur.
     */
    private fun extractChapterImages(
        ctx: EngineContext,
        html: String,
        chapterId: String?,
    ): List<String> {
        // Yeni sayfalarda `chapterImages` boş gelir; gerçek liste `_scPayload`
        // şifreli bloğundadır (salt + SHA-256 akışı, okuyucu JS'iyle aynı).
        decryptScPayload(ctx, html, chapterId).takeIf { it.isNotEmpty() }?.let { return it }

        val candidates = LinkedHashSet<String>(3)
        candidates.add(html)
        candidates.add(decodeFlight(html))
        candidates.add(html.replace("&quot;", "\"").replace("&#34;", "\""))
        // Çift kaçışlı (payload içinde stringify edilmiş) flight parçaları için kaba çözüm.
        candidates.add(
            html.replace(Regex("\\\\+\""), "\"")
                .replace(Regex("\\\\+/"), "/"),
        )

        for (text in candidates) {
            for (arrayText in findJsonArrays(text, CHAPTER_IMAGES_MARKER)) {
                val array = runCatching {
                    json.parseToJsonElement(arrayText) as? JsonArray
                }.getOrNull() ?: continue
                val urls = array.mapNotNull { element -> imageUrl(ctx, element) }
                if (urls.isNotEmpty()) return urls
            }
        }
        return emptyList()
    }

    /**
     * `_scPayload` çözümü. HTML'de `"_scPayload":"$40"` bir flight satırına
     * işaret eder; satır `40:T<hex>,<base64url>` biçimindedir. Anahtar
     * `SHA-256("<salt>:<sürüm>:<bölüm _id>")`; şifre metni 8 bayt önek +
     * 8 bayt doğrulama + XOR(SHA-256(anahtar|önek|sayaç)) ile açılır.
     */
    private fun decryptScPayload(
        ctx: EngineContext,
        html: String,
        chapterId: String?,
    ): List<String> {
        val id = chapterId ?: return emptyList()
        // Ayni sayfada birden fazla `_scPayload` olabilir; her isareti sirayla
        // dene, ilk gecerli cozumu kullan.
        var from = 0
        while (true) {
            val marker = html.indexOf("_scPayload", from)
            if (marker < 0) return emptyList()
            from = marker + 1
            val tail = html.substring(marker)
            val dollar = tail.indexOf('$')
            if (dollar < 0) continue
            val ref = tail.substring(dollar + 1).takeWhile { it.isLetterOrDigit() }
            if (ref.isEmpty()) continue

            val version = tail.substringAfter("_scV", "")
                .dropWhile { !it.isDigit() }
                .takeWhile { it.isDigit() }
                .toIntOrNull() ?: 1
            val chunk = Regex(Regex.escape(ref) + """:T[0-9a-f]+,([A-Za-z0-9_-]+)""")
                .find(html)
                ?.groupValues
                ?.get(1)
                ?: continue

            // URL-safe alfabeyi okio cozer (java.util.Base64 API 26+; minSdk 21).
            val bytes = chunk.decodeBase64()?.toByteArray() ?: continue
            if (bytes.size < 17) continue

            val key = MessageDigest.getInstance("SHA-256")
                .digest("$SC_SALT:$version:$id".toByteArray(StandardCharsets.UTF_8))
            val prefix = bytes.copyOfRange(0, 8)
            val cipher = bytes.copyOfRange(16, bytes.size)
            val plain = ByteArray(cipher.size)
            var offset = 0
            while (offset < cipher.size) {
                val block = offset / 32
                val digest = MessageDigest.getInstance("SHA-256").apply {
                    update(key)
                    update(prefix)
                    update(
                        byteArrayOf(
                            (block ushr 24).toByte(),
                            (block ushr 16).toByte(),
                            (block ushr 8).toByte(),
                            block.toByte(),
                        ),
                    )
                }.digest()
                val count = minOf(32, cipher.size - offset)
                for (i in 0 until count) {
                    plain[offset + i] = (cipher[offset + i].toInt() xor digest[i].toInt()).toByte()
                }
                offset += 32
            }

            // Cozulen metnin sonunda JSON dizisine ait olmayan bir dolgu bayti
            // geliyor (255: 0x77, 254: 0xEF olculdu); ilk kose parantez ciftiyle
            // sinirla, kalan baytlari ayristiriciya verme.
            val text = String(plain, StandardCharsets.UTF_8)
            val bracket = text.indexOf('[')
            if (bracket < 0) continue
            val closing = matchingBracket(text, bracket)
            if (closing <= bracket) continue
            val array = runCatching {
                json.parseToJsonElement(text.substring(bracket, closing + 1)) as? JsonArray
            }.getOrNull() ?: continue
            val urls = array.mapNotNull { element -> imageUrl(ctx, element) }
            if (urls.isNotEmpty()) return urls
        }
    }

    /** Bölüm kimliği: URL fragment'ı (chapters() yazar) ya da HTML'deki nesne. */
    private fun chapterIdFrom(chapterUrl: String, html: String): String? {
        val fragment = chapterUrl.substringAfter('#', "")
        val fromUrl = fragment.substringAfter("pulsar-chapter-id=", "")
            .substringBefore('&')
            .trim()
            .takeIf { it.isNotEmpty() }
        if (fromUrl != null) return fromUrl

        val unescaped = html.replace("\\\"", "\"")
        return Regex("\"_id\":\"([a-f0-9]{24})\",\"title\":\"[^\"]*\",\"chapterNumber\"")
            .find(unescaped)
            ?.groupValues
            ?.get(1)
    }

    private fun imageUrl(ctx: EngineContext, element: JsonElement): String? {
        val raw = when (element) {
            is JsonPrimitive -> element.contentOrNull
            is JsonObject -> string(element, "url") ?: string(element, "src")
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return absolute(ctx, raw)
    }

    private fun decodeFlight(raw: String): String = raw
        .replace("\\\"", "\"")
        .replace("\\/", "/")

    /** `marker` sonrasındaki dengeli `[...]` bloklarını (en fazla 8) döndürür. */
    private fun findJsonArrays(text: String, marker: String): List<String> {
        val out = ArrayList<String>(2)
        var from = 0
        while (out.size < 8) {
            val markerIndex = text.indexOf(marker, from)
            if (markerIndex < 0) break
            var i = markerIndex + marker.length
            val limit = minOf(text.length, i + 96)
            while (i < limit && text[i] != '[' && text[i] != '}' && text[i] != ']') i++
            if (i < text.length && text[i] == '[') {
                val end = matchingBracket(text, i)
                if (end > i) out.add(text.substring(i, end + 1))
            }
            from = markerIndex + marker.length
        }
        return out
    }

    private fun matchingBracket(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    /**
     * Yalnız imza işareti taşıyan URL'de ilk görseli `Range: bytes=0-0` ile yoklar.
     * 403 gelirse bölüm sayfası no-cache ile yeniden çekilir; yeni URL'ler path'e
     * göre eşlenir. Ağ hatası veya boş sonuç eski listeyi korur (okuma düşmez).
     */
    private suspend fun resignIfExpired(
        ctx: EngineContext,
        chapterUrl: String,
        images: List<String>,
        chapterId: String?,
    ): List<String> {
        val first = images.firstOrNull() ?: return images
        if (!looksSigned(first)) return images

        val probe = try {
            ctx.http.get(
                first,
                mapOf("Referer" to chapterUrl.substringBefore('#'), "Range" to "bytes=0-0"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return images
        }
        if (probe.status != 403) return images

        val refreshedHtml = try {
            ctx.http.get(
                chapterUrl,
                mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache"),
            ).body
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return images
        }
        val refreshed = extractChapterImages(ctx, refreshedHtml, chapterId)
        if (refreshed.isEmpty()) return images
        val byPath = refreshed.associateBy { pathOf(it) }
        return images.map { byPath[pathOf(it)] ?: it }
    }

    private fun looksSigned(url: String): Boolean {
        val query = try {
            URI(url).rawQuery
        } catch (e: Exception) {
            null
        } ?: return false
        val lower = query.lowercase()
        return SIGNATURE_MARKERS.any { lower.contains(it) }
    }

    private fun pathOf(url: String): String = try {
        URI(url).rawPath ?: url
    } catch (e: Exception) {
        url
    }

    // ============================== JSON yardımcıları ==============================

    private suspend fun fetchCatalogue(ctx: EngineContext, step: String): List<ApiManga> {
        val url = "${base(ctx)}/api/manga?limit=$LIST_LIMIT"
        val root = getJson(ctx, url, step)
        val array = root as? JsonArray ?: throw ParseFailure(id, step, "JSON dizisi bekleniyordu")
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = string(obj, "slug") ?: return@mapNotNull null
            val title = string(obj, "title") ?: return@mapNotNull null
            val genres = (obj["genres"] as? JsonArray).orEmpty().mapNotNull { element ->
                when (element) {
                    is JsonObject -> string(element, "name")
                    is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    else -> null
                }
            }
            ApiManga(
                id = string(obj, "_id"),
                slug = slug,
                title = title,
                cover = string(obj, "coverImage"),
                type = string(obj, "type"),
                status = string(obj, "status"),
                genres = genres,
                rating = doubleValue(obj, "bayesianRating") ?: doubleValue(obj, "ratingAverage"),
                createdAt = string(obj, "createdAt"),
            )
        }
    }

    private fun ApiManga.toSummary(ctx: EngineContext): MangaSummary = MangaSummary(
        url = mangaUrl(ctx, slug),
        title = title,
        coverUrl = cover?.let { absolute(ctx, it) },
    )

    private suspend fun getJson(ctx: EngineContext, url: String, step: String): JsonElement {
        val body = getText(ctx, url, step, XHR_HEADERS)
        return try {
            json.parseToJsonElement(body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, step, "JSON bekleniyordu: ${e.message}", e)
        }
    }

    private suspend fun getJsonObject(ctx: EngineContext, url: String, step: String): JsonObject =
        getJson(ctx, url, step) as? JsonObject
            ?: throw ParseFailure(id, step, "JSON nesnesi bekleniyordu")

    private fun string(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun names(element: JsonElement?): String? {
        val array = element as? JsonArray ?: return null
        val values = array.mapNotNull { item ->
            (item as? JsonObject)?.let { string(it, "name") }
        }
        return values.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun strings(element: JsonElement?): List<String> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { item ->
            (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun numberOf(obj: JsonObject, key: String): Double? {
        val primitive = obj[key] as? JsonPrimitive ?: return null
        return primitive.doubleOrNull
            ?: primitive.contentOrNull?.replace(',', '.')?.toDoubleOrNull()
    }

    private fun doubleValue(obj: JsonObject, key: String): Double? = numberOf(obj, key)

    // ============================== Genel yardımcılar ==============================

    private fun base(ctx: EngineContext): String = ctx.baseUrl.trimEnd('/')

    private fun mangaUrl(ctx: EngineContext, slug: String): String = "${base(ctx)}/manga/$slug"

    private fun mangaRef(ctx: EngineContext, slug: String): MangaRef =
        MangaRef(url = mangaUrl(ctx, slug), nativeId = slug)

    /**
     * `MangaRef.url` `/manga/<slug>` veya doğrudan slug olabilir; ikisini de çözer.
     * Bölüm URL'si verilirse `/manga/<slug>/<chapter>` içindeki slug alınır.
     */
    private fun slugOf(ctx: EngineContext, raw: String): String? {
        val value = absolute(ctx, raw) ?: return null
        val path = try {
            URI(value).path
        } catch (e: Exception) {
            null
        } ?: return null
        val segments = path.split('/').filter { it.isNotBlank() }
        val index = segments.indexOf("manga")
        return when {
            index >= 0 && index + 1 < segments.size -> segments[index + 1]
            segments.isNotEmpty() -> segments.last()
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun statusOf(raw: String?): PublicationStatus = when (raw?.trim()?.lowercase()) {
        "ongoing", "current" -> PublicationStatus.ONGOING
        "completed" -> PublicationStatus.COMPLETED
        "hiatus" -> PublicationStatus.HIATUS
        "cancelled", "canceled" -> PublicationStatus.CANCELLED
        else -> PublicationStatus.UNKNOWN
    }

    private fun parseDateMs(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        parseOrNull { Instant.parse(value).toEpochMilli() }?.let { return it }
        parseOrNull { OffsetDateTime.parse(value).toInstant().toEpochMilli() }?.let { return it }
        parseOrNull {
            LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }?.let { return it }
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
                URI(base(ctx) + "/").resolve(value).toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val root = base(ctx)
            if (value.startsWith("//")) "https:$value" else "$root/${value.trimStart('/')}"
        }
    }

    private suspend fun getText(
        ctx: EngineContext,
        url: String,
        step: String,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val response = ctx.http.get(url, headers)
        ensureOk(response, step)
        return response.body
    }

    /**
     * 403/503 Cloudflare olarak işaretlenir; runtime WebView çözücüsüne gider.
     * Hard block da aynı yola düşer, runtime gövdeyi kendi ayıklar.
     */
    private fun ensureOk(response: HttpResponse, step: String) {
        if (response.ok) return
        when (response.status) {
            404 -> throw NotFound(id, response.url)
            403, 503 -> throw Blocked(id, response.status, BlockKind.CLOUDFLARE)
            429 -> throw RateLimited(id, RATE_LIMIT_RETRY_MS)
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

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private data class ApiManga(
        val id: String?,
        val slug: String,
        val title: String,
        val cover: String?,
        val type: String?,
        val status: String?,
        val genres: List<String>,
        val rating: Double?,
        val createdAt: String?,
    )

    private companion object {
        const val LIST_LIMIT = 50
        const val RATE_LIMIT_RETRY_MS = 30_000L

        const val FILTER_SORT = "sort"
        const val FILTER_TYPE = "type"
        const val FILTER_STATUS = "status"
        const val FILTER_GENRE_MODE = "genre_mode"
        const val FILTER_GENRES = "genres"
        val TYPE_VALUES = setOf("manga", "manhwa", "manhua", "webtoon")
        val STATUS_VALUES = setOf("ongoing", "current", "completed", "hiatus", "cancelled")
        val SORT_VALUES = setOf("newest", "rating", "oldest", "az", "za")

        /** Okuyucu JS'indeki `NEXT_PUBLIC_SC_PAYLOAD_SALT` varsayılanı. */
        const val SC_SALT = "hs_anti_scrape_v1_2026_salt_default"

        const val LATEST_CARD_SELECTOR = ".latest-poster:has(h3)"
        const val LATEST_CARD_FALLBACK = ".latest-poster"

        /** Flight gövdesinde marker kaçışlı gelir; düz JSON'da olduğu gibi. */
        const val CHAPTER_IMAGES_MARKER = "\"chapterImages\""

        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        val XHR_HEADERS = mapOf(
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest",
        )

        val COVER_URL_REGEX = Regex("""url\(["']?([^"')]+)""")

        /**
         * İmza anahtarları canlı doğrulanmadı (CF). Upstream "signed for a few hours"
         * der; süre dolunca 403 ve bölüm sayfası yeniden çekilir.
         */
        val SIGNATURE_MARKERS = listOf(
            "expires",
            "signature",
            "x-amz-",
            "token",
            "sig=",
        )
    }
}
