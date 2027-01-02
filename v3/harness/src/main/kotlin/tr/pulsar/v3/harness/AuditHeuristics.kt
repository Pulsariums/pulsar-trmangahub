package tr.pulsar.v3.harness

import java.util.Locale

/**
 * Bağımlılıksız HTML/CF sezgileri. Tam ayrıştırıcı değildir: audit'in amacı
 * "sayfa gerçekten dolu bir liste/kart kabuğu mu, yoksa boş/challenge mı"
 * sorusuna kaba cevap vermektir. Gövde [AuditHttp] tarafından en fazla 512 KB
 * okunduğu için regex maliyeti sınırlıdır.
 */
internal object HtmlHeuristics {

    private val whitespace = Regex("\\s+")

    private val titleRegex = Regex(
        "<title[^>]*>(.*?)</title>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val anchorRegex = Regex("<a\\b[^>]*\\bhref\\s*=", RegexOption.IGNORE_CASE)

    private val hrefRegex = Regex("\\bhref\\s*=\\s*[\"']([^\"'#]+)[\"']", RegexOption.IGNORE_CASE)

    private val cardRegex = Regex(
        "<(?:div|article|li|section)\\b[^>]*class\\s*=\\s*[\"'][^\"']*" +
            "(?:manga|comic|seri|series|card|poster|thumb|listupd|book)[^\"']*[\"']",
        RegexOption.IGNORE_CASE,
    )

    private val imageRegex = Regex("<img\\b", RegexOption.IGNORE_CASE)

    private val mangaPathRegex = Regex(
        "(?:^|/)(?:manga|mangas|comic|comics|seri|series|serie|bolum|chapter|chapters|" +
            "read|oku|truyen|komik|manhwa|webtoon)(?:[/-]|$|\\?)",
        RegexOption.IGNORE_CASE,
    )

    fun analyze(html: String): HtmlHints {
        if (html.isEmpty()) return HtmlHints(0, 0, 0, 0, "", false)
        val title = titleRegex.find(html)?.groupValues?.getOrNull(1)
            ?.replace(whitespace, " ")
            ?.trim()
            ?.take(200)
            .orEmpty()
        val links = anchorRegex.findAll(html).count()
        val mangaLinks = hrefRegex.findAll(html).count { match ->
            mangaPathRegex.containsMatchIn(match.groupValues[1])
        }
        val cards = cardRegex.findAll(html).count()
        val images = imageRegex.findAll(html).count()
        val cardSignal = mangaLinks >= 3 || (cards >= 3 && images >= 1)
        return HtmlHints(links, mangaLinks, cards, images, title, cardSignal)
    }

    /**
     * Challenge sayfası belirteçleri. `challenge-platform` script'i normal CF
     * sayfalarına da eklenebildiği için tek başına sayılmaz; başlık/içerik
     * belirteçleri ve `cf-mitigated` başlığı kullanılır.
     */
    fun cfMarkers(headers: Map<String, String>, html: String): CfMarkers {
        val lowerHeaders = headers.entries.associate { it.key.lowercase(Locale.ROOT) to it.value }
        val mitigated = lowerHeaders["cf-mitigated"]?.takeIf { it.isNotBlank() }
        val server = lowerHeaders["server"]?.takeIf { it.isNotBlank() }
        val cfRay = lowerHeaders.containsKey("cf-ray")
        val body = html.take(256_000).lowercase(Locale.ROOT)
        val title = titleRegex.find(html)?.groupValues?.getOrNull(1)
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        val titleChallenge = listOf(
            "just a moment",
            "attention required",
            "checking your browser",
        ).any { title.contains(it) }
        val strong = titleChallenge ||
            body.contains("window._cf_chl_opt") ||
            body.contains("cf-chl-") ||
            body.contains("challenge-running") ||
            body.contains("challenge-stage") ||
            body.contains("checking your browser before accessing") ||
            body.contains("enable javascript and cookies to continue")
        val block = body.contains("sorry, you have been blocked") ||
            body.contains("attention required! | cloudflare") ||
            body.contains("error 1020")
        val mitigatedChallenge = mitigated?.contains("challenge", ignoreCase = true) == true
        return CfMarkers(
            mitigated = mitigated,
            server = server,
            cfRay = cfRay,
            challenge = strong || mitigatedChallenge,
            blockPage = block || mitigatedChallenge,
        )
    }
}
