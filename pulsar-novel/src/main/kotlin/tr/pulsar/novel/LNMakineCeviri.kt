package tr.pulsar.novel

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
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
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.util.EnumSet

@ContentSourceParser(
    name = "LNMAKINECEVIRI",
    title = "Türkçe Novel Makine Çeviri",
    locale = "tr",
    type = ContentType.NOVEL,
    siteUrl = "https://lnmakineceviri.blogspot.com/",
    iconUrl = "https://lnmakineceviri.blogspot.com/favicon.ico",
)
internal class LNMakineCeviri(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.LNMAKINECEVIRI, pageSize = 50) {

    override val configKeyDomain = ConfigKey.Domain(BASE_HOST)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(isSearchSupported = true)

    override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions()

    private data class FeedCard(
        val name: String,
        val path: String,
        val href: String,
        val cover: String?,
        val published: String?,
        val labels: List<String>,
    )

    private suspend fun fetch(url: String): String =
        webClient.httpGet(url, getRequestHeaders()).use { response ->
            response.body.string()
        }

    private fun absoluteUrl(path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("/") -> BASE + path
        else -> "$BASE/$path"
    }

    private fun encodeLabel(label: String): String =
        URLEncoder.encode(label, "UTF-8").replace("+", "%20")

    private suspend fun fetchFeed(label: String, startIndex: Int): Pair<List<FeedCard>, Int> {
        val url = "$BASE/feeds/posts/default/-/${encodeLabel(label)}" +
            "?alt=json&max-results=150&start-index=$startIndex"
        val feed = JSONObject(fetch(url)).optJSONObject("feed") ?: return emptyList<FeedCard>() to 0
        val total = feed.optJSONObject("openSearch\$totalResults")
            ?.optString("\$t")?.toIntOrNull() ?: 0
        val entries = feed.optJSONArray("entry") ?: JSONArray()
        val cards = ArrayList<FeedCard>(entries.length())
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val title = entry.optJSONObject("title")?.optString("\$t").orEmpty().trim()
            if (title.isEmpty()) continue
            var href = ""
            val links = entry.optJSONArray("link")
            if (links != null) {
                for (j in 0 until links.length()) {
                    val link = links.optJSONObject(j) ?: continue
                    if (link.optString("rel") == "alternate") {
                        href = link.optString("href")
                        break
                    }
                }
            }
            if (href.isEmpty()) continue
            val path = runCatching { URI(href).path }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: continue
            val thumb = entry.optJSONObject("media\$thumbnail")
                ?.optString("url")?.takeIf { it.isNotBlank() && !it.contains("U2hvZWJveA") }
                ?.replace("/s72-c/", "/s1600/")
            val labels = ArrayList<String>()
            val cats = entry.optJSONArray("category")
            if (cats != null) {
                for (j in 0 until cats.length()) {
                    val term = cats.optJSONObject(j)?.optString("term").orEmpty()
                    if (term.isNotEmpty()) labels.add(term)
                }
            }
            cards.add(
                FeedCard(
                    name = title,
                    path = path,
                    href = href,
                    cover = thumb,
                    published = entry.optJSONObject("published")?.optString("\$t"),
                    labels = labels,
                ),
            )
        }
        return cards to total
    }

    private fun seriesTitle(title: String): String =
        title.replace(Regex("\\s*[-–]\\s*Tan[ıi]t[ıi]m\\s*$", RegexOption.IGNORE_CASE), "").trim()

    private fun toContent(card: FeedCard): Content = Content(
        id = localUid("LNMAKINECEVIRI", card.path),
        title = seriesTitle(card.name),
        altTitles = emptySet(),
        url = card.path,
        publicUrl = card.href,
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = card.cover,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = source,
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val start = (page - 1) * 150 + 1
        val (cards, _) = fetchFeed("Seri", start)
        val query = normalizeKey(filter.query)
        return cards
            .filter { it.labels.contains("Seri") }
            .filter { query.isEmpty() || normalizeKey(seriesTitle(it.name)).contains(query) }
            .map { toContent(it) }
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = absoluteUrl(manga.url)
        val doc = Jsoup.parse(fetch(url), url)
        val title = doc.selectFirst("h1.post-title, h3.post-title, .post-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: manga.title
        val cover = doc.selectFirst("#ceviri1 img")?.let { img ->
            img.absUrl("src").ifBlank { img.attr("src") }
        }?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: manga.coverUrl
        val summary = doc.selectFirst("#syn_bod")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val author = doc.selectFirst("#tauther")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("n/a", ignoreCase = true) }
        val labels = doc.select(".breadcrumbs a[href*=/search/label/]").mapNotNull { a ->
            val encoded = a.attr("href").substringAfter("/search/label/", "").substringBefore("?")
            if (encoded.isBlank()) null else runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
        }
        val seriesLabel = doc.selectFirst(".chapter_get")?.attr("data-labelchapter")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: title
        // Pilot: one Blogger feed page (max 150 chapters).
        val (cards, _) = fetchFeed(seriesLabel, 1)
        val chapters = cards
            .filter { it.path != manga.url && !it.labels.contains("Seri") }
            .map { card -> card to parseMillis(card.published) }
            .sortedWith(compareBy<Pair<FeedCard, Long>>({ it.second }, { chapterNumberOf(it.first.name) }))
            .map { (card, publishedAt) ->
                ContentChapter(
                    id = localUid("LNMAKINECEVIRI", card.path),
                    title = card.name,
                    number = chapterNumberOf(card.name),
                    volume = 0,
                    url = card.path,
                    scanlator = null,
                    uploadDate = publishedAt,
                    branch = null,
                    source = source,
                )
            }
        return manga.copy(
            title = seriesTitle(title),
            coverUrl = cover,
            description = summary ?: manga.description,
            authors = setOfNotNull(author),
            chapters = chapters,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val url = absoluteUrl(chapter.url)
        val doc = Jsoup.parse(fetch(url), url)
        val content = doc.selectFirst("#ceviri") ?: doc.selectFirst(".post-body") ?: return null
        content.select("script, style, ins, iframe, a[name=more]").remove()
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
                id = localUid("LNMAKINECEVIRI", chapter.url),
                url = html.toDataUrl(context),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private fun chapterNumberOf(title: String): Float =
        Regex("(?:B[öo]l[üu]m|Fas[ıi]l|Chapter|Ch\\.?)\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
            .find(title)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f

    private fun parseMillis(value: String?): Long =
        runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrDefault(0L)

    private companion object {
        const val BASE_HOST = "lnmakineceviri.blogspot.com"
        const val BASE = "https://lnmakineceviri.blogspot.com"
    }
}
