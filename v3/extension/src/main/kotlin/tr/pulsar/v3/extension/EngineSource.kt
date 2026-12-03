package tr.pulsar.v3.extension

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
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
import tr.pulsar.v3.engines.initmanga.InitMangaEngine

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
            http = OkHttpPulsarHttpSource(engine.id, runtimeNetwork, okHttp),
            images = OkHttpImagePipeline(engine.id, runtimeNetwork, okHttp),
        )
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
            Page(
                index = ref.index,
                // `url` Mihon tarafında okuyucu sayfasının referer'ı olarak kullanılır.
                url = absolute(chapter.url),
                imageUrl = ref.url,
            )
        }
    }

    @Suppress("DEPRECATION")
    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException("imageUrlParse kullanılmıyor; getImageUrl/imageRequest kullanılır")

    override suspend fun getImageUrl(page: Page): String {
        val ref = page.toPageRef()
        return engine.imageRequest(context, ref).url
    }

    /**
     * Görsel isteğinin son hali: motorun `imageRequest` tarifi + runtime
     * başlıkları (UA) + sayfanın referer'ı. İndirmeyi Mihon yapar.
     */
    override fun imageRequest(page: Page): Request {
        val ref = page.toPageRef()
        val recipe = engine.imageRequest(context, ref)
        val headers = Headers.Builder()
        runtimeNetwork.extraHeaders.forEach { (key, value) -> headers.add(key, value) }
        recipe.headers.forEach { (key, value) -> headers.add(key, value) }
        ref.referer?.takeIf { it.isNotBlank() }?.let { headers.add("Referer", it) }
        return Request.Builder()
            .url(recipe.url)
            .headers(headers.build())
            .build()
    }

    // ------------------------------------------------------------- yardımcı

    private fun Page.toPageRef(): PageRef {
        val imageUrl = imageUrl?.takeIf { it.isNotBlank() } ?: url
        return PageRef(
            index = index,
            url = imageUrl,
            decode = ImageDecode.NONE,
            referer = url.takeIf { it.startsWith("http") },
        )
    }

    private fun MangaPage.toMangasPage(): MangasPage = MangasPage(
        mangas = items.map { it.toSManga() },
        hasNextPage = next != null,
    )

    private fun MangaSummary.toSManga(): SManga = SManga.create().apply {
        url = relative(this@toSManga.url)
        title = this@toSManga.title
        thumbnail_url = coverUrl
        initialized = false
    }

    private fun MangaDetails.applyTo(target: SManga) {
        target.title = title
        target.thumbnail_url = coverUrl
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
    }
}
