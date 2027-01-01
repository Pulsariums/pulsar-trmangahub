package tr.pulsar.novel

import org.json.JSONArray
import org.json.JSONObject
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
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.EnumSet

@ContentSourceParser(
    name = "REZEROTURKCE",
    title = "Re:Zero Türkçe",
    locale = "tr",
    type = ContentType.NOVEL,
    siteUrl = "https://www.rezeroturkce.com/",
    iconUrl = "https://www.rezeroturkce.com/favicon.ico",
)
internal class ReZeroTurkce(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.REZEROTURKCE, pageSize = 50) {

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
        if (host != "rezeroturkce.com") return null
        val rawPath = uri.path ?: return null
        if (rawPath.isBlank()) return null
        var path = rawPath.trimStart('/')
        if (!path.endsWith("/")) path += "/"
        return path
    }

    private fun isStoryPath(path: String?): Boolean {
        if (path == null) return false
        val parts = path.split('/').filter { it.isNotEmpty() }
        return parts.size == 2 && STORY_SECTIONS.contains(parts[0])
    }

    private fun hrefOf(a: Element): String = a.absUrl("href").ifBlank { a.attr("href") }

    private fun coverOf(element: Element?): String? {
        val img = element?.selectFirst("img") ?: return null
        val raw = img.absUrl("src").ifBlank { img.attr("src") }
            .ifBlank { img.attr("data-src") }
            .ifBlank { img.attr("data-lazy-src") }
        if (raw.isBlank()) return null
        return raw.replace("https://rezeroturkce.com/", "https://www.rezeroturkce.com/")
    }

    private fun toContent(title: String, path: String, cover: String?): Content = Content(
        id = localUid("REZEROTURKCE", path),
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

    private fun parseSection(
        doc: org.jsoup.nodes.Document,
        section: String,
        out: MutableList<Content>,
        seen: MutableSet<String>,
    ) {
        if (section == "yan-hikayeler") {
            val path = "yan-hikayeler/"
            if (seen.add(path)) {
                val title = clean(doc.selectFirst("main h1, h1")?.text().orEmpty())
                    .ifBlank { "Yan Hikâyeler" }
                val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf { it.isNotBlank() }
                out.add(toContent(title, path, cover))
            }
            return
        }
        doc.select("article").forEach { article ->
            val anchor = article.select("a[href]").firstOrNull { a ->
                isStoryPath(toSitePath(hrefOf(a)))
            } ?: return@forEach
            val path = toSitePath(hrefOf(anchor)) ?: return@forEach
            if (!seen.add(path)) return@forEach
            val title = clean(article.selectFirst("h2, h3, .wp-block-post-title")?.text().orEmpty())
                .ifBlank { clean(anchor.text()) }
                .ifBlank { path.trimEnd('/').substringAfterLast('/') }
            out.add(toContent(title, path, coverOf(article)))
        }
        doc.select("a[href]").forEach { a ->
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            if (!isStoryPath(path) || !seen.add(path)) return@forEach
            val block = a.parents().firstOrNull {
                it.tagName().equals("article", true) || it.hasClass("wp-block-columns")
            } ?: a
            val title = clean(block.selectFirst("h2, h3, .wp-block-post-title")?.text().orEmpty())
                .ifBlank { clean(a.text()) }
                .ifBlank { path.trimEnd('/').substringAfterLast('/') }
            out.add(toContent(title, path, coverOf(block)))
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page > 1) return emptyList()
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        for (section in listOf("ana-hikaye", "if-hikayeleri", "ex-romanlari", "yan-hikayeler")) {
            val url = BASE + section + "/"
            val doc = Jsoup.parse(fetch(url), url)
            parseSection(doc, section, result, seen)
        }
        val query = normalizeKey(filter.query)
        return if (query.isEmpty()) result else result.filter { normalizeKey(it.title).contains(query) }
    }

    private fun parseDate(text: String): String? {
        val match = Regex("^(\\d{1,2})\\s+(\\S+)\\s+(\\d{4})$").find(text.trim()) ?: return null
        val month = MONTHS.indexOf(match.groupValues[2].lowercase())
        if (month < 0) return null
        return match.groupValues[3] + "-" +
            (month + 1).toString().padStart(2, '0') + "-" +
            match.groupValues[1].padStart(2, '0')
    }

    private fun chapterNumber(name: String): Float =
        Regex("(?:B[öo]l[üu]m|K[ıi]s[ıi]m|Ek|Chapter)\\s*(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE)
            .find(name)?.groupValues?.getOrNull(1)?.replace(',', '.')?.toFloatOrNull() ?: 0f

    override suspend fun getDetails(manga: Content): Content {
        val url = BASE + manga.url.trimStart('/')
        val doc = Jsoup.parse(fetch(url), url)
        val article = doc.selectFirst("main article") ?: doc.selectFirst("article") ?: doc.body()
        val title = clean(doc.selectFirst("main h1, h1")?.text().orEmpty()).ifBlank { manga.title }
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() } ?: manga.coverUrl
        val novelPath = manga.url
        val siblingPrefix = novelPath.trimEnd('/') + "-"
        val dates = HashMap<String, String>()
        article.select("tr").forEach { tr ->
            val a = tr.selectFirst("a[href]") ?: return@forEach
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            val date = parseDate(tr.select("td").lastOrNull()?.text().orEmpty()) ?: return@forEach
            dates[path] = date
        }
        val chapters = ArrayList<ContentChapter>()
        val seen = HashSet<String>()
        article.select("a[href]").forEach { a ->
            val path = toSitePath(hrefOf(a)) ?: return@forEach
            if (path == novelPath || path.contains("/feed/")) return@forEach
            if (!path.startsWith(novelPath) && !path.startsWith(siblingPrefix)) return@forEach
            if (seen.contains(path)) return@forEach
            val li = a.parents().firstOrNull { it.tagName().equals("li", true) }
            var name = if (li != null && li.select("a[href]").size > 1) {
                if (li.select("a[href]").lastOrNull() != a) return@forEach
                clean(li.text())
            } else {
                clean(a.text()).removeSuffix(":")
            }
            if (name.isBlank()) name = path.trimEnd('/').substringAfterLast('/')
            seen.add(path)
            val uploadDate = dates[path]?.let { iso ->
                runCatching {
                    LocalDate.parse(iso).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                }.getOrNull()
            } ?: 0L
            chapters.add(
                ContentChapter(
                    id = localUid("REZEROTURKCE", path),
                    title = name,
                    number = chapterNumber(name),
                    volume = 0,
                    url = path,
                    scanlator = null,
                    uploadDate = uploadDate,
                    branch = null,
                    source = source,
                ),
            )
        }
        val indexUrl = doc.selectFirst("[data-dizin]")?.attr("data-dizin")
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("http")) it else BASE + it.trimStart('/') }
            ?: DIZIN_URL
        runCatching {
            val root = JSONObject(fetch(indexUrl))
            val entries = root.optJSONArray("b") ?: JSONArray()
            val indexed = ArrayList<ContentChapter>()
            for (i in 0 until entries.length()) {
                val item = entries.optJSONArray(i) ?: continue
                val rawPath = item.optString(7).trim()
                if (rawPath.isEmpty()) continue
                var path = rawPath.trimStart('/')
                if (!path.endsWith("/")) path += "/"
                if (path == novelPath || path.contains("/feed/")) continue
                if (!path.startsWith(novelPath) && !path.startsWith(siblingPrefix)) continue
                val baseTitle = item.optString(4).trim()
                val subTitle = item.optString(5).trim()
                val name = when {
                    baseTitle.isEmpty() -> subTitle.ifEmpty { path.trimEnd('/').substringAfterLast('/') }
                    subTitle.isEmpty() -> baseTitle
                    else -> "$baseTitle – $subTitle"
                }
                val num = item.optString(3).trim().toFloatOrNull() ?: chapterNumber(name)
                indexed.add(
                    ContentChapter(
                        id = localUid("REZEROTURKCE", path),
                        title = name,
                        number = num,
                        volume = 0,
                        url = path,
                        scanlator = null,
                        uploadDate = 0L,
                        branch = null,
                        source = source,
                    ),
                )
            }
            if (indexed.isNotEmpty()) {
                chapters.clear()
                seen.clear()
                chapters.addAll(indexed)
            }
        }
        val summaryParts = ArrayList<String>()
        article.select("h2, p").forEach { el ->
            val t = clean(el.text())
            if (t.isNotEmpty() && !normalizeKey(t).startsWith("bolumler")) summaryParts.add(t)
        }
        val summary = summaryParts.take(8).joinToString("\n\n").takeIf { it.isNotBlank() }
        return manga.copy(
            title = title,
            coverUrl = cover,
            description = summary ?: manga.description,
            chapters = chapters,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val url = BASE + chapter.url.trimStart('/')
        val doc = Jsoup.parse(fetch(url), url)
        val content = doc.selectFirst("article.entry-content")
            ?: doc.selectFirst(".entry-content")
            ?: doc.selectFirst("article")
            ?: return null
        content.select("script, style, noscript, iframe, ins, .wp-block-post-navigation-link").remove()
        content.select(".wp-block-columns").forEach { block ->
            if (block.text().trim().isEmpty() && block.select("img").isEmpty()) block.remove()
        }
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
                id = localUid("REZEROTURKCE", chapter.url),
                url = html.toDataUrl(context),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private companion object {
        const val BASE_HOST = "www.rezeroturkce.com"
        const val BASE = "https://www.rezeroturkce.com/"
        const val DIZIN_URL = "https://www.rezeroturkce.com/wp-content/uploads/rezero-ara/dizin.json"
        val STORY_SECTIONS = listOf("ana-hikaye", "if-hikayeleri", "ex-romanlari", "yan-hikayeler")
        val MONTHS = listOf(
            "ocak", "şubat", "mart", "nisan", "mayıs", "haziran",
            "temmuz", "ağustos", "eylül", "ekim", "kasım", "aralık",
        )
    }
}
