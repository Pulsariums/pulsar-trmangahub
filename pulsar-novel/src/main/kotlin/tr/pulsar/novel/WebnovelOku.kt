package tr.pulsar.novel

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.NovelChapterContent
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.EnumSet

@ContentSourceParser(
    name = "WEBNOVELOKU",
    title = "Web Novel Oku",
    locale = "tr",
    type = ContentType.NOVEL,
    siteUrl = "https://www.webnoveloku.com/",
    iconUrl = "https://www.webnoveloku.com/favicon.ico",
)
internal class WebnovelOku(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.WEBNOVELOKU, pageSize = 50) {

    override val configKeyDomain = ConfigKey.Domain(BASE_HOST)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(isSearchSupported = true)

    override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions()

    private suspend fun fetch(url: String): String =
        webClient.httpGet(url, getRequestHeaders()).use { response ->
            response.body.string()
        }

    private fun clean(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    private fun toSitePath(href: String?): String? {
        if (href.isNullOrBlank()) return null
        val uri = runCatching { URI(href.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host != "webnoveloku.com") return null
        val rawPath = uri.path ?: return null
        if (rawPath.isBlank()) return null
        var path = rawPath.trimStart('/')
        if (!path.endsWith("/")) path += "/"
        return path
    }

    private fun isMangaPath(path: String?): Boolean {
        if (path == null) return false
        val parts = path.split('/').filter { it.isNotEmpty() }
        return parts.size == 2 && parts[0] == "manga"
    }

    private fun hrefOf(a: Element): String = a.absUrl("href").ifBlank { a.attr("href") }

    private fun coverOf(block: Element?): String? {
        val img = block?.selectFirst("img") ?: return null
        val raw = img.absUrl("src").ifBlank { img.attr("src") }
            .ifBlank { img.attr("data-src") }
            .ifBlank { img.attr("data-lazy-src") }
        return raw.ifBlank { null }
    }

    private fun toContent(title: String, path: String, cover: String?): Content = Content(
        id = localUid("WEBNOVELOKU", path),
        title = title.ifBlank { "Untitled" },
        altTitles = emptySet(),
        url = path,
        publicUrl = BASE + path,
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = cover,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = source,
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page > 1) return emptyList()
        val query = filter.query.orEmpty().trim()
        val url = if (query.isNotEmpty()) {
            BASE + "?s=" + URLEncoder.encode(query, "UTF-8") + "&post_type=wp-manga"
        } else {
            BASE + "manga/"
        }
        val doc = Jsoup.parse(fetch(url), url)
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        doc.select("a[href]").forEach { a ->
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            if (!isMangaPath(path) || !seen.add(path)) return@forEach
            val block = a.parents().firstOrNull {
                it.hasClass("page-item-detail") || it.hasClass("c-tabs-item__content")
            } ?: a
            val title = clean(block.selectFirst(".post-title")?.text().orEmpty())
                .ifBlank { clean(a.attr("title")) }
                .ifBlank { clean(block.selectFirst("h3, h2")?.text().orEmpty()) }
                .ifBlank { clean(a.text()) }
                .ifBlank { path.trimEnd('/').substringAfterLast('/') }
            result.add(toContent(title, path, coverOf(block)))
        }
        if (query.isEmpty()) return result
        val normQuery = normalizeKey(query)
        return if (normQuery.isEmpty()) result else result.filter { normalizeKey(it.title).contains(normQuery) }
    }

    private fun parseDateDmy(text: String): Long {
        val match = Regex("(\\d{1,2})/(\\d{1,2})/(\\d{4})").find(text.trim()) ?: return 0L
        return runCatching {
            LocalDate.of(
                match.groupValues[3].toInt(),
                match.groupValues[2].toInt(),
                match.groupValues[1].toInt(),
            ).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    private fun chapterNumber(name: String): Float =
        Regex("(\\d+(?:[.,]\\d+)?)").find(name)?.groupValues?.get(1)
            ?.replace(',', '.')?.toFloatOrNull() ?: 0f

    private fun titleOf(doc: Document, fallback: String): String =
        clean(doc.selectFirst("div.manga-title h2, div.manga-title h1, h1")?.text().orEmpty())
            .ifBlank { clean(doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()) }
            .ifBlank { fallback }

    override suspend fun getDetails(manga: Content): Content {
        val url = BASE + manga.url.trimStart('/')
        val doc = Jsoup.parse(fetch(url), url)
        val title = titleOf(doc, manga.title)
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() } ?: manga.coverUrl
        val summary = doc.selectFirst(".summary_content .post-content")
            ?: doc.selectFirst(".summary_content")
        val description = summary?.text()?.let { clean(it) }?.takeIf { it.isNotBlank() }
            ?.take(2000) ?: manga.description
        val chapters = ArrayList<ContentChapter>()
        val seen = HashSet<String>()
        doc.select("li.wp-manga-chapter").forEach { li ->
            val a = li.selectFirst("a[href]") ?: return@forEach
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            if (!seen.add(path)) return@forEach
            val name = clean(a.text()).ifBlank { path.trimEnd('/').substringAfterLast('/') }
            val date = parseDateDmy(li.selectFirst(".chapter-release-date")?.text().orEmpty())
            chapters.add(
                ContentChapter(
                    id = localUid("WEBNOVELOKU", path),
                    title = name,
                    number = chapterNumber(name),
                    volume = 0,
                    url = path,
                    scanlator = null,
                    uploadDate = date,
                    branch = null,
                    source = source,
                ),
            )
        }
        chapters.sortWith(compareBy({ it.number }, { it.uploadDate }))
        return manga.copy(
            title = title,
            coverUrl = cover,
            description = description,
            chapters = chapters,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val url = BASE + chapter.url.trimStart('/')
        val doc = Jsoup.parse(fetch(url), url)
        val content = doc.selectFirst("div.entry-content")
            ?: return null
        content.select("script, style, noscript, iframe, ins, .sharedaddy").remove()
        val adRegex = Regex("^\\[adinserter[^\\]]*\\]$")
        content.select("p").forEach { p ->
            if (adRegex.matches(p.text().trim())) p.remove()
        }
        content.select("*").forEach { el ->
            val names = el.attributes().map { it.key }
            for (attr in names) {
                val value = el.attr(attr)
                if (attr.startsWith("on", ignoreCase = true) ||
                    value.trim().startsWith("javascript:", ignoreCase = true)
                ) {
                    el.removeAttr(attr)
                }
            }
        }
        val html = content.html().trim()
        val images = content.select("img[src]").mapNotNull { img ->
            val src = img.absUrl("src").ifBlank { img.attr("src") }
            if (src.isBlank()) null else NovelChapterContent.NovelImage(src)
        }
        return NovelChapterContent(html = html, images = images)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val html = getChapterContent(chapter)?.html.orEmpty()
        return listOf(
            ContentPage(
                id = localUid("WEBNOVELOKU", chapter.url),
                url = html.toDataUrl(context),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private companion object {
        const val BASE_HOST = "www.webnoveloku.com"
        const val BASE = "https://www.webnoveloku.com/"
    }
}
