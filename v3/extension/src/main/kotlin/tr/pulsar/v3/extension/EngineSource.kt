package tr.pulsar.v3.extension

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import android.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import rx.Observable
import tr.pulsar.v3.core.AuthRequired
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.EndpointConfig
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.FilterLevel
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.FilterState
import tr.pulsar.v3.core.FilterType
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ListKind
import tr.pulsar.v3.core.MangaDetails
import tr.pulsar.v3.core.MangaPage
import tr.pulsar.v3.core.MangaRef
import tr.pulsar.v3.core.MangaSummary
import tr.pulsar.v3.core.PageKey
import tr.pulsar.v3.core.PageRef
import tr.pulsar.v3.core.PublicationStatus
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.core.TileScramble
import tr.pulsar.v3.engines.initmanga.InitMangaEngine
import tr.pulsar.v3.engines.mangatr.MtrWasm

/**
 * Mihon `HttpSource` ↔ engine-core `SourceEngine` köprüsü.
 *
 * Ağ, TLS, Cloudflare ve görsel indirme runtime'ın işidir; bu sınıf yalnız
 * DTO eşlemesi yapar (ENGINE-CONTRACT.md §1). Motor çağrıları sayfa başına
 * bir kez kurulan [EngineContext] üzerinden gider; OkHttp istemcisi kaynak
 * örneğiyle yaşar (her çağrıda yeniden kurulmaz).
 */
internal class EngineSource(
    private val spec: SourceSpec,
    private val engine: SourceEngine,
) : HttpSource() {

    override val id: Long = spec.id
    override val name: String = spec.name
    override val lang: String = spec.lang
    override val baseUrl: String = spec.baseUrl
    override val supportsLatest: Boolean = engine.capabilities.lists.contains(ListKind.LATEST)

    /**
     * CF/WebView kullanan kaynaklarda statik UA yerine cihazın WebView default UA'sı
     * kullanılır; Kototoro `UserAgentProvider.sanitize` ile aynı sadeleştirme uygulanır
     * (`; wv`, `Version/x`, sondaki `[locale]` atılır). Böylece `cf_clearance` çerezi
     * Kototoro tarayıcısında alındığı UA ile eklenti isteklerinde de geçerli olur.
     */
    private val runtimeNetwork: RuntimeNetwork = RuntimeNetwork.from(spec).let { net ->
        if (net.cfWebview || net.webviewTransport) {
            val ua = HostContext.application()?.let { app ->
                runCatching { android.webkit.WebSettings.getDefaultUserAgent(app) }.getOrNull()
            }?.let(::sanitizeUserAgent)?.takeIf { it.isNotEmpty() }
            if (ua != null) net.withUserAgent(ua) else net
        } else {
            net
        }
    }
    /** Kototoro `UserAgentProvider.sanitize` ile birebir aynı. */
    private fun sanitizeUserAgent(raw: String): String = raw
        .replace(Regex("; wv\\b", RegexOption.IGNORE_CASE), "")
        .replace(Regex("Version/\\d+\\.\\d+\\s?", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s*\\[[a-zA-Z0-9._]+\\]\\s*$", RegexOption.IGNORE_CASE), "")
        .trim()

    private val okHttp = OkHttpPulsarHttpSource.defaultClient(runtimeNetwork)

    /** CF login/çözücü yolu; bayraklar kapalıysa hiçbir WebView açılmaz. */
    private val cfWebview = CfWebViewSupport(runtimeNetwork)

    /** Yalnız `webview_transport` açık kaynakta kurulur; normal kaynaklar etkilenmez. */
    private val webViewTransport: WebViewTransport? =
        if (runtimeNetwork.webviewTransport) WebViewTransport(runtimeNetwork.userAgent) else null

    private val context: EngineContext by lazy {
        val endpoint = EndpointConfig(
            id = spec.endpointId,
            engineId = spec.engineId,
            baseUrl = spec.baseUrl,
            mirrors = spec.mirrors,
            // Veri snake_case; motor kendi anahtarlarını okur. Eşleme tek
            // yerde, EngineRegistry'de.
            params = EngineRegistry.adaptParams(spec),
        )
        EngineContext(
            sourceKey = spec.sourceKey,
            endpoint = endpoint,
            http = OkHttpPulsarHttpSource(engine.id, runtimeNetwork, okHttp, cfWebview, webViewTransport),
            images = OkHttpImagePipeline(engine.id, runtimeNetwork, okHttp),
        )
    }

    /**
     * `tiled-v1` sayfaları için loopback köprüsü. Mihon görseli kendi
     * OkHttp'iyle indirdiği ve baytları motorun hattından geçirmediği için
     * çözme ancak `imageRequest`ın loopback URL'si üzerinden yapılabilir.
     * Yalnız ilk tile sayfası istendiğinde kurulur.
     */
    private val tileServer: TileHttpServer by lazy { TileHttpServer(context.images) }

    /**
     * CDN görselleri host'un kendi istemcisiyle indirilir; kaynak TLS parçalama
     * veya çerez istiyorsa bu yol yetmez. `image_proxy` açıkken kapak ve sayfa
     * görselleri 127.0.0.1 köprüsünden, motorun kendi HTTP istemcisiyle geçer.
     */
    private val imageProxyEnabled: Boolean =
        (spec.params["image_proxy"] ?: spec.network["image_proxy"])
            ?.trim()
            ?.equals("true", ignoreCase = true) == true

    /**
     * Bölüm sayfası `AuthRequired` döndüğünde görünür WebView'ı açıp kullanıcının
     * giriş / reklam kapısı adımını tamamlamasını bekler. Yalnız kaynağında
     * `webview_gate=true` olan motorlarda etkindir (Hattori reklam kapısı).
     */
    private val webViewGate: Boolean =
        (spec.params["webview_gate"] ?: spec.network["webview_gate"])
            ?.trim()
            ?.equals("true", ignoreCase = true) == true

    private fun proxiedImage(url: String?, referer: String? = null): String? {
        if (!imageProxyEnabled || url.isNullOrBlank()) return url
        val parsed = runCatching { java.net.URI(url) }.getOrNull()
        val cdnHost = parsed?.host?.equals("cdn.okutoon.net", ignoreCase = true) == true
        // Cloudflare aynı IP'de Host'a göre yönlendiriyor; SNI engelini
        // `okutoon.net` ile geçip CDN içeriğini `Host: cdn.okutoon.net` ile al.
        val target = if (cdnHost) {
            buildString {
                append("https://okutoon.net")
                append(parsed.rawPath ?: "")
                parsed.rawQuery?.let { append('?').append(it) }
            }
        } else {
            url
        }
        val headers = buildMap {
            if (cdnHost) put("Host", "cdn.okutoon.net")
            if (!referer.isNullOrBlank()) put("Referer", referer.substringBefore('#'))
        }
        return tileServer.submit(target, headers) ?: url
    }

    // ------------------------------------------------------------- listeler

    /** Son motor filtre şeması (STATIC'te getFilterList, REMOTE'da ilk aramada doldurulur). */
    @Volatile private var cachedFilterSchema: FilterSchema? = null

    /** Şema bir kez denendi mi; REMOTE ağ hatasında her aramada tekrar denenmez. */
    @Volatile private var filterSchemaProbed = false

    /** `getFilterList` görünen adı → motor filtre grubu eşlemesi. */
    @Volatile private var filterBindings: Map<String, FilterBinding> = emptyMap()

    override suspend fun getPopularManga(page: Int): MangasPage =
        engine.list(context, ListKind.POPULAR, PageKey.Number(page.coerceAtLeast(1)))
            .toMangasPage()

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        engine.list(context, ListKind.LATEST, PageKey.Number(page.coerceAtLeast(1)))
            .toMangasPage()

    override suspend fun getSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val search = SearchQuery(text = query.trim(), filters = filters.toFilterState())
        val result = engine.search(context, search, PageKey.Number(page.coerceAtLeast(1)))
        // REMOTE şemalar ağa çıkar; senkron getFilterList'te çağrılamaz. İlk aramada
        // bir kez önbelleğe alınır, sonraki getFilterList çağrıları bunu kullanır.
        if (!filterSchemaProbed && engine.capabilities.filters != FilterLevel.NONE) {
            cachedFilterSchema = runCatching { engine.filters(context) }.getOrNull()
            filterSchemaProbed = true
        }
        return result.toMangasPage()
    }

    /**
     * Mihon'un `getFilterList()` yüzeyi senkrondur; burada ağ çağrısı yapılmaz.
     * Sıra: önbellekteki motor şeması → `params` tabanlı statik filtreler →
     * boş `FilterList()`. `STATIC` motorların `filters()` sözleşmesi ağsız
     * olduğundan yalnız onlar için senkron çağrılır; `REMOTE` şema ilk
     * `getSearchManga` sırasında önbelleğe alınır.
     */
    override fun getFilterList(): FilterList {
        if (!filterSchemaProbed && engine.capabilities.filters != FilterLevel.NONE) {
            val cached = cachedFilterSchema
            if (cached != null) {
                filterSchemaProbed = true
            } else if (engine.capabilities.filters == FilterLevel.STATIC) {
                val schema = runCatching { runBlocking { engine.filters(context) } }.getOrNull()
                filterSchemaProbed = true
                if (schema != null) cachedFilterSchema = schema
            }
        }
        cachedFilterSchema?.takeIf { it.groups.isNotEmpty() }?.let { return buildFilterList(it) }
        val fromParams = filtersFromParams()
        return if (fromParams.isNotEmpty()) fromParams else FilterList()
    }

    // Eski Rx API köprüsü: host (Mihon/Kototoro) `fetch*` çağırırsa varsayılan
    // gövde UnsupportedOperationException atar. Kendi suspend yolumuzu sar.
    @Suppress("DEPRECATION")
    override fun fetchPopularManga(page: Int): Observable<MangasPage> =
        Observable.fromCallable { runBlocking { getPopularManga(page) } }

    @Suppress("DEPRECATION")
    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> =
        Observable.fromCallable { runBlocking { getLatestUpdates(page) } }

    @Suppress("DEPRECATION")
    override fun fetchSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): Observable<MangasPage> =
        Observable.fromCallable { runBlocking { getSearchManga(page, query, filters) } }

    @Suppress("DEPRECATION")
    override fun fetchMangaDetails(manga: SManga): Observable<SManga> =
        Observable.fromCallable {
            runBlocking {
                getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
            }
        }

    @Suppress("DEPRECATION")
    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> =
        Observable.fromCallable {
            runBlocking {
                getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true).chapters
            }
        }

    @Suppress("DEPRECATION")
    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> =
        Observable.fromCallable { runBlocking { getPageList(chapter) } }

    // ------------------------------------------------------------- detay

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val ref = MangaRef(url = absolute(manga.url))
        if (fetchDetails) {
            engine.details(context, ref).applyTo(manga)
        }
        val list = if (fetchChapters) fetchAllChapters(ref) else chapters
        return SMangaUpdate(manga, list)
    }

    private suspend fun fetchAllChapters(ref: MangaRef): List<SChapter> {
        // InitMangaEngine.chaptersAll tüm sayfaları toplar; SourceEngine yüzeyi
        // sayfa sayfa `chapters()` verir. Evrensel yol: ilk sayfa + `next`.
        val all = if (engine is InitMangaEngine) {
            engine.chaptersAll(context, ref)
        } else {
            val out = ArrayList<ChapterRef>()
            var key: PageKey? = PageKey.Start
            while (key != null) {
                val page: ChapterPage = engine.chapters(context, ref, key)
                out += page.items
                key = page.next
            }
            out
        }
        return all.map { it.toSChapter() }
    }

    // ------------------------------------------------------------- sayfalar

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterRef = ChapterRef(
            url = absolute(chapter.url),
            name = chapter.name,
            number = chapter.chapter_number.takeIf { it >= 0f }?.toDouble(),
            manga = MangaRef(url = absolute(chapter.url)),
        )
        val pageRefs = try {
            engine.pages(context, chapterRef)
        } catch (e: AuthRequired) {
            if (!webViewGate) throw e
            val target = e.webViewUrl ?: chapterRef.url
            val completed = try {
                cfWebview.openInteractive(target, runtimeNetwork.userAgent)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                false
            }
            if (!completed) throw e
            try {
                engine.pages(context, chapterRef)
            } catch (again: AuthRequired) {
                throw again
            }
        }
        return pageRefs.map { ref ->
            val tile = ref.headers.entries
                .firstOrNull { it.key.equals(TileScramble.HEADER, ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
            val plan = ref.headers.entries
                .firstOrNull { it.key.equals(MtrWasm.HEADER, ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
            val remoteUrl = if (
                ref.headers.entries.any {
                    it.key.equals("X-Pulsar-Proxy", ignoreCase = true) && it.value == "1"
                }
            ) {
                proxiedImage(ref.url, ref.referer ?: chapterRef.url) ?: ref.url
            } else {
                ref.url
            }
            Page(
                index = ref.index,
                // `url` Mihon tarafında okuyucu sayfasının referer'ı olarak kullanılır.
                url = absolute(chapter.url),
                // Mihon `Page` başlık alanı taşımaz. Tile/plan ve sayfa başına
                // görsel başlıkları URL fragment'ında saklanır; fragment sunucuya
                // gitmez, `imageRequest` buradan yeniden okur.
                imageUrl = remoteUrl.withImageMarkers(tile, plan, ref.headers),
            )
        }
    }

    @Suppress("DEPRECATION")
    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException("imageUrlParse kullanılmıyor; getImageUrl/imageRequest kullanılır")

    override suspend fun getImageUrl(page: Page): String {
        // Tile/plan sayfasında işaretli `imageUrl` aynen döner; bazı fork'lar bu
        // yolu koşulsuz çağırıp URL'yi yeniden üretirse işaret kaybolmasın.
        if (page.tileSpec() != null || page.planRecipe() != null || page.headerSpec().isNotEmpty()) {
            return page.imageUrl ?: page.url
        }
        val ref = page.toPageRef()
        return engine.imageRequest(context, ref).url
    }

    /**
     * Görsel isteğinin son hali: motorun `imageRequest` tarifi + runtime
     * başlıkları (UA) + sayfanın referer'ı. İndirmeyi Mihon yapar.
     *
     * Tile/plan sayfasında doğrudan uzak URL verilmez; istek 127.0.0.1 köprüsüne
     * yönlendirilir. Köprü görseli motorun hattıyla indirir, `tiled-v1` karelerini
     * veya `mtr_plan` iki parçalı çizimini uygular ve PNG döner.
     */
    override fun imageRequest(page: Page): Request {
        val ref = page.toPageRef()
        val recipe = engine.imageRequest(context, ref)
        val headers = LinkedHashMap<String, String>(runtimeNetwork.extraHeaders.size + recipe.headers.size + 2)
        headers.putAll(runtimeNetwork.extraHeaders)
        headers.putAll(recipe.headers)
        // `recipe.headers` referer'ı zaten taşıyabilir; ikinci kez eklenmez.
        if (headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
            ref.referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
        }
        val tile = page.tileSpec()
        val plan = page.planRecipe()
        if (tile != null || plan != null) {
            tile?.let { headers[TileScramble.HEADER] = it.headerValue() }
            plan?.let { headers[MtrWasm.HEADER] = it }
            val localUrl = tileServer.submit(recipe.url, headers)
            if (localUrl != null) {
                return Request.Builder().url(localUrl).get().build()
            }
            // Köprü kurulamadıysa iç işaretler sunucuya sızmasın: doğrudan yola düş.
            headers.remove(TileScramble.HEADER)
            headers.remove(MtrWasm.HEADER)
        }
        val builder = Headers.Builder()
        headers.forEach { (key, value) -> builder.add(key, value) }
        return Request.Builder()
            .url(recipe.url)
            .headers(builder.build())
            .build()
    }

    // ------------------------------------------------------------- yardımcı

    /** Görsel URL'sine `#pulsar-tile=...` / `#pulsar-plan=...` işaretlerini ekler. */
    private fun String.withImageMarkers(
        tile: String?,
        plan: String?,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val base = substringBefore('#')
        val markers = buildList {
            tile?.let { add(TILE_FRAGMENT + it) }
            plan?.let { add(PLAN_FRAGMENT + it) }
            val extra = headers.filterKeys {
                !it.equals(TileScramble.HEADER, ignoreCase = true) &&
                    !it.equals(MtrWasm.HEADER, ignoreCase = true)
            }
            if (extra.isNotEmpty()) {
                val json = JSONObject(extra).toString()
                val encoded = Base64.encodeToString(
                    json.toByteArray(Charsets.UTF_8),
                    Base64.URL_SAFE or Base64.NO_WRAP,
                )
                add(HEADER_FRAGMENT + encoded)
            }
        }
        return if (markers.isEmpty()) base else base + "#" + markers.joinToString("&")
    }

    /** `imageUrl` fragment'ındaki sayfa başına görsel başlıkları. */
    private fun Page.headerSpec(): Map<String, String> {
        val encoded = fragmentMarker(HEADER_FRAGMENT) ?: return emptyMap()
        return runCatching {
            val json = String(
                Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP),
                Charsets.UTF_8,
            )
            val obj = JSONObject(json)
            buildMap {
                obj.keys().forEach { key -> put(key, obj.optString(key)) }
            }
        }.getOrDefault(emptyMap())
    }

    /** `imageUrl` fragment'ındaki `pulsar-tile=grid:seed` işareti. */
    private fun Page.tileSpec(): TileScramble.Spec? {
        val marker = fragmentMarker(TILE_FRAGMENT) ?: return null
        return TileScramble.parseHeader(marker)
    }

    /** `imageUrl` fragment'ındaki `pulsar-plan=mtrv1:...` işareti. */
    private fun Page.planRecipe(): String? = fragmentMarker(PLAN_FRAGMENT)

    /** `#pulsar-tile=...&pulsar-plan=...` içinden tek işaretin değerini okur. */
    private fun Page.fragmentMarker(prefix: String): String? =
        imageUrl.orEmpty()
            .substringAfter('#', "")
            .split('&')
            .firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.takeIf { it.isNotBlank() }

    private fun Page.toPageRef(): PageRef {
        val imageUrl = imageUrl?.takeIf { it.isNotBlank() } ?: url
        return PageRef(
            index = index,
            url = imageUrl.substringBefore('#'),
            decode = ImageDecode.NONE,
            referer = url.takeIf { it.startsWith("http") },
            headers = headerSpec(),
        )
    }

    private fun MangaPage.toMangasPage(): MangasPage = MangasPage(
        mangas = items.map { it.toSManga() },
        hasNextPage = next != null,
    )

    private fun MangaSummary.toSManga(): SManga = SManga.create().apply {
        url = relative(this@toSManga.url)
        title = this@toSManga.title
        thumbnail_url = proxiedImage(coverUrl, spec.baseUrl)
        initialized = false
    }

    private fun MangaDetails.applyTo(target: SManga) {
        target.title = title
        target.thumbnail_url = proxiedImage(coverUrl, spec.baseUrl)
        target.author = author
        target.artist = artist
        target.description = description
        target.status = status.toMihonStatus()
        target.genre = genres.takeIf { it.isNotEmpty() }?.joinToString(", ")
        target.initialized = true
    }

    private fun ChapterRef.toSChapter(): SChapter = SChapter.create().apply {
        url = relative(this@toSChapter.url)
        name = this@toSChapter.name
        chapter_number = this@toSChapter.number?.toFloat() ?: -1f
        date_upload = this@toSChapter.uploadedAt ?: 0L
        scanlator = ""
    }

    private fun PublicationStatus.toMihonStatus(): Int = when (this) {
        PublicationStatus.ONGOING -> SManga.ONGOING
        PublicationStatus.COMPLETED -> SManga.COMPLETED
        PublicationStatus.HIATUS -> SManga.ON_HIATUS
        PublicationStatus.CANCELLED -> SManga.CANCELLED
        PublicationStatus.UNKNOWN -> SManga.UNKNOWN
    }

    private fun absolute(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            spec.baseUrl.trimEnd('/') + "/" + trimmed.trimStart('/')
        }
    }

    private fun relative(url: String): String {
        val root = spec.baseUrl.trimEnd('/')
        val trimmed = url.trim()
        return when {
            trimmed.startsWith(root, ignoreCase = true) -> {
                val rest = trimmed.substring(root.length)
                rest.ifBlank { "/" }
            }
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> "/" + trimmed.trimStart('/')
        }
    }

    /**
     * Mihon `FilterList` → `Map<anahtar, Set<değer>>`.
     *
     * Anahtar daima motor filtre grubunun `id`'sidir; görünen ad ile motor id'si
     * arasındaki eşleme [getFilterList] üretilirken `filterBindings` içinde tutulur.
     * Böylece host'un `Filter` tipi (id alanı taşımaz) ile motorların beklediği
     * anahtarlar (`sirala`, `durum`, `genres`, `sort`, ...) eşleşir.
     */
    private fun FilterList.toFilterState(): FilterState {
        val out = LinkedHashMap<String, MutableSet<String>>()
        val bindings = filterBindings
        fun put(key: String, value: String) {
            out.getOrPut(key) { LinkedHashSet() }.add(value)
        }
        for (filter in this) {
            when (filter) {
                is Filter.Select<*> -> {
                    val index = filter.state
                    if (index <= 0) continue
                    val binding = bindings[filter.name]
                    val value = when {
                        binding != null && index < binding.optionValues.size ->
                            binding.optionValues[index]
                        index < filter.values.size ->
                            filter.values[index].let { if (it is OptionLabel) it.value else it?.toString() }
                        else -> null
                    }?.takeIf { it.isNotBlank() } ?: continue
                    put(binding?.id ?: filter.name, value)
                }
                is Filter.Text -> {
                    val value = filter.state.trim()
                    if (value.isNotEmpty()) put(bindings[filter.name]?.id ?: filter.name, value)
                }
                is Filter.TriState -> {
                    val key = bindings[filter.name]?.id ?: filter.name
                    when {
                        filter.isIncluded() -> put(key, "1")
                        filter.isExcluded() -> put(key, "0")
                        else -> Unit
                    }
                }
                is Filter.Sort -> {
                    val selection = filter.state ?: continue
                    val binding = bindings[filter.name]
                    val value = when {
                        binding != null && selection.index in binding.optionValues.indices ->
                            binding.optionValues[selection.index]
                        selection.index in filter.values.indices -> filter.values[selection.index]
                        else -> null
                    }
                    if (!value.isNullOrBlank()) {
                        val key = binding?.id ?: filter.name
                        put(key, value)
                        put("$key:asc", if (selection.ascending) "1" else "0")
                    }
                }
                is Filter.Group<*> -> {
                    val binding = bindings[filter.name]
                    val key = binding?.id ?: filter.name
                    for (item in filter.state) {
                        when (item) {
                            is Filter.CheckBox -> if (item.state) {
                                val value = binding?.checkboxValues?.get(item.name)
                                    ?: item.name.takeIf { it.isNotBlank() }
                                    ?: continue
                                put(key, value)
                            }
                            is Filter.TriState -> if (item.isIncluded()) {
                                val value = binding?.checkboxValues?.get(item.name)
                                    ?: item.name.takeIf { it.isNotBlank() }
                                    ?: continue
                                put(key, value)
                            }
                            else -> Unit
                        }
                    }
                }
                is Filter.CheckBox -> {
                    if (filter.state) put(bindings[filter.name]?.id ?: filter.name, "1")
                }
                else -> Unit
            }
        }
        return out.mapValues { (_, values) -> values.toSet() }
    }

    // ------------------------------------------------------- filtre şeması

    /** Motor [FilterSchema]'sını Mihon `FilterList`'ine çevirir ve ad→id eşlemesini kurar. */
    private fun buildFilterList(schema: FilterSchema): FilterList {
        val out = ArrayList<Filter<*>>()
        val bindings = HashMap<String, FilterBinding>()
        val used = HashSet<String>()
        for (group in schema.groups) {
            val display = uniqueDisplayName(group.id, group.name, used)
            when (group.type) {
                FilterType.TEXT -> {
                    out += PulsarTextFilter(display)
                    bindings[display] = FilterBinding(group.id, group.type)
                }
                FilterType.TRI_STATE -> {
                    out += PulsarTriStateFilter(display)
                    bindings[display] = FilterBinding(group.id, group.type)
                }
                FilterType.SELECT -> {
                    val values = ArrayList<OptionLabel>()
                    val optionValues = ArrayList<String>()
                    values += OptionLabel("", ALL_OPTION_LABEL)
                    optionValues += ""
                    for (option in group.options) {
                        if (option.value.isBlank()) continue
                        values += OptionLabel(option.value, option.label.ifBlank { option.value })
                        optionValues += option.value
                    }
                    out += PulsarSelectFilter(display, values.toTypedArray())
                    bindings[display] = FilterBinding(group.id, group.type, optionValues = optionValues)
                }
                FilterType.CHECK -> {
                    val boxes = ArrayList<Filter.CheckBox>()
                    val checkValues = LinkedHashMap<String, String>()
                    val usedBoxes = HashSet<String>()
                    for (option in group.options) {
                        if (option.value.isBlank()) continue
                        var boxName = option.label.ifBlank { option.value }
                        if (!usedBoxes.add(boxName)) {
                            boxName = "$boxName [${option.value}]"
                            usedBoxes.add(boxName)
                        }
                        boxes += PulsarCheckBoxFilter(boxName)
                        checkValues[boxName] = option.value
                    }
                    if (boxes.isEmpty()) continue
                    out += PulsarGroupFilter(display, boxes)
                    bindings[display] = FilterBinding(
                        group.id,
                        group.type,
                        checkboxValues = checkValues,
                    )
                }
                FilterType.SORT -> {
                    val labels = ArrayList<String>()
                    val optionValues = ArrayList<String>()
                    for (option in group.options) {
                        labels += option.label.ifBlank { option.value }
                        optionValues += option.value
                    }
                    if (labels.isEmpty()) continue
                    out += PulsarSortFilter(display, labels.toTypedArray())
                    bindings[display] = FilterBinding(group.id, group.type, optionValues = optionValues)
                }
            }
        }
        filterBindings = bindings
        return FilterList(out)
    }

    /**
     * `params` tabanlı statik filtre listesi (ağsız). `filters.genreOptions`,
     * `filters.statusOptions`, `filters.typeOptions`, `filters.sortOptions`
     * anahtarları `value|Label,...` biçimindedir; geriye uyum için `genres`
     * (Madara) ve `*Options` kısa adları da okunur.
     */
    private fun filtersFromParams(): FilterList {
        val params = runCatching { EngineRegistry.adaptParams(spec) }.getOrDefault(spec.params)
        val out = ArrayList<Filter<*>>()
        val bindings = HashMap<String, FilterBinding>()
        val used = HashSet<String>()

        fun addSelect(raw: String?, id: String, name: String) {
            val options = parseOptionPairs(raw).filter { it.first.isNotBlank() }
            if (options.isEmpty()) return
            val display = uniqueDisplayName(id, name, used)
            val values = ArrayList<OptionLabel>()
            val optionValues = ArrayList<String>()
            values += OptionLabel("", ALL_OPTION_LABEL)
            optionValues += ""
            for ((value, label) in options) {
                values += OptionLabel(value, label)
                optionValues += value
            }
            out += PulsarSelectFilter(display, values.toTypedArray())
            bindings[display] = FilterBinding(id, FilterType.SELECT, optionValues = optionValues)
        }

        fun addCheckGroup(raw: String?, id: String, name: String) {
            val options = parseOptionPairs(raw).filter { it.first.isNotBlank() }
            if (options.isEmpty()) return
            val display = uniqueDisplayName(id, name, used)
            val boxes = ArrayList<Filter.CheckBox>()
            val checkValues = LinkedHashMap<String, String>()
            val usedBoxes = HashSet<String>()
            for ((value, label) in options) {
                var boxName = label.ifBlank { value }
                if (!usedBoxes.add(boxName)) {
                    boxName = "$boxName [$value]"
                    usedBoxes.add(boxName)
                }
                boxes += PulsarCheckBoxFilter(boxName)
                checkValues[boxName] = value
            }
            out += PulsarGroupFilter(display, boxes)
            bindings[display] = FilterBinding(id, FilterType.CHECK, checkboxValues = checkValues)
        }

        fun addSort(raw: String?, id: String, name: String) {
            val options = parseOptionPairs(raw)
            if (options.isEmpty()) return
            val display = uniqueDisplayName(id, name, used)
            val labels = ArrayList<String>()
            val optionValues = ArrayList<String>()
            for ((value, label) in options) {
                labels += label.ifBlank { value }
                optionValues += value
            }
            out += PulsarSortFilter(display, labels.toTypedArray())
            bindings[display] = FilterBinding(id, FilterType.SORT, optionValues = optionValues)
        }

        val madara = spec.engineId == MADARA_ENGINE || spec.engineId == MADARA_NOAJAX_ENGINE
        val genreRaw = paramValue(params, "filters.genreOptions")
            ?: paramValue(params, "genreOptions")
            ?: if (madara) paramValue(params, "genres") else null
        addCheckGroup(genreRaw, if (madara) "turler" else "genres", "Türler")

        addSelect(
            paramValue(params, "filters.statusOptions") ?: paramValue(params, "statusOptions"),
            if (madara) "durum" else "status",
            "Durum",
        )
        addSelect(
            paramValue(params, "filters.typeOptions") ?: paramValue(params, "typeOptions"),
            "type",
            "Tür",
        )
        addSort(
            paramValue(params, "filters.sortOptions") ?: paramValue(params, "sortOptions"),
            when (spec.engineId) {
                MADARA_ENGINE, MADARA_NOAJAX_ENGINE -> "sirala"
                MANGATHEMESIA_ENGINE -> "order"
                else -> "sort"
            },
            "Sıralama",
        )
        filterBindings = bindings
        return FilterList(out)
    }

    private fun parseOptionPairs(raw: String?): List<Pair<String, String>> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        return text.split(',').mapNotNull { entry ->
            val parts = entry.split('|')
            val value = parts.getOrNull(0)?.trim().orEmpty()
            val label = parts.getOrNull(1)?.trim().orEmpty()
            if (value.isEmpty() && label.isEmpty()) null
            else value to label.ifEmpty { value.ifEmpty { label } }
        }
    }

    private fun paramValue(params: Map<String, String>, key: String): String? {
        val snakeDotted = key.split('.').joinToString(".") { part ->
            part.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase(java.util.Locale.ROOT)
        }
        val candidates = listOf(key, key.replace('.', '_'), snakeDotted)
        for (candidate in candidates) {
            params[candidate]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    private fun uniqueDisplayName(id: String, name: String, used: MutableSet<String>): String {
        val base = name.trim().ifEmpty { id }
        if (used.add(base)) return base
        var candidate = "$base [$id]"
        var n = 2
        while (!used.add(candidate)) {
            candidate = "$base [$id #${n++}]"
        }
        return candidate
    }

    private companion object {
        const val ALL_OPTION_LABEL = "Tümü"
        const val MADARA_ENGINE = "madara"
        const val MADARA_NOAJAX_ENGINE = "madara_noajax"
        const val MANGATHEMESIA_ENGINE = "mangathemesia"

        /** `Page.imageUrl` fragment'ındaki tile işareti; sunucuya gitmez. */
        const val TILE_FRAGMENT = "pulsar-tile="

        /** `Page.imageUrl` fragment'ındaki mtr_plan reçetesi; sunucuya gitmez. */
        const val PLAN_FRAGMENT = "pulsar-plan="

        /** Sayfa başına görsel başlıkları (base64 JSON); sunucuya gitmez. */
        const val HEADER_FRAGMENT = "pulsar-header="
    }
}

/**
 * Görünen etiket ile motora gidecek değeri taşır. `toString()` host'un
 * göstereceği etikettir; `toFilterState` gerçek `value`'yu kullanır.
 */
private data class OptionLabel(val value: String, val label: String) {
    override fun toString(): String = label
}

/** Görünen filtre adı → motor filtre grubu id'si ve değer eşlemesi. */
private data class FilterBinding(
    val id: String,
    val kind: FilterType,
    val optionValues: List<String> = emptyList(),
    val checkboxValues: Map<String, String> = emptyMap(),
)

private class PulsarSelectFilter(
    name: String,
    values: Array<OptionLabel>,
    state: Int = 0,
) : Filter.Select<OptionLabel>(name, values, state)

private class PulsarTextFilter(name: String, state: String = "") : Filter.Text(name, state)

private class PulsarCheckBoxFilter(name: String, state: Boolean = false) : Filter.CheckBox(name, state)

private class PulsarTriStateFilter(
    name: String,
    state: Int = Filter.TriState.STATE_IGNORE,
) : Filter.TriState(name, state)

private class PulsarGroupFilter(
    name: String,
    state: List<Filter.CheckBox>,
) : Filter.Group<Filter.CheckBox>(name, state)

private class PulsarSortFilter(
    name: String,
    values: Array<String>,
    state: Filter.Sort.Selection? = null,
) : Filter.Sort(name, values, state)
