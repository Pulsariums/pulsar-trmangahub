package tr.pulsar.novel

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.config.ContentSourceConfig
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.newParser
import org.skepsun.kototoro.parsers.util.LinkResolver
import java.util.concurrent.TimeUnit

class TestContext : ContentLoaderContext() {
    override val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    override val cookieJar: CookieJar = CookieJar.NO_COOKIES

    override fun newParserInstance(source: ContentSource): ContentParser =
        throw UnsupportedOperationException("not needed")

    override fun newLinkResolver(link: HttpUrl): LinkResolver =
        throw UnsupportedOperationException("not needed")

    override suspend fun evaluateJs(script: String): String? = null

    override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

    override fun getConfig(source: ContentSource): ContentSourceConfig = object : ContentSourceConfig {
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: ConfigKey<T>): T = key.defaultValue as T
    }

    override fun getDefaultUserAgent(): String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    override fun redrawImageResponse(
        response: Response,
        redraw: (image: org.skepsun.kototoro.parsers.bitmap.Bitmap) -> org.skepsun.kototoro.parsers.bitmap.Bitmap,
    ): Response = response

    override fun createBitmap(width: Int, height: Int): org.skepsun.kototoro.parsers.bitmap.Bitmap =
        throw UnsupportedOperationException("not needed")
}

private suspend fun verifySource(source: ContentParserSource, context: ContentLoaderContext) {
    val parser = source.newParser(context)
    val list = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
    val first3 = list.take(3).joinToString(" | ") { it.title }
    println("PARSER=${source.name} LIST_COUNT=${list.size} FIRST3=$first3")
    val target = when (source.name) {
        "REZEROTURKCE" -> list.firstOrNull { it.url.contains("kisim-3") } ?: list.firstOrNull()
        "SUNLIGHTNOVELS" -> list.firstOrNull { it.url.contains("omniscient-readers-viewpoint") } ?: list.firstOrNull()
        else -> list.firstOrNull()
    }
    if (target == null) {
        println("PARSER=${source.name} DETAIL=EMPTY_LIST")
        return
    }
    val details = parser.getDetails(target)
    val chapters = details.chapters.orEmpty()
    println("PARSER=${source.name} DETAIL_URL=${target.url} DETAIL_TITLE=${details.title} CHAPTER_COUNT=${chapters.size} FIRST_CHAPTER=${chapters.firstOrNull()?.url ?: "NONE"}")
    val chapter = chapters.firstOrNull()
    if (chapter == null) {
        println("PARSER=${source.name} CHAPTER=NONE")
        return
    }
    val content = parser.getChapterContent(chapter)
    val html = content?.html.orEmpty()
    val head = html.take(100).replace("\n", " ").replace("\r", " ")
    println("PARSER=${source.name} CHAPTER_HTML_LEN=${html.length} IMAGE_COUNT=${content?.images?.size ?: 0} HEAD100=$head")
}

fun main() = runBlocking {
    val context = TestContext()
    val only = System.getenv("ONLY_SOURCE")
    val sources = if (only.isNullOrBlank()) {
        ContentParserSource.entries.toList()
    } else {
        ContentParserSource.entries.filter { it.name == only }
    }
    for (source in sources) verifySource(source, context)
}
