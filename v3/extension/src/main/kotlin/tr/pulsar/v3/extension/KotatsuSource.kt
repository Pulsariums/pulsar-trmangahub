package tr.pulsar.v3.extension

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga as LibManga
import org.koitharu.kotatsu.parsers.model.MangaChapter as LibChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource as LibMangaSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import rx.Observable
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val PAGE_STEP = 20
private const val KOTATSU_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private val CHAPTER_PATTERNS = listOf(
    Regex("""(?:chapter|chap|ch\.?|episode|ep\.?)\s*[:#\-]?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE),
    Regex("""第\s*(\d+(?:\.\d+)?)\s*(?:话|話|章|回)""", RegexOption.IGNORE_CASE),
    Regex("""(?:^|\s)(\d+(?:\.\d+)?)\s*(?:화|話|话|章|回)(?:\s|$)""", RegexOption.IGNORE_CASE),
)

/**
 * Kotatsu-Redo parser enum'unu Mihon `HttpSource`'una bağlayan köprü.
 *
 * Kaynak başına tek örnek üretilir; parser **lazy**'dir: yalnız kaynak ilk
 * açıldığında [KotatsuLoaderContext] ve parser kurulur. Böylece 1300+ kaynak
 * bellek/CPU şişirmeden listelenir.
 *
 * Flavor süzgeci `MangaParserSource.locale` + `contentType == HENTAI` ile
 * yapılır ([KotatsuSources.matches]) — tr/tr18/global/global18.
 */
internal class KotatsuSource(
    private val entry: MangaParserSource,
) : HttpSource() {

    override val id: Long = kotatsuStableId("kotatsu/${entry.name}")

    override val name: String = entry.title.ifBlank { entry.name }

    override val lang: String =
        if (entry.locale.equals("tr", ignoreCase = true)) "tr" else entry.locale.ifBlank { "all" }

    override val supportsLatest: Boolean = true

    private val loader: KotatsuLoaderContext by lazy { KotatsuLoaderContext(entry) }

    private val parser: MangaParser by lazy {
        loader.newParserInstance(entry).also { loader.bind(it) }
    }

    /**
     * Parser'ın config'ten okuduğu domain. Parser kurulumu başarısız olursa
     * (ör. eksik config) boş kalır; kaynak listede yine görünür.
     */
    override val baseUrl: String by lazy {
        runCatching { "https://" + parser.domain }.getOrDefault("")
    }

    // HttpSource.client varsayılanı Injekt `NetworkHelper` ister; V3 Injekt
    // kullanmaz. Kendi istemcimizi veriyoruz (parser interceptor'ı bağlı).
    override val client: OkHttpClient get() = loader.httpClient

    // ------------------------------------------------------------- listeler

    override suspend fun getPopularManga(page: Int): MangasPage =
        listPage(page, SortOrder.POPULARITY, null)

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        listPage(page, SortOrder.UPDATED, null)

    override suspend fun getSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        if (query.isBlank()) return MangasPage(emptyList(), hasNextPage = false)
        val direct = runCatching { listPage(page, SortOrder.RELEVANCE, query) }.getOrNull()
        if (direct != null && direct.mangas.isNotEmpty()) return direct
        // Bazı parser'lar aramayı desteklemez; popüler listenin başlığında
        // yerel filtre uygulanır (v2 PulsarKotatsuSource davranışı).
        val popular = runCatching { listPage(page, SortOrder.POPULARITY, null) }.getOrNull()
            ?: return MangasPage(emptyList(), hasNextPage = false)
        val needle = query.trim().lowercase()
        return MangasPage(
            popular.mangas.filter { it.title.lowercase().contains(needle) },
            hasNextPage = false,
        )
    }

    private suspend fun listPage(page: Int, order: SortOrder, query: String?): MangasPage {
        val filter = if (query.isNullOrBlank()) {
            MangaListFilter.EMPTY
        } else {
            MangaListFilter(query = query)
        }
        val items = parser.getList((page - 1) * PAGE_STEP, order, filter)
        return MangasPage(items.map { it.toSManga() }, hasNextPage = items.isNotEmpty())
    }

    override fun getFilterList(): FilterList = FilterList()

    // ------------------------------------------------------------- detay

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val full: LibManga? = if (fetchDetails || fetchChapters) {
            runCatching { parser.getDetails(manga.toLib()) }.getOrNull()
        } else {
            null
        }
        val updated = if (fetchDetails && full != null) full.toSManga(initialized = true) else manga
        val list = if (fetchChapters) {
            (full?.chapters ?: emptyList()).toMihonChapters()
        } else {
            chapters
        }
        return SMangaUpdate(updated, list)
    }

    // ------------------------------------------------------------- sayfalar

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pages = parser.getPages(chapter.toLibChapter())
        return pages.mapIndexed { index, page ->
            val raw = page.url.ifBlank { parser.getPageUrl(page) ?: "" }
            Page(
                index = index,
                // Reader referer'ı için bölüm adresi.
                url = chapter.url,
                imageUrl = raw.toAbsoluteUrl(parser.domain),
            )
        }
    }

    override fun imageRequest(page: Page): Request {
        val url = page.imageUrl?.takeIf { it.isNotBlank() } ?: page.url
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", KOTATSU_USER_AGENT)
        page.url.takeIf { it.startsWith("http", ignoreCase = true) }
            ?.let { builder.header("Referer", it) }
        return builder.build()
    }

    @Suppress("DEPRECATION")
    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException("imageUrlParse kullanılmıyor; getImageUrl/imageRequest kullanılır")

    override suspend fun getImageUrl(page: Page): String =
        page.imageUrl?.takeIf { it.isNotBlank() } ?: page.url

    override fun getMangaUrl(manga: SManga): String = manga.url

    override fun getChapterUrl(chapter: SChapter): String = chapter.url

    // ------------------------------------------------- eski Rx köprüsü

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

    // ------------------------------------------------------------- eşleme

    private fun LibManga.toSManga(initialized: Boolean = false): SManga = SManga.create().also { s ->
        s.url = url
        s.title = title
        s.thumbnail_url = largeCoverUrl ?: coverUrl
        s.author = authors.joinToString().ifBlank { null }
        s.description = description
        s.genre = tags.joinToString { it.title }
        s.status = state.toMihonStatus()
        s.initialized = initialized
    }

    private fun SManga.toLib(): LibManga = LibManga(
        id = url.hashCode().toLong(),
        title = title,
        altTitles = emptySet(),
        url = url,
        // Parser detay isteğini publicUrl üzerinden kurar; göreli url
        // "Expected URL scheme" atar (bazı parser'lar).
        publicUrl = url,
        rating = -1f,
        contentRating = null,
        coverUrl = thumbnail_url,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = entry,
    )

    private fun SChapter.toLibChapter(): LibChapter = LibChapter(
        id = url.hashCode().toLong(),
        title = name,
        number = chapter_number,
        volume = 0,
        url = url,
        scanlator = scanlator,
        uploadDate = date_upload,
        branch = null,
        source = entry,
    )

    /**
     * Bölüm sırası normalizasyonu: kotatsu sırası site başına değişken,
     * Mihon index 0'ı EN YENİ sayar. Kronolojik sıra numaradan (yoksa
     * uploadDate'ten) türetilir, sonra newest-first'e çevrilir.
     */
    private fun List<LibChapter>.toMihonChapters(): List<SChapter> {
        if (isEmpty()) return emptyList()
        val keyed = mapIndexed { index, chapter ->
            KeyedChapter(chapter, chapterNumberOf(chapter.title, chapter.number), index)
        }
        val chronological = when {
            keyed.count { it.number != null } >= 2 -> keyed.sortedWith(
                compareBy(
                    { it.chapter.volume.takeIf { v -> v > 0 } ?: 0 },
                    { it.number ?: Float.MAX_VALUE },
                    { it.chapter.uploadDate.takeIf { d -> d > 0L } ?: Long.MAX_VALUE },
                    { it.index },
                ),
            )
            keyed.count { it.chapter.uploadDate > 0L } >= 2 -> keyed.sortedWith(
                compareBy(
                    { it.chapter.uploadDate.takeIf { d -> d > 0L } ?: Long.MAX_VALUE },
                    { it.index },
                ),
            )
            else -> keyed
        }
        val newestFirst = chronological.asReversed()
        return newestFirst.mapIndexed { index, keyed ->
            keyed.chapter.toSChapter(keyed.number ?: (newestFirst.size - index).toFloat())
        }
    }

    private class KeyedChapter(
        val chapter: LibChapter,
        val number: Float?,
        val index: Int,
    )

    private fun chapterNumberOf(title: String?, parserNumber: Float): Float? =
        title.parseChapterNumber() ?: parserNumber.takeIf { it > 0f }

    private fun String?.parseChapterNumber(): Float? {
        val value = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        CHAPTER_PATTERNS.firstNotNullOfOrNull {
            it.find(value)?.groupValues?.getOrNull(1)?.toFloatOrNull()
        }?.let { return it }
        return value.toFloatOrNull()
    }

    private fun LibChapter.toSChapter(number: Float): SChapter = SChapter.create().also { c ->
        c.url = url
        c.chapter_number = number
        c.name = title?.takeIf { it.isNotBlank() }
            ?: if (number > 0f) "Chapter ${number.asChapterLabel()}" else "Chapter"
        c.scanlator = scanlator
        c.date_upload = uploadDate
    }

    private fun Float.asChapterLabel(): String =
        if (this % 1f == 0f) toInt().toString() else toString()

    private fun MangaState?.toMihonStatus(): Int = when (this) {
        MangaState.ONGOING -> SManga.ONGOING
        MangaState.FINISHED -> SManga.COMPLETED
        MangaState.ABANDONED -> SManga.CANCELLED
        MangaState.PAUSED -> SManga.ON_HIATUS
        else -> SManga.UNKNOWN
    }
}

/**
 * `MangaParserSource.entries` → flavor'a uyan [KotatsuSource] listesi.
 * Her kayıt `runCatching` ile izole edilir; tek bozuk enum girdisi tüm
 * listeyi düşürmez.
 */
internal object KotatsuSources {

    /**
     * 1.6.904 yayın kapısı: yalnız canlı list/chapters/pages + ilk görsel
     * indirmesi (HTTP 200, image türü) geçen Kotatsu kaynakları paketlenir.
     * Veri setindeki aynı siteler (baseUrl/başlık eşi) bu listede yoktur.
     * Kanıt: .work/v3/wave20/out/media-check.* ve kotatsu-sonuc.csv.
     */
    private val VERIFIED_TITLES: Set<String> = setOf(
        "Mangaoku",
        "MangaWow",
        "TilkiScans",
        "ShadowCeviri",
        "Mikrokosmosfb",
        "SnscoeurTurkey",
    )

    fun build(flavor: Flavor): List<Source> = MangaParserSource.entries.mapNotNull { entry ->
        if (!matches(entry, flavor)) return@mapNotNull null
        val title = entry.title.ifBlank { entry.name }
        if (!BuildConfig.PULSAR_KOTATSU_TEST_ALL && title !in VERIFIED_TITLES) return@mapNotNull null
        runCatching { KotatsuSource(entry) as Source }.getOrNull()
    }

    /**
     * tr      = locale tr, HENTAI değil
     * tr18    = locale tr, HENTAI
     * global  = diğer locale, HENTAI değil
     * global18= diğer locale, HENTAI
     *
     * Boş/"all" locale TR sayılmaz; global paketlere gider (v2 ile aynı kural).
     */
    fun matches(entry: MangaParserSource, flavor: Flavor): Boolean {
        val turkish = entry.locale.equals("tr", ignoreCase = true)
        val hentai = entry.contentType == ContentType.HENTAI
        return when (flavor.id) {
            "tr" -> turkish && !hentai
            "tr18" -> turkish && hentai
            "global" -> !turkish && !hentai
            "global18" -> !turkish && hentai
            else -> false
        }
    }
}

/**
 * Kotatsu parser'larının konak bağlamı. WebView/bitmap erişimi yoktur;
 * ağ, cookie ve config burada sağlanır.
 */
internal class KotatsuLoaderContext(
    private val source: MangaParserSource,
) : MangaLoaderContext() {

    @Volatile
    private var parserInterceptor: Interceptor? = null

    private val cookies = ConcurrentHashMap<String, MutableList<Cookie>>()

    override val cookieJar: CookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            this@KotatsuLoaderContext.cookies.getOrPut(url.host) { ArrayList() }.apply {
                cookies.forEach { incoming ->
                    removeAll { it.name == incoming.name && it.path == incoming.path }
                    add(incoming)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            this@KotatsuLoaderContext.cookies[url.host].orEmpty().filter { it.matches(url) }
    }

    /**
     * Parser'ın kendi interceptor'ı (Site-Id/UA başlıkları) zincire takılır.
     * `bind` parser kurulduktan hemen sonra çağrılır; o ana kadar istekler
     * doğrudan geçer. İstemci `lazy`: yalnız ilk ağ çağrısında kurulur, böylece
     * listeleme sırasında 100+ kaynak için boş OkHttpClient açılmaz.
     */
    override val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            // DPI: Kotatsu kaynakları da motorlarla aynı taşıma katmanını kullanır.
            // TLS ClientHello parçalanır; sistem DNS'i çözmezse DoH devreye girer.
            // Trust-all yok; sistem güven depoları kullanılır.
            .dns(DohResolver(null).dns)
            .sslSocketFactory(
                FragmentedSslSocketFactory(
                    systemSslContext().socketFactory,
                    listOf(1, 2),
                    10,
                ),
                systemTrustManager(),
            )
            .cookieJar(cookieJar)
            .addInterceptor(
                Interceptor { chain ->
                    val parser = parserInterceptor
                    if (parser != null) parser.intercept(chain) else chain.proceed(chain.request())
                },
            )
            .build()
    }

    fun bind(parser: MangaParser) {
        parserInterceptor = parser
    }

    override fun getConfig(mangaSource: LibMangaSource): MangaSourceConfig =
        object : MangaSourceConfig {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(key: ConfigKey<T>): T = when (key) {
                is ConfigKey.UserAgent -> KOTATSU_USER_AGENT as T
                else -> key.defaultValue
            }
        }

    override fun getDefaultUserAgent(): String = KOTATSU_USER_AGENT

    // Bazı parser'lar base64 gövdesini boşluk/satır sonuyla verir; MIME
    // çözücü yedek olarak kullanılır (v2 PulsarContext davranışı).
    override fun decodeBase64(data: String): ByteArray {
        val clean = data.filterNot { it.isWhitespace() }
        return runCatching { Base64.getDecoder().decode(clean) }
            .getOrElse { Base64.getMimeDecoder().decode(data) }
    }

    override fun encodeBase64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    @Deprecated("WebView yok; JS'li kaynaklar zarifçe düşer")
    override suspend fun evaluateJs(script: String): String? = null

    override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null

    override fun redrawImageResponse(
        response: Response,
        redraw: (image: Bitmap) -> Bitmap,
    ): Response = response

    override fun createBitmap(width: Int, height: Int): Bitmap = object : Bitmap {
        override val width: Int = width
        override val height: Int = height
        override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = Unit
    }
}

/** Enum adından kararlı, pozitif Mihon kaynak kimliği (FNV-1a 64). */
private fun kotatsuStableId(key: String): Long {
    var hash = -3750763034362895579L
    for (ch in key) {
        hash = hash xor ch.code.toLong()
        hash *= 1099511628211L
    }
    val positive = hash and Long.MAX_VALUE
    return if (positive == 0L) 1L else positive
}
