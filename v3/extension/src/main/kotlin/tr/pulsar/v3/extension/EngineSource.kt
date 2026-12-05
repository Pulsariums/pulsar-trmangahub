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
import tr.pulsar.v3.core.ChapterPage
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.EndpointConfig
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.FilterState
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

    private val runtimeNetwork: RuntimeNetwork = RuntimeNetwork.from(spec)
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
        return engine.search(context, search, PageKey.Number(page.coerceAtLeast(1)))
            .toMangasPage()
    }

    /**
     * `initmanga` filtreleri uzaktan (`filters = REMOTE`) gelir; Mihon'un
     * `getFilterList()` yüzeyi senkron olduğu için ağ burada beklenemez.
     * Bu yüzden filtre listesi boş döner, fakat [getSearchManga] host'un
     * gönderdiği `FilterList`'i yine de `FilterState`'e çevirir.
     */
    override fun getFilterList(): FilterList = FilterList()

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
        return engine.pages(context, chapterRef).map { ref ->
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
     * `initmanga` tür süzgecini `genres` anahtarıyla (ve grup adıyla) okur;
     * seçili türün `value` alanı göreli kategori yoludur.
     */
    private fun FilterList.toFilterState(): FilterState {
        val out = LinkedHashMap<String, MutableSet<String>>()
        for (filter in this) {
            when (filter) {
                is Filter.Select<*> -> {
                    if (filter.state <= 0) continue
                    val value = filter.values.getOrNull(filter.state)?.toString()
                        ?.takeIf { it.isNotBlank() } ?: continue
                    out.getOrPut(GENRES_KEY) { LinkedHashSet() }.add(value)
                    out.getOrPut(filter.name) { LinkedHashSet() }.add(value)
                }
                is Filter.Text -> {
                    val value = filter.state.trim()
                    if (value.isNotEmpty()) {
                        out.getOrPut(filter.name) { LinkedHashSet() }.add(value)
                    }
                }
                is Filter.CheckBox -> {
                    if (filter.state) out.getOrPut(filter.name) { LinkedHashSet() }.add("1")
                }
                is Filter.TriState -> {
                    if (filter.isIncluded()) out.getOrPut(filter.name) { LinkedHashSet() }.add("1")
                }
                else -> Unit
            }
        }
        return out.mapValues { (_, values) -> values.toSet() }
    }

    private companion object {
        const val GENRES_KEY = "genres"

        /** `Page.imageUrl` fragment'ındaki tile işareti; sunucuya gitmez. */
        const val TILE_FRAGMENT = "pulsar-tile="

        /** `Page.imageUrl` fragment'ındaki mtr_plan reçetesi; sunucuya gitmez. */
        const val PLAN_FRAGMENT = "pulsar-plan="

        /** Sayfa başına görsel başlıkları (base64 JSON); sunucuya gitmez. */
        const val HEADER_FRAGMENT = "pulsar-header="
    }
}
