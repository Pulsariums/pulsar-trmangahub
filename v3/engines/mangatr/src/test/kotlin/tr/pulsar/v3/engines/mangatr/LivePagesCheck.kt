package tr.pulsar.v3.engines.mangatr

import kotlinx.coroutines.runBlocking
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.EndpointConfig
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.HttpResponse
import tr.pulsar.v3.core.ImagePipeline
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.LoadedImage
import tr.pulsar.v3.core.MangaRef
import tr.pulsar.v3.core.PulsarHttpSource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration

/**
 * Canlı `pages()` denetimi: gerçek `MangaTrEngine` + imzalı `POST /reader/panel/`.
 *
 * Çalıştırma: main + test sınıfları + engine-core + kotlin-stdlib + coroutines + jsoup
 * classpath'te iken bu dosyanın main'i. Ağ: manga-tr.com (Googlebot UA).
 *
 * Beklenen: `PAGES=21 URLS=21+`.
 */
private const val CHAPTER_URL =
    "https://manga-tr.com/id-100193664-read-sugarless-chapter-6.html"
private const val UA =
    "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

private class LiveHttp : PulsarHttpSource {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        send("GET", url, null, headers)

    override suspend fun post(url: String, body: String, headers: Map<String, String>): HttpResponse =
        send("POST", url, body.toByteArray(Charsets.ISO_8859_1), headers)

    private fun send(method: String, url: String, body: ByteArray?, headers: Map<String, String>): HttpResponse {
        val builder = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(30))
            .header("User-Agent", UA)
            .header("Accept-Language", "tr-TR,tr;q=0.9")
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (body != null) {
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body))
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody())
        }
        val response = client.send(builder.build(), BodyHandlers.ofByteArray())
        val headerMap = response.headers().map().mapValues { it.value.joinToString(",") }
        return HttpResponse(
            url = url,
            status = response.statusCode(),
            body = String(response.body(), Charsets.ISO_8859_1),
            headers = headerMap,
        )
    }
}

private object NoImages : ImagePipeline {
    override suspend fun load(request: ImageRequest): LoadedImage =
        throw UnsupportedOperationException("canlı pages() denetimi görsel indirmez")
}

fun main() = runBlocking {
    val engine = MangaTrEngine()
    val ctx = EngineContext(
        sourceKey = "mangatr|tr|manga",
        endpoint = EndpointConfig(
            id = "mangatr-test",
            engineId = engine.id,
            baseUrl = "https://manga-tr.com",
        ),
        http = LiveHttp(),
        images = NoImages,
    )
    val manga = MangaRef(url = "https://manga-tr.com/manga-sugarless.html", nativeId = "sugarless")
    val chapter = ChapterRef(
        url = CHAPTER_URL,
        name = "Bölüm 6",
        number = 6.0,
        manga = manga,
        nativeId = "100193664",
    )

    val pages = engine.pages(ctx, chapter)
    println("PAGES=${pages.size}")
    for (p in pages) {
        println("PAGE ${p.index} plan=${p.headers["X-Pulsar-Plan"]}")
    }
    val unique = pages.map { it.url }.distinct().size
    val httpish = pages.count { it.url.startsWith("https://image.mngtr.site/") }
    println("URLS=$unique IMAGE_HOST=$httpish")
    if (pages.size != 21 || unique != 21) kotlin.system.exitProcess(1)
}
