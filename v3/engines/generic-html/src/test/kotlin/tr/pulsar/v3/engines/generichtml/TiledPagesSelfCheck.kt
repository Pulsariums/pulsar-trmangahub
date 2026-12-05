package tr.pulsar.v3.engines.generichtml

import kotlinx.coroutines.runBlocking
import tr.pulsar.v3.core.ChapterRef
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EndpointConfig
import tr.pulsar.v3.core.HttpResponse
import tr.pulsar.v3.core.ImagePipeline
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.LoadedImage
import tr.pulsar.v3.core.MangaRef
import tr.pulsar.v3.core.PulsarHttpSource
import tr.pulsar.v3.core.TileScramble
import java.io.File

/**
 * Kaydedilmiş MangaDenizi bölüm HTML'i üzerinde `pages()` kontrolü.
 *
 * Nuxt `devalue` indekslerinin gerçek seed'e çözüldüğünü ve `X-Pulsar-Tile`
 * başlığının URL sırasıyla eşleştiğini doğrular.
 *
 * Çalıştırma: `gradle :engines:generic-html:tiledPagesCheck -PhtmlFile=<page.html>`.
 */
private class FileHttp(private val file: File) : PulsarHttpSource {
    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        HttpResponse(url = url, status = 200, body = file.readText())

    override suspend fun post(
        url: String,
        body: String,
        headers: Map<String, String>,
    ): HttpResponse = error("POST beklenmiyor")
}

private object NoImages : ImagePipeline {
    override suspend fun load(request: ImageRequest): LoadedImage = error("görsel beklenmiyor")
}

fun main(args: Array<String>) {
    val html = File(args.firstOrNull() ?: error("htmlFile yok"))
    check(html.isFile) { "HTML yok: ${html.absolutePath}" }
    val engine = GenericHtmlEngine()
    val params = mapOf(
        "readerJsonPattern" to "\"(https://img.mangadenizi.net/reader-images/[A-Za-z0-9._/-]+)\"",
        "readerSeedPattern" to "\"seed\":(\\d+)",
        "readerSeedDevalue" to "true",
        "readerTileGrid" to "10",
    )
    val endpoint = EndpointConfig(
        id = "generic-html:mangadenizi.net",
        engineId = GenericHtmlEngine.ID,
        baseUrl = "https://mangadenizi.net",
        params = params,
    )
    val ctx = EngineContext(
        sourceKey = "mangadenizi.net|tr|manga",
        endpoint = endpoint,
        http = FileHttp(html),
        images = NoImages,
    )
    val chapter = ChapterRef(
        url = "https://mangadenizi.net/read/one-piece/0762",
        name = "0762",
        number = 762.0,
        manga = MangaRef(url = "https://mangadenizi.net/manga/one-piece"),
    )
    val pages = runBlocking { engine.pages(ctx, chapter) }
    check(pages.size == 17) { "sayfa sayısı 17 değil: ${pages.size}" }
    val expectedSeeds = listOf(4006204392L, 1026275713L, 595422032L)
    for (i in expectedSeeds.indices) {
        val header = pages[i].headers[TileScramble.HEADER]
        val expected = "10:${expectedSeeds[i]}"
        check(header == expected) { "page[$i] başlık: $header, beklenen: $expected" }
        println("PASS page[$i] $header")
    }
    val tiled = pages.count { it.headers.containsKey(TileScramble.HEADER) }
    check(tiled == pages.size) { "başlıklı sayfa $tiled/${pages.size}" }
    val request = engine.imageRequest(ctx, pages[0])
    check(request.headers[TileScramble.HEADER] == "10:4006204392") {
        "imageRequest başlığı taşımıyor: ${request.headers}"
    }
    println("PASS ${pages.size}/${pages.size} sayfa X-Pulsar-Tile taşıyor; ilk URL=${pages[0].url}")
}
