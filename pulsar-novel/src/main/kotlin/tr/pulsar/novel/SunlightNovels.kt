package tr.pulsar.novel

import org.jsoup.Jsoup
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
import java.net.URLDecoder
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.EnumSet

@ContentSourceParser(
    name = "SUNLIGHTNOVELS",
    title = "Sunlight Novels",
    locale = "tr",
    type = ContentType.NOVEL,
    siteUrl = "https://sunlightnovels.com/",
    iconUrl = "https://sunlightnovels.com/favicon.ico",
)
internal class SunlightNovels(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.SUNLIGHTNOVELS, pageSize = 50) {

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

    private fun hrefOf(a: Element): String = a.absUrl("href").ifBlank { a.attr("href") }

    private fun toSitePath(href: String?): String? {
        if (href.isNullOrBlank()) return null
        val uri = runCatching { URI(href.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host != "sunlightnovels.com") return null
        val rawPath = uri.path ?: return null
        if (rawPath.isBlank()) return null
        return rawPath
    }

    private fun coverOf(a: Element): String? {
        val img = a.selectFirst("img") ?: return null
        val src = img.attr("src").ifBlank {
            img.attr("srcset").substringBefore(',').substringBefore(' ').trim()
        }
        if (src.isBlank()) return null
        val decoded = if (src.contains("/_next/image")) {
            Regex("[?&]url=([^&]+)").find(src)?.groupValues?.getOrNull(1)
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                ?: src
        } else {
            src
        }
        return if (decoded.startsWith("http")) decoded
        else runCatching { URI(BASE).resolve(decoded).toString() }.getOrNull()
    }

    private fun titleFromLabel(label: String): String {
        val raw = clean(label)
        if (raw.isEmpty()) return ""
        if (raw.endsWith(" sayfasına git")) return raw.removeSuffix(" sayfasına git").trim()
        return raw.substringBefore(" · ").trim()
    }

    private fun toContent(title: String, path: String, cover: String?): Content = Content(
        id = localUid("SUNLIGHTNOVELS", path),
        title = title.ifBlank { "Untitled" },
        altTitles = emptySet(),
        url = path,
        publicUrl = BASE + path.trimStart('/'),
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
        val url = BASE
        val doc = Jsoup.parse(fetch(url), url)
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        doc.select("a[href]").forEach { a ->
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            val parts = path.split('/').filter { it.isNotEmpty() }
            if (parts.size != 2 || parts[0] != "novel") return@forEach
            val normalized = "/novel/" + parts[1]
            if (!seen.add(normalized)) return@forEach
            val title = titleFromLabel(a.attr("aria-label"))
                .ifBlank { titleFromLabel(a.attr("title")) }
                .ifBlank { clean(a.selectFirst("span.truncate, h3, h2, h4")?.text().orEmpty()) }
                .ifBlank { clean(a.text()) }
                .ifBlank { parts[1].replace('-', ' ') }
            result.add(toContent(title, normalized, coverOf(a)))
        }
        val query = filter.query.orEmpty().trim()
        if (query.isEmpty()) return result
        val normQuery = normalizeKey(query)
        return if (normQuery.isEmpty()) result else result.filter { normalizeKey(it.title).contains(normQuery) }
    }

    private fun parseDate(text: String): Long {
        val match = Regex("(\\d{1,2})\\s+([A-Za-zÇĞİÖŞÜçğıöşü]{3,4})\\s+(\\d{4})$")
            .find(text.trim()) ?: return 0L
        val month = MONTHS.indexOf(match.groupValues[2].lowercase().take(3))
        if (month < 0) return 0L
        return runCatching {
            LocalDate.of(match.groupValues[3].toInt(), month + 1, match.groupValues[1].toInt())
                .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    private fun chapterNumber(path: String): Float =
        Regex("bolum-(\\d+)", RegexOption.IGNORE_CASE).find(path)?.groupValues?.getOrNull(1)
            ?.toFloatOrNull() ?: 0f

    override suspend fun getDetails(manga: Content): Content {
        val url = BASE + manga.url.trimStart('/')
        val doc = Jsoup.parse(fetch(url), url)
        val title = clean(doc.selectFirst("h1")?.text().orEmpty())
            .ifBlank { clean(doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()) }
            .ifBlank { manga.title }
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() } ?: manga.coverUrl
        val description = doc.selectFirst("meta[name=description]")?.attr("content")
            ?.let { clean(it) }?.takeIf { it.isNotBlank() } ?: manga.description
        val slug = manga.url.trimEnd('/').substringAfterLast('/')
        val chapterPrefix = "/read/$slug/"
        val chapters = ArrayList<ContentChapter>()
        val seen = HashSet<String>()
        doc.select("a[href]").forEach { a ->
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            if (!path.startsWith(chapterPrefix)) return@forEach
            if (!Regex("^/read/[^/]+/bolum-\\d+$").matches(path)) return@forEach
            if (!seen.add(path)) return@forEach
            val fullText = clean(a.text())
            val uploadDate = parseDate(fullText)
            var name = fullText.replace(
                Regex("\\s+\\d{1,2}\\s+[A-Za-zÇĞİÖŞÜçğıöşü]{3,4}\\s+\\d{4}$"), "",
            ).trim()
            if (name.isBlank()) name = "Bölüm " + chapterNumber(path).toInt()
            chapters.add(
                ContentChapter(
                    id = localUid("SUNLIGHTNOVELS", path),
                    title = name,
                    number = chapterNumber(path),
                    volume = 0,
                    url = path,
                    scanlator = null,
                    uploadDate = uploadDate,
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
        val url = if (chapter.url.startsWith("http")) chapter.url else BASE + chapter.url.trimStart('/')
        val doc = Jsoup.parse(fetch(url), url)
        val content = doc.selectFirst("#chapter-text-container")
            ?: doc.selectFirst("div.reader-prose")
            ?: return null
        content.select("script, style, noscript, iframe, ins").remove()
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
                id = localUid("SUNLIGHTNOVELS", chapter.url),
                url = html.toDataUrl(context),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private companion object {
        const val BASE_HOST = "sunlightnovels.com"
        const val BASE = "https://sunlightnovels.com/"
        val MONTHS = listOf(
            "oca", "şub", "mar", "nis", "may", "haz",
            "tem", "ağu", "eyl", "eki", "kas", "ara",
        )
    }
}
