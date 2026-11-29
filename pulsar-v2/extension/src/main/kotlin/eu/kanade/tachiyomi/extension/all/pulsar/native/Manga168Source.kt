package eu.kanade.tachiyomi.extension.all.pulsar.native

import android.util.Base64
import eu.kanade.tachiyomi.extension.all.pulsar.PulsarSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Manga168x — native kaynak (2026-11-30 ölçümü).
 *
 * Config motoru okuyucu API'sini ifade edemiyordu: sayfa listesi
 * `GET /api/manga/mangas/{slug}/{n}/images` yanıtındaki `p` alanında
 * **Base64 + tekrar eden bayt XOR** (`mf7:{slug}:{n}`) ile geliyor.
 * Anahtar bölüm yol segmentini aynen taşır (`ch-1` ≠ `1`).
 */
class Manga168Source(
    rawConfig: JSONObject,
    lang: String,
) : PulsarSource(rawConfig, lang) {

    // ---- Liste -------------------------------------------------------------

    override fun popularMangaRequest(page: Int): Request = listRequest(page)

    override fun popularMangaParse(response: Response): MangasPage = parseList(doc(response))

    override fun latestUpdatesRequest(page: Int): Request = listRequest(page)

    override fun latestUpdatesParse(response: Response): MangasPage = parseList(doc(response))

    private fun listRequest(page: Int): Request {
        val url = if (page > 1) "$baseUrl/page/$page" else "$baseUrl/"
        return Request.Builder().url(url).headers(headers).build()
    }

    private fun parseList(document: Document): MangasPage {
        val cards = document.select("article.group")
        val out = ArrayList<SManga>(cards.size)
        for (card in cards) {
            val link = card.selectFirst("a[href^=\"/manga/\"], a[href*=\"/manga/\"]")
                ?: continue
            val href = link.attr("href").trim()
            if (!href.contains("/manga/")) continue
            out.add(
                SManga.create().apply {
                    url = pathOf(href)
                    title = card.selectFirst("h3")?.text()?.trim()?.ifBlank { null } ?: "?"
                    thumbnail_url = card.selectFirst("img[src]")?.attr("src")?.trim()
                        ?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
                },
            )
        }
        return MangasPage(out, out.size >= 20)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        Request.Builder().url("$baseUrl/titles?search=" + URLEncoder.encode(query, "UTF-8"))
            .headers(headers).build()

    // /titles istemci tarafında; HTML'de kart yok → popüler listeyi başlıkta süz.
    override fun searchMangaParse(response: Response): MangasPage {
        val direct = parseList(doc(response))
        if (direct.mangas.isNotEmpty()) return direct
        val popular = runCatching {
            client.newCall(popularMangaRequest(1)).execute().use { r ->
                if (r.isSuccessful) parseList(doc(r)) else MangasPage(emptyList(), false)
            }
        }.getOrElse { MangasPage(emptyList(), false) }
        val needle = response.request.url.queryParameter("search").orEmpty().trim().lowercase()
        if (needle.isEmpty()) return MangasPage(emptyList(), false)
        return MangasPage(popular.mangas.filter { it.title.lowercase().contains(needle) }, false)
    }

    // ---- Detay / bölümler --------------------------------------------------

    override fun mangaDetailsRequest(manga: SManga): Request =
        Request.Builder().url(absolute(manga.url)).headers(headers).build()

    override fun mangaDetailsParse(response: Response): SManga {
        val document = doc(response)
        return SManga.create().apply {
            url = pathOf(response.request.url.encodedPath)
            title = document.selectFirst("h1")?.text()?.trim()
                ?.ifBlank { null } ?: document.title().trim().ifBlank { "?" }
            thumbnail_url = document.selectFirst("img[src*=\"cover.manga168x.com\"]")
                ?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
                ?: document.selectFirst("img[src*=\"/store/manga/\"]")?.attr("src")?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
            description = document.selectFirst("div.line-clamp-3")?.text()?.trim()?.ifBlank { null }
        }
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = doc(response)
        val out = ArrayList<SChapter>()
        for (a in document.select("a[href*=\"/chapter/\"]")) {
            val href = a.attr("href").trim()
            if (!href.contains("/chapter/")) continue
            val name = a.text().trim()
            out.add(
                SChapter.create().apply {
                    url = pathOf(href)
                    this.name = name.ifBlank { "Bölüm" }
                    chapter_number = CH_NUM.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
                },
            )
        }
        return out.distinctBy { it.url }
    }

    // ---- Okuyucu -----------------------------------------------------------

    override fun pageListRequest(chapter: SChapter): Request {
        val parts = chapter.url.trim('/').split('/')
        // /manga/{slug}/chapter/{seg}
        val slug = parts.getOrNull(1).orEmpty()
        val seg = parts.lastOrNull().orEmpty()
        val url = "$baseUrl/api/manga/mangas/$slug/$seg/images?v=2"
        return Request.Builder()
            .url(url)
            .headers(headers)
            .header("Referer", "$baseUrl/")
            .header("Accept", "application/json")
            .build()
    }

    override fun pageListParse(response: Response): List<Page> {
        val body = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val payload = root.optString("p", "").trim()
        if (payload.isEmpty()) return emptyList()
        val parts = response.request.url.encodedPath.trim('/').split('/')
        // /api/manga/mangas/{slug}/{seg}/images
        val slug = parts.getOrNull(3).orEmpty()
        val seg = parts.getOrNull(4).orEmpty()
        val urls = decode(payload, "mf7:$slug:$seg")
        return urls.mapIndexed { i, url -> Page(i, url, url) }
    }

    private fun decode(payload: String, key: String): List<String> {
        val raw = runCatching { Base64.decode(payload, Base64.DEFAULT) }.getOrNull() ?: return emptyList()
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        if (keyBytes.isEmpty()) return emptyList()
        val out = ByteArray(raw.size) { i -> (raw[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte() }
        val text = String(out, Charsets.UTF_8)
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.startsWith("http") }
        }
    }

    override fun imageUrlParse(response: Response): String = response.request.url.toString()

    private fun doc(response: Response): Document =
        Jsoup.parse(response.body?.string().orEmpty(), baseUrl)

    private fun pathOf(href: String): String = when {
        href.startsWith("http") -> href.substringAfter(baseUrl.trimEnd('/'), href)
        href.startsWith("/") -> href
        else -> "/$href"
    }

    private fun absolute(u: String): String = when {
        u.startsWith("http") -> u
        u.startsWith("//") -> "https:$u"
        u.startsWith("/") -> baseUrl + u
        else -> "$baseUrl/$u"
    }

    private companion object {
        val CH_NUM = Regex("""(?:ch-)?(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    }
}
