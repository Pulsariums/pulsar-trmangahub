package tr.pulsar.v3.engines.mangathemesia

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import tr.pulsar.v3.core.filterSearchRelevant
import java.net.URI
import java.net.URLEncoder
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Locale

/**
 * MangaThemesia ailesi motoru (`engine:mangathemesia`).
 *
 * Kaynak davranışı: yerel Keiyoushi klonu `lib-multisrc/mangathemesia/MangaThemesia.kt`
 * (libVersion 1.6, 628 satır) ve `.work/v3/team/15/report.md`.
 * Sözleşme: v3/docs/ENGINE-CONTRACT.md (SourceEngine v1).
 * Yapı örneği: `engines/initmanga/InitMangaEngine.kt`.
 *
 * Akış özeti:
 * - Liste ve arama **aynı** uçtan okunur: `GET {baseUrl}{mangaUrlDirectory}?title=&page=&...`.
 *   Popüler = `order=popular`, güncel = `order=update`; katalog = sıralama parametresiz.
 *   Proje filtresi seçilirse ilk yol segmenti `/project` olur (parametre değil).
 * - Görüntülenme sayacı `POST {baseUrl}/wp-admin/admin-ajax.php` (`action=dynamic_view_ajax`,
 *   `post_id=<id>`). Bu bir **yazma yan etkisidir**; varsayılan kapalıdır, `sendViewCount=true`
 *   parametresiyle açılır (motor testte kendiliğinden POST atmaz).
 * - Detay/bölüm/okuyucu normal HTML GET'tir; ek API yoktur.
 * - Okuyucu: `div#readerarea img`, boşsa base64 `data:text/javascript` script'ine gömülü
 *   `ts_reader.run({... images|imageUrls ...})` JSON'u çözülür.
 * - Lazy görsel özniteliği sırası: `data-lazy-src` → `data-src` → `data-cfsrc` → `src`.
 *
 * Durum: motor durumsuzdur (alan olarak cache/mutable yok, sözleşme §2 kural 3); `baseUrl`
 * tutulmaz, her çağrıda `ctx.baseUrl` kullanılır; duvar saati okunmaz.
 */
class MangaThemesiaEngine(
    private val config: MangaThemesiaConfig = MangaThemesiaConfig(),
) : SourceEngine {

    override val id: String = "mangathemesia"

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST, ListKind.CATALOG),
        search = true,
        // supportsFilterFetching = true; tür listesi liste sayfasından gelir.
        filters = FilterLevel.REMOTE,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        // 15 sitenin hiçbirinde görsel interceptor'ı / zorunlu referer yok (rapor §4).
        images = ImageHandling(referer = false, decode = setOf(ImageDecode.NONE)),
        auth = AuthKind.NONE,
        cloudflare = false,
        mirrors = false,
        challenge = ChallengePolicy.NONE,
        // koreliscans `span[data-mrh-locked]`, summertoon paywall: kilit bir sonuçtur.
        lockedChapters = true,
        // TODO(sözleşme): MangaDetails DTO'sunda `related` alanı yok (ENGINE-CONTRACT §2.2);
        // alan eklenene kadar bayrak false (InitMangaEngine ile aynı kısıt).
        related = false,
        random = true,
    )

    override val paging: PagingPlan = PagingPlan(
        popular = PagingMode.PAGE,
        latest = PagingMode.PAGE,
        catalog = PagingMode.PAGE,
        search = PagingMode.PAGE,
        chapters = PagingMode.PAGE,
    )

    // ts_reader JSON'u tek tırnak / kaçış varyantlarıyla gelebilir; isLenient toleransı.
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ------------------------------------------------------------------ listeler

    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage {
        val n = pageNumber(page)
        val sortOpts = parseFilterOpts(fparam(ctx, "filters.sortOptions")).map { it.value }
        val order = when (kind) {
            ListKind.POPULAR ->
                sortOpts.firstOrNull { it.equals("popular", ignoreCase = true) } ?: config.popularOrder
            ListKind.LATEST ->
                sortOpts.firstOrNull { it.equals("latest", ignoreCase = true) || it.equals("update", ignoreCase = true) }
                    ?: config.latestOrder
            ListKind.CATALOG -> ""
        }
        return fetchList(ctx, n, text = "", filters = emptyMap(), orderOverride = order, step = STEP_LIST)
    }

    // ------------------------------------------------------------------ arama

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val n = pageNumber(page)
        val mode = filterMode(ctx)
        val filtersActive = query.filters.any { (_, values) -> values.any { it.isNotBlank() } }
        // Kullanıcı filtre seçtiyse searchApiUrl/searchPath tanımlı olsa bile API/searchPath
        // yerine filtreli HTML liste yolu kullanılır; filtre yoksa eski davranış korunur.
        if (filtersActive && mode != "api" && mode != "none") {
            if (mode != null && query.text.isBlank()) {
                val filteredUrl = filteredListUrl(ctx, mode, query.filters, n)
                if (filteredUrl != null) {
                    val doc = fetchDocument(ctx, filteredUrl, STEP_SEARCH)
                    val searchCardSelector = param(ctx, "searchCardSelector", "search_card_selector")
                    return parseList(ctx, doc, n, STEP_SEARCH, searchCardSelector, allowNext = true)
                }
            }
            // Metin + filtre (veya modsuz kaynak): searchUrl Yomiko alan adlarını ve
            // searchQueryParam/title ile sayfalamayı kurar.
            return fetchList(ctx, n, query.text, query.filters, orderOverride = null, step = STEP_SEARCH)
        }
        // JSON API modu: tema canlı aramayı HTML yerine AJAX/JSON uçtan veriyorsa.
        val apiTemplate = param(ctx, "searchApiUrl", "search_api_url")
        if (apiTemplate != null) return searchFromApi(ctx, query, n, apiTemplate)
        // Site aramayı tema yolunun dışında yapıyorsa `searchPath` ile ezilir
        // (ör. Yomiko olmayan temada kök `?s=`). `{query}` ve `{page}` destekler.
        val searchPath = param(ctx, "searchPath", "search_path")
        if (searchPath != null) {
            val hasPageToken = searchPath.contains("{page}")
            if (n > 1 && !hasPageToken) return MangaPage(items = emptyList(), next = null)
            var path = searchPath.replace("{query}", urlEncode(query.text.trim()))
            if (hasPageToken) path = path.replace("{page}", n.toString())
            val url = if (path.startsWith("http://") || path.startsWith("https://")) {
                path
            } else {
                ctx.baseUrl.trimEnd('/') + "/" + path.trimStart('/')
            }
            val doc = fetchDocument(ctx, url, STEP_SEARCH)
            val searchCardSelector = param(ctx, "searchCardSelector", "search_card_selector")
            return parseList(
                ctx, doc, n, STEP_SEARCH, searchCardSelector,
                allowNext = hasPageToken, query = query.text,
            )
        }
        // Arama, ayrı bir uç kullanmaz: liste URL'i + filtre parametreleri (rapor §4).
        return fetchList(ctx, n, query.text, query.filters, orderOverride = null, step = STEP_SEARCH)
    }

    /**
     * Aramayı JSON API'sinden okur. `searchApiUrl` şablonundaki `{query}` ve `{page}`
     * yer tutucuları doldurulur; `searchApiMethod=POST` ise gövde `searchApiBody`
     * şablonundan üretilir. Dizi yolu `searchApiItems` (varsayılan `results`, `.` kök
     * dizi), alanlar `searchApiTitleField` / `searchApiUrlField` / `searchApiCoverField`
     * ile belirtilir; göreli değerler `searchApiUrlPrefix` / `searchApiCoverPrefix` ile
     * birleştirilir.
     */
    private suspend fun searchFromApi(
        ctx: EngineContext,
        query: SearchQuery,
        requested: Int,
        template: String,
    ): MangaPage {
        val hasPageToken = template.contains("{page}")
        if (requested > 1 && !hasPageToken) return MangaPage(items = emptyList(), next = null)
        val encoded = urlEncode(query.text.trim())
        var url = template.replace("{query}", encoded)
        if (hasPageToken) url = url.replace("{page}", requested.toString())
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = ctx.baseUrl.trimEnd('/') + "/" + url.trimStart('/')
        }
        val method = param(ctx, "searchApiMethod", "search_api_method")?.uppercase(Locale.ROOT) ?: "GET"
        val response = if (method == "POST") {
            val bodyTemplate = param(ctx, "searchApiBody", "search_api_body").orEmpty()
            val body = bodyTemplate
                .replace("{query}", encoded)
                .replace("{page}", requested.toString())
            ctx.http.post(
                url,
                body,
                mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                    "X-Requested-With" to "XMLHttpRequest",
                ),
            )
        } else {
            ctx.http.get(url, emptyMap())
        }
        requireSuccess(response.status, url, STEP_SEARCH)
        val root = try {
            json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw ParseFailure(id, STEP_SEARCH, "API JSON çözülemedi: $url")
        }
        val itemsPath = param(ctx, "searchApiItems", "search_api_items") ?: "results"
        val array = jsonValueAt(root, itemsPath) as? JsonArray
            ?: throw ParseFailure(id, STEP_SEARCH, "API yolunda dizi yok: $itemsPath")
        val titleField = param(ctx, "searchApiTitleField", "search_api_title_field") ?: "title"
        val urlField = param(ctx, "searchApiUrlField", "search_api_url_field") ?: "url"
        val coverField = param(ctx, "searchApiCoverField", "search_api_cover_field") ?: "cover_url"
        val urlPrefix = param(ctx, "searchApiUrlPrefix", "search_api_url_prefix").orEmpty()
        val coverPrefix = param(ctx, "searchApiCoverPrefix", "search_api_cover_prefix").orEmpty()
        val items = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val title = jsonStringAt(obj, titleField)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val rawUrl = jsonStringAt(obj, urlField)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val itemUrl = absolute(ctx.baseUrl, joinPrefix(urlPrefix, rawUrl))
                ?: return@mapNotNull null
            val cover = jsonStringAt(obj, coverField)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { absolute(ctx.baseUrl, joinPrefix(coverPrefix, it)) }
            MangaSummary(url = itemUrl, title = title, coverUrl = cover)
        }.distinctBy { it.url }
        return MangaPage(
            items = items,
            next = if (hasPageToken) PageKey.Number(requested + 1) else null,
        )
    }

    /** `a.b.0.c` yolunu JSON ağacında gezer; sayısal segment dizide indekstir. */
    private fun jsonValueAt(root: JsonElement, path: String): JsonElement? {
        if (path.isBlank() || path == ".") return root
        var current: JsonElement = root
        for (segment in path.split('.')) {
            current = when (current) {
                is JsonObject -> current[segment] ?: return null
                is JsonArray -> current.getOrNull(segment.toIntOrNull() ?: return null) ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun jsonStringAt(root: JsonElement, path: String): String? =
        (jsonValueAt(root, path) as? JsonPrimitive)?.contentOrNull

    private fun joinPrefix(prefix: String, value: String): String {
        if (prefix.isBlank()) return value
        if (value.startsWith("http://") || value.startsWith("https://") ||
            value.startsWith("data:") || value.startsWith("//")
        ) {
            return value
        }
        return prefix.trimEnd('/') + "/" + value.trimStart('/')
    }

    private suspend fun fetchList(
        ctx: EngineContext,
        page: Int,
        text: String,
        filters: Map<String, Set<String>>,
        orderOverride: String?,
        step: String,
    ): MangaPage {
        val url = searchUrl(ctx, page, text, filters, orderOverride)
        val doc = fetchDocument(ctx, url, step)
        return parseList(ctx, doc, page, step, query = text.takeIf { it.isNotBlank() })
    }

    private fun searchUrl(
        ctx: EngineContext,
        page: Int,
        text: String,
        filters: Map<String, Set<String>>,
        orderOverride: String?,
    ): String {
        val project = hasProjectPage(ctx) && isProjectSelected(filters)
        val mode = filterMode(ctx)
        val useParams = mode != null && mode != "none"
        // Proje filtresi path segmentidir; actionPath varsa bile proje yolu kazanır.
        val actionPath = if (useParams && !project) fparam(ctx, "filters.actionPath") else null
        val path = if (project) {
            projectPage(ctx).trim('/')
        } else {
            mangaDir(ctx).trim('/')
        }
        var root = if (!actionPath.isNullOrBlank()) {
            if (actionPath.startsWith("http://") || actionPath.startsWith("https://")) {
                actionPath
            } else {
                ctx.baseUrl.trimEnd('/') + "/" + actionPath.trimStart('/')
            }
        } else {
            ctx.baseUrl.trimEnd('/') + "/" + path + "/"
        }

        val params = ArrayList<Pair<String, String>>()
        // Veri odaklı filtre modunda Yomiko sabit dönüşümü uygulanmaz; params adları geçerlidir.
        val yomikoHost = isYomiko(ctx)
        val yomiko = !useParams && yomikoHost

        // Pretty-permalink sayfalama (ör. amangaplanet `/manga/page/2/`). Param varsa
        // 2+ sayfalarda yol şablonu kullanılır; `page` sorgu parametresi eklenmez.
        val paginationPath = if (yomiko) null else param(ctx, "paginationPath", "pagination_path")
        val pathPage = page > 1 && !paginationPath.isNullOrBlank()
        if (pathPage) {
            root += paginationPath!!.trimStart('/').replace("{page}", page.toString())
        }

        // Yomiko teması (gafeland): sorgu `q`, sayfa `pg`, sıralama `orderby`.
        val searchQueryParam = fparam(ctx, "filters.searchQueryParam")
        val searchAtRoot = useParams && yomikoHost && text.isNotBlank() && searchQueryParam != null
        val effectiveRoot = if (searchAtRoot) ctx.baseUrl.trimEnd('/') + "/" else root
        if (text.isNotBlank()) {
            val textParam = searchQueryParam ?: if (yomikoHost) "q" else "title"
            params += textParam to text.trim()
        }
        if (!pathPage) params += (if (yomiko) "pg" else "page") to page.toString()

        if (useParams) {
            val statusParam = fparam(ctx, "filters.statusParam") ?: "status"
            val typeParam = fparam(ctx, "filters.typeParam") ?: "type"
            val orderParam = fparam(ctx, "filters.sortParam") ?: "order"
            val genreParam = fparam(ctx, "filters.genreParam") ?: "genre[]"
            val multi = fparam(ctx, "filters.genreMulti")?.lowercase(Locale.ROOT) ?: "repeat"
            firstFilter(filters, FILTER_STATUS)?.let { params += statusParam to it }
            firstFilter(filters, FILTER_TYPE)?.let { params += typeParam to it }
            val order = orderOverride?.takeIf { it.isNotBlank() }
                ?: firstFilter(filters, FILTER_ORDER).orEmpty()
            if (order.isNotBlank()) params += orderParam to order
            val genreValues = filters[FILTER_GENRES].orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            when (multi) {
                "comma" -> if (genreValues.isNotEmpty()) params += genreParam to genreValues.joinToString(",")
                "single" -> genreValues.firstOrNull()?.let { params += genreParam to it }
                else -> genreValues.forEach { params += genreParam to it }
            }
            firstFilter(filters, FILTER_AUTHOR)?.let { params += "author" to it }
            firstFilter(filters, FILTER_YEAR)?.let { params += "yearx" to it }
        } else if (yomiko) {
            // Tema değerleri Türkçe etiketlerdir; tür `format`, tür listesi tekil `genre`.
            if (project) {
                // Yomiko'da proje sayfası yok; filtre yok sayılır (parametre eklenmez).
            }
            firstFilter(filters, FILTER_STATUS)?.let { params += "status" to it }
            firstFilter(filters, FILTER_TYPE)?.let { params += "format" to it }
            val order = orderOverride?.takeIf { it.isNotBlank() }
                ?: firstFilter(filters, FILTER_ORDER).orEmpty()
            if (order.isNotBlank()) params += "orderby" to yomikoOrder(order)
            firstFilter(filters, FILTER_GENRES)?.let { params += "genre" to it }
        } else {
            firstFilter(filters, FILTER_STATUS)?.let { params += "status" to it }
            firstFilter(filters, FILTER_TYPE)?.let { params += "type" to it }

            val order = orderOverride?.takeIf { it.isNotBlank() }
                ?: firstFilter(filters, FILTER_ORDER).orEmpty()
            if (order.isNotBlank()) params += "order" to order

            // Tür üç durumludur: hariç tutulan değer `-<value>` önekini taşır (URL semantiği).
            filters[FILTER_GENRES]?.forEach { value ->
                val trimmed = value.trim()
                if (trimmed.isEmpty()) return@forEach
                params += "genre[]" to trimmed
            }

            firstFilter(filters, FILTER_AUTHOR)?.let { params += "author" to it }
            firstFilter(filters, FILTER_YEAR)?.let { params += "yearx" to it }
        }

        if (params.isEmpty()) return effectiveRoot
        return effectiveRoot + "?" + params.joinToString("&") { (k, v) -> urlEncode(k) + "=" + urlEncode(v) }
    }

    private fun parseList(
        ctx: EngineContext,
        doc: Document,
        page: Int,
        step: String,
        cardSelector: String? = null,
        allowNext: Boolean = true,
        query: String? = null,
    ): MangaPage {
        val cards = doc.select(cardSelector ?: CARD_SELECTOR)
        if (cards.isEmpty()) {
            // Son sayfa 200 + boş liste dönebilir -> akış sonu (rapor §2 sayfalama).
            // Arama sonucu boş olabilir: olmayan başlık "no cards" hatası değil, boş sonuçtur.
            if (page > 1 || step == STEP_SEARCH) return MangaPage(items = emptyList(), next = null)
            throw ParseFailure(id, step, "no cards: ${doc.location()}")
        }

        val seen = HashSet<String>()
        val items = ArrayList<MangaSummary>(cards.size)
        val exclude = param(ctx, "itemExcludeSelector", "item_exclude_selector")
        val titleExclude = param(ctx, "itemExcludeTitlePattern", "item_exclude_title_pattern")
            ?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        for (card in cards) {
            // Roman/novel kartları manga sayfa listesine girmesin; bölüm
            // sayfasında görsel yerine metin olur ve okuyucu 0 sayfa gösterir.
            if (!exclude.isNullOrBlank() && card.selectFirst(exclude) != null) continue
            val link = card.selectFirst("a[href]") ?: continue
            val url = absolute(ctx.baseUrl, link.attr("href")) ?: continue
            if (!seen.add(url)) continue

            val title = link.attr("title").trim()
                .ifBlank { card.selectFirst("h2, h3")?.text()?.trim().orEmpty() }
                .ifBlank { link.text().trim() }
                .ifBlank { card.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            if (title.isEmpty()) continue
            if (titleExclude != null && titleExclude.containsMatchIn(title)) continue

            items += MangaSummary(
                url = url,
                title = title,
                coverUrl = listCover(card)?.let { absolute(ctx.baseUrl, it) },
            )
        }
        // Site çok kelimeli sorguda alakasız kartlar döndürebiliyor (WordPress arama
        // yedeği). Ortak politika: sorgu tokenlarından (>=3 harf) en az biri başlıkta
        // geçmeyen kartlar atılır; hiçbiri geçmiyorsa sonuç boştur, parse hatası değildir.
        if (step == STEP_SEARCH && !query.isNullOrBlank()) {
            val filtered = filterSearchRelevant(items, query)
            items.clear()
            items.addAll(filtered)
        }
        if (items.isEmpty()) {
            if (page > 1 || step == STEP_SEARCH) return MangaPage(items = emptyList(), next = null)
            throw ParseFailure(id, step, "all cards filtered")
        }

        val next = if (allowNext && hasNextPage(doc)) PageKey.Number(page + 1) else null
        return MangaPage(items = items, next = next)
    }

    /**
     * `div.pagination .next, div.hpage .r` var mı? Upstream yalnız varlığa bakıyor; biz
     * son sayfadaki pasif `<span class="next">` yanlış pozitifini elemek için bağlantı arıyoruz.
     */
    private fun hasNextPage(doc: Document): Boolean {
        // lagoonscans `nav.pg`: son sayfada da önceki sayfa bağlantıları kalır. Mevcut
        // sayfa `<b>` içinde; `next` sınıfı ya da mevcut sayfadan büyük numaralı bir
        // bağlantı yoksa sonraki sayfa yoktur.
        doc.selectFirst("nav.pg")?.let { nav ->
            val anchors = nav.select("a[href]")
            if (anchors.isNotEmpty()) {
                val current = nav.selectFirst("b")?.text()?.trim()?.toIntOrNull()
                if (current == null) return true
                return anchors.any { a ->
                    val number = a.text().trim().toIntOrNull()
                    a.hasClass("next") || (number != null && number > current)
                }
            }
        }
        val marker = doc.selectFirst(NEXT_PAGE_SELECTOR) ?: return false
        val href = marker.attr("href").trim()
        if (href.isNotEmpty()) return true
        val childHref = marker.selectFirst("a[href]")?.attr("href")?.trim().orEmpty()
        return childHref.isNotEmpty()
    }

    // ------------------------------------------------------------------ filtreler

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val paramGenreOpts = parseFilterOpts(fparam(ctx, "filters.genreOptions"))
            .map { FilterOption(it.value, it.label) }
        val paramStatus = parseFilterOpts(fparam(ctx, "filters.statusOptions"))
            .map { FilterOption(it.value, it.label) }
        val paramType = parseFilterOpts(fparam(ctx, "filters.typeOptions"))
            .map { FilterOption(it.value, it.label) }
        val paramSort = parseFilterOpts(fparam(ctx, "filters.sortOptions"))
            .map { FilterOption(it.value, it.label) }
        val hasParamFilters = paramGenreOpts.isNotEmpty() || paramStatus.isNotEmpty() ||
            paramType.isNotEmpty() || paramSort.isNotEmpty() ||
            fparam(ctx, "filters.genreListPath") != null || filterMode(ctx) != null
        if (hasParamFilters) {
            val groups = ArrayList<FilterGroup>()
            val yomikoHost = isYomiko(ctx)
            val linkedGenres = if (paramGenreOpts.isEmpty()) discoverGenres(ctx) else emptyList()
            val needStatusDiscovery = paramStatus.isEmpty()
            val needTypeDiscovery = paramType.isEmpty()
            val needSortDiscovery = paramSort.isEmpty()
            val needRootDoc = needStatusDiscovery || needTypeDiscovery || needSortDiscovery ||
                (paramGenreOpts.isEmpty() && linkedGenres.isEmpty())
            // Eksik grupları listRoot sayfasındaki <select> öğelerinden tamamla; sayfa
            // alınamazsa sessizce atlanır (hata toleranslı).
            val rootDoc = if (needRootDoc) filterRootDocument(ctx) else null
            val genres = when {
                paramGenreOpts.isNotEmpty() -> paramGenreOpts
                linkedGenres.isNotEmpty() -> linkedGenres
                rootDoc != null -> parseGenres(rootDoc)
                else -> emptyList()
            }
            if (genres.isNotEmpty()) {
                groups += FilterGroup(FILTER_GENRES, LABEL_GENRES, FilterType.CHECK, genres)
            }
            val statusOpts = if (paramStatus.isNotEmpty()) {
                paramStatus
            } else if (needStatusDiscovery) {
                parseSelectOptions(rootDoc, listOfNotNull(fparam(ctx, "filters.statusParam"), "status"))
            } else {
                emptyList()
            }
            if (statusOpts.isNotEmpty()) {
                val withAll = if (statusOpts.any { it.value.isEmpty() }) statusOpts
                else listOf(FilterOption("", "Tümü")) + statusOpts
                groups += FilterGroup(FILTER_STATUS, LABEL_STATUS, FilterType.SELECT, withAll)
            }
            val typeOpts = if (paramType.isNotEmpty()) {
                paramType
            } else if (needTypeDiscovery) {
                parseSelectOptions(
                    rootDoc,
                    listOfNotNull(
                        fparam(ctx, "filters.typeParam"),
                        if (yomikoHost) "format" else null,
                        "type",
                    ).distinct(),
                )
            } else {
                emptyList()
            }
            if (typeOpts.isNotEmpty()) {
                val withAll = if (typeOpts.any { it.value.isEmpty() }) typeOpts
                else listOf(FilterOption("", "Tümü")) + typeOpts
                groups += FilterGroup(FILTER_TYPE, LABEL_TYPE, FilterType.SELECT, withAll)
            }
            val sortOpts = if (paramSort.isNotEmpty()) {
                paramSort
            } else if (needSortDiscovery) {
                parseSelectOptions(
                    rootDoc,
                    listOfNotNull(
                        fparam(ctx, "filters.sortParam"),
                        if (yomikoHost) "orderby" else null,
                        "order",
                    ).distinct(),
                )
            } else {
                emptyList()
            }
            if (sortOpts.isNotEmpty()) {
                groups += FilterGroup(FILTER_ORDER, LABEL_ORDER, FilterType.SORT, sortOpts)
            }
            if (hasProjectPage(ctx)) {
                groups += FilterGroup(
                    id = FILTER_PROJECT,
                    name = LABEL_PROJECT,
                    type = FilterType.CHECK,
                    options = listOf(FilterOption(PROJECT_ON, LABEL_PROJECT_ONLY)),
                )
            }
            return FilterSchema(groups)
        }

        val doc = fetchDocument(ctx, listRoot(ctx), STEP_FILTERS)

        val groups = ArrayList<FilterGroup>(6)
        groups += FilterGroup(FILTER_AUTHOR, LABEL_AUTHOR, FilterType.TEXT)
        groups += FilterGroup(FILTER_YEAR, LABEL_YEAR, FilterType.TEXT)
        groups += FilterGroup(
            id = FILTER_STATUS,
            name = LABEL_STATUS,
            type = FilterType.SELECT,
            options = statusOptions(ctx),
        )
        groups += FilterGroup(
            id = FILTER_TYPE,
            name = LABEL_TYPE,
            type = FilterType.SELECT,
            options = statuslessOptions(TYPE_OPTIONS),
        )
        groups += FilterGroup(
            id = FILTER_ORDER,
            name = LABEL_ORDER,
            type = FilterType.SORT,
            options = statuslessOptions(ORDER_OPTIONS),
        )

        val genres = parseGenres(doc)
        if (genres.isNotEmpty()) {
            groups += FilterGroup(FILTER_GENRES, LABEL_GENRES, FilterType.CHECK, genres)
        }
        if (hasProjectPage(ctx)) {
            groups += FilterGroup(
                id = FILTER_PROJECT,
                name = LABEL_PROJECT,
                type = FilterType.CHECK,
                options = listOf(FilterOption(PROJECT_ON, LABEL_PROJECT_ONLY)),
            )
        }
        return FilterSchema(groups)
    }

    // ------------------------------------------------------------------ random

    override suspend fun random(ctx: EngineContext): MangaRef {
        val path = param(ctx, "randomPath", "random_path")
            ?: throw Unsupported(id, "random")
        val mode = param(ctx, "random.mode", "random_mode")?.lowercase(Locale.ROOT) ?: "redirect"
        val url = absolute(ctx.baseUrl, path) ?: throw ParseFailure(id, "random", "geçersiz randomPath: $path")
        return when (mode) {
            "redirect" -> {
                val response = ctx.http.get(url, emptyMap())
                requireSuccess(response.status, url, STEP_RANDOM)
                val finalUrl = response.url.trim().takeIf {
                    it.startsWith("http://") || it.startsWith("https://")
                } ?: url
                MangaRef(url = finalUrl)
            }
            "list-pick" -> {
                val doc = fetchDocument(ctx, url, STEP_RANDOM)
                val cards = doc.select(CARD_SELECTOR)
                val urls = cards.mapNotNull { card ->
                    card.selectFirst("a[href]")?.let { absolute(ctx.baseUrl, it.attr("href")) }
                }.distinct()
                if (urls.isEmpty()) throw ParseFailure(id, "random", "liste kartı yok: $url")
                MangaRef(url = urls[kotlin.random.Random.nextInt(urls.size)])
            }
            else -> throw ParseFailure(id, "random", "bilinmeyen random.mode: $mode")
        }
    }

    private suspend fun discoverGenres(ctx: EngineContext): List<FilterOption> {
        val listPath = fparam(ctx, "filters.genreListPath") ?: return emptyList()
        val pattern = fparam(ctx, "filters.genreUrlPattern") ?: return emptyList()
        if (!pattern.contains("{genre}")) return emptyList()
        val url = absolute(ctx.baseUrl, listPath) ?: return emptyList()
        val doc = try {
            fetchDocument(ctx, url, STEP_FILTERS)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        val selector = fparam(ctx, "filters.genreLinkSelector") ?: "a[href]"
        val prefix = pattern.substringBefore("{genre}")
        val suffix = pattern.substringAfter("{genre}")
        val out = LinkedHashMap<String, String>()
        for (a in doc.select(selector)) {
            val href = absolute(ctx.baseUrl, a.attr("href")) ?: continue
            val path = try { URI(href).path ?: continue } catch (_: Exception) { continue }
            val idx = path.indexOf(prefix)
            if (idx < 0) continue
            val rest = path.substring(idx + prefix.length)
            val end = if (suffix.isNotEmpty()) rest.indexOf(suffix) else rest.length
            if (end <= 0) continue
            val slug = rest.substring(0, end).trim('/')
            if (slug.isEmpty() || slug.contains('/')) continue
            val label = a.text().trim().ifEmpty { slug }
            out.putIfAbsent(slug, label)
        }
        return out.map { (value, label) -> FilterOption(value, label) }
    }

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

    private fun filteredListUrl(
        ctx: EngineContext,
        mode: String,
        filters: Map<String, Set<String>>,
        page: Int,
    ): String? {
        val pairs = ArrayList<Pair<String, String>>()
        val project = hasProjectPage(ctx) && isProjectSelected(filters)
        val genres = filters[FILTER_GENRES].orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        val sortValue = firstFilter(filters, FILTER_ORDER)
            ?: firstFilter(filters, "sort")
        val sortOpt = parseFilterOpts(fparam(ctx, "filters.sortOptions"))
            .firstOrNull { it.value == sortValue }
        val genrePattern = fparam(ctx, "filters.genreUrlPattern")
        val configuredGenreParam = fparam(ctx, "filters.genreParam")
        if (mode == "links" && !project) {
            if (sortOpt?.target != null) {
                return absolute(ctx.baseUrl, sortOpt.target.replace("{page}", page.toString()))
            }
            if (genres.isNotEmpty() && genrePattern != null && genrePattern.contains("{genre}")) {
                return absolute(ctx.baseUrl, genrePattern.replace("{genre}", urlEncode(genres.first())))
            }
        } else if (!project && genres.isNotEmpty() && configuredGenreParam == null &&
            genrePattern != null && genrePattern.contains("{genre}")
        ) {
            val target = absolute(ctx.baseUrl, genrePattern.replace("{genre}", urlEncode(genres.first()))) ?: return null
            return appendQuery(target, pairs, page)
        }
        val genreParam = configuredGenreParam
            ?: if (genres.isNotEmpty()) (if (isYomiko(ctx)) "genre" else "genre[]") else null
        if (genres.isNotEmpty() && genreParam != null) {
            val multi = fparam(ctx, "filters.genreMulti")?.lowercase(Locale.ROOT) ?: "repeat"
            when (multi) {
                "comma" -> pairs += genreParam to genres.joinToString(",")
                "single" -> pairs += genreParam to genres.first()
                else -> genres.forEach { pairs += genreParam to it }
            }
        }
        firstFilter(filters, FILTER_STATUS)?.let {
            pairs += (fparam(ctx, "filters.statusParam") ?: "status") to it
        }
        firstFilter(filters, FILTER_TYPE)?.let {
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
                return appendQuery(absolute(ctx.baseUrl, target) ?: return null, pairs, page)
            } else {
                pairs += (fparam(ctx, "filters.sortParam") ?: "order") to sortValue
            }
        }
        firstFilter(filters, FILTER_AUTHOR)?.let { pairs += "author" to it }
        firstFilter(filters, FILTER_YEAR)?.let { pairs += "yearx" to it }
        val action = if (project) {
            projectPage(ctx).trim('/') + "/"
        } else {
            fparam(ctx, "filters.actionPath")
                ?: fparam(ctx, "filters.listPath")
                ?: (mangaDir(ctx).trim('/') + "/")
        }
        val base = if (action.startsWith("http://") || action.startsWith("https://")) action
        else absolute(ctx.baseUrl, action) ?: return null
        return appendQuery(base, pairs, page)
    }

    private fun appendQuery(base: String, pairs: List<Pair<String, String>>, page: Int): String {
        val all = ArrayList(pairs)
        if (page > 1 && all.none { it.first == "page" }) all += "page" to page.toString()
        if (all.isEmpty()) return base
        val query = all.joinToString("&") { (k, v) -> urlEncode(k) + "=" + urlEncode(v) }
        return base + (if (base.contains("?")) "&" else "?") + query
    }

    /** Bağlantı tabanlı tür listesi yoksa liste sayfasındaki filtre formundan türleri topla. */
    private suspend fun scanPageGenres(ctx: EngineContext): List<FilterOption> {
        val doc = try {
            fetchDocument(ctx, listRoot(ctx), STEP_FILTERS)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        return parseGenres(doc)
    }

    /** Param modunda eksik filtre grupları için liste sayfasını getirir; hata toleranslıdır. */
    private suspend fun filterRootDocument(ctx: EngineContext): Document? = try {
        fetchDocument(ctx, listRoot(ctx), STEP_FILTERS)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Liste sayfasındaki `<select name=...>` öğelerinden seçenekleri okur. Verilen adlar
     * sırayla denenir; ilk dolu select kazanır. Sayfa/select yoksa boş liste döner.
     */
    private fun parseSelectOptions(doc: Document?, names: List<String>): List<FilterOption> {
        if (doc == null) return emptyList()
        for (name in names) {
            val select = doc.select("select").firstOrNull {
                it.attr("name").trim().equals(name, ignoreCase = true)
            } ?: continue
            val options = ArrayList<FilterOption>()
            val seen = HashSet<String>()
            for (option in select.select("option")) {
                val value = if (option.hasAttr("value")) {
                    option.attr("value").trim()
                } else {
                    option.text().trim()
                }
                val label = option.text().trim().ifEmpty { value }
                if (value.isEmpty() && label.isEmpty()) continue
                if (!seen.add(value)) continue
                options += FilterOption(value, label)
            }
            if (options.isNotEmpty()) return options
        }
        return emptyList()
    }

    /**
     * Tür seçenekleri iki biçimde gelir:
     * - eski MangaThemesia: `ul.genrez li` içinde `input[type=checkbox]`;
     * - yeni mrc/arşiv formu (ör. arenascan): `input[type=checkbox][name="genre[]"]`
     *   ve etiketi `label`/`span` veya `aria-label` (değerler sayısal terim kimliği).
     */
    private fun parseGenres(doc: Document): List<FilterOption> {
        val out = LinkedHashMap<String, String>()
        doc.selectFirst("ul.genrez")?.select("li")?.forEach { li ->
            val label = li.selectFirst("label")?.text()?.trim().orEmpty()
            val value = li.selectFirst("input[type=checkbox]")?.attr("value")?.trim().orEmpty()
            if (value.isNotEmpty()) out.putIfAbsent(value, label.ifEmpty { value })
        }
        for (input in doc.select("input[type=checkbox][name^=genre]")) {
            val value = input.attr("value").trim()
            if (value.isEmpty() || value.startsWith("-")) continue
            val label = input.closest("label")?.text()?.trim().orEmpty()
                .ifEmpty { input.parent()?.selectFirst("span")?.text()?.trim().orEmpty() }
                .ifEmpty { input.attr("aria-label").trim() }
                .ifEmpty { value }
            out.putIfAbsent(value, label)
        }
        return out.map { (value, label) -> FilterOption(value, label) }
    }

    private fun statuslessOptions(source: List<Pair<String, String>>): List<FilterOption> =
        source.map { (value, label) -> FilterOption(value, label) }

    private fun statusOptions(ctx: EngineContext): List<FilterOption> {
        // Taban küme upstream `statusOptions`; summertoon ek değerleri params'tan gelir.
        val base = statuslessOptions(STATUS_OPTIONS).toMutableList()
        val extra = param(ctx, "extraStatusOptions", "extra_status_options")
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        for (value in extra) {
            if (base.none { it.value == value }) {
                base += FilterOption(value, value.replaceFirstChar { it.titlecase(TR) })
            }
        }
        return base
    }

    // ------------------------------------------------------------------ detay

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = ref.url.trim()
        val doc = fetchDocument(ctx, url, STEP_DETAILS)

        val root = doc.selectFirst(SERIES_DETAILS) ?: throw ParseFailure(id, STEP_DETAILS, "series root missing")
        val title = doc.selectFirst(SERIES_TITLE)?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, STEP_DETAILS, "title missing")

        val description = root.selectFirst(SERIES_DESCRIPTION)?.text()?.trim()?.takeIf { it.isNotEmpty() }

        val altRaw = root.selectFirst(SERIES_ALT)?.ownText()?.trim()?.takeIf { it.isNotEmpty() }
        val altTitles = altRaw
            ?.split(ALT_NAME_SEPARATOR)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        val author = ownOrText(root.selectFirst(if (isYomiko(ctx)) YOMIKO_AUTHOR else authorSelector()))
            ?.takeUnless { isPlaceholder(it) }
        // Yomiko tek künye satırında "Yazar / Çizer" birleşiktir; ayrı çizer alanı yoktur.
        val artist = if (isYomiko(ctx)) {
            null
        } else {
            ownOrText(root.selectFirst(artistSelector()))?.takeUnless { isPlaceholder(it) }
        }

        val genres = LinkedHashSet<String>()
        root.select(SERIES_GENRE).forEach { el ->
            val text = el.text().trim()
            if (text.isNotEmpty()) genres += capitalize(text)
        }
        ownOrText(root.selectFirst(typeSelector()))?.takeUnless { isPlaceholder(it) }?.let { genres += capitalize(it) }

        val coverRaw = root.selectFirst(SERIES_THUMB)?.let { imgAttr(it) }
            ?: doc.selectFirst(".bigbanner[data-bg]")?.attr("data-bg")?.trim()?.takeIf { it.isNotEmpty() }

        return MangaDetails(
            ref = MangaRef(
                url = url,
                nativeId = nativeIdOf(doc)
                    ?: ref.nativeId
                    ?: url.substringBefore('?').trimEnd('/').substringAfterLast('/'),
            ),
            title = title,
            coverUrl = absolute(url, coverRaw),
            description = description,
            author = author,
            artist = artist,
            status = parseStatus(root.selectFirst(if (isYomiko(ctx)) YOMIKO_STATUS else statusSelector())?.text()),
            genres = genres.toList(),
            altTitles = altTitles,
        )
    }

    // ------------------------------------------------------------------ bölümler

    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        // MangaThemesia'da bölüm listesi tek HTML sayfasında gelir; sayfalama yok.
        pageNumber(page)
        val doc = fetchDocument(ctx, ref.url.trim(), STEP_CHAPTERS)
        val roots = doc.select(CHAPTER_SELECTOR)

        val manga = MangaRef(url = ref.url.trim(), nativeId = ref.nativeId ?: nativeIdOf(doc))
        val zone = zone(ctx)
        val pattern = datePattern(ctx)
        val lockedSelector = lockedChapterSelector(ctx)

        val items = ArrayList<ChapterRef>(roots.size)
        val seenUrls = HashSet<String>(roots.size)
        val seriesUrl = manga.url.substringBefore('#').trimEnd('/')
        for (el in roots) {
            // Yomiko'da satırın kendisi `<a class="ymk-chapter-item">`; selectFirst kendini görmez.
            val anchor = el.selectFirst("a[href]")
                ?: el.takeIf { it.tagName().equals("a", ignoreCase = true) && it.hasAttr("href") }
            val href = anchor?.attr("href")?.trim().orEmpty()
            val chapterUrl = absolute(ref.url, href) ?: continue
            // Sasangeyou "Chapter Batch" CTA'sı bölüm değildir: data-num="Batch" ya da href /batch-...
            if (el.attr("data-num").trim().equals("Batch", ignoreCase = true) ||
                BATCH_CTA_REGEX.containsMatchIn(chapterUrl)
            ) continue
            // Kilitli satırda href yok ya da "#" gibi sayfa içi bağlantı olur; seri sayfası bölüm değildir.
            if (chapterUrl.substringBefore('#').trimEnd('/') == seriesUrl) continue
            // Aynı bölüm iki kez listelenmişse ilk kayıt tutulur; DOM sırası korunur.
            if (!seenUrls.add(chapterUrl.trimEnd('/'))) continue

            val name = el.selectFirst(NAME_SELECTOR)?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: anchor?.text()?.trim().orEmpty()
            if (name.isEmpty()) continue

            val locked = lockedSelector != null && el.selectFirst(lockedSelector) != null
            val dateText = el.selectFirst(DATE_SELECTOR)?.text()?.trim()

            items += ChapterRef(
                url = chapterUrl,
                name = name,
                number = parseChapterNumber(name, chapterUrl),
                manga = manga,
                nativeId = chapterNativeId(el),
                uploadedAt = parseDate(dateText, pattern, zone),
                locked = locked,
            )
        }

        // İlk bölümde tarih yoksa "Updated On" `time` etiketinden alınır (upstream davranışı).
        if (items.isNotEmpty() && items[0].uploadedAt == null) {
            val updatedOn = doc.selectFirst(UPDATED_ON_SELECTOR)?.attr("datetime")?.trim()
            val parsed = parseDate(updatedOn, UPDATED_ON_PATTERN, zone)
            if (parsed != null) items[0] = items[0].copy(uploadedAt = parsed)
        }

        // Bazı siteler bölümleri sezon/duyuru sırasına göre karışık veriyor.
        // Yalnız istenen kaynakta ve sıra ne artan ne azalan ise numaraya göre diz.
        val ordered = if (
            ctx.param("chapters.sortMixed")?.trim()?.equals("true", ignoreCase = true) == true &&
            items.size > 1 && items.all { it.number != null }
        ) {
            val numbers = items.map { it.number!! }
            val desc = numbers.zipWithNext().all { (a, b) -> a >= b }
            val asc = numbers.zipWithNext().all { (a, b) -> a <= b }
            if (!desc && !asc) items.sortedByDescending { it.number } else items
        } else {
            items
        }

        return ChapterPage(items = ordered, next = null, total = ordered.size)
    }

    // ------------------------------------------------------------------ okuyucu

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        if (chapter.locked) throw Locked(id, chapter.url)

        val chapterUrl = chapter.url
        val doc = fetchDocument(ctx, chapterUrl, STEP_PAGES)

        // Görüntülenme sayacı: yalnız istenirse, hata sessizce yutulur (yan etki veri değildir).
        if (sendViewCount(ctx)) {
            postIdOf(doc)?.let { sendView(ctx, it) }
        }

        if (doc.selectFirst(lockedPageSelector(ctx)) != null) throw Locked(id, chapterUrl)

        val pageSelector = ctx.param("readerSelector")
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: ctx.param("reader_selector")?.trim()?.takeIf { it.isNotEmpty() }
            ?: PAGE_SELECTOR
        val htmlPages = ArrayList<String>()
        for (img in doc.select(pageSelector)) {
            val raw = imgAttr(img) ?: continue
            val abs = absolute(chapterUrl, raw) ?: continue
            htmlPages += abs
        }
        if (htmlPages.isNotEmpty()) return toPageRefs(htmlPages, chapterUrl)

        // Yedek: base64 `ts_reader.run({... images|imageUrls ...})` (rapor §2 sayfa).
        val scriptUrls = imageListFromScripts(doc)
        if (scriptUrls.isNotEmpty()) return toPageRefs(scriptUrls.mapNotNull { absolute(chapterUrl, it) }, chapterUrl)

        throw ParseFailure(id, STEP_PAGES, "no pages: $chapterUrl")
    }

    private fun toPageRefs(urls: List<String>, chapterUrl: String): List<PageRef> {
        if (urls.isEmpty()) throw ParseFailure(id, STEP_PAGES, "no pages: $chapterUrl")
        val seen = HashSet<String>()
        val out = ArrayList<PageRef>(urls.size)
        for (url in urls) {
            // Sıra korunur (C9: index bitişik). Yinelenen URL atlanmazsa indeks kayar; atlanır.
            if (!seen.add(url)) continue
            out += PageRef(index = out.size, url = url, referer = chapterUrl)
        }
        if (out.isEmpty()) throw ParseFailure(id, STEP_PAGES, "no unique pages: $chapterUrl")
        return out
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest =
        ImageRequest(
            url = page.url,
            headers = page.headers,
            decode = page.decode,
            expectedMime = null,
        )

    private suspend fun sendView(ctx: EngineContext, postId: String) {
        val url = ctx.baseUrl.trimEnd('/') + config.viewAjaxPath
        val body = "action=dynamic_view_ajax&post_id=" + urlEncode(postId)
        val headers = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            "X-Requested-With" to "XMLHttpRequest",
        )
        try {
            ctx.http.post(url, body, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Sayaç yan etkisidir; başarısızlık bölüm okumayı düşürmez (sözleşme §5.1 felsefesi).
        }
    }

    /**
     * `ts_reader` gömülü script'lerinden görsel listesi. Script `src` base64 data URL ise
     * çözülür; gömülü script ise ham gövde taranır. Son çare tam belge HTML'i taranır.
     */
    private fun imageListFromScripts(doc: Document): List<String> {
        for (body in scriptBodies(doc)) {
            val found = extractImageList(body)
            if (found.isNotEmpty()) return found
        }
        return extractImageList(doc.outerHtml())
    }

    private fun scriptBodies(doc: Document): List<String> {
        val out = ArrayList<String>()
        for (script in doc.select("script")) {
            val src = script.attr("src").trim()
            if (src.isNotEmpty()) {
                decodeDataScript(src)?.let { if (it.isNotBlank()) out += it }
            } else {
                val data = script.data()
                if (data.isNotBlank()) out += data
            }
        }
        return out
    }

    private fun decodeDataScript(src: String): String? {
        if (!src.startsWith(DATA_JS_PREFIX, ignoreCase = true)) return null
        val encoded = src.substring(DATA_JS_PREFIX.length).trim()
        if (encoded.isEmpty()) return null
        return try {
            String(Base64.getMimeDecoder().decode(encoded), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun extractImageList(text: String): List<String> {
        if (!text.contains("images") && !text.contains("imageUrls")) return emptyList()
        val raw = IMAGE_LIST_REGEX.find(text)?.groupValues?.getOrNull(1) ?: return emptyList()
        val array = try {
            json.parseToJsonElement(raw).jsonArray
        } catch (_: Exception) {
            return emptyList()
        }
        return array.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    // ------------------------------------------------------------------ yardımcılar

    private fun pageNumber(page: PageKey): Int = when (page) {
        is PageKey.Number -> {
            if (page.value < 1) throw ContractViolation(id, "page<1")
            page.value
        }
        PageKey.Start -> 1
        is PageKey.Cursor -> throw Unsupported(id, "page:cursor")
        is PageKey.Offset -> throw Unsupported(id, "page:offset")
    }

    private fun listRoot(ctx: EngineContext): String =
        ctx.baseUrl.trimEnd('/') + "/" + mangaDir(ctx).trim('/') + "/"

    /**
     * Yomiko temasına geçmiş siteler (gafeland, gaiatoon). Bu tema MangaThemesia
     * seçicilerini bırakır: kart `article.ymk-card-view`, sayfalama `pg` + `a.next`,
     * arama `q`, sıralama `orderby` (views/modified/title/date).
     */
    private fun isYomiko(ctx: EngineContext): Boolean =
        try {
            URI(ctx.baseUrl).host?.lowercase(Locale.ROOT) in YOMIKO_HOSTS
        } catch (_: Exception) {
            false
        }

    /** Motor sıralama değerleri → Yomiko `orderby` değerleri. */
    private fun yomikoOrder(value: String): String = when (value.trim().lowercase(Locale.ROOT)) {
        "popular" -> "views"
        "update" -> "modified"
        "latest" -> "date"
        "title", "titlereverse" -> "title"
        else -> value.trim()
    }

    private fun mangaDir(ctx: EngineContext): String =
        param(ctx, "mangaUrlDirectory", "manga_url_directory", "mangaUrlDir")
            ?: config.mangaUrlDirectory

    private fun projectPage(ctx: EngineContext): String =
        param(ctx, "projectPageString", "project_page_string", "projectPage")
            ?: config.projectPageString

    private fun hasProjectPage(ctx: EngineContext): Boolean =
        param(ctx, "hasProjectPage", "has_project_page")
            ?.let { it.toBooleanStrictOrNull() ?: it.equals("true", ignoreCase = true) }
            ?: config.hasProjectPage

    private fun isProjectSelected(filters: Map<String, Set<String>>): Boolean =
        filters[FILTER_PROJECT]?.any { it == PROJECT_ON || it.equals("project-filter-on", ignoreCase = true) } == true

    private fun datePattern(ctx: EngineContext): String =
        param(ctx, "datePattern", "date_pattern") ?: config.datePattern

    private fun lockedChapterSelector(ctx: EngineContext): String? =
        param(ctx, "lockedChapterSelector", "locked_chapter_selector") ?: config.lockedChapterSelector

    private fun lockedPageSelector(ctx: EngineContext): String =
        param(ctx, "lockedPageSelector", "locked_page_selector") ?: config.lockedPageSelector

    private fun sendViewCount(ctx: EngineContext): Boolean =
        param(ctx, "sendViewCount", "send_view_count")?.toBooleanStrictOrNull() ?: config.sendViewCount

    private fun zone(ctx: EngineContext): ZoneId {
        val raw = param(ctx, "siteZone", "site_zone", "time_zone")
        if (raw.isNullOrEmpty()) return config.siteZone
        return try {
            ZoneId.of(raw)
        } catch (_: DateTimeException) {
            config.siteZone
        }
    }

    private fun firstFilter(filters: Map<String, Set<String>>, key: String): String? =
        filters[key]?.firstOrNull { it.isNotBlank() }?.trim()

    private fun param(ctx: EngineContext, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> ctx.param(key)?.trim()?.takeIf { it.isNotEmpty() } }

    private fun authorSelector(): String =
        selector(
            ".infotable tr:contains(%s) td:last-child, .tsinfo .imptdt:contains(%s) i, .fmed b:contains(%s)+span, span:contains(%s)",
            AUTHOR_LABELS,
        )

    private fun artistSelector(): String =
        selector(
            ".infotable tr:contains(%s) td:last-child, .tsinfo .imptdt:contains(%s) i, .fmed b:contains(%s)+span, span:contains(%s)",
            ARTIST_LABELS,
        )

    private fun statusSelector(): String =
        selector(
            ".infotable tr:contains(%s) td:last-child, .tsinfo .imptdt:contains(%s) i, .fmed b:contains(%s)+span span:contains(%s)",
            STATUS_LABELS,
        )

    private fun typeSelector(): String =
        selector(
            ".infotable tr:contains(%s) td:last-child, .tsinfo .imptdt:contains(%s) i, .tsinfo .imptdt:contains(%s) a, .fmed b:contains(%s)+span, span:contains(%s) a",
            TYPE_LABELS,
        ) + ", a[href*=type\\=]"

    private fun selector(template: String, labels: List<String>): String =
        labels.joinToString(", ") { template.replace("%s", it) }

    private fun parseStatus(raw: String?): PublicationStatus {
        val value = raw?.trim()?.lowercase(TR) ?: return PublicationStatus.UNKNOWN
        if (value.isEmpty()) return PublicationStatus.UNKNOWN
        val ongoing = listOf("ongoing", "on going", "publishing", "devam", "güncel", "guncel", "berjalan", "updating")
        val completed = listOf("completed", "complete", "tamamland", "bitti", "bitmiş", "one-shot", "one shot")
        val cancelled = listOf("canceled", "cancelled", "dropped", "bırakıldı", "birakildi", "iptal", "discontinued")
        val hiatus = listOf("hiatus", "on hold", "season end", "sezon finali", "ara ver", "pausa")
        return when {
            ongoing.any { value.contains(it) } -> PublicationStatus.ONGOING
            completed.any { value.contains(it) } -> PublicationStatus.COMPLETED
            cancelled.any { value.contains(it) } -> PublicationStatus.CANCELLED
            hiatus.any { value.contains(it) } -> PublicationStatus.HIATUS
            else -> PublicationStatus.UNKNOWN
        }
    }

    /**
     * Detay script'lerinden gönderi kimliği (upstream `Document.postId`).
     * `post_id:` / `ts_dynamic_ajax_view` / `tsUpdateView` / `chapter_id = <n>;`.
     * Yomiko temasında script yerine `data-manga-id` özniteliği taşınır.
     */
    private fun postIdOf(doc: Document): String? =
        doc.select("script").firstNotNullOfOrNull { script ->
            MANGA_PAGE_ID_REGEX.find(script.data())?.groupValues?.getOrNull(1)
                ?: CHAPTER_PAGE_ID_REGEX.find(script.data())?.groupValues?.getOrNull(1)
                ?: SERIES_ID_REGEX.find(script.data())?.groupValues?.getOrNull(1)
        }

    private fun nativeIdOf(doc: Document): String? =
        postIdOf(doc)
            ?: doc.selectFirst("[data-postid]")?.attr("data-postid")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("[data-post-id]")?.attr("data-post-id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("[data-series-id]")?.attr("data-series-id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("[data-manga-id]")?.attr("data-manga-id")?.trim()
                ?.takeIf { it.isNotEmpty() }

    /** Yomiko bölüm satırı kendi `data-chapter-id` özniteliğini taşır. */
    private fun chapterNativeId(el: Element): String? =
        el.attr("data-chapter-id").trim().takeIf { it.isNotEmpty() }
            ?: el.selectFirst("[data-chapter-id]")?.attr("data-chapter-id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: postIdOf(el)

    /** Bölüm listesindeki satır içi script'ten de id çıkabilir (koreliscans kilit işareti). */
    private fun postIdOf(el: Element): String? =
        el.select("script").firstNotNullOfOrNull { script ->
            MANGA_PAGE_ID_REGEX.find(script.data())?.groupValues?.getOrNull(1)
                ?: CHAPTER_PAGE_ID_REGEX.find(script.data())?.groupValues?.getOrNull(1)
        }

    private fun parseChapterNumber(name: String, url: String): Double? {
        for (source in listOf(name, url.trimEnd('/').substringAfterLast('/'))) {
            val match = CHAPTER_NUMBER_REGEX.find(source) ?: continue
            match.groupValues.getOrNull(1)
                ?.replace(',', '.')
                ?.toDoubleOrNull()
                ?.let { return it }
        }
        val fallback = NUMBER_REGEX.find(name)?.groupValues?.getOrNull(1) ?: return null
        return fallback.replace(',', '.').toDoubleOrNull()
    }

    private fun parseDate(raw: String?, pattern: String, zone: ZoneId): Long? {
        if (raw.isNullOrBlank()) return null
        val text = raw.trim()
        if (text.isEmpty()) return null

        val trFormatter = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern(pattern)
            .toFormatter(TR)
            .withZone(zone)

        localDate(text, trFormatter, zone)?.let { return it }
        localDateTime(text, trFormatter, zone)?.let { return it }

        // Upstream yedek: aynı desen, ABD yereli.
        val usFormatter = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern(pattern)
            .toFormatter(Locale.US)
            .withZone(zone)
        localDate(text, usFormatter, zone)?.let { return it }
        return localDateTime(text, usFormatter, zone)
    }

    private fun localDate(text: String, formatter: DateTimeFormatter, zone: ZoneId): Long? = try {
        LocalDate.parse(text, formatter).atStartOfDay(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

    private fun localDateTime(text: String, formatter: DateTimeFormatter, zone: ZoneId): Long? = try {
        LocalDateTime.parse(text, formatter).atZone(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

    private fun ownOrText(el: Element?): String? {
        if (el == null) return null
        val own = el.ownText().trim()
        val value = if (own.isNotEmpty()) own else el.text().trim()
        return value.takeIf { it.isNotEmpty() }
    }

    private fun isPlaceholder(value: String): Boolean =
        value.trim().lowercase(TR) in PLACEHOLDERS

    private fun capitalize(value: String): String =
        value.replaceFirstChar { it.titlecase(TR) }

    /**
     * Lazy yükleme özniteliği sırası upstream ile aynıdır:
     * `data-lazy-src` → `data-src` → `data-cfsrc` → `src`.
     */
    private fun imgAttr(img: Element): String? {
        for (name in IMG_ATTRS) {
            val value = img.attr(name).trim()
            if (value.isNotEmpty() && !value.startsWith("data:", ignoreCase = true)) return value
        }
        return null
    }

    /**
     * Liste kartı kapağı: önce `<img>` (lazy öznitelikleriyle); img yoksa inline
     * `style="--art:url(...)"` değeri (mangatrend `a.card` kartlarında img yoktur).
     */
    private fun listCover(card: Element): String? {
        card.selectFirst("img")?.let { imgAttr(it) }?.let { return it }
        val art = card.selectFirst("[style*=\"--art:\"]")
            ?: card.takeIf { it.attr("style").contains("--art:") }
        val style = art?.attr("style").orEmpty()
        return ART_URL_REGEX.find(style)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun absolute(baseUrl: String, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("#") || value.startsWith("data:", ignoreCase = true)) return null
        if (value.startsWith("//")) return "https:$value"
        return try {
            val base = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            val resolved = URI(base).resolve(value)
            if (resolved.isAbsolute) resolved.toString() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private suspend fun fetchDocument(ctx: EngineContext, url: String, step: String): Document {
        val response = ctx.http.get(url, emptyMap())
        requireSuccess(response.status, url, step)
        if (response.body.isBlank()) throw ParseFailure(id, step, "empty body: $url")
        return Jsoup.parse(response.body, url)
    }

    private fun requireSuccess(status: Int, url: String, step: String) {
        if (status in 200..299) return
        throw httpError(status, url, step)
    }

    /** Sözleşme §5 hata sınıflarına eşleme. */
    private fun httpError(status: Int, url: String, step: String): EngineException = when {
        status == 404 -> NotFound(id, url)
        status == 403 -> Blocked(id, status, BlockKind.WAF)
        status == 429 -> RateLimited(id, RATE_LIMIT_RETRY_MS)
        status == 503 -> Blocked(id, status, BlockKind.CLOUDFLARE)
        else -> ParseFailure(id, step, "http $status: $url")
    }

    private companion object {
        const val STEP_LIST = "list"
        const val STEP_SEARCH = "search"
        const val STEP_FILTERS = "filters"
        const val STEP_DETAILS = "details"
        const val STEP_CHAPTERS = "chapters"
        const val STEP_PAGES = "pages"
        const val STEP_RANDOM = "random"

        const val RATE_LIMIT_RETRY_MS = 30_000L

        const val FILTER_AUTHOR = "author"
        const val FILTER_YEAR = "year"
        const val FILTER_STATUS = "status"
        const val FILTER_TYPE = "type"
        const val FILTER_ORDER = "order"
        const val FILTER_GENRES = "genres"
        const val FILTER_PROJECT = "project"

        const val LABEL_AUTHOR = "Yazar"
        const val LABEL_YEAR = "Yıl"
        const val LABEL_STATUS = "Durum"
        const val LABEL_TYPE = "Tür"
        const val LABEL_ORDER = "Sıralama"
        const val LABEL_GENRES = "Türler"
        const val LABEL_PROJECT = "Proje"
        const val LABEL_PROJECT_ONLY = "Sadece projeler"
        const val PROJECT_ON = "on"

        val TR: Locale = Locale.forLanguageTag("tr")

        // Upstream `searchMangaSelector` + Yomiko teması (gafeland/gaiatoon) + yeni
        // MangaThemesia kartları: arenascan `li.mrc-title`, lagoonscans `article.c`,
        // mangatrend `a.card`.
        const val CARD_SELECTOR =
            ".utao .uta .imgu, .listupd .bs .bsx, .listo .bs .bsx, " +
                ".ymk-archive-results article.ymk-card-view, li.mrc-title, article.c, a.card"
        // Upstream `searchMangaNextPageSelector` + Yomiko (`a.next.page-numbers`) +
        // lagoonscans `nav.pg a[href]` (son sayfa denetimi `hasNextPage` içindedir).
        const val NEXT_PAGE_SELECTOR =
            "div.pagination .next, div.hpage .r, a.next.page-numbers, .page-numbers.next, " +
                "nav.pg a[href]"

        const val SERIES_DETAILS =
            "div.bigcontent, div.animefull, div.main-info, div.postbody, div.ymk-series-detail"
        const val SERIES_TITLE =
            ".entry-title, .ts-breadcrumb li:last-child span, .ymk-series-detail h1"
        const val SERIES_DESCRIPTION =
            ".desc, .entry-content[itemprop=description], .ymk-series-synopsis-content"
        const val SERIES_ALT =
            ".alternative, .wd-full:contains(alt) span, .alter, .seriestualt, .infotable tr:contains(Alternatif) td:last-child, .ymk-series-hero-body h1 + div"
        const val SERIES_GENRE = "div.gnr a, .mgen a, .seriestugenre a, .ymk-series-genre-pills a"
        const val SERIES_THUMB = ".infomanga > div[itemprop=image] img, .thumb img, .ymk-series-main-cover img"

        const val CHAPTER_SELECTOR =
            "div.bxcl li, div.cl li, #chapterlist li, ul li:has(div.chbox):has(div.eph-num), a.ymk-chapter-item"
        const val NAME_SELECTOR = ".lch a, .chapternum, .ymk-ch-num-label"
        const val DATE_SELECTOR = ".chapterdate"
        const val UPDATED_ON_SELECTOR = ".listinfo time[itemprop=dateModified], .fmed:contains(update) time, span:contains(update) time"
        const val UPDATED_ON_PATTERN = "yyyy-MM-dd"

        const val PAGE_SELECTOR = "div#readerarea img, .ymk-reader-content img.ymk-chapter-img"
        const val DATA_JS_PREFIX = "data:text/javascript;base64,"

        val AUTHOR_LABELS = listOf("Author", "Auteur", "Mangaka", "Yazar", "autor")
        val ARTIST_LABELS = listOf("Artist", "Artiste", "İllüstratör", "Çizer", "Sanatçı")
        val STATUS_LABELS = listOf("status", "Durum", "Statüsü", "Statut")
        val TYPE_LABELS = listOf("type", "Türü", "tipe")

        val STATUS_OPTIONS = listOf(
            "" to "Tümü",
            "ongoing" to "Devam Ediyor",
            "completed" to "Tamamlandı",
            "hiatus" to "Ara Verdi",
            "dropped" to "Bırakıldı",
        )
        val TYPE_OPTIONS = listOf(
            "" to "Tümü",
            "Manga" to "Manga",
            "Manhwa" to "Manhwa",
            "Manhua" to "Manhua",
            "Comic" to "Comic",
        )
        val ORDER_OPTIONS = listOf(
            "" to "Varsayılan",
            "title" to "A-Z",
            "titlereverse" to "Z-A",
            "update" to "Son Güncelleme",
            "latest" to "Son Eklenen",
            "popular" to "Popüler",
        )

        val IMG_ATTRS = listOf("data-wpfc-original-src", "data-lazy-src", "data-src", "data-cfsrc", "src")

        /** mangatrend `a.card` kart kapağı: `style="--art:url(https://...)"`. */
        val ART_URL_REGEX = Regex("""--art\s*:\s*url\(\s*['"]?([^'")\s]+)['"]?\s*\)""")

        /** Yomiko temasına geçen siteler; host eşleşmesi site parametresi yerine geçer. */
        val YOMIKO_HOSTS = setOf("gafeland.com", "www.gafeland.com", "gaiatoon.com", "www.gaiatoon.com", "patimanga.com", "www.patimanga.com")

        // Yomiko künye şeridi: etiket `span.ymk-qm-label`, değer `strong.ymk-qm-value`.
        const val YOMIKO_AUTHOR = ".ymk-qm-item:contains(Yazar) .ymk-qm-value"
        const val YOMIKO_STATUS = ".ymk-qm-item:contains(Durum) .ymk-qm-value"

        val ALT_NAME_SEPARATOR = Regex("""[|/•,;]""")

        val PLACEHOLDERS = setOf("-", "n/a", "unknown", "?", "bilinmiyor")

        // Upstream `JSON_IMAGE_LIST_REGEX`; DOT_MATCHES_ALL çok satırlı JSON için.
        val IMAGE_LIST_REGEX = Regex(
            """["']?(?:images|imageUrls)["']?\s*[:=]\s*(\[.*?])""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )

        val MANGA_PAGE_ID_REGEX = Regex("""(?:post_id["']?\s*:\s*|ts_dynamic_ajax_view\D*|tsUpdateView\D*)(\d+)""")
        val CHAPTER_PAGE_ID_REGEX = Regex("""chapter_id\s*=\s*(\d+);""")
        val SERIES_ID_REGEX = Regex("""["']?series_id["']?\s*[:=]\s*["']?(\d+)""")

        val CHAPTER_NUMBER_REGEX = Regex(
            """(?i)(?:b[oö]l[uü]m|chapter|ch\.?|episode|ep\.?)[\s\-_.:#]*(\d+(?:[.,]\d+)?)""",
        )
        /** Sasangeyou "Chapter Batch" CTA bağlantısı; bölüm listesine girmemeli. */
        val BATCH_CTA_REGEX = Regex("""(?i)/batch-""")
        val NUMBER_REGEX = Regex("""(\d+(?:[.,]\d+)?)""")
    }
}

/**
 * MangaThemesia site parametreleri. Yeni bir MangaThemesia sitesi = yeni config satırı;
 * motor kodu değişmez. `baseUrl` burada yoktur (`EngineContext.baseUrl`).
 *
 * Site düzeyinde ölçülen sapmalar (15. rapor §3):
 * - amangaplanet: `datePattern = "dd/MM/yyyy"`
 * - arcurafansub, shijiescans: `mangaUrlDirectory = "/seri"`
 * - strayfansub: `datePattern = "d MMMM yyyy"`
 * - koreliscans: kilit seçicisi `span[data-mrh-locked]`
 * - summertoon: `extraStatusOptions = "current,season_final"`, paywall seçicisi
 */
data class MangaThemesiaConfig(
    val mangaUrlDirectory: String = "/manga",
    val projectPageString: String = "/project",
    val datePattern: String = "MMMM d, yyyy",
    val siteZone: ZoneId = ZoneId.of("Europe/Istanbul"),
    val popularOrder: String = "popular",
    val latestOrder: String = "update",
    val hasProjectPage: Boolean = false,
    val lockedChapterSelector: String = "span[data-mrh-locked]",
    val lockedPageSelector: String = "span[data-mrh-locked], .wmcp-paywall-wrapper",
    val viewAjaxPath: String = "/wp-admin/admin-ajax.php",
    /** Görüntülenme POST'u yazma yan etkisidir; varsayılan kapalı (test gürültüsü olmasın). */
    val sendViewCount: Boolean = false,
)

private data class FilterOpt(val value: String, val label: String, val target: String?)

/** `value|Label` veya `value|Label|hedef` biçimini virgülle ayrılmış listeden çözer. */
private fun parseFilterOpts(raw: String?): List<FilterOpt> {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    return text.split(',').mapNotNull { entry ->
        val parts = entry.split('|')
        val value = parts.getOrNull(0)?.trim().orEmpty()
        if (value.isEmpty()) return@mapNotNull null
        val label = parts.getOrNull(1)?.trim().orEmpty().ifEmpty { value }
        val target = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        FilterOpt(value, label, target)
    }
}
