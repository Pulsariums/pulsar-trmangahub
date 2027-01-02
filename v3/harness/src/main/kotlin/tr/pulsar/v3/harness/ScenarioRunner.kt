package tr.pulsar.v3.harness

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import tr.pulsar.v3.core.AuthRequired as CoreAuthRequired
import tr.pulsar.v3.core.Blocked as CoreBlocked
import tr.pulsar.v3.core.ContractViolation as CoreContractViolation
import tr.pulsar.v3.core.EngineException as CoreEngineException
import tr.pulsar.v3.core.Locked as CoreLocked
import tr.pulsar.v3.core.NetKind
import tr.pulsar.v3.core.NetworkFailure as CoreNetworkFailure
import tr.pulsar.v3.core.NotFound as CoreNotFound
import tr.pulsar.v3.core.ParseFailure as CoreParseFailure
import tr.pulsar.v3.core.RateLimited as CoreRateLimited
import tr.pulsar.v3.core.Unsupported as CoreUnsupported

/**
 * Varsayılan arama sorgusu. InitManga ailesi siteleri tek harflik `term=a` sorgusuna
 * 200 + boş liste döner (site kuralı: en az 2 karakter); iki harf tüm sitelerde eşleşir.
 */
private const val DEFAULT_SEARCH_PROBE = "ab"
private const val SERIES_FALLBACK_TRIES = 5

/** HARNESS-JVM §3 senaryo kimlikleri. Sıra kanıt sırasıdır, deterministik koşar. */
object ScenarioIds {
    const val HOME_POPULAR = "home.popular"
    const val HOME_LATEST = "home.latest"
    const val HOME_SCROLL = "home.scroll"
    const val SEARCH_QUERY = "search.query"
    const val SEARCH_FILTERS = "search.filters"
    const val MANGA_COVER = "manga.cover"
    const val MANGA_CHAPTERS = "manga.chapters"
    const val READER_PAGES = "reader.pages"
    const val READER_IMAGES = "reader.images"
    const val MIRROR_FALLBACK = "mirror.fallback"

    val ALL = listOf(
        HOME_POPULAR,
        HOME_LATEST,
        HOME_SCROLL,
        SEARCH_QUERY,
        SEARCH_FILTERS,
        MANGA_COVER,
        MANGA_CHAPTERS,
        READER_PAGES,
        READER_IMAGES,
        MIRROR_FALLBACK,
    )

    /** §5.1 smoke: 1, 4, 7, 8 */
    val SMOKE = listOf(HOME_POPULAR, SEARCH_QUERY, MANGA_CHAPTERS, READER_PAGES)

    /** §3 tablosundaki senaryo timeout'ları (ms). */
    fun timeoutMs(id: String): Long = when (id) {
        HOME_POPULAR, HOME_LATEST, HOME_SCROLL -> 30_000L
        SEARCH_QUERY -> 25_000L
        SEARCH_FILTERS -> 30_000L
        MANGA_COVER -> 35_000L
        MANGA_CHAPTERS -> 45_000L
        READER_PAGES -> 50_000L
        READER_IMAGES -> 70_000L
        MIRROR_FALLBACK -> 60_000L
        else -> 30_000L
    }
}

enum class ListKind { POPULAR, LATEST, CATALOG }

// ---- harness içi DTO'lar (sözleşme tiplerinin dar karşılığı) ----

data class ListItem(val title: String?, val url: String?, val coverUrl: String?)

data class ListPage(val items: List<ListItem>, val nextPage: Int? = null)

data class SearchItem(val title: String?, val url: String?, val postType: String?, val coverUrl: String?)

data class SearchPage(val items: List<SearchItem>)

data class FilterOptionLite(val value: String, val label: String)

data class FilterGroupLite(
    val id: String,
    val name: String,
    val type: String,
    val options: List<FilterOptionLite> = emptyList(),
)

data class Details(
    val url: String,
    val title: String?,
    val coverUrl: String?,
    val nativeId: String?,
)

data class ChapterItem(
    val url: String,
    val name: String,
    val number: Double?,
    val locked: Boolean,
)

data class ChaptersPage(
    val items: List<ChapterItem>,
    val nextPage: Int? = null,
    val totalPages: Int? = null,
    val currentPage: Int? = null,
)

data class PageItem(val index: Int, val url: String)

data class ImagePayload(
    val bytes: ByteArray,
    val contentType: String?,
    val url: String,
    val status: Int = 200,
)

/**
 * Motor SPI'ının harness tarafındaki dar portu. Canlı sürümde bunu
 * HarnessEngineAdapter (SourceEngine) doldurur; replay'de FixtureEngine doldurur.
 * `http` her senaryo öncesi temizlenir, böylece kanıt sırası senaryoya aittir.
 */
interface HarnessEnginePort {
    val http: MutableList<HttpRecord>

    /** Replay `true`; canlı adaptör `false` (hata sınıfı/exit kodu ayrımı için). */
    val offline: Boolean get() = true

    fun list(kind: ListKind, page: Int): ListPage

    /** Mirror denemesi için host'a sabitlenmiş liste; canlı adaptör override eder. */
    fun listAt(host: String, kind: ListKind, page: Int): ListPage = list(kind, page)
    fun search(query: String, page: Int, filters: Map<String, Set<String>> = emptyMap()): SearchPage
    fun filters(): List<FilterGroupLite>
    fun details(url: String): Details
    fun chapters(mangaId: String, page: Int): ChaptersPage
    fun pages(chapterUrl: String): List<PageItem>
    fun image(url: String): ImagePayload

    /** Mirror senaryosu için alternatif host listesi (replay'de boş). */
    fun hosts(): List<String> = emptyList()

    /** Replay'e özgü: korpusta sayfaları bulunan bölüm URL'i. Canlıda null. */
    fun hintChapterUrl(): String? = null
}

/** Replay'de istenen kaynak/yanıt korpusta yok. Kapıda ENV olarak raporlanır. */
class FixtureAbsent(message: String) : Exception(message)

/** Senaryo yetenek yokluğundan koşulamıyor (FAIL değil, izinli SKIP). */
class CapabilityAbsent(val reason: String) : Exception(reason)

/** Kilitli bölümde sayfa listesi döndürülmesi sözleşme gereği hatadır. */
class ChapterLocked(val chapterUrl: String) : Exception("bölüm kilitli: $chapterUrl")

/**
 * Profil dosyası (HARNESS-JVM §3.1). Yoksa min_items=1; ölçüm uydurulmaz.
 */
class Profile(
    val source: String?,
    val searchProbe: String?,
    private val expectedMinItems: Map<String, Int>,
    val pageSize: Int? = null,
) {
    fun minItems(id: String): Int = expectedMinItems[id] ?: 1

    companion object {
        fun load(path: Path?): Profile {
            if (path == null || !Files.exists(path)) return Profile(null, null, emptyMap())
            return try {
                val root = jsonMap(MiniJson.parse(Files.readString(path, Charsets.UTF_8)))
                val expected = jsonMap(root["expected"])
                val mins = linkedMapOf<String, Int>()
                for ((id, raw) in expected) {
                    val min = jsonInt(jsonMap(raw)["min_items"])
                    if (min != null) mins[id] = min
                }
                Profile(
                    source = jsonStr(root["source"]),
                    searchProbe = jsonStr(root["search_probe"]),
                    expectedMinItems = mins,
                    pageSize = jsonInt(jsonMap(expected[ScenarioIds.MANGA_CHAPTERS])["page_size"]),
                )
            } catch (e: Exception) {
                Profile(null, null, emptyMap())
            }
        }
    }
}

class ScenarioRunner(
    private val port: HarnessEnginePort,
    private val baseUrl: String,
    private val profile: Profile,
    private val level: String = "normal",
) {

    private val titleThreshold: Double get() = if (level == "strict") 1.0 else 0.95
    private val uniqueThreshold: Double get() = if (level == "strict") 1.0 else 0.98
    private val scrollThreshold: Double get() = if (level == "strict") 0.70 else 0.50

    fun runAll(ids: List<String>): List<ScenarioEvidence> = ids.map { runWithTimeout(it) }

    private fun runWithTimeout(id: String): ScenarioEvidence {
        val pool = Executors.newSingleThreadExecutor()
        var future: Future<ScenarioEvidence>? = null
        try {
            val task: Callable<ScenarioEvidence> = Callable { runOne(id) }
            val submitted = pool.submit(task)
            future = submitted
            return submitted.get(ScenarioIds.timeoutMs(id), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future?.cancel(true)
            return ScenarioEvidence(
                id = id,
                status = "ERROR",
                durationMs = ScenarioIds.timeoutMs(id),
                attempts = 1,
                http = port.http.toList(),
                metrics = emptyMap(),
                assertions = emptyList(),
                error = ScenarioError("TIMEOUT", "senaryo zaman aşımı: ${ScenarioIds.timeoutMs(id)}ms"),
            )
        } catch (e: ExecutionException) {
            val cause = e.cause
            val kind = kindOf(cause)
            return ScenarioEvidence(
                id = id,
                status = if (ErrorKind.isBlocked(kind)) "BLOCKED" else "ERROR",
                durationMs = 0L,
                attempts = 1,
                http = port.http.toList(),
                metrics = emptyMap(),
                assertions = emptyList(),
                error = ScenarioError(
                    kind = kind,
                    message = cause?.message ?: "senaryo hatası",
                    stackHash = cause?.let { Sha256.hex(it.stackTraceToString()) },
                ),
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return ScenarioEvidence(
                id = id,
                status = "ERROR",
                durationMs = 0L,
                attempts = 1,
                http = port.http.toList(),
                metrics = emptyMap(),
                assertions = emptyList(),
                error = ScenarioError("TIMEOUT", "senaryo kesildi"),
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun runOne(id: String): ScenarioEvidence {
        port.http.clear()
        val startNs = System.nanoTime()
        val draft = Draft()
        try {
            when (id) {
                ScenarioIds.HOME_POPULAR -> homePopular(draft)
                ScenarioIds.HOME_LATEST -> homeLatest(draft)
                ScenarioIds.HOME_SCROLL -> homeScroll(draft)
                ScenarioIds.SEARCH_QUERY -> searchQuery(draft)
                ScenarioIds.SEARCH_FILTERS -> searchFilters(draft)
                ScenarioIds.MANGA_COVER -> mangaCover(draft)
                ScenarioIds.MANGA_CHAPTERS -> mangaChapters(draft)
                ScenarioIds.READER_PAGES -> readerPages(draft)
                ScenarioIds.READER_IMAGES -> readerImages(draft)
                ScenarioIds.MIRROR_FALLBACK -> mirrorFallback(draft)
                else -> throw IllegalArgumentException("bilinmeyen senaryo: $id")
            }
        } catch (e: CapabilityAbsent) {
            draft.skipReason = e.reason
        } catch (e: FixtureAbsent) {
            val kind = if (port.offline) "ENV" else "CONTRACT"
            return errorEvidence(id, startNs, kind, e.message ?: "fixture yok", "fixture_absent", e)
        } catch (e: Exception) {
            return errorEvidence(id, startNs, kindOf(e), e.message ?: e.javaClass.simpleName, null, e)
        }
        return ScenarioEvidence(
            id = id,
            status = draft.status(),
            durationMs = elapsedMs(startNs),
            attempts = 1,
            http = port.http.toList(),
            metrics = draft.metrics,
            assertions = draft.assertions,
            sample = draft.sample,
            skipReason = draft.skipReason,
            warnings = draft.warnings,
        )
    }

    private fun errorEvidence(
        id: String,
        startNs: Long,
        kind: String,
        message: String,
        detail: String?,
        t: Throwable?,
    ): ScenarioEvidence = ScenarioEvidence(
        id = id,
        status = if (ErrorKind.isBlocked(kind)) "BLOCKED" else "ERROR",
        durationMs = elapsedMs(startNs),
        attempts = 1,
        http = port.http.toList(),
        metrics = emptyMap(),
        assertions = emptyList(),
        error = ScenarioError(
            kind = kind,
            message = message,
            detail = detail,
            stackHash = t?.let { Sha256.hex(it.stackTraceToString()) },
        ),
    )

    // ---- senaryolar ----

    private fun homePopular(d: Draft) {
        val page = port.list(ListKind.POPULAR, 1)
        structuralList(d, page, ScenarioIds.HOME_POPULAR)
        d.sample.addAll(sampleOf(page.items))
    }

    private fun homeLatest(d: Draft) {
        val latest = port.list(ListKind.LATEST, 1)
        structuralList(d, latest, ScenarioIds.HOME_LATEST)
        val popular = port.list(ListKind.POPULAR, 1)
        val latestUrls = latest.items.mapNotNull { it.url }.toSet()
        val popularUrls = popular.items.mapNotNull { it.url }.toSet()
        val overlap = ratio(latestUrls.count { it in popularUrls }, latestUrls.size)
        d.metrics["overlap_with_popular"] = overlap
        if (overlap >= 1.0) d.warn("latest_same_as_popular")
        d.sample.addAll(sampleOf(latest.items))
    }

    private fun homeScroll(d: Draft) {
        // HARNESS-JVM §3: `latest(2)` veya `popular(2)`. Popular 2. sayfa boşsa
        // (site yalnız tek sayfa veriyorsa) latest ile aynı kontrol denenir.
        var kind = ListKind.POPULAR
        var page1 = port.list(kind, 1)
        var page2 = port.list(kind, 2)
        if (page2.items.isEmpty()) {
            val latest1 = port.list(ListKind.LATEST, 1)
            val latest2 = port.list(ListKind.LATEST, 2)
            if (latest2.items.isNotEmpty()) {
                kind = ListKind.LATEST
                page1 = latest1
                page2 = latest2
            }
        }
        val page1Urls = page1.items.mapNotNull { it.url }.toSet()
        val urls2 = page2.items.mapNotNull { it.url }
        val fresh = urls2.count { it !in page1Urls }
        val newRatio = ratio(fresh, urls2.size)
        val unique = ratio(urls2.toSet().size, urls2.size)
        d.metrics["items"] = page2.items.size
        d.metrics["page1_items"] = page1.items.size
        d.metrics["new_url_ratio"] = newRatio
        d.metrics["pagination"] = "page"
        d.metrics["list_kind"] = kind.name.lowercase()
        d.check("http.status_200", lastHttpStatus() == 200, 200, lastHttpStatus())
        d.check("scroll.page2_non_empty", page2.items.isNotEmpty(), ">0", page2.items.size)
        d.check("scroll.new_url_ratio", newRatio >= scrollThreshold, ">=${scrollThreshold}", newRatio)
        d.check("scroll.page2_differs", urls2.toSet() != page1Urls, "different", urls2.toSet().size)
        d.check("list.unique_urls", unique >= uniqueThreshold, ">=${uniqueThreshold}", unique)
        d.sample.addAll(sampleOf(page2.items))
    }

    private fun searchQuery(d: Draft) {
        val query = searchProbe()
        val page = port.search(query, 1)
        val items = page.items
        val nonManga = items.count { it.postType != "manga" }
        val titleCov = ratio(items.count { !it.title.isNullOrBlank() }, items.size)
        val absolute = ratio(items.count { isAbsolute(it.url) }, items.size)
        // Arama ucu sorguyu gerçekten süzüyor mu? Sorgu sözcüklerinden en az biri
        // başlıkta geçmeli; aksi hâlde site tüm kataloğu döndürüyor olabilir.
        val tokens = query.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
        val relevant = if (tokens.isEmpty()) items.size else items.count { item ->
            val title = item.title?.lowercase().orEmpty()
            tokens.any { title.contains(it) }
        }
        val relevance = ratio(relevant, items.size)
        d.metrics["query"] = query
        d.metrics["items"] = items.size
        d.metrics["non_manga"] = nonManga
        d.metrics["title_coverage"] = titleCov
        d.metrics["relevance"] = relevance
        val minSearchItems = profile.minItems(ScenarioIds.SEARCH_QUERY)
        d.check("http.status_200", lastHttpStatus() == 200, 200, lastHttpStatus())
        d.check("search.non_empty", items.size >= minSearchItems, ">= $minSearchItems", items.size)
        d.check("search.non_manga", nonManga == 0, 0, nonManga)
        d.check("search.relevance", items.isEmpty() || relevance >= 0.2, ">=0.2", relevance)
        d.check("item.title_non_empty", items.isEmpty() || titleCov >= titleThreshold, ">=${titleThreshold}", titleCov)
        d.check("item.url_absolute", items.isEmpty() || absolute == 1.0, "1.0", absolute)
        d.sample.addAll(
            items.take(3).map {
                linkedMapOf<String, Any?>("title" to it.title, "url" to it.url, "post_type" to it.postType)
            },
        )
    }

    /**
     * Arama testi için sabit "ab" yerine kataloğun ilk başlığından bir kelime
     * seçer. Böylece site araması çalışıyor ama "ab" eşleşmesi yok diye
     * yanlış FAIL üretilmez. Profilde `search_probe` varsa o kazanır.
     */
    private fun searchProbe(): String {
        profile.searchProbe?.takeIf { it.isNotBlank() }?.let { return it }
        for (kind in listOf(ListKind.POPULAR, ListKind.LATEST)) {
            val title = runCatching { port.list(kind, 1).items.firstOrNull()?.title }
                .getOrNull()
                ?.trim()
                .orEmpty()
            val word = title.split(Regex("\\s+"))
                .firstOrNull { it.length >= 3 && it.any(Char::isLetter) }
            if (!word.isNullOrBlank()) return word.take(24)
        }
        return DEFAULT_SEARCH_PROBE
    }

    private fun searchFilters(d: Draft) {
        val schema = port.filters()
        if (schema.isEmpty()) throw CapabilityAbsent("capability_absent")
        // İlk grup metin alanı olabilir (Madara: Yazar/Çizer/Yıl). Seçilebilir bir
        // seçeneği olan ilk grubu uygula; yoksa filtre testi anlamsızdır.
        val group = schema.firstOrNull { g -> g.options.any { it.value.isNotBlank() } }
            ?: throw CapabilityAbsent("capability_absent")
        val option = group.options.firstOrNull { it.value.isNotBlank() }
            ?: throw CapabilityAbsent("capability_absent")
        val state = mapOf(group.id to setOf(option.value))
        val query = profile.searchProbe ?: DEFAULT_SEARCH_PROBE
        val before = port.search(query, 1)
        val after = port.search(query, 1, state)
        val nonManga = after.items.count { it.postType != "manga" }
        d.metrics["filters"] = schema.size
        d.metrics["applied"] = "${group.id}=${option.value}"
        d.metrics["items_before"] = before.items.size
        d.metrics["items_after"] = after.items.size
        d.check("filters.available", schema.isNotEmpty(), ">0", schema.size)
        d.check("filters.applied", lastHttpStatus() == 200, "http_200", lastHttpStatus())
        d.check("search.non_manga", nonManga == 0, 0, nonManga)
        // Opsiyonel (yalnız canlı): boş metin + filtre yolu (`filters.mode` veri odaklı URL).
        // Replay davranışı değişmez; canlıda ilk gerçek seçenekli grup seçilir.
        if (!port.offline) {
            val liveGroup = schema.firstOrNull { g -> g.options.any { it.value.isNotBlank() } }
            val liveOption = liveGroup?.options?.firstOrNull { it.value.isNotBlank() }
            if (liveGroup != null && liveOption != null) {
                val blank = port.search("", 1, mapOf(liveGroup.id to setOf(liveOption.value)))
                d.metrics["filter_blank_group"] = liveGroup.id
                d.metrics["filter_blank_value"] = liveOption.value
                d.metrics["filter_blank_items"] = blank.items.size
                val blankNonManga = blank.items.count { it.postType != "manga" }
                d.check("filter.blank_http_200", lastHttpStatus() == 200, 200, lastHttpStatus())
                d.check("filter.blank_non_empty", blank.items.isNotEmpty(), ">0", blank.items.size)
                d.check("filter.blank_non_manga", blankNonManga == 0, 0, blankNonManga)
            }
        }
    }

    private fun mangaCover(d: Draft) {
        val det = firstDetail()
        d.metrics["detail_url"] = det.url
        d.metrics["cover_url"] = det.coverUrl
        d.check("details.http_200", lastHttpStatus() == 200, 200, lastHttpStatus())
        d.check("details.title_non_empty", !det.title.isNullOrBlank(), "non-empty", det.title)
        d.check("cover.url_absolute", isAbsolute(det.coverUrl), "http(s)://", det.coverUrl)
        val cover = det.coverUrl
        if (cover == null) {
            d.warn("cover_url_absent")
            return
        }
        val img = try {
            port.image(cover)
        } catch (e: FixtureAbsent) {
            d.metrics["cover_probe"] = "fixture_absent"
            d.warn("cover_bytes_not_replayed")
            if (d.assertions.all { it.ok }) d.skipReason = "fixture_absent"
            return
        }
        val magic = magicOf(img.bytes)
        val contentType = img.contentType
        d.metrics["bytes"] = img.bytes.size
        d.metrics["content_type"] = contentType
        d.metrics["magic"] = magic
        d.check("cover.http_200", img.status == 200, 200, img.status)
        d.check("cover.content_type", contentType?.startsWith("image/") == true, "image/*", contentType)
        d.check("cover.bytes", img.bytes.size >= 1024, ">=1024", img.bytes.size)
        d.check("cover.magic", magic != null, "jpeg|png|webp|gif|avif", magic)
    }

    private fun mangaChapters(d: Draft) {
        val det = firstDetail()
        val nativeId = det.nativeId
        d.metrics["detail_url"] = det.url
        d.metrics["manga_id"] = nativeId
        d.check("details.native_id", nativeId != null, "present", nativeId)
        if (nativeId == null) return

        val page = port.chapters(nativeId, 1)
        val items = page.items
        val slugs = items.map { slugOf(it.url) }
        val numbers = items.mapNotNull { it.number }
        val unique = slugs.toSet().size
        val order = orderOf(numbers)
        d.metrics["pages_fetched"] = 1
        d.metrics["total_items"] = items.size
        d.metrics["unique_slugs"] = unique
        d.metrics["order"] = order
        d.metrics["locked_count"] = items.count { it.locked }
        d.metrics["total_pages"] = page.totalPages
        d.check("http.status_200", lastHttpStatus() == 200, 200, lastHttpStatus())
        d.check("chapters.non_empty", items.isNotEmpty(), ">0", items.size)
        d.check("chapters.slug_unique", items.isNotEmpty() && unique == items.size, "1.0", ratio(unique, items.size))
        d.check("chapters.order", order == "asc" || order == "desc" || order == "single", "asc|desc", order)
        d.check("chapters.number_parsed", numbers.size == items.size || (items.size == 1 && order == "single"), "all", numbers.size)
        val total = page.totalPages
        if (total != null && total > 1) d.warn("partial_fixture: pages 1/${total}")
    }

    private fun readerPages(d: Draft) {
        val probe = resolvePages(d)
        val urls = probe.pages.map { it.url }
        val unique = ratio(urls.toSet().size, urls.size)
        val absolute = ratio(urls.count { isAbsolute(it) }, urls.size)
        d.metrics["chapter_url"] = probe.chapterUrl
        d.metrics["pages"] = probe.pages.size
        d.check("http.status_200", probe.pages.isNotEmpty() && lastHttpStatus() == 200, 200, lastHttpStatus())
        d.check("pages.non_empty", probe.pages.isNotEmpty(), ">0", probe.pages.size)
        d.check("pages.unique", unique == 1.0, "1.0", unique)
        d.check("pages.index_contiguous", probe.pages.indices.all { probe.pages[it].index == it }, "0..n-1", probe.pages.size)
        d.check("pages.url_absolute", absolute == 1.0, "1.0", absolute)

        val lockedUrl = probe.lockedChapterUrl
        if (lockedUrl == null) {
            d.metrics["locked_probe"] = "absent"
            d.warn("locked_chapter_absent")
            return
        }
        val lockedPages = try {
            port.pages(lockedUrl)
        } catch (e: ChapterLocked) {
            d.metrics["locked_probe"] = "empty"
            d.check("pages.locked_empty", true, "0", 0)
            return
        } catch (e: FixtureAbsent) {
            d.metrics["locked_probe"] = "fixture_absent"
            d.warn("locked_probe_fixture_absent")
            return
        }
        d.metrics["locked_probe"] = "returned_pages"
        d.check("pages.locked_empty", lockedPages.isEmpty(), "0", lockedPages.size)
    }

    private fun readerImages(d: Draft) {
        val probe = resolvePages(d)
        val urls = probe.pages.map { it.url }
        val requested = (urls.take(3) + urls.takeLast(1)).distinct()
        val perImage = mutableListOf<Map<String, Any?>>()
        val hashes = mutableListOf<String>()
        for ((i, url) in requested.withIndex()) {
            val img = try {
                port.image(url)
            } catch (e: FixtureAbsent) {
                null
            }
            if (img == null) continue
            val magic = magicOf(img.bytes)
            val sha = Sha256.hex(img.bytes)
            hashes.add(sha)
            perImage.add(
                linkedMapOf(
                    "url" to url,
                    "bytes" to img.bytes.size,
                    "content_type" to img.contentType,
                    "magic" to magic,
                    "sha256" to sha,
                ),
            )
            d.check("image[$i].http_200", img.status == 200, 200, img.status)
            d.check("image[$i].content_type", img.contentType?.startsWith("image/") == true, "image/*", img.contentType)
            d.check("image[$i].bytes", img.bytes.size >= 1024, ">=1024", img.bytes.size)
            d.check("image[$i].magic", magic != null, "jpeg|png|webp|gif|avif", magic)
        }
        d.metrics["requested"] = requested.size
        d.metrics["sampled"] = perImage.size
        d.metrics["per_image"] = perImage
        if (perImage.isEmpty()) throw FixtureAbsent("görsel fixture yok")
        d.check("image.body_unique", hashes.toSet().size == hashes.size, "1.0", ratio(hashes.toSet().size, hashes.size))
        if (perImage.size < requested.size) d.warn("partial_fixture: images ${perImage.size}/${requested.size}")
    }

    private fun mirrorFallback(d: Draft) {
        val hosts = port.hosts()
        if (hosts.size < 2) throw FixtureAbsent("alternatif host fixture yok")
        val rows = mutableListOf<Map<String, Any?>>()
        var winner: String? = null
        for (host in hosts) {
            val started = System.nanoTime()
            val page = try {
                port.listAt(host, ListKind.POPULAR, 1)
            } catch (e: FixtureAbsent) {
                null
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            val items = page?.items?.size ?: 0
            rows.add(
                linkedMapOf(
                    "url" to host,
                    "http" to if (page != null) 200 else 0,
                    "ms" to ms,
                    "items" to items,
                ),
            )
            if (winner == null && items > 0) winner = host
        }
        d.metrics["hosts"] = rows
        d.metrics["winner"] = winner
        d.check("mirror.any_host", winner != null, ">=1", rows.count { (it["items"] as? Int ?: 0) > 0 })
    }

    // ---- yardımcılar ----

    private fun structuralList(d: Draft, page: ListPage, id: String) {
        val items = page.items
        val urls = items.mapNotNull { it.url }
        val unique = urls.toSet().size
        val titleCov = ratio(items.count { !it.title.isNullOrBlank() }, items.size)
        val coverCov = ratio(items.count { !it.coverUrl.isNullOrBlank() }, items.size)
        val absolute = ratio(items.count { isAbsolute(it.url) }, items.size)
        val uniqueRatio = ratio(unique, items.size)
        val minItems = profile.minItems(id)
        d.metrics["items"] = items.size
        d.metrics["unique_urls"] = unique
        d.metrics["title_coverage"] = titleCov
        d.metrics["cover_coverage"] = coverCov
        d.check("http.status_200", lastHttpStatus() == 200, 200, lastHttpStatus())
        d.check("list.non_empty", items.isNotEmpty(), ">0", items.size)
        d.check("list.min_items", items.size >= minItems, ">=${minItems}", items.size)
        d.check("item.title_non_empty", titleCov >= titleThreshold, ">=${titleThreshold}", titleCov)
        d.check("item.url_absolute", absolute == 1.0, "1.0", absolute)
        d.check("list.unique_urls", uniqueRatio >= uniqueThreshold, ">=${uniqueThreshold}", uniqueRatio)
        d.check("item.cover_non_empty", coverCov >= titleThreshold, ">=${titleThreshold}", coverCov)
    }

    private fun firstDetail(): Details {
        val page = port.list(ListKind.POPULAR, 1)
        if (page.items.isEmpty()) throw FixtureAbsent("liste fixture boş")
        // Kaynak başına deterministik "rastgele" kart: aynı audit tekrar edilebilir,
        // fakat hep ilk kart (tanıtım/boş seri) seçilmez. Detay 404 dönerse
        // (sitede ölü kart) sıradaki karta düşülür.
        val n = page.items.size
        val start = Math.floorMod(baseUrl.hashCode(), n)
        var lastError: Throwable? = null
        val tries = minOf(SERIES_FALLBACK_TRIES, n)
        for (offset in 0 until tries) {
            val url = page.items[(start + offset) % n].url ?: continue
            try {
                return port.details(url)
            } catch (e: CoreNotFound) {
                lastError = e
            } catch (e: CoreParseFailure) {
                lastError = e
            }
        }
        throw lastError ?: FixtureAbsent("seçilen kartın URL'si yok")
    }

    private fun resolvePages(d: Draft): PageProbe {
        val page = port.list(ListKind.POPULAR, 1)
        if (page.items.isEmpty()) throw FixtureAbsent("liste fixture boş")
        val n = page.items.size
        val start = Math.floorMod(baseUrl.hashCode(), n)
        val tries = minOf(SERIES_FALLBACK_TRIES, n)
        var lockedChapterUrl: String? = null
        var skippedLocked = 0
        var lockedCandidateUrl: String? = null
        var lastLocked: ChapterLocked? = null
        for (offset in 0 until tries) {
            val url = page.items[(start + offset) % n].url ?: continue
            val det = try {
                port.details(url)
            } catch (e: CoreNotFound) {
                continue
            } catch (e: CoreParseFailure) {
                continue
            }
            val chapters = try {
                port.chapters(det.nativeId ?: "", 1)
            } catch (e: FixtureAbsent) {
                if (offset == 0) d.metrics["chapters_probe"] = "fixture_absent"
                continue
            }
            if (chapters.items.isEmpty()) continue
            if (lockedChapterUrl == null) lockedChapterUrl = chapters.items.firstOrNull { it.locked }?.url
            val candidates = chapters.items.filter { !it.locked }.map { it.url }.take(10)
            if (offset == 0) {
                d.metrics["free_chapter_found"] = candidates.isNotEmpty()
                d.metrics["locked_chapter_found"] = lockedChapterUrl != null
            }
            if (candidates.isEmpty()) {
                lockedCandidateUrl = chapters.items.first().url
                continue
            }
            for (candidate in candidates) {
                try {
                    val pages = port.pages(candidate)
                    if (offset > 0) d.metrics["series_fallback"] = offset
                    return PageProbe(candidate, pages, lockedChapterUrl)
                } catch (e: ChapterLocked) {
                    skippedLocked++
                    lastLocked = e
                    lockedCandidateUrl = candidate
                    continue
                } catch (e: FixtureAbsent) {
                    if (offset == 0) d.metrics["chapter_pages_probe"] = "fixture_absent"
                    continue
                }
            }
        }
        if (skippedLocked > 0) d.metrics["locked_skipped"] = skippedLocked
        val locked = lastLocked ?: lockedCandidateUrl?.let { ChapterLocked(it) }
        if (locked != null) throw locked
        val hint = port.hintChapterUrl() ?: throw FixtureAbsent("okuyucu fixture yok")
        d.metrics["chapter_source"] = "fixture_hint"
        d.metrics["base_url"] = baseUrl
        return PageProbe(hint, port.pages(hint), lockedChapterUrl)
    }

    private fun sampleOf(items: List<ListItem>, n: Int = 3): List<Map<String, Any?>> =
        items.take(n).map { linkedMapOf<String, Any?>("title" to it.title, "url" to it.url) }

    private fun lastHttpStatus(): Int? = port.http.lastOrNull()?.status

    private fun isAbsolute(url: String?): Boolean =
        url != null && (url.startsWith("http://") || url.startsWith("https://"))

    private fun ratio(n: Int, d: Int): Double {
        if (d <= 0) return 0.0
        return kotlin.math.round(n.toDouble() / d.toDouble() * 10000.0) / 10000.0
    }

    private fun slugOf(url: String): String = url.trimEnd('/').substringAfterLast('/')

    private fun orderOf(numbers: List<Double>): String {
        if (numbers.size < 2) return "single"
        val desc = numbers.zipWithNext().all { (a, b) -> a >= b }
        val asc = numbers.zipWithNext().all { (a, b) -> a <= b }
        return when {
            desc -> "desc"
            asc -> "asc"
            else -> "mixed"
        }
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000

    private fun kindOf(t: Throwable?): String = when (t) {
        is FixtureAbsent -> if (port.offline) "ENV" else "CONTRACT"
        is ChapterLocked -> ErrorKind.BLOCKED_AUTH
        is CoreNetworkFailure -> when (t.kind) {
            NetKind.TIMEOUT -> "TIMEOUT"
            NetKind.DNS -> "NETWORK_DNS"
            NetKind.TLS -> "NETWORK_TLS"
            else -> "NETWORK"
        }
        is CoreRateLimited -> "NETWORK"
        is CoreBlocked -> ErrorKind.BLOCKED_AUTH
        is CoreAuthRequired -> ErrorKind.BLOCKED_AUTH
        is CoreParseFailure -> "PARSE"
        is CoreNotFound -> "PARSE"
        is CoreContractViolation -> "CONTRACT"
        is CoreUnsupported -> "CONTRACT"
        is CoreLocked -> ErrorKind.BLOCKED_AUTH
        is CoreEngineException -> "CONTRACT"
        is IllegalArgumentException -> "PARSE"
        is TimeoutException -> "TIMEOUT"
        is java.net.SocketTimeoutException -> "TIMEOUT"
        is java.io.IOException -> "NETWORK"
        else -> "CONTRACT"
    }

    private fun magicOf(b: ByteArray): String? {
        fun at(i: Int): Int = if (i < b.size) b[i].toInt() and 0xff else -1
        if (b.size >= 12 && at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50
        ) {
            return "WEBP"
        }
        if (b.size >= 3 && at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) return "JPEG"
        if (b.size >= 4 && at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) return "PNG"
        if (b.size >= 4 && at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38) return "GIF"
        if (b.size >= 12 && at(4) == 0x66 && at(5) == 0x74 && at(6) == 0x79 && at(7) == 0x70) {
            val brand = String(b, 8, 4, Charsets.US_ASCII)
            if (brand == "avif" || brand == "avis") return "AVIF"
        }
        return null
    }

    private class Draft {
        val metrics = linkedMapOf<String, Any?>()
        val assertions = mutableListOf<Assertion>()
        val sample = mutableListOf<Map<String, Any?>>()
        val warnings = mutableListOf<String>()
        var skipReason: String? = null

        fun check(name: String, ok: Boolean, expected: Any?, actual: Any?) {
            assertions.add(Assertion(name, ok, expected, actual))
        }

        fun warn(message: String) {
            warnings.add(message)
        }

        fun status(): String = when {
            skipReason != null -> "SKIP"
            assertions.any { !it.ok } -> "FAIL"
            else -> "PASS"
        }
    }

    private data class PageProbe(
        val chapterUrl: String,
        val pages: List<PageItem>,
        val lockedChapterUrl: String?,
    )
}
