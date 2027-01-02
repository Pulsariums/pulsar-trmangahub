package tr.pulsar.v3.engines.generichtml

import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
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
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.HttpResponse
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
import tr.pulsar.v3.core.TileScramble
import tr.pulsar.v3.core.Unsupported
import tr.pulsar.v3.core.filterSearchRelevant
import tr.pulsar.v3.core.hasReaderLock
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.jsoup.nodes.Document as JsoupDocument

/**
 * Yapılandırılabilir HTML motoru — TR özel siteler için seçici tabanlı genel akış.
 *
 * Siteye özel hiçbir değer kodda taşınmaz; hepsi `EndpointConfig.params` içinden
 * `ctx.param` ile okunur. Motor durumsuzdur ve eşzamanlı çağrı alabilir.
 *
 * Tanınan parametreler (camelCase; snake_case veri anahtarları da kabul edilir):
 * - `listPath` (varsayılan `/`)
 * - `searchPath` (varsayılan `/?s={query}`; `{page}` destekler)
 * - `itemSelector` (zorunlu)
 * - `titleSelector` (varsayılan `a`)
 * - `coverSelector` (varsayılan `img`)
 * - `detailsCoverSelector` (isteğe bağlı; detay sayfasında `og:image` yerine bu seçici)
 * - `chapterSelector` (zorunlu)
 * - `chapterRscPattern` (isteğe bağlı; doluysa bölüm listesi detay HTML'indeki JSON/RSC'den
 *   regex ile çıkarılır; gruplar: 1=bölüm numarası, 2=başlık, 3=URL veya slug)
 * - `chapterLockPattern` (isteğe bağlı; DOM'dan okunan bölüm listesine RSC'deki kilit
 *   durumunu uygular; gruplar: 1=bölüm numarası, 2=`true`/`false`)
 * - `readerSelector` (zorunlu)
 * - `paginationPattern` (isteğe bağlı, ör. `/page/{page}/`)
 * - `listApiUrl` (isteğe bağlı; doluysa manga listesi HTML yerine JSON API'den okunur;
 *   `{page}` yer tutucusunu destekler), `listApiItems` (varsayılan `data`),
 *   `listApiTitleField` (varsayılan `title`), `listApiUrlField` (varsayılan `url`),
 *   `listApiCoverField` (varsayılan `cover_url`), `listApiUrlPrefix`, `listApiCoverPrefix`
 * - `chaptersApiUrl` (isteğe bağlı; doluysa bölüm listesi JSON API'den okunur;
 *   `{manga}` ve `{page}` yer tutucularını destekler), `chaptersApiItems`
 *   (varsayılan `chapters`), `chapterApiNumberField` (varsayılan `number`),
 *   `chapterApiTitleField` (varsayılan `title`), `chapterApiUrlField`
 *   (varsayılan `url`), `chapterApiUrlPrefix`
 * - `pagesApiUrl` (isteğe bağlı; doluysa `{chapter}` yer tutucusuyla JSON API'den
 *   sayfa listesi okunur), `pagesApiItems` (varsayılan `pages`),
 *   `pageApiUrlField` (varsayılan `image_url`; eski ad `pageApiFieldUrl`), `pageApiUrlPrefix`
 * - `searchApiUrl` (isteğe bağlı; doluysa arama HTML yerine JSON API'den okunur;
 *   `{query}`, `{page}`, `{genre}`, `{status}`, `{type}`, `{sort}` yer tutucularını destekler)
 * - `paginationParam` (isteğe bağlı; sayfalama sorgu parametresi adı; yoksa
 *   `paginationPattern` içindeki `?ad={page}` değerinden türetilir, o da yoksa `page`)
 * - `filters.mode` (`query|form|links|api`), `filters.genreOptions`,
 *   `filters.statusOptions`, `filters.typeOptions`, `filters.sortOptions`
 *   (`value|Label,...`), `filters.genreParam`, `filters.statusParam`,
 *   `filters.typeParam`, `filters.sortParam`, `filters.genreMulti`
 *   (`repeat|comma|single`), `filters.actionPath`, `filters.searchQueryParam`,
 *   `filters.genreUrlPattern`, `filters.sortValueMap` (`deger=hedef,...`),
 *   `filters.listPath`, `filters.paginationParam`, `filters.paginationPath`
 *   (filtreli sayfalarda `{page}` yol şablonu; ör. `/page/{page}/`),
 *   `filters.typePaths` (`deger=/yol,...`; seçili tipe göre actionPath) ve
 *   ek gruplar: `filters.customParam`/`filters.extraParam` +
 *   `filters.extraOptions`/`filters.customOptions` (5. grup) ya da numaralı
 *   `filters.extra1Param`, `filters.extra1Options`, `filters.extra1Label`,
 *   `filters.extra1Type` (`select|check|text|sort`), `filters.extra1Multi`
 *   (`repeat|comma|single`), `filters.extra1Default`; bayraklar için
 *   `filters.flagOptions` (`param|value|Label` veya `param=value|Label`)
 * - `searchApiItems` (varsayılan `results`; kök yanıt `JsonArray` ise yol
 *   verilmediğinde doğrudan kök dizi kullanılır), `searchApiTitleField` (varsayılan `title`),
 *   `searchApiUrlField` (varsayılan `url`), `searchApiCoverField` (varsayılan `cover_url`),
 *   `searchApiUrlPrefix`, `searchApiCoverPrefix` (göreli değerlerin önüne eklenir)
 * - `pageApiUrl` (isteğe bağlı; doluysa `readerSelector` yerine JSON API kullanılır)
 * - `pageApiIdPattern`, `pageApiItems`, `pageApiFieldUrl` (API modu yardımcıları)
 * - `readerJsonPattern` (isteğe bağlı; doluysa sayfa URL'leri HTML içindeki JSON'dan regex ile çıkarılır)
 * - `readerUrlPrefix` (isteğe bağlı; göreli sayfa yollarını farklı bir CDN köküne bağlar)
 * - `itemExcludeSelector` (isteğe bağlı; roman/novel kartlarını listeden çıkarır)
 * - `itemExcludeTitlePattern` (isteğe bağlı; başlığı desene uyan kartları çıkarır)
 * - `readerSeedPattern` (isteğe bağlı; ilk grup sayfa başına seed; `readerJsonPattern` ile sıralı eşleşir)
 * - `readerSeedDevalue` (isteğe bağlı; `true` ise seed grubu `__NUXT_DATA__` düz dizisinde indekstir)
 * - `readerTileGrid` (isteğe bağlı; `X-Pulsar-Tile` için ızgara, varsayılan 10)
 *
 * Zorunlu seçici yoksa `ParseFailure` fırlatılır; varsayılan uydurulmaz.
 */
class GenericHtmlEngine : SourceEngine {

    override val id: EngineId = ID

    override val capabilities: EngineCapabilities = EngineCapabilities(
        lists = setOf(ListKind.POPULAR, ListKind.LATEST),
        search = true,
        // Şema `filters.*Options` parametrelerinden üretilir; params yoksa boş döner.
        filters = FilterLevel.STATIC,
        pagination = setOf(PagingMode.PAGE),
        chapters = true,
        pages = true,
        images = ImageHandling(referer = true),
        auth = AuthKind.NONE,
        random = true,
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
        // SPA modu: site listeyi yalnız JSON uçtan veriyorsa (ör. Next.js).
        val apiTemplate = param(ctx, "listApiUrl", "list_api_url")
        if (apiTemplate != null) return listFromApi(ctx, kind, requested, apiTemplate)
        val mode = filterMode(ctx)
        val filtersActive = mode != null && mode != "none"
        val listPath = (if (filtersActive) filterParam(ctx, "filters.listPath") else null)
            ?: param(ctx, "listPath", "list_path") ?: DEFAULT_LIST_PATH
        val pattern = param(ctx, "paginationPattern", "pagination_pattern")
        val sortQuery = if (filtersActive) listSortQuery(ctx, kind) else null

        // Sayfalama deseni yoksa ikinci sayfa yoktur; istenirse boş sayfa döner.
        if (sortQuery == null && requested > 1 && pattern.isNullOrBlank()) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }
        val url = if (sortQuery != null) {
            var base = resolve(ctx, listPath)
            if (requested > 1) {
                base = if (pattern != null && pattern.contains(PAGE_TOKEN)) {
                    resolve(ctx, pattern.replace(PAGE_TOKEN, requested.toString()))
                } else {
                    base + (if (base.contains("?")) "&" else "?") +
                        enc(paginationParam(ctx)) + "=" + requested
                }
            }
            base + (if (base.contains("?")) "&" else "?") + sortQuery
        } else {
            val path = if (requested <= 1) {
                listPath
            } else {
                pattern!!.replace(PAGE_TOKEN, requested.toString())
            }
            resolve(ctx, path)
        }
        val selector = requireSelector(ctx, "itemSelector", "item_selector")
        val document = fetch(ctx, url, "list:$kind")
        val exclude = param(ctx, "itemExcludeSelector", "item_exclude_selector")
        val titleExclude = param(ctx, "itemExcludeTitlePattern", "item_exclude_title_pattern")
            ?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        val items = document.select(selector)
            .filter { item -> exclude.isNullOrBlank() || item.selectFirst(exclude) == null }
            .mapNotNull { toSummary(it, ctx) }
            .filter { titleExclude == null || !titleExclude.containsMatchIn(it.title) }
            .distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "list:$kind", "seçici boş: $selector")

        return MangaPage(
            items = items,
            next = if (pattern.isNullOrBlank()) null else PageKey.Number(requested + 1),
            total = items.size,
        )
    }

    /**
     * Listeyi JSON API'sinden okur. `listApiUrl` şablonundaki `{page}` yer tutucusu
     * doldurulur; şablonda `{page}` yoksa yalnız 1. sayfa vardır.
     *
     * Dizi yolu `listApiItems` (varsayılan `data`), alanlar `listApiTitleField`
     * (varsayılan `title`), `listApiUrlField` (varsayılan `url`) ve
     * `listApiCoverField` (varsayılan `cover_url`) ile belirtilir. Göreli değerler
     * `listApiUrlPrefix` / `listApiCoverPrefix` ile birleştirilip `baseUrl`e göre
     * mutlaklaştırılır. HTML yolu (`itemSelector`) API modunda okunmaz.
     */
    private suspend fun listFromApi(
        ctx: EngineContext,
        kind: ListKind,
        requested: Int,
        template: String,
    ): MangaPage {
        val hasPageToken = template.contains(PAGE_TOKEN)
        if (requested > 1 && !hasPageToken) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }
        val apiUrl = if (hasPageToken) template.replace(PAGE_TOKEN, requested.toString()) else template
        val response = ctx.http.get(absolute(apiUrl, ctx))
        ensureOk(response, "list:$kind")
        val root = try {
            Json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "list:$kind", "API JSON çözülemedi")
        }
        val itemsPath = param(ctx, "listApiItems", "list_api_items")
        val array = apiArray(root, itemsPath, DEFAULT_LIST_API_ITEMS)
            ?: throw ParseFailure(
                id,
                "list:$kind",
                "API yolunda dizi yok: ${itemsPath ?: DEFAULT_LIST_API_ITEMS}",
            )
        val titleField = param(ctx, "listApiTitleField", "list_api_title_field") ?: "title"
        val urlField = param(ctx, "listApiUrlField", "list_api_url_field") ?: "url"
        val coverField = param(ctx, "listApiCoverField", "list_api_cover_field") ?: "cover_url"
        val urlPrefix = param(ctx, "listApiUrlPrefix", "list_api_url_prefix").orEmpty()
        val coverPrefix = param(ctx, "listApiCoverPrefix", "list_api_cover_prefix").orEmpty()
        val items = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val title = jsonStringAt(obj, titleField)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val rawUrl = jsonStringAt(obj, urlField)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val url = absoluteOrNull(joinPrefix(urlPrefix, rawUrl), ctx) ?: return@mapNotNull null
            val cover = jsonStringAt(obj, coverField)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { absoluteOrNull(joinPrefix(coverPrefix, it), ctx) }
            MangaSummary(url = url, title = title, coverUrl = cover)
        }.distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "list:$kind", "API listesi boş: $itemsPath")
        return MangaPage(
            items = items,
            next = if (hasPageToken) PageKey.Number(requested + 1) else null,
            total = items.size,
        )
    }

    private fun toSummary(
        item: Element,
        ctx: EngineContext,
        titleSelector: String? = null,
        coverSelector: String? = null,
    ): MangaSummary? {
        val titleElement = item.selectFirst(
            titleSelector ?: param(ctx, "titleSelector", "title_selector") ?: DEFAULT_TITLE_SELECTOR,
        ) ?: return null
        val title = titleElement.text().trim().takeIf { it.isNotEmpty() }
            ?: titleElement.attr("alt").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val href = item.selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: item.attr("href").takeIf { it.isNotBlank() }
            ?: return null
        val url = absoluteOrNull(href, ctx) ?: return null

        val coverElement = item.selectFirst(
            coverSelector ?: param(ctx, "coverSelector", "cover_selector") ?: DEFAULT_COVER_SELECTOR,
        )
        val cover = coverElement?.let { element ->
            val raw = element.attr("data-src")
                .ifBlank { element.attr("src") }
                .ifBlank {
                    // `srcset` (HTML'de `srcSet` de olabilir; jsoup küçük harfe indirir):
                    // ilk aday URL alınır — "url 480w, url 800w" biçiminin başı.
                    element.attr("srcset").split(',').firstOrNull()
                        ?.trim()?.substringBefore(' ')?.trim().orEmpty()
                }
            absoluteOrNull(raw, ctx)
        }
        return MangaSummary(url = url, title = title, coverUrl = cover)
    }

    // ============================== Arama ==============================

    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage {
        val requested = pageNumber(page, "search")
        // API modu: site aramayı yalnız JSON uçtan veriyorsa (ör. Next.js/Nuxt SPA).
        val apiTemplate = param(ctx, "searchApiUrl", "search_api_url")
        val mode = filterMode(ctx)
        val filters = query.filters
        val filtersActive = mode != null && mode != "none" &&
            filters.any { (_, values) -> values.any { it.isNotBlank() } }
        // Veri odaklı filtre: boş metin ya da API'siz aramada filtreli URL kurulur.
        // `mode=api` ise şablon doluysa her zaman API yolu seçilir; şablon yoksa sorgu URL'ine düşülür.
        if (filtersActive && (mode != "api" || apiTemplate == null) &&
            (query.text.isBlank() || apiTemplate == null)
        ) {
            val filtered = filteredListUrl(ctx, mode!!, filters, requested, query.text.takeIf { it.isNotBlank() })
            if (filtered != null) {
                return parseSearchHtml(ctx, filtered, query, requested, hasPageToken = true)
            }
        }
        if (apiTemplate != null) return searchFromApi(ctx, query, requested, apiTemplate, mode)
        val searchPath = param(ctx, "searchPath", "search_path") ?: DEFAULT_SEARCH_PATH
        val hasPageToken = searchPath.contains(PAGE_TOKEN)
        if (requested > 1 && !hasPageToken) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }
        val encoded = URLEncoder.encode(query.text, StandardCharsets.UTF_8).replace("+", "%20")
        val replaced = searchPath.replace(QUERY_TOKEN, encoded)
        val path = if (hasPageToken) replaced.replace(PAGE_TOKEN, requested.toString()) else replaced
        return parseSearchHtml(ctx, resolve(ctx, path), query, requested, hasPageToken)
    }

    private suspend fun parseSearchHtml(
        ctx: EngineContext,
        url: String,
        query: SearchQuery,
        requested: Int,
        hasPageToken: Boolean,
    ): MangaPage {
        val selector = param(ctx, "searchItemSelector", "search_item_selector")
            ?: requireSelector(ctx, "itemSelector", "item_selector")
        val searchTitleSelector = param(ctx, "searchTitleSelector", "search_title_selector")
        val searchCoverSelector = param(ctx, "searchCoverSelector", "search_cover_selector")
        val document = fetch(ctx, url, "search")
        val exclude = param(ctx, "itemExcludeSelector", "item_exclude_selector")
        val titleExclude = param(ctx, "itemExcludeTitlePattern", "item_exclude_title_pattern")
            ?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        val items = document.select(selector)
            .filter { item -> exclude.isNullOrBlank() || item.selectFirst(exclude) == null }
            .mapNotNull { toSummary(it, ctx, searchTitleSelector, searchCoverSelector) }
            .filter { titleExclude == null || !titleExclude.containsMatchIn(it.title) }
            .distinctBy { it.url }
            .let { if (query.text.isNotBlank()) filterSearchRelevant(it, query.text) else it }
        // Arama sonucunun boş olması geçerli bir sonuçtur (eşleşme yok); hata değildir.
        return MangaPage(
            items = items,
            next = if (hasPageToken) PageKey.Number(requested + 1) else null,
            total = items.size,
        )
    }

    /**
     * Aramayı JSON API'sinden okur. `searchApiUrl` şablonundaki `{query}` ve `{page}`
     * yer tutucuları doldurulur. Dizi yolu `searchApiItems` (varsayılan `results`),
     * alanlar `searchApiTitleField` / `searchApiUrlField` / `searchApiCoverField` ile
     * belirtilir; göreli değerler `searchApiUrlPrefix` / `searchApiCoverPrefix` ile
     * birleştirilir, sonra `baseUrl`e göre mutlaklaştırılır.
     */
    private suspend fun searchFromApi(
        ctx: EngineContext,
        query: SearchQuery,
        requested: Int,
        template: String,
        mode: String?,
    ): MangaPage {
        val hasPageToken = template.contains(PAGE_TOKEN)
        if (requested > 1 && !hasPageToken) {
            return MangaPage(items = emptyList(), next = null, total = 0)
        }
        val encoded = URLEncoder.encode(query.text, StandardCharsets.UTF_8).replace("+", "%20")
        var apiUrl = template.replace(QUERY_TOKEN, encoded)
        if (hasPageToken) apiUrl = apiUrl.replace(PAGE_TOKEN, requested.toString())
        apiUrl = applyFilterPlaceholders(ctx, apiUrl, query.filters, mode)
        val response = ctx.http.get(absolute(apiUrl, ctx))
        ensureOk(response, "search")
        val root = try {
            Json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "search", "API JSON çözülemedi")
        }
        val itemsPath = param(ctx, "searchApiItems", "search_api_items")
        val array = apiArray(root, itemsPath, DEFAULT_SEARCH_API_ITEMS)
            ?: throw ParseFailure(
                id,
                "search",
                "API yolunda dizi yok: ${itemsPath ?: DEFAULT_SEARCH_API_ITEMS}",
            )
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
            val url = absoluteOrNull(joinPrefix(urlPrefix, rawUrl), ctx) ?: return@mapNotNull null
            val cover = jsonStringAt(obj, coverField)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { absoluteOrNull(joinPrefix(coverPrefix, it), ctx) }
            MangaSummary(url = url, title = title, coverUrl = cover)
        }.distinctBy { it.url }
            .let { filterSearchRelevant(it, query.text) }
        return MangaPage(
            items = items,
            next = if (hasPageToken) PageKey.Number(requested + 1) else null,
            total = items.size,
        )
    }

    /** `a.b.c` yolunu JSON nesnesinde gezer; ilkel metin yoksa `null`. */
    private fun jsonStringAt(root: JsonElement, path: String): String? {
        var current: JsonElement = root
        for (segment in path.split('.')) {
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return (current as? JsonPrimitive)?.contentOrNull
    }

    private fun joinPrefix(prefix: String, value: String): String {
        if (prefix.isBlank()) return value
        if (value.startsWith("http://") || value.startsWith("https://") ||
            value.startsWith("data:") || value.startsWith("//")
        ) {
            return value
        }
        return prefix.trimEnd('/') + "/" + value.trimStart('/')
    }

    override suspend fun filters(ctx: EngineContext): FilterSchema {
        val groups = ArrayList<FilterGroup>()
        val genres = parseFilterOpts(optionParam(ctx, "genreOptions")).filter { it.value.isNotBlank() }
        if (genres.isNotEmpty()) {
            groups += FilterGroup("genres", "Türler", FilterType.CHECK, genres.map { FilterOption(it.value, it.label) })
        }
        val statuses = parseFilterOpts(optionParam(ctx, "statusOptions")).filter { it.value.isNotBlank() }
        if (statuses.isNotEmpty()) {
            groups += FilterGroup("status", "Durum", FilterType.SELECT, statuses.map { FilterOption(it.value, it.label) })
        }
        val types = parseFilterOpts(optionParam(ctx, "typeOptions")).filter { it.value.isNotBlank() }
        if (types.isNotEmpty()) {
            groups += FilterGroup("type", "Tür", FilterType.SELECT, types.map { FilterOption(it.value, it.label) })
        }
        val sorts = parseFilterOpts(optionParam(ctx, "sortOptions")).filter { it.value.isNotBlank() }
        if (sorts.isNotEmpty()) {
            groups += FilterGroup("sort", "Sıralama", FilterType.SORT, sorts.map { FilterOption(it.value, it.label) })
        }
        // 5.+ özel gruplar / bayraklar (yalnız ilgili yeni params varsa eklenir).
        val used = hashSetOf("genres", "status", "type", "sort")
        for (extra in extraFilters(ctx)) {
            val groupId = if (extra.id in used) "extra_${extra.param}" else extra.id
            if (!used.add(groupId)) continue
            val options = extra.options.map { FilterOption(it.value, it.label) }
            when (extra.type) {
                FilterType.TEXT -> groups += FilterGroup(groupId, extra.label, FilterType.TEXT)
                FilterType.TRI_STATE -> groups += FilterGroup(groupId, extra.label, FilterType.TRI_STATE)
                FilterType.CHECK -> if (options.isNotEmpty()) {
                    groups += FilterGroup(groupId, extra.label, FilterType.CHECK, options)
                }
                FilterType.SELECT -> if (options.isNotEmpty()) {
                    groups += FilterGroup(groupId, extra.label, FilterType.SELECT, options)
                }
                FilterType.SORT -> if (options.isNotEmpty()) {
                    groups += FilterGroup(groupId, extra.label, FilterType.SORT, options)
                }
            }
        }
        return FilterSchema(groups)
    }

    // ============================== Random ==============================

    override suspend fun random(ctx: EngineContext): MangaRef {
        val path = param(ctx, "randomPath", "random_path")
            ?: throw Unsupported(id, "random")
        val mode = param(ctx, "random.mode", "random_mode")?.lowercase(Locale.ROOT) ?: "redirect"
        val url = resolve(ctx, path)
        return when (mode) {
            "redirect" -> {
                val response = ctx.http.get(url)
                ensureOk(response, "random")
                val finalUrl = response.url.trim().takeIf {
                    it.startsWith("http://") || it.startsWith("https://")
                } ?: url
                MangaRef(url = finalUrl)
            }
            "list-pick" -> {
                val document = fetch(ctx, url, "random")
                val selector = param(ctx, "itemSelector", "item_selector")
                    ?: throw ParseFailure(id, "random", "itemSelector yok")
                val items = document.select(selector)
                    .mapNotNull { toSummary(it, ctx) }
                    .distinctBy { it.url }
                if (items.isEmpty()) throw ParseFailure(id, "random", "seçici boş: $selector")
                MangaRef(url = items[kotlin.random.Random.nextInt(items.size)].url)
            }
            "api" -> {
                val response = ctx.http.get(url)
                ensureOk(response, "random")
                val root = try {
                    Json.parseToJsonElement(response.body)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw ParseFailure(id, "random", "API JSON çözülemedi")
                }
                val itemsPath = param(ctx, "random.itemsPath", "random_items_path")
                    ?: throw ParseFailure(id, "random", "random.itemsPath yok")
                val array = jsonArrayAt(root, itemsPath)
                    ?: throw ParseFailure(id, "random", "API yolunda dizi yok: $itemsPath")
                val urlField = param(ctx, "random.urlField", "random_url_field") ?: "url"
                val urlPrefix = param(ctx, "random.urlPrefix", "random_url_prefix").orEmpty()
                val raw = array.firstNotNullOfOrNull { element ->
                    (element as? JsonObject)
                        ?.let { jsonStringAt(it, urlField)?.trim()?.takeIf { v -> v.isNotEmpty() } }
                } ?: throw ParseFailure(id, "random", "random öğe URL yok")
                MangaRef(url = absolute(joinPrefix(urlPrefix, raw), ctx))
            }
            else -> throw ParseFailure(id, "random", "bilinmeyen random.mode: $mode")
        }
    }

    // ============================== Filtre yardımcıları ==============================

    private fun filterMode(ctx: EngineContext): String? =
        filterParam(ctx, "filters.mode")?.lowercase(Locale.ROOT)

    /** `filters.<ad>` öncelikli; kısa `<ad>` ve snake/camel varyantları da okunur. */
    private fun optionParam(ctx: EngineContext, name: String): String? =
        filterParam(ctx, "filters.$name") ?: filterParam(ctx, name)

    /**
     * Sayfalama sorgu parametresi adı: açık `paginationParam` / `filters.paginationParam`,
     * yoksa `paginationPattern` içindeki `?ad={page}` anahtarı; o da yoksa `page`.
     */
    private fun paginationParam(ctx: EngineContext): String {
        filterParam(ctx, "filters.paginationParam")?.let { return it }
        filterParam(ctx, "paginationParam")?.let { return it }
        val pattern = param(ctx, "paginationPattern", "pagination_pattern") ?: return "page"
        val tokenIndex = pattern.indexOf(PAGE_TOKEN)
        if (tokenIndex < 0) return "page"
        val before = pattern.substring(0, tokenIndex)
        val sep = maxOf(before.lastIndexOf('?'), before.lastIndexOf('&'))
        if (sep < 0) return "page"
        val segment = before.substring(sep + 1)
        val eq = segment.lastIndexOf('=')
        if (eq <= 0) return "page"
        return segment.substring(0, eq).trim().ifEmpty { "page" }
    }

    private fun filterParam(ctx: EngineContext, key: String): String? {
        val snake = key.split('.').joinToString(".") { part ->
            part.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase(Locale.ROOT)
        }
        val parts = key.split('.', '_').filter { it.isNotEmpty() }
        val dottedCamel = if (parts.isEmpty()) {
            emptyList()
        } else {
            val camel = parts.first() + parts.drop(1).joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }
            listOf(camel, camel.replaceFirstChar { it.lowercase() })
        }
        val candidates = (listOf(key, key.replace('.', '_'), snake, snake.replace('.', '_')) + dottedCamel)
            .distinct()
        return candidates.firstNotNullOfOrNull { candidate ->
            ctx.param(candidate)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun firstFilterParam(ctx: EngineContext, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { filterParam(ctx, it) }

    /** `filters.customParam/extraOptions` ve numaralı `filters.extraN*` gruplarını okur. */
    private fun extraFilters(ctx: EngineContext): List<ExtraFilterConfig> {
        val out = ArrayList<ExtraFilterConfig>()
        val seen = HashSet<String>()
        fun add(config: ExtraFilterConfig) {
            if (config.param.isBlank() || !seen.add(config.id)) return
            out += config
        }

        val singleParam = firstFilterParam(ctx, "filters.customParam", "filters.extraParam")
        val singleOptions = firstFilterParam(
            ctx,
            "filters.customOptions",
            "filters.extraOptions",
        )
        val singleLabel = firstFilterParam(ctx, "filters.customLabel", "filters.extraLabel")
        val singleType = firstFilterParam(ctx, "filters.customType", "filters.extraType")
        val singleMulti = firstFilterParam(ctx, "filters.customMulti", "filters.extraMulti")
        val singleDefault = firstFilterParam(ctx, "filters.customDefault", "filters.extraDefault")
        if (singleParam != null || singleOptions != null) {
            add(
                buildExtraFilter(
                    param = singleParam ?: "extra",
                    label = singleLabel ?: "Ek Filtre",
                    rawOptions = singleOptions,
                    rawType = singleType,
                    rawMulti = singleMulti,
                    default = singleDefault,
                ),
            )
        }

        for (i in 1..MAX_EXTRA_FILTERS) {
            val param = firstFilterParam(
                ctx,
                "filters.extra${i}Param",
                "filters.extraParam$i",
                "filters.custom${i}Param",
                "filters.customParam$i",
            )
            val options = firstFilterParam(
                ctx,
                "filters.extra${i}Options",
                "filters.extraOptions$i",
                "filters.custom${i}Options",
                "filters.customOptions$i",
            )
            val label = firstFilterParam(
                ctx,
                "filters.extra${i}Label",
                "filters.extraLabel$i",
                "filters.custom${i}Label",
                "filters.customLabel$i",
            )
            val type = firstFilterParam(
                ctx,
                "filters.extra${i}Type",
                "filters.extraType$i",
                "filters.custom${i}Type",
                "filters.customType$i",
            )
            val multi = firstFilterParam(
                ctx,
                "filters.extra${i}Multi",
                "filters.extraMulti$i",
                "filters.custom${i}Multi",
                "filters.customMulti$i",
            )
            val default = firstFilterParam(
                ctx,
                "filters.extra${i}Default",
                "filters.extraDefault$i",
                "filters.custom${i}Default",
                "filters.customDefault$i",
            )
            if (param == null && options == null) continue
            if (param == null) continue
            add(
                buildExtraFilter(
                    param = param,
                    label = label ?: param,
                    rawOptions = options,
                    rawType = type,
                    rawMulti = multi,
                    default = default,
                ),
            )
        }

        val flagsRaw = firstFilterParam(ctx, "filters.flagOptions", "filters.flags")
        if (!flagsRaw.isNullOrBlank()) {
            for (flag in parseFlagOptions(flagsRaw)) add(flag)
        }
        return out
    }

    private fun buildExtraFilter(
        param: String,
        label: String,
        rawOptions: String?,
        rawType: String?,
        rawMulti: String?,
        default: String?,
    ): ExtraFilterConfig {
        val typeName = rawType?.trim()?.lowercase(Locale.ROOT)
        val multiName = rawMulti?.trim()?.lowercase(Locale.ROOT)
        var options = parseFilterOpts(rawOptions).filter { it.value.isNotBlank() }
        val type = when (typeName) {
            "text" -> FilterType.TEXT
            "tri", "tristate", "tri_state" -> FilterType.TRI_STATE
            "check", "checkbox", "flag", "flags" -> FilterType.CHECK
            "sort" -> FilterType.SORT
            "select" -> FilterType.SELECT
            else -> when {
                multiName == "repeat" || multiName == "comma" -> FilterType.CHECK
                options.size == 1 &&
                    options.first().value.lowercase(Locale.ROOT) in BOOLEAN_FLAG_VALUES ->
                    FilterType.CHECK
                else -> FilterType.SELECT
            }
        }
        if (type == FilterType.CHECK && options.isEmpty()) {
            val flagValue = default?.trim()?.takeIf { it.isNotEmpty() } ?: "true"
            options = listOf(FilterOpt(flagValue, label, null))
        }
        val multi = when (multiName) {
            "comma" -> "comma"
            "single" -> "single"
            "repeat" -> "repeat"
            else -> if (type == FilterType.CHECK) "repeat" else "single"
        }
        return ExtraFilterConfig(
            id = param,
            label = label.trim().ifEmpty { param },
            param = param,
            type = type,
            multi = multi,
            default = default?.trim()?.takeIf { it.isNotEmpty() },
            options = options,
        )
    }

    /** `filters.flagOptions`: `param|value|Label`, `param|Label` veya `param=value|Label`. */
    private fun parseFlagOptions(raw: String): List<ExtraFilterConfig> {
        val out = ArrayList<ExtraFilterConfig>()
        for (entry in raw.split(',')) {
            val text = entry.trim()
            if (text.isEmpty()) continue
            val eq = text.indexOf('=')
            val pipe = text.split('|')
            val param: String
            var value = "true"
            val label: String
            when {
                eq > 0 -> {
                    param = text.substring(0, eq).trim()
                    val rest = text.substring(eq + 1).split('|')
                    value = rest.getOrNull(0)?.trim().orEmpty().ifEmpty { "true" }
                    label = rest.getOrNull(1)?.trim().orEmpty().ifEmpty { param }
                }
                pipe.size >= 3 -> {
                    param = pipe[0].trim()
                    value = pipe[1].trim().ifEmpty { "true" }
                    label = pipe[2].trim().ifEmpty { param }
                }
                pipe.size == 2 -> {
                    param = pipe[0].trim()
                    label = pipe[1].trim().ifEmpty { param }
                }
                else -> {
                    param = text
                    label = text
                }
            }
            if (param.isEmpty()) continue
            out += ExtraFilterConfig(
                id = param,
                label = label,
                param = param,
                type = FilterType.CHECK,
                multi = "repeat",
                default = null,
                options = listOf(FilterOpt(value, label, null)),
            )
        }
        return out
    }

    private fun extraValues(
        filters: Map<String, Set<String>>,
        extra: ExtraFilterConfig,
        index: Int,
    ): List<String> {
        val keys = listOf(
            extra.id,
            extra.param,
            extra.label,
            "extra${index + 1}",
            "extra_${extra.param}",
        )
            .filter { it.isNotBlank() }
            .distinct()
        return keys.flatMap { filters[it].orEmpty() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun extraSelections(
        ctx: EngineContext,
        filters: Map<String, Set<String>>,
    ): List<Pair<ExtraFilterConfig, List<String>>> =
        extraFilters(ctx).mapIndexed { index, extra ->
            val selected = extraValues(filters, extra, index)
            extra to selected.ifEmpty { listOfNotNull(extra.default) }
        }

    private fun listSortQuery(ctx: EngineContext, kind: ListKind): String? {
        val sortParamName = filterParam(ctx, "filters.sortParam") ?: return null
        val wanted = when (kind) {
            ListKind.POPULAR -> listOf("popular")
            ListKind.LATEST -> listOf("latest", "update")
            ListKind.CATALOG -> return null
        }
        val opt = parseFilterOpts(optionParam(ctx, "sortOptions"))
            .firstOrNull { it.value.lowercase(Locale.ROOT) in wanted }
            ?: return null
        if (opt.target != null && opt.target.startsWith("/")) return null
        return enc(sortParamName) + "=" + enc(opt.value)
    }

    private fun filteredListUrl(
        ctx: EngineContext,
        mode: String,
        filters: Map<String, Set<String>>,
        page: Int,
        text: String?,
    ): String? {
        val pairs = ArrayList<Pair<String, String>>()
        val genres = valuesOf(filters, "genres", "genre", "turler")
        val sortValue = firstValue(filters, "sort", "sirala", "order")
        val sortOpt = parseFilterOpts(optionParam(ctx, "sortOptions"))
            .firstOrNull { it.value == sortValue }
        val genrePattern = filterParam(ctx, "filters.genreUrlPattern")

        if (mode == "links") {
            if (sortOpt?.target != null) {
                return resolve(ctx, sortOpt.target.replace(PAGE_TOKEN, page.toString()))
            }
            if (genres.isNotEmpty() && genrePattern != null && genrePattern.contains("{genre}")) {
                return resolve(ctx, genrePattern.replace("{genre}", enc(genres.first())))
            }
        }

        if (!text.isNullOrBlank()) {
            val textParam = filterParam(ctx, "filters.searchQueryParam") ?: "q"
            pairs += textParam to text
        }
        if (genres.isNotEmpty()) {
            val genreParam = filterParam(ctx, "filters.genreParam")
            if (genreParam != null) {
                val multi = filterParam(ctx, "filters.genreMulti")?.lowercase(Locale.ROOT) ?: "repeat"
                when (multi) {
                    "comma" -> pairs += genreParam to genres.joinToString(",")
                    "single" -> pairs += genreParam to genres.first()
                    else -> genres.forEach { pairs += genreParam to it }
                }
            } else if (genrePattern != null && genrePattern.contains("{genre}")) {
                val target = resolve(ctx, genrePattern.replace("{genre}", enc(genres.first())))
                return appendQuery(ctx, target, pairs, page)
            } else {
                pairs += (filterParam(ctx, "filters.genreParam") ?: "genre") to genres.first()
            }
        }
        firstValue(filters, "status")?.let {
            pairs += (filterParam(ctx, "filters.statusParam") ?: "status") to it
        }
        val typeValue = firstValue(filters, "type")
        val typePath = typeValue?.let { typePathFor(ctx, it) }
        if (typeValue != null && typePath == null) {
            pairs += (filterParam(ctx, "filters.typeParam") ?: "type") to typeValue
        }
        // Ek gruplar / bayraklar (5.+): seçili değer, yoksa tanımlı varsayılan.
        extraSelections(ctx, filters).forEach { (extra, values) ->
            if (values.isEmpty()) return@forEach
            pairs.removeAll { it.first == extra.param }
            when (extra.multi) {
                "comma" -> pairs += extra.param to values.joinToString(",")
                "single" -> pairs += extra.param to values.first()
                else -> values.forEach { pairs += extra.param to it }
            }
        }
        if (!sortValue.isNullOrBlank()) {
            val sortParamName = filterParam(ctx, "filters.sortParam") ?: "sort"
            val target = sortOpt?.target
            if (target != null && target.startsWith("?")) {
                target.removePrefix("?").split("&").forEach { part ->
                    val i = part.indexOf('=')
                    if (i > 0) pairs += part.substring(0, i) to part.substring(i + 1)
                }
            } else if (target != null) {
                return appendQuery(ctx, resolve(ctx, target), pairs, page)
            } else {
                pairs += sortParamName to sortValue
            }
        }
        val action = typePath
            ?: filterParam(ctx, "filters.actionPath")
            ?: filterParam(ctx, "filters.listPath")
            ?: param(ctx, "listPath", "list_path")
            ?: "/"
        val paginationTemplate = filteredPaginationPath(ctx)
        if (page > 1 && paginationTemplate != null) {
            val pageUrl = paginationPageUrl(ctx, action, paginationTemplate, page)
            return appendQuery(ctx, pageUrl, pairs, 1)
        }
        return appendQuery(ctx, resolve(ctx, action), pairs, page)
    }

    /** Seçili tipe göre actionPath: `typeOptions` üçüncü alanı veya `filters.typePaths`. */
    private fun typePathFor(ctx: EngineContext, typeValue: String): String? {
        val typeOpt = parseFilterOpts(optionParam(ctx, "typeOptions"))
            .firstOrNull { it.value == typeValue }
        typeOpt?.target?.takeIf { it.isNotEmpty() && !it.startsWith("?") }?.let { return it }
        val raw = firstFilterParam(ctx, "filters.typePaths", "filters.typePath", "filters.typeActionPaths")
            ?: return null
        for (entry in raw.split(',')) {
            val text = entry.trim()
            if (text.isEmpty()) continue
            val sep = text.indexOf('=').takeIf { it > 0 }
                ?: text.indexOf('|').takeIf { it > 0 }
                ?: continue
            val key = text.substring(0, sep).trim()
            val target = text.substring(sep + 1).trim()
            if (key == typeValue && target.isNotEmpty()) return target
        }
        return null
    }

    /**
     * Filtreli sayfalarda yol tabanlı sayfalama şablonu: önce `filters.paginationPath`,
     * yoksa açık sayfalama sorgu parametresi tanımlı değilse `paginationPattern` içindeki
     * saf yol `{page}` deseni.
     */
    private fun filteredPaginationPath(ctx: EngineContext): String? {
        filterParam(ctx, "filters.paginationPath")?.let { return it }
        if (filterParam(ctx, "filters.paginationParam") != null ||
            filterParam(ctx, "paginationParam") != null
        ) {
            return null
        }
        val pattern = param(ctx, "paginationPattern", "pagination_pattern") ?: return null
        if (!pattern.contains(PAGE_TOKEN) || pattern.contains('?')) return null
        return pattern.takeIf {
            it.contains("/$PAGE_TOKEN") || it.trimStart('/').startsWith(PAGE_TOKEN)
        }
    }

    private fun paginationPageUrl(
        ctx: EngineContext,
        actionPath: String,
        template: String,
        page: Int,
    ): String {
        val filled = template.replace(PAGE_TOKEN, page.toString())
        if (filled.startsWith("http://") || filled.startsWith("https://")) return resolve(ctx, filled)
        val action = actionPath.trim()
        val actionIsAbsolute = action.startsWith("http://") || action.startsWith("https://")
        val actionPathOnly = if (actionIsAbsolute) {
            runCatching { URI(action).path.orEmpty() }.getOrDefault("")
        } else {
            action
        }
        val actionNorm = actionPathOnly.trimEnd('/')
        val actionRel = actionNorm.trimStart('/')
        val filledRel = filled.trimStart('/')
        if (actionRel.isNotEmpty() && (filledRel == actionRel || filledRel.startsWith("$actionRel/"))) {
            return resolve(ctx, "/" + filledRel)
        }
        if (actionIsAbsolute) return action.trimEnd('/') + "/" + filledRel
        if (actionNorm.isEmpty() || actionNorm == "/") return resolve(ctx, "/" + filledRel)
        return resolve(ctx, actionNorm + "/" + filledRel)
    }

    private fun appendQuery(
        ctx: EngineContext,
        base: String,
        pairs: List<Pair<String, String>>,
        page: Int,
    ): String {
        val all = ArrayList(pairs)
        val pageParam = paginationParam(ctx)
        if (page > 1 && all.none { it.first == pageParam } && !base.hasQueryParam(pageParam)) {
            all += pageParam to page.toString()
        }
        if (all.isEmpty()) return base
        val query = all.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
        return base + (if (base.contains("?")) "&" else "?") + query
    }

    private fun String.hasQueryParam(name: String): Boolean {
        val query = substringBefore('#').substringAfter('?', "")
        if (query.isEmpty()) return false
        return query.split('&').any { it.substringBefore('=') == name }
    }

    private fun sortValueMap(ctx: EngineContext, value: String): String {
        if (value.isBlank()) return ""
        val mapRaw = filterParam(ctx, "filters.sortValueMap").orEmpty()
        return mapRaw.split(',')
            .mapNotNull { part ->
                val i = part.indexOf('=')
                if (i > 0) part.substring(0, i).trim() to part.substring(i + 1).trim() else null
            }
            .firstOrNull { it.first == value }
            ?.second ?: value
    }

    /**
     * `searchApiUrl` şablonundaki `{genre}`, `{status}`, `{type}`, `{sort}` yer
     * tutucularını seçili filtre değerleriyle doldurur. Değer yoksa şablondaki
     * ilgili sorgu parametresi atılır; `{genre}` için `filters.genreMulti`
     * ("repeat" varsayılan, "comma", "single") uygulanır. `filters.mode=api`
     * veya şablonda en az bir filtre yer tutucusu varsa, şablonda karşılığı
     * olmayan seçili filtreler `filters.*Param` (varsayılan `genre/status/type/sort`)
     * adıyla sorguya eklenir.
     */
    private fun applyFilterPlaceholders(
        ctx: EngineContext,
        template: String,
        filters: Map<String, Set<String>>,
        mode: String?,
    ): String {
        val genres = valuesOf(filters, "genres", "genre", "turler")
        val status = firstValue(filters, "status")
        val type = firstValue(filters, "type")
        val sort = sortValueMap(ctx, firstValue(filters, "sort", "sirala", "order").orEmpty())
        val extras = extraSelections(ctx, filters)
        val extraOverrideKeys = extras
            .filter { (_, values) -> values.isNotEmpty() }
            .map { (extra, _) -> extra.param }
            .toSet()
        val tokenValues: Map<String, List<String>> = linkedMapOf(
            GENRE_TOKEN to genres,
            STATUS_TOKEN to listOfNotNull(status),
            TYPE_TOKEN to listOfNotNull(type),
            SORT_TOKEN to listOfNotNull(sort.takeIf { it.isNotBlank() }),
        )
        val presentTokens = tokenValues.filterKeys { template.contains(it) }.keys
        val appendMissing = presentTokens.isNotEmpty() || mode == "api"

        fun replaceText(text: String): String = tokenValues.entries.fold(text) { acc, (token, values) ->
            if (acc.contains(token)) acc.replace(token, enc(values.firstOrNull().orEmpty())) else acc
        }

        val hashIndex = template.indexOf('#')
        val body = if (hashIndex >= 0) template.substring(0, hashIndex) else template
        val fragment = if (hashIndex >= 0) template.substring(hashIndex) else ""
        val queryIndex = body.indexOf('?')
        val rawBase = if (queryIndex >= 0) body.substring(0, queryIndex) else body
        val rawQuery = if (queryIndex >= 0) body.substring(queryIndex + 1) else ""

        val outBase = replaceText(rawBase)
        val outParts = ArrayList<String>()
        val outKeys = HashSet<String>()

        fun addPair(key: String, value: String) {
            if (key.isEmpty()) return
            outParts += "$key=$value"
            outKeys += key
        }

        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq < 0) {
                    val replaced = replaceText(pair)
                    if (replaced.isNotEmpty()) outParts += replaced
                    continue
                }
                val rawKey = pair.substring(0, eq)
                val rawValue = pair.substring(eq + 1)
                // Seçili/varsayılan ek filtre aynı adlı şablon değerini geçersiz kılar.
                if (rawKey.trim() in extraOverrideKeys) continue
                val outKey = replaceText(rawKey)
                val token = tokenValues.keys.firstOrNull { rawValue == it }
                if (token != null) {
                    val values = tokenValues[token].orEmpty()
                    if (values.isEmpty()) continue
                    if (token == GENRE_TOKEN && values.size > 1) {
                        when (filterParam(ctx, "filters.genreMulti")?.lowercase(Locale.ROOT)) {
                            "comma" -> addPair(outKey, enc(values.joinToString(",")))
                            "single" -> addPair(outKey, enc(values.first()))
                            else -> values.forEach { addPair(outKey, enc(it)) }
                        }
                    } else {
                        addPair(outKey, enc(values.first()))
                    }
                } else if (tokenValues.keys.any { rawValue.contains(it) || rawKey.contains(it) }) {
                    addPair(outKey, replaceText(rawValue))
                } else {
                    outParts += pair
                    outKeys += rawKey
                }
            }
        }

        if (appendMissing) {
            fun appendValues(configKey: String, defaultParam: String, values: List<String>, isGenre: Boolean) {
                if (values.isEmpty()) return
                val paramName = filterParam(ctx, "filters.$configKey") ?: defaultParam
                if (paramName in outKeys) return
                if (isGenre && values.size > 1) {
                    when (filterParam(ctx, "filters.genreMulti")?.lowercase(Locale.ROOT)) {
                        "comma" -> outParts += enc(paramName) + "=" + enc(values.joinToString(","))
                        "single" -> outParts += enc(paramName) + "=" + enc(values.first())
                        else -> values.forEach { outParts += enc(paramName) + "=" + enc(it) }
                    }
                } else {
                    outParts += enc(paramName) + "=" + enc(values.first())
                }
                outKeys += paramName
            }
            if (GENRE_TOKEN !in presentTokens) appendValues("genreParam", "genre", genres, isGenre = true)
            if (STATUS_TOKEN !in presentTokens) {
                appendValues("statusParam", "status", listOfNotNull(status), isGenre = false)
            }
            if (TYPE_TOKEN !in presentTokens) appendValues("typeParam", "type", listOfNotNull(type), isGenre = false)
            if (SORT_TOKEN !in presentTokens) {
                appendValues("sortParam", "sort", listOfNotNull(sort.takeIf { it.isNotBlank() }), isGenre = false)
            }
            for ((extra, values) in extras) {
                if (values.isEmpty()) continue
                val paramName = extra.param
                if (paramName in outKeys) continue
                when (extra.multi) {
                    "comma" -> outParts += enc(paramName) + "=" + enc(values.joinToString(","))
                    "single" -> outParts += enc(paramName) + "=" + enc(values.first())
                    else -> values.forEach { outParts += enc(paramName) + "=" + enc(it) }
                }
                outKeys += paramName
            }
        }

        val query = outParts.joinToString("&")
        return outBase + (if (query.isEmpty()) "" else "?" + query) + fragment
    }

    private fun firstValue(filters: Map<String, Set<String>>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            filters[key]?.firstOrNull { it.isNotBlank() }?.trim()
        }

    private fun valuesOf(filters: Map<String, Set<String>>, vararg keys: String): List<String> =
        keys.flatMap { key -> filters[key].orEmpty() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    // ============================== Detay ==============================

    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails {
        val url = absolute(ref.url, ctx)
        val document = fetch(ctx, url, "details")
        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseFailure(id, "details", "başlık yok (h1 / og:title)")

        val cover = param(ctx, "detailsCoverSelector", "details_cover_selector")
            ?.let { selector -> document.selectFirst(selector) }
            ?.let { element ->
                element.attr("data-src").ifBlank { element.attr("src") }
                    .takeIf { it.isNotBlank() }
            }
            ?.let { absoluteOrNull(it, ctx) }
            ?: document.selectFirst("meta[property=og:image]")
                ?.attr("content")
                ?.let { absoluteOrNull(it, ctx) }
        val description = document.selectFirst("meta[name=description]")
            ?.attr("content")
            ?.trim()
            ?.ifBlank { null }

        val nativeId = ref.nativeId?.takeIf { it.isNotBlank() }
            ?: url.substringBefore('#').substringBefore('?').trimEnd('/').substringAfterLast('/')
                .takeIf { it.isNotBlank() }
        return MangaDetails(
            ref = MangaRef(url = url, nativeId = nativeId),
            title = title,
            coverUrl = cover,
            description = description,
            author = null,
            artist = null,
            status = PublicationStatus.UNKNOWN,
        )
    }

    // ============================== Bölümler ==============================

    /**
     * Bölüm listesi tek sayfadır; `paginationPattern` yalnız manga listesi içindir.
     * Sayfa 2 istenirse boş sayfa döner (yeniden istek atılmaz).
     */
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage {
        val requested = pageNumber(page, "chapters")
        // SPA modu: bölüm listesi JSON uçtan geliyorsa HTML/RSC yolu atlanır.
        val apiTemplate = param(ctx, "chaptersApiUrl", "chapters_api_url")
        if (apiTemplate != null) return chaptersFromApi(ctx, ref, requested, apiTemplate)
        if (requested > 1) return ChapterPage(items = emptyList(), next = null, total = 0)

        val url = absolute(ref.url, ctx)
        param(ctx, "chapterRscPattern", "chapter_rsc_pattern")?.let { pattern ->
            return chaptersFromRsc(ctx, url, ref, pattern)
        }
        val selector = requireSelector(ctx, "chapterSelector", "chapter_selector")
        val document = fetch(ctx, url, "chapters")
        val candidates = document.select(selector).mapNotNull { element ->
            chapterUrlOf(element, ctx)?.let { element to it }
        }
        val items = candidates.mapNotNull { (element, chapterUrl) ->
            val name = chapterName(element) ?: return@mapNotNull null
            ChapterRef(
                url = chapterUrl,
                name = name,
                number = chapterNumber(name, chapterUrl),
                manga = ref,
                locked = false,
            )
        }.groupBy { it.url }.values.map { group ->
            // Aynı URL'de CTA ile gerçek satır varsa bölüm işaretçili adı seç; ilk satırın yerini koru.
            group.firstOrNull { CHAPTER_LABEL_REGEX.containsMatchIn(it.name) } ?: group.first()
        }
        // CTA geri dönüşü: seçici yalnızca "Okumaya Başla" gibi CTA'ları eşlediyse (MonoManga) liste
        // boş kalmasın; adı URL'den türet: "/bolum-107" → "Bölüm 107". Gerçek satır varsa çalışmaz.
        val fallback = if (items.isEmpty()) {
            candidates.mapNotNull { (element, chapterUrl) ->
                val name = nameFromUrl(chapterUrl) ?: cleanChapterName(element.text()) ?: return@mapNotNull null
                ChapterRef(
                    url = chapterUrl,
                    name = name,
                    number = chapterNumber(name, chapterUrl),
                    manga = ref,
                    locked = false,
                )
            }.distinctBy { it.url }
        } else {
            emptyList()
        }
        if (items.isEmpty() && fallback.isEmpty()) throw ParseFailure(id, "chapters", "seçici boş: $selector")
        val result = items.ifEmpty { fallback }
        // Bazı siteler (ör. nyxscans) bölüm listesini numaraya göre karışık döndürüyor
        // (11 -> 8 -> 10 -> 9). Yalnız sıra ne artan ne azalan ise numaraya göre azalan
        // sırala; monoton listeler site sırasını korur (Madara sortMixedChapters kuralı).
        val sortMixed = param(ctx, "chapters.sortMixed", "chapters_sort_mixed")
            ?.let { it.equals("true", ignoreCase = true) || it == "1" } ?: false
        val sorted = if (sortMixed && result.size > 1 && result.all { it.number != null }) {
            val numbers = result.map { it.number!! }
            val desc = numbers.zipWithNext().all { (a, b) -> a >= b }
            val asc = numbers.zipWithNext().all { (a, b) -> a <= b }
            if (!desc && !asc) result.sortedByDescending { it.number } else result
        } else {
            result
        }
        return ChapterPage(items = applyChapterLocks(ctx, document, sorted), next = null, total = sorted.size)
    }

    /**
     * Bölüm listesini JSON API'sinden okur. `chaptersApiUrl` şablonundaki `{manga}`
     * ve `{page}` yer tutucuları doldurulur. `{manga}` değeri `ref.nativeId`, yoksa
     * manga URL'sinin son yol parçasıdır.
     *
     * Dizi yolu `chaptersApiItems` (varsayılan `chapters`), alanlar
     * `chapterApiNumberField` (varsayılan `number`), `chapterApiTitleField`
     * (varsayılan `title`) ve `chapterApiUrlField` (varsayılan `url`) ile belirtilir;
     * göreli URL değeri `chapterApiUrlPrefix` ile birleştirilir. Başlık boşsa ad
     * numaradan ("Bölüm N"), o da yoksa URL'den türetilir.
     */
    private suspend fun chaptersFromApi(
        ctx: EngineContext,
        ref: MangaRef,
        requested: Int,
        template: String,
    ): ChapterPage {
        val hasPageToken = template.contains(PAGE_TOKEN)
        if (requested > 1 && !hasPageToken) {
            return ChapterPage(items = emptyList(), next = null, total = 0)
        }
        val mangaKey = mangaKeyOf(ref)
            ?: throw ParseFailure(id, "chapters", "manga anahtarı yok: ${ref.url}")
        var apiUrl = template.replace(MANGA_TOKEN, mangaKey)
        if (hasPageToken) apiUrl = apiUrl.replace(PAGE_TOKEN, requested.toString())
        val response = ctx.http.get(absolute(apiUrl, ctx))
        ensureOk(response, "chapters")
        val root = try {
            Json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "chapters", "API JSON çözülemedi")
        }
        val itemsPath = param(ctx, "chaptersApiItems", "chapters_api_items") ?: DEFAULT_CHAPTERS_API_ITEMS
        val array = jsonArrayAt(root, itemsPath)
            ?: throw ParseFailure(id, "chapters", "API yolunda dizi yok: $itemsPath")
        val numberField = param(ctx, "chapterApiNumberField", "chapter_api_number_field") ?: "number"
        val titleField = param(ctx, "chapterApiTitleField", "chapter_api_title_field") ?: "title"
        val urlField = param(ctx, "chapterApiUrlField", "chapter_api_url_field") ?: "url"
        val urlPrefix = param(ctx, "chapterApiUrlPrefix", "chapter_api_url_prefix").orEmpty()
        val items = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val rawUrl = jsonStringAt(obj, urlField)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val chapterUrl = absoluteOrNull(joinPrefix(urlPrefix, rawUrl), ctx)
                ?: return@mapNotNull null
            val numberText = jsonStringAt(obj, numberField)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.replace(',', '.')
            val number = numberText?.toDoubleOrNull()
            val title = jsonStringAt(obj, titleField)?.trim()?.takeIf { it.isNotEmpty() }
            val name = when {
                title != null -> title
                numberText != null -> "Bölüm $numberText"
                else -> nameFromUrl(chapterUrl)
            } ?: return@mapNotNull null
            ChapterRef(
                url = chapterUrl,
                name = name,
                number = number ?: chapterNumber(name, chapterUrl),
                manga = ref,
                locked = false,
            )
        }.distinctBy { it.url }
        if (items.isEmpty()) throw ParseFailure(id, "chapters", "API bölüm listesi boş: $itemsPath")
        return ChapterPage(
            items = items,
            next = if (hasPageToken) PageKey.Number(requested + 1) else null,
            total = items.size,
        )
    }

    /** `{manga}` değeri: nativeId, yoksa URL'nin son yol parçası (sorgu/çapa atılır). */
    private fun mangaKeyOf(ref: MangaRef): String? {
        ref.nativeId?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val path = ref.url.substringBefore('#').substringBefore('?').trimEnd('/')
        return path.substringAfterLast('/').takeIf { it.isNotEmpty() }
    }

    /**
     * Sayfa listesini JSON API'sinden okur. `pagesApiUrl` şablonundaki `{chapter}`
     * yer tutucusu bölüm anahtarıyla doldurulur; anahtar `chapter.url`nin sorgu ve
     * çapası atılmış son yol parçasıdır (ör. `107`). Dizi yolu `pagesApiItems`
     * (varsayılan `pages`), URL alanı `pageApiUrlField` (varsayılan `image_url`;
     * eski ad `pageApiFieldUrl` de okunur) ile belirtilir; `pageApiUrlPrefix`
     * göreli değerlerin önüne eklenir.
     */
    private suspend fun pagesFromApiTemplate(
        ctx: EngineContext,
        chapter: ChapterRef,
        template: String,
    ): List<PageRef> {
        val chapterKey = chapterKeyOf(chapter.url)
        val apiUrl = template.replace(CHAPTER_TOKEN, chapterKey)
        val response = ctx.http.get(absolute(apiUrl, ctx))
        ensureOk(response, "pages")
        val root = try {
            Json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "API JSON çözülemedi")
        }
        val itemsPath = param(ctx, "pagesApiItems", "pages_api_items") ?: DEFAULT_PAGES_API_ITEMS
        val field = param(ctx, "pageApiUrlField", "page_api_url_field")
            ?: param(ctx, "pageApiFieldUrl", "page_api_field_url")
            ?: DEFAULT_PAGE_API_FIELD
        val prefix = param(ctx, "pageApiUrlPrefix", "page_api_url_prefix").orEmpty()
        val array = jsonArrayAt(root, itemsPath)
            ?: throw ParseFailure(id, "pages", "API yolunda dizi yok: $itemsPath")
        val urls = array.mapNotNull { element ->
            val value = (element as? JsonObject)?.get(field)?.jsonPrimitive?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            absoluteOrNull(joinPrefix(prefix, value), ctx)
        }.distinct()
        if (urls.isEmpty()) {
            throw ParseFailure(id, "pages", "API görsel listesi boş: $itemsPath.$field")
        }
        val referer = absoluteOrNull(chapter.url, ctx) ?: ctx.baseUrl
        return urls.mapIndexed { index, pageUrl ->
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = referer,
            )
        }
    }

    /** `{chapter}` değeri: sorgu/çapası atılmış son yol parçası; yol yoksa ham değer. */
    private fun chapterKeyOf(raw: String): String {
        val value = raw.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        return value.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: value
    }

    /**
     * `chapterLockPattern` doluysa detay HTML'indeki RSC/JSON kilit alanlarını okuyup
     * bölüm numarasına göre eşler. Desen eşleşmezse liste olduğu gibi döner.
     */
    private fun applyChapterLocks(
        ctx: EngineContext,
        document: JsoupDocument,
        items: List<ChapterRef>,
    ): List<ChapterRef> {
        val pattern = param(ctx, "chapterLockPattern", "chapter_lock_pattern") ?: return items
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "chapters", "geçersiz chapterLockPattern")
        }
        val text = document.html()
            .replace("\\\"", "\"")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
        val locks = regex.findAll(text).mapNotNull { match ->
            val number = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
            val locked = match.groupValues.getOrNull(2)?.equals("true", ignoreCase = true) ?: false
            number to locked
        }.toMap()
        if (locks.isEmpty()) return items
        return items.map { item -> item.number?.let { locks[it] }?.let { item.copy(locked = it) } ?: item }
    }

    /**
     * Bölüm listesini detay sayfasına gömülü JSON/RSC verisinden regex ile çıkarır.
     *
     * `chapterRscPattern` grupları: 1=bölüm numarası, 2=başlık, 3=URL veya slug.
     * Üçüncü grup mutlak URL ya da `/` ile başlıyorsa kök URL'ye, aksi halde detay
     * sayfası URL'sinin altına çözülür (MonoManga: `/manga/{eser}/bolum-107`).
     * Eşleşme yoksa `ParseFailure` fırlatılır; DOM yolu yalnız parametre yokken çalışır.
     */
    private suspend fun chaptersFromRsc(
        ctx: EngineContext,
        detailUrl: String,
        ref: MangaRef,
        pattern: String,
    ): ChapterPage {
        val response = ctx.http.get(detailUrl)
        ensureOk(response, "chapters")
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "chapters", "geçersiz chapterRscPattern")
        }
        val decoded = response.body
            .replace("\\\"", "\"")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
        val items = regex.findAll(decoded).mapNotNull { match ->
            val numberText = match.groupValues.getOrNull(1)?.trim()?.replace(',', '.') ?: ""
            val title = match.groupValues.getOrNull(2)?.trim().orEmpty()
            val target = match.groupValues.getOrNull(3)?.trim().orEmpty()
            if (target.isEmpty()) return@mapNotNull null
            val chapterUrl = rscChapterUrl(target, detailUrl, ctx) ?: return@mapNotNull null
            val name = when {
                title.isNotEmpty() && numberText.isNotEmpty() -> "Bölüm $numberText: $title"
                title.isNotEmpty() -> title
                numberText.isNotEmpty() -> "Bölüm $numberText"
                else -> nameFromUrl(chapterUrl)
            } ?: return@mapNotNull null
            ChapterRef(
                url = chapterUrl,
                name = name,
                number = numberText.toDoubleOrNull() ?: chapterNumber(name, chapterUrl),
                manga = ref,
                locked = false,
            )
        }.distinctBy { it.url }.toList()
        if (items.isEmpty()) throw ParseFailure(id, "chapters", "chapterRscPattern eşleşmedi")
        return ChapterPage(items = items, next = null, total = items.size)
    }

    /** RSC bölüm hedefini URL'ye çevirir; slug detay sayfasının altına eklenir. */
    private fun rscChapterUrl(target: String, detailUrl: String, ctx: EngineContext): String? {
        val value = target.trim()
        if (value.startsWith("http://") || value.startsWith("https://") || value.startsWith("/")) {
            return absoluteOrNull(value, ctx)
        }
        return absoluteOrNull(detailUrl.trimEnd('/') + "/" + value, ctx)
    }

    // ============================== Sayfalar ==============================

    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): List<PageRef> {
        if (chapter.locked) throw Locked(id, chapter.url)
        val templateApiUrl = param(ctx, "pagesApiUrl", "pages_api_url")
        if (templateApiUrl != null) return pagesFromApiTemplate(ctx, chapter, templateApiUrl)
        val apiTemplate = param(ctx, "pageApiUrl", "page_api_url")
        if (apiTemplate != null) return pagesFromApi(ctx, chapter, apiTemplate)

        val jsonPattern = param(ctx, "readerJsonPattern", "reader_json_pattern")
        if (jsonPattern != null) return pagesFromHtmlJson(ctx, chapter, jsonPattern)

        val selector = requireSelector(ctx, "readerSelector", "reader_selector")
        val url = absolute(chapter.url, ctx)
        val response = ctx.http.get(url)
        ensureOk(response, "pages")
        val document = Jsoup.parse(response.body, response.url)
        val urls = document.select(selector).mapNotNull { element ->
            val raw = element.attr("data-src").ifBlank { element.attr("src") }
            absoluteOrNull(raw, ctx)
        }.distinct()
        if (urls.isEmpty()) {
            // Seçici yanlış değil: premium/üyelik duvarı okuyucuda hiç görsel bırakmıyor.
            // Kilit işaretlerinden biri gövdedeyse ParseFailure yerine Locked fırlatılır;
            // seçici eşleşme döndürdüğünde bu kontrol yapılmaz (serbest sayfa korunur).
            if (hasReaderLock(response.body, hasImages = false, hasPayload = false)) {
                throw Locked(id, chapter.url)
            }
            throw ParseFailure(id, "pages", "seçici boş: $selector")
        }
        return urls.mapIndexed { index, pageUrl ->
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = url,
            )
        }
    }

    /**
     * Sayfa URL'lerini bölüm HTML'ine gömülü JSON'dan regex ile çıkarır.
     * `readerJsonPattern` ilk grubu URL olmalıdır. HTML'deki kaçışlı tırnaklar
     * (`\"`) düz tırnağa çevrilerek ikinci kez denenir.
     */
    private suspend fun pagesFromHtmlJson(
        ctx: EngineContext,
        chapter: ChapterRef,
        pattern: String,
    ): List<PageRef> {
        val chapterUrl = absolute(chapter.url, ctx)
        val response = ctx.http.get(chapterUrl)
        ensureOk(response, "pages")
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "geçersiz readerJsonPattern")
        }
        val decoded = response.body
            .replace("\\\"", "\"")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
        val texts = listOf(response.body, decoded)
        val urlPrefix = param(ctx, "readerUrlPrefix", "reader_url_prefix")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        val urls = texts.asSequence()
            .flatMap { text ->
                regex.findAll(text).mapNotNull { match ->
                    match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                }
            }
            .mapNotNull { raw ->
                // Bazı siteler göreli yolu farklı bir CDN köküne bağlar
                // (MonoManga: chapters/... -> https://cdn.monomanga.com.tr/...).
                // Önek yoksa eski davranış: bölüm URL'sine göre çöz.
                if (urlPrefix != null && !raw.startsWith("http://") && !raw.startsWith("https://")) {
                    urlPrefix.trimEnd('/') + "/" + raw.trimStart('/')
                } else {
                    absoluteOrNull(raw, ctx)
                }
            }
            .distinct()
            .toList()
        if (urls.isEmpty()) throw ParseFailure(id, "pages", "readerJsonPattern eşleşmedi")
        // Seed/grid çifti varsa görsel hattına taşınır. URL deseni bölüm dışı
        // öneri görsellerini de yakalayabilir (MangaDenizi'nde sonraki bölümün
        // 3 önizlemesi URL listesinin SONUNA düşer); seed sayısı daha azsa ilk
        // N URL sayfa kabul edilir. Seed URL'den fazlaysa eşleştirme yapılmaz.
        val seeds = readerSeeds(ctx, response.body, decoded)
        val pageUrls = when {
            seeds.isEmpty() -> urls
            seeds.size <= urls.size -> urls.take(seeds.size)
            else -> urls
        }
        val usableSeeds = if (seeds.size <= urls.size) seeds else emptyList()
        val tileGrid = param(ctx, "readerTileGrid", "reader_tile_grid")
            ?.toIntOrNull()
            ?.takeIf { it >= 1 }
            ?: DEFAULT_TILE_GRID
        return pageUrls.mapIndexed { index, pageUrl ->
            val seed = usableSeeds.getOrNull(index)
            val headers = if (seed == null) {
                emptyMap()
            } else {
                mapOf(TileScramble.HEADER to "$tileGrid:$seed")
            }
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = chapterUrl,
                headers = headers,
            )
        }
    }

    /**
     * `readerSeedPattern` eşleşmelerini sırayla toplar.
     *
     * MangaDenizi Nuxt verisi `devalue` biçimindedir: `"seed":34` bir indekstir,
     * gerçek uint32 değer `__NUXT_DATA__` dizisinin 34. elemanındadır. Bu yüzden
     * `readerSeedDevalue=true` iken her grup kök dizide çözülür. Çözüm başarısızsa
     * boş liste döner (URL'ler olduğu gibi kalır).
     */
    private fun readerSeeds(
        ctx: EngineContext,
        body: String,
        decoded: String,
    ): List<String> {
        val pattern = param(ctx, "readerSeedPattern", "reader_seed_pattern") ?: return emptyList()
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "geçersiz readerSeedPattern")
        }
        val captured = regex.findAll(decoded).mapNotNull { match ->
            match.groupValues.getOrNull(1)?.trim()?.toLongOrNull()
        }.toList()
        if (captured.isEmpty()) return emptyList()

        val devalue = param(ctx, "readerSeedDevalue", "reader_seed_devalue")
            ?.let { it.equals("true", ignoreCase = true) || it == "1" }
            ?: false
        val seeds = if (devalue) resolveDevalueSeeds(body, captured) else captured
        return seeds.map { it.toString() }
    }

    /** `__NUXT_DATA__` kök dizisinde indeks → sayısal değer. */
    private fun resolveDevalueSeeds(body: String, indexes: List<Long>): List<Long> {
        val match = NUXT_DATA_REGEX.find(body) ?: return emptyList()
        val root = try {
            Json.parseToJsonElement(match.groupValues[1]) as? JsonArray
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        val resolved = ArrayList<Long>(indexes.size)
        for (index in indexes) {
            if (index < 0 || index > Int.MAX_VALUE) return emptyList()
            val position = index.toInt()
            val value = (root.getOrNull(position) as? JsonPrimitive)?.longOrNull
                ?: return emptyList()
            resolved.add(value)
        }
        return resolved
    }

    /**
     * Sayfa listesini JSON API'sinden okur. `pageApiUrl` şablonundaki `{1}` ve
     * `{2}` yer tutucuları `pageApiIdPattern` regex'inin ilk iki grubuyla
     * doldurulur. Dizi yolu `pageApiItems` (varsayılan `data.pages`), görsel
     * alanı `pageApiFieldUrl` (varsayılan `image_url`) ile belirtilir.
     */
    private suspend fun pagesFromApi(
        ctx: EngineContext,
        chapter: ChapterRef,
        template: String,
    ): List<PageRef> {
        val pattern = param(ctx, "pageApiIdPattern", "page_api_id_pattern")
            ?: throw ParseFailure(id, "pages", "pageApiUrl için pageApiIdPattern yok")
        val regex = try {
            Regex(pattern)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "geçersiz pageApiIdPattern: $pattern")
        }
        val chapterUrl = absolute(chapter.url, ctx)
        val path = try {
            URI(chapterUrl).path
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: throw ParseFailure(id, "pages", "bölüm yolu okunamadı: $chapterUrl")
        val match = regex.find(path)
            ?: throw ParseFailure(id, "pages", "pageApiIdPattern eşleşmedi: $path")
        if (match.groupValues.size < 3) {
            throw ParseFailure(id, "pages", "pageApiIdPattern en az 2 grup içermeli")
        }
        val apiUrl = template
            .replace("{1}", match.groupValues[1])
            .replace("{2}", match.groupValues[2])
        val response = ctx.http.get(apiUrl)
        ensureOk(response, "pages")
        val root = try {
            Json.parseToJsonElement(response.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ParseFailure(id, "pages", "API JSON çözülemedi")
        }
        val itemsPath = param(ctx, "pageApiItems", "page_api_items") ?: DEFAULT_PAGE_API_ITEMS
        val field = param(ctx, "pageApiFieldUrl", "page_api_field_url") ?: DEFAULT_PAGE_API_FIELD
        val array = jsonArrayAt(root, itemsPath)
            ?: throw ParseFailure(id, "pages", "API yolunda dizi yok: $itemsPath")
        val urls = array.mapNotNull { element ->
            val value = when (element) {
                is JsonObject -> element.get(field)?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> element.contentOrNull
                else -> null
            }
            value?.let { absoluteOrNull(it, ctx) }
        }.distinct()
        if (urls.isEmpty()) {
            throw ParseFailure(id, "pages", "API görsel listesi boş: $itemsPath.$field")
        }
        return urls.mapIndexed { index, pageUrl ->
            PageRef(
                index = index,
                url = pageUrl,
                decode = ImageDecode.NONE,
                referer = chapterUrl,
            )
        }
    }

    /**
     * API dizisini çözer. Yanıt kökü `JsonArray` ise ve özel `itemsPath` verilmemişse
     * (ya da varsayılan yola/`$`/`.` kök işaretine denkse) doğrudan kök dizi kullanılır
     * (ör. Kairatoon `/api/webtoons`).
     */
    private fun apiArray(root: JsonElement, explicitPath: String?, defaultPath: String): JsonArray? {
        val path = explicitPath?.trim()?.takeIf { it.isNotEmpty() }
        if (root is JsonArray && (path == null || path == defaultPath || path == "$" || path == ".")) {
            return root
        }
        if (path == "$" || path == ".") return root as? JsonArray
        return jsonArrayAt(root, path ?: defaultPath)
    }

    /** `a.b.c` yolunu JSON ağacında gezer; dizi yoksa `null`. */
    private fun jsonArrayAt(root: JsonElement, path: String): JsonArray? {
        var current: JsonElement = root
        for (segment in path.split('.')) {
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current as? JsonArray
    }

    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest = ImageRequest(
        url = page.url,
        headers = page.headers + (page.referer?.let { mapOf("Referer" to it) } ?: emptyMap()),
        decode = page.decode,
        expectedMime = null,
    )

    // ============================== Ağ / URL ==============================

    private suspend fun fetch(ctx: EngineContext, url: String, step: String): JsoupDocument {
        val response = ctx.http.get(url)
        ensureOk(response, step)
        return Jsoup.parse(response.body, response.url)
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

    /** Göreli URL'yi `URI(baseUrl).resolve(href)` ile çözer; çözülemezse `null`. */
    private fun absoluteOrNull(raw: String, ctx: EngineContext): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:") || value.startsWith("javascript:")) {
            return null
        }
        return try {
            val uri = URI(value)
            if (uri.isAbsolute) uri.toString() else URI(ctx.baseUrl).resolve(uri).toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun absolute(raw: String, ctx: EngineContext): String =
        absoluteOrNull(raw, ctx) ?: throw ParseFailure(id, "url", "geçersiz URL: $raw")

    private fun resolve(ctx: EngineContext, path: String): String =
        absoluteOrNull(path, ctx) ?: throw ParseFailure(id, "url", "geçersiz yol: $path")

    // ============================== Parametre / yardımcılar ==============================

    /** camelCase anahtar öncelikli; veri satırındaki snake_case anahtar yedek olarak okunur. */
    private fun param(ctx: EngineContext, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            ctx.param(key)?.trim()?.takeIf { it.isNotEmpty() }
        }

    private fun requireSelector(ctx: EngineContext, vararg keys: String): String =
        param(ctx, *keys)
            ?: throw ParseFailure(
                id,
                "param:${keys.first()}",
                "zorunlu seçici parametresi yok",
            )

    private fun pageNumber(page: PageKey, op: String): Int = when (page) {
        is PageKey.Number ->
            page.value.takeIf { it >= 1 }
                ?: throw ContractViolation(id, "$op geçersiz sayfa: ${page.value}")

        is PageKey.Offset -> page.value + 1
        PageKey.Start -> 1
        is PageKey.Cursor -> throw ContractViolation(id, "$op PAGE bekler, Cursor geldi")
    }

    /** CTA/kısayol metinlerini ayıklar; "İlk Bölüm", "Son Bölüm", "Okumaya Başla", "1. Bölümü Oku"... */
    private fun isCta(text: String): Boolean {
        val folded = text.replace('İ', 'i').replace('I', 'ı').lowercase()
        return CTA_REGEX.containsMatchIn(folded)
    }

    /**
     * Bölüm adını verir: CTA satırlarını atar, bilinen başlık düğümünü, en kısa bölüm
     * işaretçili alt düğümü, olmazsa tarih/görüntüleme alt düğümleri silinmiş metni kullanır.
     */
    private fun chapterName(element: Element): String? {
        val raw = element.text().trim()
        if (raw.isEmpty()) {
            // Metinsiz kaplama bağlantısı: erişilebilirlik etiketi bölüm işaretçisi taşıyorsa kullan.
            return sequenceOf("aria-label", "title")
                .map { element.attr(it).trim() }
                .firstOrNull { it.isNotEmpty() && CHAPTER_LABEL_REGEX.containsMatchIn(it) }
                ?.let(::cleanChapterName)
        }
        if (isCta(raw)) return null

        // Önce bilinen başlık düğümleri.
        val preferred = element.select(CHAPTER_TITLE_SELECTOR)
            .map { it.text().trim() }
            .firstOrNull { it.isNotEmpty() && !isCta(it) && CHAPTER_LABEL_REGEX.containsMatchIn(it) }
        if (preferred != null) return cleanChapterName(preferred)

        // En kısa işaretçili alt düğüm; dış kapsayıcının tarih/görüntüleme metnine takılmaz.
        val labelled = element.select("*")
            .mapNotNull { child ->
                child.text().trim().takeIf {
                    it.isNotEmpty() && !isCta(it) && CHAPTER_LABEL_REGEX.containsMatchIn(it)
                }
            }
            .minByOrNull { it.length }
        if (labelled != null) return cleanChapterName(labelled)

        // Kopyada tarih/görüntüleme/süre/yorum düğümlerini kaldır, kalan metni kullan.
        val copy = element.clone()
        copy.select(METADATA_SELECTOR).remove()
        return cleanChapterName(copy.text())
    }

    private fun cleanChapterName(raw: String): String? =
        raw.replace(WHITESPACE_REGEX, " ")
            .trim()
            .replace(NAME_TAIL_REGEX, "")
            .trimEnd(' ', '•', '·', '|', '-', ',', ':', '—', '–')
            .takeIf { it.isNotEmpty() }

    /** Elemanın bölüm bağlantısını mutlaklaştırır; bağlantı yoksa null. */
    private fun chapterUrlOf(element: Element, ctx: EngineContext): String? {
        val href = element.selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: element.attr("href").takeIf { it.isNotBlank() }
            ?: return null
        return absoluteOrNull(href, ctx)
    }

    /** URL'den bölüm adı türetir: "/bolum-107" → "Bölüm 107", "chapter-12.5" → "Bölüm 12.5". */
    private fun nameFromUrl(url: String): String? =
        URL_CHAPTER_REGEX.find(url)?.groupValues?.get(1)?.let { "Bölüm $it" }

    /** Önce "Bölüm 73"/"Chapter 12.5" işaretçisi, yoksa URL'deki bolum-73, yoksa tek sayı. */
    private fun chapterNumber(name: String, url: String): Double? {
        CHAPTER_LABEL_REGEX.find(name)?.groupValues?.get(1)
            ?.replace(',', '.')?.toDoubleOrNull()?.let { return it }
        URL_CHAPTER_REGEX.find(url)?.groupValues?.get(1)
            ?.toDoubleOrNull()?.let { return it }
        return SINGLE_NUMBER_REGEX.findAll(name).map { it.value }.singleOrNull()
            ?.replace(',', '.')?.toDoubleOrNull()
    }

    companion object {
        const val ID: String = "generic-html"

        private const val DEFAULT_LIST_PATH = "/"
        private const val DEFAULT_SEARCH_PATH = "/?s={query}"
        private const val DEFAULT_TITLE_SELECTOR = "a"
        private const val DEFAULT_COVER_SELECTOR = "img"
        private const val PAGE_TOKEN = "{page}"
        private const val QUERY_TOKEN = "{query}"
        private const val MANGA_TOKEN = "{manga}"
        private const val CHAPTER_TOKEN = "{chapter}"
        private const val GENRE_TOKEN = "{genre}"
        private const val STATUS_TOKEN = "{status}"
        private const val TYPE_TOKEN = "{type}"
        private const val SORT_TOKEN = "{sort}"
        private const val DEFAULT_LIST_API_ITEMS = "data"
        private const val DEFAULT_CHAPTERS_API_ITEMS = "chapters"
        private const val DEFAULT_PAGES_API_ITEMS = "pages"
        private const val DEFAULT_PAGE_API_ITEMS = "data.pages"
        private const val DEFAULT_PAGE_API_FIELD = "image_url"
        private const val DEFAULT_SEARCH_API_ITEMS = "results"
        private const val DEFAULT_TILE_GRID = 10
        private const val MAX_EXTRA_FILTERS = 8
        private val BOOLEAN_FLAG_VALUES = setOf("true", "1", "on", "yes")
        private val NUXT_DATA_REGEX = Regex(
            """<script[^>]*id="__NUXT_DATA__"[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val CTA_REGEX = Regex(
            """^(?:\d+\.\s*)?(?:ilk|son)\s+bölüm|^(?:\d+\.\s*)?bölümü\s+oku|okumaya\s+(?:başla|devam)|^start\s+reading|^read\s+(?:first|last|now)|^continue\s+reading""",
        )
        private val CHAPTER_LABEL_REGEX = Regex(
            """(?i)\b(?:b(?:ö|o)l(?:ü|u)m|chap(?:ter)?|ch\.?|episode|ep\.?)\s*#?\s*(\d+(?:[.,]\d+)?)""",
        )
        private val URL_CHAPTER_REGEX = Regex(
            """(?i)(?:b(?:ö|o)l(?:ü|u)m|chap(?:ter)?|episode|ep)[-_/](\d+(?:\.\d+)?)""",
        )
        private val SINGLE_NUMBER_REGEX = Regex("""\d+(?:[.,]\d+)?""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val NAME_TAIL_REGEX = Regex("""\s+(?:oku|read|reading|izle)$""", RegexOption.IGNORE_CASE)
        private const val CHAPTER_TITLE_SELECTOR =
            "[class*=chapter-title], [class*=chapter-name], [class*=chapter][class*=num], " +
                ".chapternum, .eph-num, h3, h4, strong, b"
        private const val METADATA_SELECTOR =
            "time, .date, .chapter-date, .post-on, .views, .view, .comment, .duration, small, " +
                "[class*=date], [class*=view], [class*=time], [class*=comment]"
    }
}

private data class FilterOpt(val value: String, val label: String, val target: String?)

private data class ExtraFilterConfig(
    val id: String,
    val label: String,
    val param: String,
    val type: FilterType,
    val multi: String,
    val default: String?,
    val options: List<FilterOpt>,
)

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
