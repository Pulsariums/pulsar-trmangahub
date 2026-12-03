package tr.pulsar.v3.harness

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Paradox fixture korpusunu (v3/harness/fixtures/paradox) okuyup senaryoları
 * ağsız koşturan replay katmanı. Eşleşmeyen istek canlıya sızmaz:
 * FixtureAbsent -> ERROR kind=ENV (HARNESS-JVM §4).
 */
class FixtureEntry(
    val path: String,
    val sourceUrl: String?,
    val bytes: Long,
    val sha256: String?,
)

class FixtureCorpus(val root: Path) {

    private val entries = linkedMapOf<String, FixtureEntry>()
    val declaredSource: String?

    init {
        val manifestPath = root.resolve("manifest.json")
        if (!Files.exists(manifestPath)) {
            throw FixtureAbsent("fixture manifest yok: $manifestPath")
        }
        val rootMap = jsonMap(MiniJson.parse(Files.readString(manifestPath, Charsets.UTF_8)))
        declaredSource = jsonStr(rootMap["source"])
        for (raw in jsonList(rootMap["files"])) {
            val m = jsonMap(raw)
            val path = jsonStr(m["path"]) ?: continue
            entries[path] = FixtureEntry(
                path = path,
                sourceUrl = jsonStr(m["source_url"]),
                bytes = jsonLong(m["bytes"]) ?: 0L,
                sha256 = jsonStr(m["sha256"]),
            )
        }
    }

    fun entry(name: String): FixtureEntry = entries[name] ?: throw FixtureAbsent("fixture yok: $name")

    fun text(name: String): String = Files.readString(root.resolve(entry(name).path), Charsets.UTF_8)

    fun bytes(name: String): ByteArray = Files.readAllBytes(root.resolve(entry(name).path))

    fun size(name: String): Long = Files.size(root.resolve(entry(name).path))
}

/**
 * Fixture'lardan beslenen motor portu. Yalnız korpusta kanıtlanmış dosyaları
 * döner; olmayan uç FixtureAbsent fırlatır (uydurma yanıt yok).
 */
class FixtureEngine(
    private val corpus: FixtureCorpus,
    private val baseUrl: String,
) : HarnessEnginePort {

    override val http = mutableListOf<HttpRecord>()

    private val detailSlug = "infinite-evolution-starting-from-zero"

    override fun list(kind: ListKind, page: Int): ListPage {
        if (kind != ListKind.POPULAR) throw FixtureAbsent("güncel liste fixture yok")
        if (page != 1 && page != 2) throw FixtureAbsent("liste sayfası fixture yok: $page")
        val file = if (page == 1) "listing-manga-ranking.html" else "listing-page2.html"
        val html = corpus.text(file)
        recordHttp(file, "text/html; charset=UTF-8")
        val next = if (page == 1) 2 else 3
        return ListPage(parseCards(html), next)
    }

    override fun search(query: String, page: Int, filters: Map<String, Set<String>>): SearchPage {
        if (filters.isNotEmpty()) throw FixtureAbsent("filtreli arama fixture yok")
        if (page != 1) throw FixtureAbsent("arama sayfası fixture yok: $page")
        val file = "search-one.json"
        val arr = jsonList(MiniJson.parse(corpus.text(file)))
        recordHttp(file, "application/json")
        val items = arr.map { raw ->
            val m = jsonMap(raw)
            SearchItem(
                title = jsonStr(m["title"]),
                url = jsonStr(m["url"]),
                postType = jsonStr(m["post_type"]),
                coverUrl = jsonStr(m["thumb"]),
            )
        }
        return SearchPage(items)
    }

    override fun filters(): List<FilterGroupLite> = throw FixtureAbsent("filtre şeması fixture yok")

    override fun details(url: String): Details {
        if (!url.contains(detailSlug)) throw FixtureAbsent("detay fixture yok: $url")
        val file = "detail-infinite-evolution.html"
        val html = corpus.text(file)
        recordHttp(file, "text/html; charset=UTF-8")
        val title = firstMatch(html, OG_TITLE_PROPERTY_FIRST)
            ?: firstMatch(html, OG_TITLE_CONTENT_FIRST)
            ?: firstMatch(html, H1)
            ?: firstMatch(html, TITLE)
        val cover = firstMatch(html, OG_IMAGE_PROPERTY_FIRST)
            ?: firstMatch(html, OG_IMAGE_CONTENT_FIRST)
        val nativeId = Regex("postid-(\\d+)").find(html)?.groupValues?.getOrNull(1)
        return Details(
            url = url,
            title = title?.let { unescapeHtml(stripTags(it)).trim() },
            coverUrl = cover?.let { unescapeHtml(it).trim() },
            nativeId = nativeId,
        )
    }

    override fun chapters(mangaId: String, page: Int): ChaptersPage {
        if (mangaId != "2469" || page != 1) {
            throw FixtureAbsent("bölüm fixture yok: manga=$mangaId page=$page")
        }
        val file = "chapters-2469-p1.json"
        val root = jsonMap(MiniJson.parse(corpus.text(file)))
        recordHttp(file, "application/json")
        val current = jsonInt(root["current_page"])
        val total = jsonInt(root["total_pages"])
        val items = jsonList(root["items"]).map { raw ->
            val m = jsonMap(raw)
            val slug = jsonStr(m["slug"]) ?: ""
            val lockType = jsonStr(m["lock_type"]) ?: "none"
            val purchased = jsonBool(m["is_purchased"]) == true
            ChapterItem(
                url = "$baseUrl/seri/$detailSlug/$slug/",
                name = slug,
                number = jsonDouble(m["number"]),
                locked = lockType != "none" && !purchased,
            )
        }
        val next = if (current != null && total != null && current < total) current + 1 else null
        return ChaptersPage(items, next, total, current)
    }

    override fun pages(chapterUrl: String): List<PageItem> {
        if (!chapterUrl.contains("/bolum-2/")) {
            throw FixtureAbsent("okuyucu fixture yok: $chapterUrl")
        }
        val file = "pages-bolum-2.json"
        val arr = jsonList(MiniJson.parse(corpus.text(file)))
        recordHttp(file, "application/json")
        return arr.mapIndexed { index, raw ->
            PageItem(index, jsonStr(raw) ?: throw FixtureAbsent("sayfa URL'i yok: $index"))
        }
    }

    override fun image(url: String): ImagePayload {
        if (!url.endsWith("0001.webp")) throw FixtureAbsent("görsel fixture yok: $url")
        val file = "page1.webp"
        val bytes = corpus.bytes(file)
        recordHttp(file, "image/webp")
        return ImagePayload(bytes, "image/webp", url, 200)
    }

    override fun hosts(): List<String> = emptyList()

    override fun hintChapterUrl(): String? = corpus.entry("reader-bolum-2.html").sourceUrl

    private fun recordHttp(file: String, contentType: String) {
        val entry = corpus.entry(file)
        http.add(HttpRecord("GET", entry.sourceUrl ?: file, 200, corpus.size(file), 0L, contentType))
    }

    private fun parseCards(html: String): List<ListItem> {
        val parts = html.split("class=\"manga-item-grid\"")
        val collected = mutableListOf<ListItem>()
        for (index in 1 until parts.size) {
            val block = parts[index]
            val href = firstMatch(block, SERIES_LINK) ?: continue
            val cleanHref = unescapeHtml(href)
            if (cleanHref.contains("#") || cleanHref.endsWith("/seri/")) continue
            val title = firstMatch(block, COVER_ALT)?.let { unescapeHtml(it).trim() }
            val cover = firstMatch(block, DATA_SRC)?.let { unescapeHtml(it) }
                ?: firstMatch(block, ABS_SRC)?.let { unescapeHtml(it) }
            collected.add(ListItem(title, cleanHref, cover))
        }
        val seen = linkedSetOf<String>()
        val unique = mutableListOf<ListItem>()
        for (item in collected) {
            val url = item.url ?: continue
            if (seen.add(url)) unique.add(item)
        }
        return unique
    }

    companion object {
        private val SERIES_LINK = Regex("href=\"(https?://[^\"]+/seri/[^\"]+)\"")
        private val COVER_ALT = Regex("alt=\"([^\"]*?) kapak görseli\"")
        private val DATA_SRC = Regex("data-src=\"(https?://[^\"]+)\"")
        private val ABS_SRC = Regex("src=\"(https?://[^\"]+)\"")
        private val OG_TITLE_PROPERTY_FIRST =
            Regex("<meta[^>]+property=\"og:title\"[^>]+content=\"([^\"]*)\"")
        private val OG_TITLE_CONTENT_FIRST =
            Regex("<meta[^>]+content=\"([^\"]*)\"[^>]+property=\"og:title\"")
        private val OG_IMAGE_PROPERTY_FIRST =
            Regex("<meta[^>]+property=\"og:image\"[^>]+content=\"([^\"]*)\"")
        private val OG_IMAGE_CONTENT_FIRST =
            Regex("<meta[^>]+content=\"([^\"]*)\"[^>]+property=\"og:image\"")
        private val H1 = Regex("<h1[^>]*>(.*?)</h1>", RegexOption.DOT_MATCHES_ALL)
        private val TITLE = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
    }
}

private fun firstMatch(text: String, regex: Regex): String? =
    regex.find(text)?.groupValues?.getOrNull(1)

private fun stripTags(raw: String): String =
    raw.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()

private fun unescapeHtml(raw: String): String = raw
    .replace("&amp;", "&")
    .replace("&quot;", "\"")
    .replace("&#039;", "'")
    .replace("&#39;", "'")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&nbsp;", " ")
    .replace("&#8217;", "'")
    .replace("&#8211;", "-")

/**
 * Replay koşusunun girişi: korpusu açar, senaryoları sırayla koşturur,
 * evidence.json + evidence.ndjson + evidence.md + http/<id>.json yazar.
 */
object FixtureReplay {

    fun execute(
        corpusRoot: Path,
        outDir: Path,
        level: String,
        scenarioIds: List<String>,
        engineId: String,
        sourceKey: String,
        profilePath: Path?,
        runIdOverride: String?,
    ): RunEvidence {
        val corpus = FixtureCorpus(corpusRoot)
        val baseUrl = corpus.entry("listing-manga-ranking.html").sourceUrl?.let { originOf(it) }
            ?: throw FixtureAbsent("liste fixture kaynak URL'i yok")
        val profile = Profile.load(profilePath)
        val engine = FixtureEngine(corpus, baseUrl)
        val runner = ScenarioRunner(engine, baseUrl, profile, level)
        val startedAt = Instant.now().toString()
        val runId = runIdOverride ?: buildRunId(sourceKey)

        var scenarios = runner.runAll(scenarioIds)
        Files.createDirectories(outDir)
        val httpDir = outDir.resolve("http")
        Files.createDirectories(httpDir)
        scenarios = scenarios.map { scenario ->
            val body = linkedMapOf<String, Any?>(
                "scenario" to scenario.id,
                "offline" to true,
                "records" to scenario.http.map { it.toJson() },
            )
            Files.writeString(
                httpDir.resolve("${scenario.id}.json"),
                Json.write(body) + "\n",
                Charsets.UTF_8,
            )
            scenario.copy(artifacts = scenario.artifacts + "http/${scenario.id}.json")
        }

        val finishedAt = Instant.now().toString()
        val base = RunEvidence(
            runId = runId,
            startedAt = startedAt,
            finishedAt = finishedAt,
            level = level,
            engine = EngineInfo(
                id = engineId,
                version = "BULUNAMADI",
                commit = System.getenv("GIT_COMMIT") ?: "BULUNAMADI",
            ),
            source = SourceInfo(
                key = sourceKey,
                baseUrl = baseUrl,
                profile = profile.source ?: sourceKey.substringBefore("|"),
            ),
            env = EnvInfo(
                jdk = System.getProperty("java.version") ?: "BULUNAMADI",
                os = System.getProperty("os.name")?.lowercase(Locale.ROOT) ?: "BULUNAMADI",
                offline = true,
            ),
            scenarios = scenarios,
        )
        val gate = Gate.evaluate(base.verdicts(), true)
        val withGate = base.copy(gate = gate.gate, gateReasons = gate.reasons)
        val runSha = "sha256:" + Sha256.hex(canonicalPayload(withGate))
        val run = withGate.copy(runSha = runSha)
        writeAll(run, outDir)
        return run
    }

    private fun writeAll(run: RunEvidence, outDir: Path) {
        Files.writeString(
            outDir.resolve("evidence.json"),
            Json.write(run.toJson()) + "\n",
            Charsets.UTF_8,
        )
        Files.writeString(
            outDir.resolve("evidence.ndjson"),
            ndjson(run) + "\n",
            Charsets.UTF_8,
        )
        Files.writeString(
            outDir.resolve("evidence.md"),
            humanSummary(run),
            Charsets.UTF_8,
        )
    }

    private fun humanSummary(run: RunEvidence): String {
        val summary = run.summary()
        val reasons = run.gateReasons.joinToString(", ").ifEmpty { "neden yok" }
        return buildString {
            appendLine("# Harness koşusu ${run.runId}")
            appendLine()
            appendLine("- gate: ${run.gate} ($reasons)")
            appendLine("- seviye: ${run.level} | engine: ${run.engine.id} | offline: ${run.env.offline}")
            appendLine("- PASS ${summary["pass"]} · FAIL ${summary["fail"]} · SKIP ${summary["skip"]} · ERROR ${summary["error"]}")
            appendLine("- run_sha: ${run.runSha}")
            appendLine()
            for (scenario in run.scenarios) {
                val skip = scenario.skipReason?.let { " ($it)" } ?: ""
                val err = scenario.error?.let { " [${it.kind}] ${it.message}" } ?: ""
                appendLine("- ${scenario.id}: ${scenario.status}$skip$err ${scenario.durationMs}ms")
            }
        }
    }

    private fun buildRunId(sourceKey: String): String {
        val formatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        return formatter.format(Instant.now()) + "-" + sourceKey.substringBefore("|")
    }

    private fun originOf(url: String): String {
        val uri = java.net.URI.create(url)
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "${uri.scheme}://${uri.host}$port"
    }
}
