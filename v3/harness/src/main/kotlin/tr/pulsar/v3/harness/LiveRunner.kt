package tr.pulsar.v3.harness

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.runBlocking
import tr.pulsar.v3.core.ChapterPage as CoreChapterPage
import tr.pulsar.v3.core.ChapterRef as CoreChapterRef
import tr.pulsar.v3.core.EngineContext
import tr.pulsar.v3.core.EndpointConfig
import tr.pulsar.v3.core.FilterSchema
import tr.pulsar.v3.core.ListKind as CoreListKind
import tr.pulsar.v3.core.Locked as CoreLocked
import tr.pulsar.v3.core.MangaDetails
import tr.pulsar.v3.core.MangaPage as CoreMangaPage
import tr.pulsar.v3.core.MangaRef
import tr.pulsar.v3.core.MangaSummary
import tr.pulsar.v3.core.NetworkProfile
import tr.pulsar.v3.core.PageKey
import tr.pulsar.v3.core.PageRef
import tr.pulsar.v3.core.SearchQuery
import tr.pulsar.v3.core.SourceEngine

/** Veri seti / ortam hatası: exit 3 (HARNESS-JVM §1.2). */
class EnvironmentException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DatasetEndpoint(
    val id: String,
    val technique: String,
    val baseUrl: String,
    val mirrors: List<String>,
    val params: Map<String, String>,
    val role: String,
    val priority: Int,
)

class DatasetSource(
    val key: String,
    val name: String?,
    val endpoints: List<DatasetEndpoint>,
)

/**
 * Canlı (replay olmayan) koşu: `sources.json` satırını seçer, motoru kurar,
 * gerçek OkHttp hattıyla senaryoları koşturur ve `.work/v3/livetest/<key>/`
 * altına `evidence.json` + `report.md` yazar.
 *
 * Kanıt şeması replay ile aynıdır ([RunEvidence]); fark `env.offline=false`,
 * `env` alanı gerçek JDK/OS ve `source.base_url` veri satırından gelir.
 */
object LiveRunner {

    /** Canlı koşuda istenen senaryolar (HARNESS-JVM §3; filtre/mirror dışarıda). */
    val LIVE_SCENARIOS: List<String> = listOf(
        ScenarioIds.HOME_POPULAR,
        ScenarioIds.HOME_LATEST,
        ScenarioIds.HOME_SCROLL,
        ScenarioIds.SEARCH_QUERY,
        ScenarioIds.MANGA_COVER,
        ScenarioIds.MANGA_CHAPTERS,
        ScenarioIds.READER_PAGES,
        ScenarioIds.READER_IMAGES,
    )

    /** Çıktı dizini: `<kök>/<sanitize(source_key)>` (`|` Windows yolunda geçersiz). */
    fun outputDir(root: Path, sourceKey: String): Path = root.resolve(sanitize(sourceKey))

    fun execute(
        datasetPath: Path,
        sourceKey: String,
        outRoot: Path,
        level: String,
        scenarioIds: List<String>,
        profilePath: Path?,
        engineOverride: String? = null,
    ): RunEvidence {
        if (!Files.exists(datasetPath)) {
            throw EnvironmentException("veri seti yok: $datasetPath")
        }
        val sources = try {
            loadDataset(datasetPath)
        } catch (e: Exception) {
            throw EnvironmentException("veri seti okunamadı: ${e.message}", e)
        }
        val source = sources.firstOrNull { it.key == sourceKey }
            ?: sources.firstOrNull { it.key.equals(sourceKey, ignoreCase = true) }
            ?: throw EnvironmentException("kaynak bulunamadı: $sourceKey")

        val endpoint = selectEndpoint(source)
            ?: throw EnvironmentException("kaynakta kayıtlı motora bağlanabilen endpoint yok: $sourceKey")
        val engineId = engineOverride ?: HarnessEngineRegistry.engineIdOf(endpoint.technique)
            ?: throw EnvironmentException("bilinmeyen motor tekniği: ${endpoint.technique}")
        val params = normalizedParams(endpoint)
        val engine = HarnessEngineRegistry.create(engineId, params)
            ?: throw EnvironmentException("motor kurulamadı: $engineId")

        // DPI/DoH alanları veri satırının `params`'ından gelir (RUNTIME-DESIGN §3).
        val network = NetworkProfile(
            userAgent = System.getenv("HARNESS_UA")?.takeIf { it.isNotBlank() }
                ?: actualUserAgent(endpoint),
            cookie = System.getenv("HARNESS_COOKIE")?.takeIf { it.isNotBlank() },
            headers = linkedMapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/*;q=0.8,*/*;q=0.7"),
            tlsFragment = payloadBool(params, "tlsFragment"),
            fragmentSizes = payloadIntList(params, "fragmentSizes"),
            fragmentDelayMs = payloadInt(params, "fragmentDelay") ?: 10,
            dohUrl = params["dohUrl"]?.takeIf { it.isNotBlank() },
            referer = params["referer"]?.takeIf { it.isNotBlank() },
        )
        val records = mutableListOf<HttpRecord>()
        val http = JvmHttpBridge(engineId, network, records)
        val config = EndpointConfig(
            id = endpoint.id,
            engineId = engineId,
            baseUrl = endpoint.baseUrl,
            mirrors = endpoint.mirrors,
            params = params,
            network = network,
        )
        val ctx = EngineContext(sourceKey, config, http, http)
        val port = LiveEnginePort(engine, ctx, records)

        val profile = Profile.load(profilePath ?: defaultProfilePath(sourceKey))
        val runner = ScenarioRunner(port, endpoint.baseUrl, profile, level)
        val startedAt = Instant.now().toString()
        val outDir = outputDir(outRoot, sourceKey)
        val run = try {
            val scenarios = runner.runAll(scenarioIds)
            val base = RunEvidence(
                runId = buildRunId(sourceKey),
                startedAt = startedAt,
                finishedAt = Instant.now().toString(),
                level = level,
                engine = EngineInfo(
                    id = engineId,
                    version = engine.version.toString(),
                    commit = System.getenv("GIT_COMMIT") ?: "BULUNAMADI",
                ),
                source = SourceInfo(
                    key = sourceKey,
                    baseUrl = endpoint.baseUrl,
                    profile = profile.source ?: sourceKey.substringBefore("|"),
                ),
                env = EnvInfo(
                    jdk = System.getProperty("java.version") ?: "BULUNAMADI",
                    os = System.getProperty("os.name")?.lowercase(Locale.ROOT) ?: "BULUNAMADI",
                    offline = false,
                ),
                scenarios = scenarios,
            )
            val gate = Gate.evaluate(base.verdicts(), false)
            val withGate = base.copy(gate = gate.gate, gateReasons = gate.reasons)
            val runSha = "sha256:" + Sha256.hex(canonicalPayload(withGate))
            withGate.copy(runSha = runSha)
        } catch (e: EnvironmentException) {
            throw e
        } catch (e: Exception) {
            throw EnvironmentException("canlı koşu hatası: ${e.message}", e)
        }

        Files.createDirectories(outDir)
        Files.writeString(outDir.resolve("evidence.json"), Json.write(run.toJson()) + "\n", Charsets.UTF_8)
        Files.writeString(outDir.resolve("report.md"), report(run, source, endpoint), Charsets.UTF_8)
        return run
    }

    // ------------------------------------------------------------------ veri seti

    private fun loadDataset(path: Path): List<DatasetSource> {
        val root = jsonMap(MiniJson.parse(Files.readString(path, Charsets.UTF_8)))
        return jsonList(root["sources"]).mapNotNull { raw ->
            val source = jsonMap(raw)
            val key = jsonStr(source["source_key"]) ?: return@mapNotNull null
            val endpoints = jsonList(source["endpoints"]).mapNotNull { epRaw ->
                val ep = jsonMap(epRaw)
                val base = jsonStr(ep["base_url"]) ?: return@mapNotNull null
                DatasetEndpoint(
                    id = jsonStr(ep["id"]) ?: "endpoint:${jsonStr(ep["technique"]) ?: "?"}",
                    technique = jsonStr(ep["technique"]).orEmpty(),
                    baseUrl = base,
                    mirrors = parseMirrors(ep["mirrors"]),
                    params = jsonMap(ep["params"]).mapNotNull { (k, v) ->
                        scalarString(v)?.let { k to it }
                    }.toMap(),
                    role = jsonStr(ep["role"]) ?: "primary",
                    priority = jsonInt(ep["priority"]) ?: 100,
                )
            }
            DatasetSource(key, jsonStr(source["name"]), endpoints)
        }
    }

    private fun parseMirrors(raw: Any?): List<String> = jsonList(raw).mapNotNull { item ->
        when (item) {
            is String -> item
            else -> {
                val m = jsonMap(item)
                jsonStr(m["base_url"]) ?: jsonStr(m["url"])
            }
        }
    }

    private fun selectEndpoint(source: DatasetSource): DatasetEndpoint? =
        source.endpoints
            .filter { HarnessEngineRegistry.engineIdOf(it.technique) != null }
            .sortedWith(compareBy({ roleRank(it.role) }, { it.priority }))
            .firstOrNull()

    private fun roleRank(role: String): Int = when (role.lowercase(Locale.ROOT)) {
        "primary" -> 0
        "candidate" -> 1
        else -> 2
    }

    private fun actualUserAgent(endpoint: DatasetEndpoint): String {
        val candidate = endpoint.params["user_agent"]?.takeIf { it.isNotBlank() }
        return if (candidate != null && (candidate.contains("Mozilla") || candidate.contains("/"))) {
            candidate
        } else {
            NetworkProfile.DEFAULT_USER_AGENT
        }
    }

    /**
     * `sources.json` snake_case; motorlar camelCase ve noktalı anahtar okur.
     * Eşleme tek yerde yapılır (extension/EngineRegistry ile aynı sözleşme).
     */
    private fun normalizedParams(endpoint: DatasetEndpoint): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, value) in endpoint.params) {
            val resolved = if (value.contains("\$baseUrl")) {
                value.replace("\$baseUrl", endpoint.baseUrl.trimEnd('/'))
            } else {
                value
            }
            out[key] = resolved
        }
        for ((key, value) in endpoint.params.toList()) {
            val camel = snakeToCamel(key)
            if (camel != key) out.putIfAbsent(camel, out[key] ?: value)
        }
        fun alias(from: String, to: String) {
            out[from]?.let { out.putIfAbsent(to, it) }
        }
        alias("date_format", "dates.format")
        alias("date_locale", "dates.locale")
        alias("time_zone", "dates.zone")
        alias("manga_url_directory", "paths.manga")
        alias("genre_directory", "paths.genre")
        alias("strip_wordpress_size", "image.stripWordPressSize")
        alias("accept", "image.accept")
        alias("host_normalize_www", "http.normalizeWww")
        alias("rate_limit", "http.rateLimit")
        alias("login_path", "http.loginPaths")
        alias("login_selector", "auth.loginRequiredSelectors")
        alias("locked_selector", "chapter.lockedSelectors")
        alias("chapter_url_selector", "selectors.chapterUrl")
        alias("chapter_date_selector", "selectors.chapterDate")
        alias("chapter_list_selector", "selectors.chapterList")
        alias("page_list_selector", "selectors.pages")
        alias("status_selector", "selectors.status")
        alias("type_selector", "selectors.type")
        alias("alt_name_selector", "selectors.altName")
        alias("title_selector", "selectors.title")
        alias("thumbnail_selector", "selectors.thumbnail")
        return out
    }

    private fun payloadBool(params: Map<String, String>, key: String): Boolean =
        params[key]?.trim()?.let { it.equals("true", true) || it == "1" } ?: false

    private fun payloadInt(params: Map<String, String>, key: String): Int? =
        params[key]?.trim()?.toIntOrNull()

    /** `"1,2"` → `[1, 2]`; en fazla 4 parça, her parça 1-64 bayt (RUNTIME-DESIGN §3). */
    private fun payloadIntList(params: Map<String, String>, key: String): List<Int> {
        val raw = params[key] ?: return listOf(1, 2)
        val parsed = raw.split(',', ' ')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..64 }
            .take(4)
        return parsed.ifEmpty { listOf(1, 2) }
    }

    private fun snakeToCamel(raw: String): String {
        if (!raw.contains('_')) return raw
        val parts = raw.split('_').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return raw
        return parts.first() + parts.drop(1).joinToString("") { part ->
            part.replaceFirstChar { ch -> ch.uppercase(Locale.ROOT) }
        }
    }

    private fun scalarString(value: Any?): String? = when (value) {
        null -> null
        is String -> value
        is Boolean -> value.toString()
        is Number -> if (value is Double && value % 1.0 == 0.0) {
            value.toLong().toString()
        } else {
            value.toString()
        }
        else -> null
    }

    private fun defaultProfilePath(sourceKey: String): Path =
        Paths.get("v3", "data", "harness", "profiles", sourceKey.substringBefore("|") + ".json")

    private fun sanitize(sourceKey: String): String =
        sourceKey.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun buildRunId(sourceKey: String): String {
        val formatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        return formatter.format(Instant.now()) + "-" + sourceKey.substringBefore("|")
    }

    // ------------------------------------------------------------------ rapor

    private fun report(run: RunEvidence, source: DatasetSource, endpoint: DatasetEndpoint): String {
        val summary = run.summary()
        val reasons = run.gateReasons.joinToString(", ").ifEmpty { "yok" }
        fun metric(id: String, key: String): Any? =
            run.scenarios.firstOrNull { it.id == id }?.metrics?.get(key)
        fun status(id: String): String =
            run.scenarios.firstOrNull { it.id == id }?.status ?: "BULUNAMADI"
        val imageSample = run.scenarios.firstOrNull { it.id == ScenarioIds.READER_IMAGES }?.metrics
            ?.get("per_image") as? List<*>
        val totalHttp = run.scenarios.sumOf { it.http.size }
        return buildString {
            appendLine("# Canlı koşu ${source.key}")
            appendLine()
            appendLine("- motor: ${run.engine.id} v${run.engine.version} | taban: ${endpoint.baseUrl}")
            appendLine("- gate: ${run.gate} ($reasons)")
            appendLine("- seviye: ${run.level} | offline: ${run.env.offline} | run_sha: ${run.runSha}")
            appendLine(
                "- PASS ${summary["pass"]} · FAIL ${summary["fail"]} · " +
                    "BLOCKED ${summary["blocked"]} · SKIP ${summary["skip"]} · ERROR ${summary["error"]}",
            )
            appendLine("- popular: ${status(ScenarioIds.HOME_POPULAR)} items=${metric(ScenarioIds.HOME_POPULAR, "items")}")
            appendLine("- latest: ${status(ScenarioIds.HOME_LATEST)} items=${metric(ScenarioIds.HOME_LATEST, "items")}")
            appendLine("- scroll2: ${status(ScenarioIds.HOME_SCROLL)} items=${metric(ScenarioIds.HOME_SCROLL, "items")} new_url_ratio=${metric(ScenarioIds.HOME_SCROLL, "new_url_ratio")}")
            appendLine("- search: ${status(ScenarioIds.SEARCH_QUERY)} items=${metric(ScenarioIds.SEARCH_QUERY, "items")}")
            appendLine("- chapters: ${status(ScenarioIds.MANGA_CHAPTERS)} items=${metric(ScenarioIds.MANGA_CHAPTERS, "total_items")}")
            appendLine("- pages: ${status(ScenarioIds.READER_PAGES)} pages=${metric(ScenarioIds.READER_PAGES, "pages")}")
            appendLine("- images: ${status(ScenarioIds.READER_IMAGES)} sampled=${metric(ScenarioIds.READER_IMAGES, "sampled")}/${imageSample?.size ?: 0}")
            appendLine("- http isteği: $totalHttp | başlangıç: ${run.startedAt}")
            appendLine("- hata sınıfları: ${errorClasses(run)}")
        }
    }

    private fun errorClasses(run: RunEvidence): String {
        val classes = run.scenarios.mapNotNull { s ->
            val error = s.error ?: return@mapNotNull null
            "${s.id}=${error.kind}"
        }
        return if (classes.isEmpty()) "yok" else classes.joinToString(", ")
    }
}

/**
 * `SourceEngine` (suspend) → `HarnessEnginePort` (bloklayan) köprüsü.
 * Her çağrı yeni bir `runBlocking`; senaryolar zaten sırayla koşar.
 */
private class LiveEnginePort(
    private val engine: SourceEngine,
    private val ctx: EngineContext,
    override val http: MutableList<HttpRecord>,
) : HarnessEnginePort {

    override val offline: Boolean get() = false
    private var lastDetails: MangaDetails? = null
    private var lastChapterUrl: String? = null
    private val pageRefs = HashMap<String, PageRef>()
    private val chapterRefs = HashMap<String, CoreChapterRef>()

    override fun list(kind: ListKind, page: Int): ListPage = listOn(ctx, kind, page)

    override fun listAt(host: String, kind: ListKind, page: Int): ListPage {
        val alt = EngineContext(
            ctx.sourceKey,
            ctx.endpoint.copy(baseUrl = host),
            ctx.http,
            ctx.images,
        )
        return listOn(alt, kind, page)
    }

    private fun listOn(target: EngineContext, kind: ListKind, page: Int): ListPage = runBlocking {
        val result: CoreMangaPage = engine.list(target, kind.toCore(), PageKey.Number(page))
        ListPage(result.items.map { it.toListItem() }, nextNumber(result.next))
    }

    override fun search(
        query: String,
        page: Int,
        filters: Map<String, Set<String>>,
    ): SearchPage = runBlocking {
        val result: CoreMangaPage = engine.search(
            ctx,
            SearchQuery(query, filters),
            PageKey.Number(page),
        )
        SearchPage(
            result.items.map {
                SearchItem(it.title, it.url, postType = "manga", coverUrl = it.coverUrl)
            },
        )
    }

    override fun filters(): List<FilterGroupLite> = runBlocking {
        val schema: FilterSchema = engine.filters(ctx)
        schema.groups.map { group ->
            FilterGroupLite(
                id = group.id,
                name = group.name,
                type = group.type.name,
                options = group.options.map { FilterOptionLite(it.value, it.label) },
            )
        }
    }

    override fun details(url: String): Details = runBlocking {
        val details = engine.details(ctx, MangaRef(url))
        lastDetails = details
        Details(
            url = details.ref.url,
            title = details.title,
            coverUrl = details.coverUrl,
            nativeId = details.ref.nativeId,
        )
    }

    override fun chapters(mangaId: String, page: Int): ChaptersPage = runBlocking {
        val ref = lastDetails?.ref ?: MangaRef(mangaId)
        val result: CoreChapterPage = engine.chapters(ctx, ref, PageKey.Number(page))
        result.items.forEach { chapterRefs[it.url] = it }
        ChaptersPage(
            items = result.items.map { ChapterItem(it.url, it.name, it.number, it.locked) },
            nextPage = nextNumber(result.next),
            totalPages = result.total,
            currentPage = page,
        )
    }

    override fun pages(chapterUrl: String): List<PageItem> = runBlocking {
        val chapter = chapterRefs[chapterUrl] ?: CoreChapterRef(
            url = chapterUrl,
            name = chapterUrl,
            number = null,
            manga = lastDetails?.ref ?: MangaRef(chapterUrl),
        )
        try {
            val pages = engine.pages(ctx, chapter)
            lastChapterUrl = chapterUrl
            pages.forEach { pageRefs[it.url] = it }
            pages.map { PageItem(it.index, it.url) }
        } catch (e: CoreLocked) {
            throw ChapterLocked(chapterUrl)
        }
    }

    /**
     * Görsel isteği: `PageRef.headers` (motorun `imageRequest` çıktısı) içinde Referer
     * yoksa sayfa referer'ı, bölüm URL'si ya da detay URL'si eklenir. Referer'siz CDN
     * istekleri 403 döndüğü için (ör. afroditscans) sıra korunur.
     */
    override fun image(url: String): ImagePayload = runBlocking {
        val known = pageRefs[url]
        val page = known ?: PageRef(
            index = 0,
            url = url,
            referer = lastDetails?.ref?.url,
        )
        val base = engine.imageRequest(ctx, page)
        val explicit = base.headers.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value
        val referer = explicit
            ?: page.referer
            ?: if (known != null) {
                lastChapterUrl ?: ctx.endpoint.baseUrl
            } else {
                lastDetails?.ref?.url ?: ctx.endpoint.baseUrl
            }
        val headers = LinkedHashMap(base.headers)
        if (headers.keys.none { it.equals("Referer", ignoreCase = true) } && referer.isNotBlank()) {
            headers["Referer"] = referer
        }
        val loaded = ctx.images.load(base.copy(headers = headers))
        ImagePayload(loaded.bytes, loaded.mime, url, 200)
    }

    override fun hosts(): List<String> = ctx.endpoint.mirrors

    override fun hintChapterUrl(): String? = null

    private fun nextNumber(next: PageKey?): Int? = when (next) {
        is PageKey.Number -> next.value
        else -> null
    }
}

private fun ListKind.toCore(): CoreListKind = when (this) {
    ListKind.POPULAR -> CoreListKind.POPULAR
    ListKind.LATEST -> CoreListKind.LATEST
    ListKind.CATALOG -> CoreListKind.CATALOG
}

private fun MangaSummary.toListItem(): ListItem = ListItem(title, url, coverUrl)
