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
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Hanman18 — native kaynak (2026-11-30 ölçümü).
 *
 * Okuyucu sayfaları DOM'da değil, bölüm HTML'indeki
 * `var slides_p_path = [ "<base64>", ... ];` dizisinde; her eleman Base64
 * çözülünce mutlak görsel adresine dönüşüyor. Config motoru base64 çözmediği
 * için native sınıf gerekli.
 */
class Hanman18Source(
    rawConfig: JSONObject,
    lang: String,
) : PulsarSource(rawConfig, lang) {

    // ---- Liste -------------------------------------------------------------

    override fun popularMangaRequest(page: Int): Request = listRequest(page, "views")

    override fun popularMangaParse(response: Response): MangasPage = parseList(doc(response))

    override fun latestUpdatesRequest(page: Int): Request = listRequest(page, "lastest")

    override fun latestUpdatesParse(response: Response): MangasPage = parseList(doc(response))

    private fun listRequest(page: Int, order: String): Request {
        val base = if (page > 1) "$baseUrl/list-manga/$page" else "$baseUrl/list-manga"
        return Request.Builder().url("$base?order_by=$order").headers(headers).build()
    }

    private fun parseList(document: Document): MangasPage {
        val cards = document.select("div.recoment_box div.story_item")
        val out = ArrayList<SManga>(cards.size)
        for (card in cards) {
            val link = card.selectFirst("div.story_images a[href]") ?: continue
            val href = link.attr("href").trim()
            if (!href.contains("/manhwa/")) continue
            val titleEl = card.selectFirst("div.mg_name a")
            val title = titleEl?.text()?.trim().orEmpty()
                .ifBlank { titleEl?.attr("title")?.trim().orEmpty() }
                .ifBlank { link.attr("title").trim() }
                .ifBlank { "?" }
            out.add(
                SManga.create().apply {
                    url = pathOf(href)
                    this.title = title
                    thumbnail_url = card.selectFirst("div.story_images img[src]")
                        ?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
                },
            )
        }
        return MangasPage(out, out.size >= 20)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        Request.Builder()
            .url("$baseUrl/list-manga?search=" + URLEncoder.encode(query, "UTF-8"))
            .headers(headers).build()

    override fun searchMangaParse(response: Response): MangasPage = parseList(doc(response))

    // ---- Detay / bölümler --------------------------------------------------

    override fun mangaDetailsRequest(manga: SManga): Request =
        Request.Builder().url(absolute(manga.url)).headers(headers).build()

    override fun mangaDetailsParse(response: Response): SManga {
        val document = doc(response)
        return SManga.create().apply {
            url = pathOf(response.request.url.encodedPath)
            title = document.selectFirst("div.detail_name h1")?.text()?.trim()
                ?.ifBlank { null } ?: document.title().trim().ifBlank { "?" }
            thumbnail_url = document.selectFirst("div.detail_avatar img")?.attr("src")?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
            description = document.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.ifBlank { null }
        }
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = doc(response)
        val out = ArrayList<SChapter>()
        for (a in document.select("a.chapter_num[href]")) {
            val href = a.attr("href").trim()
            if (href.isEmpty()) continue
            val name = a.text().trim()
            out.add(
                SChapter.create().apply {
                    url = pathOf(href)
                    this.name = name.ifBlank { "Bölüm" }
                    chapter_number = NUM.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
                },
            )
        }
        // Site yeni → eski sırada basıyor; Mihon da en yeniyi başta bekler.
        return out.distinctBy { it.url }
    }

    // ---- Okuyucu -----------------------------------------------------------

    override fun pageListRequest(chapter: SChapter): Request =
        Request.Builder().url(absolute(chapter.url)).headers(headers).build()

    override fun pageListParse(response: Response): List<Page> {
        val html = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
        val block = SLIDES.find(html)?.groupValues?.get(1) ?: return emptyList()
        val urls = QUOTED.findAll(block).mapNotNull { m ->
            decode(m.groupValues[1])
        }.toList()
        return urls.mapIndexed { i, url -> Page(i, url, url) }
    }

    private fun decode(b64: String): String? =
        runCatching { String(Base64.decode(b64.trim(), Base64.DEFAULT), Charsets.UTF_8).trim() }
            .getOrNull()?.takeIf { it.startsWith("http") }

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
        val SLIDES = Regex("""slides_p_path\s*=\s*\[(.*?)]\s*;""", setOf(RegexOption.DOT_MATCHES_ALL))
        val QUOTED = Regex("""["']([A-Za-z0-9+/=\s]{8,})["']""")
        val NUM = Regex("""(\d+(?:\.\d+)?)""")
    }
}
