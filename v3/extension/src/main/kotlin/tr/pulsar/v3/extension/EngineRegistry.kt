package tr.pulsar.v3.extension

import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.engines.comiciviewer.ComiciViewerEngine
import tr.pulsar.v3.engines.duckscans.DuckScansEngine
import tr.pulsar.v3.engines.generichtml.GenericHtmlEngine
import tr.pulsar.v3.engines.gigaviewer.GigaViewerEngine
import tr.pulsar.v3.engines.initmanga.InitMangaConfig
import tr.pulsar.v3.engines.initmanga.InitMangaEngine
import tr.pulsar.v3.engines.madara.MadaraEngine
import tr.pulsar.v3.engines.madara.MadaraNoAjaxEngine
import tr.pulsar.v3.engines.mangareader.MangaReaderEngine
import tr.pulsar.v3.engines.mangathemesia.MangaThemesiaEngine
import tr.pulsar.v3.engines.mangatr.MangaTrEngine
import tr.pulsar.v3.engines.seitoon.SeitoonEngine
import tr.pulsar.v3.engines.okutoon.OkutoonEngine
import tr.pulsar.v3.engines.mangitto.MangittoEngine
import tr.pulsar.v3.engines.hattori.HattoriEngine
import tr.pulsar.v3.engines.hattorimanga.HattoriMangaEngine
import tr.pulsar.v3.engines.hentaiturk.HentaiTurkEngine
import tr.pulsar.v3.engines.uzaymanga.UzaymangaEngine
import tr.pulsar.v3.engines.webtoonoku.WebtoonOkuEngine
import tr.pulsar.v3.engines.zeistmanga.ZeistmangaEngine
import java.time.ZoneId

/**
 * Bir veri satırından (`SourceSpec`) motor örneği üreten fabrika.
 *
 * Motorlar durumsuzdur fakat yapılandırmaları endpoint satırına bağlıdır
 * (`popular_url_slug`, `time_zone` gibi). Bu yüzden kayıt defteri tek motor
 * örneği değil, satır başına örnek kuran bir fabrika tutar.
 */
internal fun interface EngineFactory {
    fun create(spec: SourceSpec): SourceEngine
}

/**
 * Motor kayıt defteri (ENGINE-CONTRACT.md §7.5).
 *
 * Yankıma (reflection) ve otomatik keşif yoktur; motorlar açıkça kaydedilir.
 * Gömülü motorlar [registerBuiltins] ile kaydedilir.
 *
 * Uyumluluk için [register] ve [find] hâlâ desteklenir: hazır bir motor
 * örneği kaydedilebilir, `create` onu aynen döndürür.
 */
internal object EngineRegistry {

    private val factories = LinkedHashMap<String, EngineFactory>()
    private val instances = LinkedHashMap<String, SourceEngine>()

    @Synchronized
    fun register(id: String, factory: EngineFactory) {
        factories[id] = factory
    }

    @Synchronized
    fun register(engine: SourceEngine) {
        instances[engine.id] = engine
    }

    @Synchronized
    fun registerAll(vararg engines: SourceEngine) {
        engines.forEach { register(it) }
    }

    /** Veri satırı için motor örneği kurar; kayıt yoksa `null`. */
    @Synchronized
    fun create(spec: SourceSpec): SourceEngine? =
        factories[spec.engineId]?.create(spec) ?: instances[spec.engineId]

    @Synchronized
    fun find(id: String): SourceEngine? = instances[id]

    @Synchronized
    fun ids(): Set<String> = LinkedHashSet(factories.keys + instances.keys)

    @Synchronized
    fun size(): Int = (factories.keys + instances.keys).size

    @Synchronized
    fun clear() {
        factories.clear()
        instances.clear()
    }

    /**
     * Gömülü motorları kaydeder. `PulsarSourceFactory` açılışında bir kez çağrılır.
     *
     * `madara`/`madara_noajax` iki ayrı liste yolu kullanır ([MadaraEngine],
     * [MadaraNoAjaxEngine]); diğer üç motor site parametrelerini doğrudan
     * `EngineContext`'ten okur. `mangathemesia` henüz bağlı değildir ve
     * fabrika tarafından sessizce atlanır.
     */
    @Synchronized
    fun registerBuiltins() {
        if (factories.containsKey(INITMANGA)) return
        register(INITMANGA) { spec -> InitMangaEngine(initMangaConfig(spec)) }
        register(MADARA) { MadaraEngine() }
        register(MANGATHEMESIA) { MangaThemesiaEngine() }
        register(MADARA_NOAJAX) { MadaraNoAjaxEngine() }
        register(UZAYMANGA) { UzaymangaEngine() }
        register(DUCKSCANS) { DuckScansEngine() }
        register(ZEISTMANGA) { ZeistmangaEngine() }
        register(MANGAREADER) { MangaReaderEngine() }
        register(COMICIVIEWER) { ComiciViewerEngine() }
        register(GIGAVIEWER) { GigaViewerEngine() }
        register(WEBTOONOKU) { WebtoonOkuEngine() }
        register(GENERIC_HTML) { GenericHtmlEngine() }
        register(MANGATR) { MangaTrEngine() }
        register(SEITOOON) { SeitoonEngine() }
        register(OKUTOON) { OkutoonEngine() }
        register(MANGITTO) { MangittoEngine() }
        register(HATTORI) { HattoriEngine() }
        register(HATTORIMANGA) { HattoriMangaEngine() }
        register(HENTAITURK) { HentaiTurkEngine() }
    }

    /**
     * `sources.json` endpoint `params` alanı snake_case'tir; motorlar kendi
     * anahtar adlarını okur. [EngineSource] `EndpointConfig`'i kurarken bu
     * haritayı kullanır.
     *
     * `initmanga` yapılandırması fabrikada [initMangaConfig] ile kurulduğu
     * için ham harita korunur. `madara`/`madara_noajax` `MadaraConfig.from(ctx)`
     * üzerinden camelCase ve noktalı anahtar okur; `uzaymanga` yalnız
     * `cdnUrl` parametresini tanır. `duckscans`/`zeistmanga` veri setinde
     * parametre taşımadığı için ham harita aynen geçer.
     */
    @Synchronized
    fun adaptParams(spec: SourceSpec): Map<String, String> = withCamelAliases(
        when (spec.engineId) {
            MADARA, MADARA_NOAJAX -> madaraParams(spec.params)
            UZAYMANGA -> uzaymangaParams(spec.params, spec.baseUrl)
            else -> spec.params
        },
    )

    /**
     * Harness `normalizedParams` sözleşmesi: snake_case anahtarın camelCase
     * karşılığı yoksa eklenir (`supports_latest` → `supportsLatest`,
     * `site_zone` → `siteZone`). Mevcut camel anahtar ezilmez.
     */
    private fun withCamelAliases(params: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>(params)
        for ((key, value) in params) {
            val camel = snakeToCamel(key)
            if (camel != key) out.putIfAbsent(camel, value)
        }
        return out
    }

    private fun snakeToCamel(raw: String): String {
        if (!raw.contains('_')) return raw
        val parts = raw.split('_').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return raw
        return parts.first() + parts.drop(1).joinToString("") { part ->
            part.replaceFirstChar { ch -> ch.uppercase(java.util.Locale.ROOT) }
        }
    }

    /**
     * Madara snake_case → motor anahtarı eşlemesi. Hedef anahtar açıkça
     * verilmişse (ör. veri elle düzeltilmişse) o değer korunur.
     */
    private fun madaraParams(raw: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>(raw)

        fun map(target: String, source: String) {
            if (out.containsKey(target)) return
            val value = raw[source]?.trim()?.takeIf { it.isNotEmpty() } ?: return
            out[target] = value
        }

        map("paths.manga", "manga_url_directory")
        map("paths.genre", "genre_directory")
        map("chapterMode", "chapter_mode")
        map("dates.format", "date_format")
        map("dates.locale", "date_locale")
        map("dates.zone", "time_zone")
        map("selectors.chapterList", "chapter_list_selector")
        map("selectors.chapterDate", "chapter_date_selector")
        map("selectors.chapterUrl", "chapter_url_selector")
        map("selectors.title", "title_selector")
        map("selectors.status", "status_selector")
        map("selectors.type", "type_selector")
        map("selectors.altName", "alt_name_selector")
        map("selectors.thumbnail", "thumbnail_selector")
        map("selectors.pages", "page_list_selector")
        map("selectors.genreCloud", "filter_genres_selector")
        map("chapter.lockedSelectors", "locked_selector")
        map("auth.loginRequiredSelectors", "login_selector")
        map("http.loginPaths", "login_path")
        map("list.filterNonManga", "filter_non_manga_items")
        map("image.stripWordPressSize", "strip_wordpress_size")
        map("http.normalizeWww", "host_normalize_www")
        map("image.accept", "accept")
        map("http.rateLimit", "rate_limit")

        // `chapter_date: "none"` = bölüm tarihini yok say (GhosToon).
        if (!out.containsKey("dates.ignore") &&
            raw["chapter_date"]?.trim().equals("none", ignoreCase = true) == true
        ) {
            out["dates.ignore"] = "1"
        }
        return out
    }

    /**
     * UzayManga tek site parametresi olarak `cdnUrl` okur; veri `cdn_url`
     * taşır. Değerdeki `$baseUrl` yer tutucusu kaynağın adresine çözülür
     * (Manga Kulesi: `$baseUrl/upload`).
     */
    private fun uzaymangaParams(raw: Map<String, String>, baseUrl: String): Map<String, String> {
        val out = LinkedHashMap<String, String>(raw)
        if (!out.containsKey("cdnUrl")) {
            raw["cdn_url"]?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
                out["cdnUrl"] = value.replace("\$baseUrl", baseUrl.trimEnd('/'))
            }
        }
        return out
    }

    /**
     * `sources.json` endpoint `params` alanı snake_case'tir; [InitMangaConfig]
     * camelCase bekler. Eşleme burada, tek yerde yapılır.
     */
    private fun initMangaConfig(spec: SourceSpec): InitMangaConfig {
        val defaults = InitMangaConfig()
        val params = spec.params
        val zone = param(params, "time_zone", "timeZone", "siteZone", "site_zone")
            ?.let { raw -> runCatching { ZoneId.of(raw) }.getOrNull() }
            ?: defaults.siteZone

        return defaults.copy(
            popularSlug = param(params, "popularUrlSlug", "popular_url_slug") ?: defaults.popularSlug,
            latestSlug = param(params, "latestUrlSlug", "latest_url_slug") ?: defaults.latestSlug,
            catalogSlug = param(params, "catalogSlug", "catalog_slug", "manga_url_directory")
                ?: defaults.catalogSlug,
            mangaDir = param(params, "mangaDir", "manga_dir", "manga_url_directory")
                ?: defaults.mangaDir,
            siteZone = zone,
            chapterDatePattern = param(params, "chapterDatePattern", "chapter_date_pattern")
                ?: defaults.chapterDatePattern,
            chapterPrefix = param(params, "chapterPrefix", "chapter_prefix") ?: defaults.chapterPrefix,
            chaptersPerPage = param(params, "chaptersPerPage", "chapters_per_page")
                ?.toIntOrNull() ?: defaults.chaptersPerPage,
            requestDelayMs = param(params, "requestDelayMs", "request_delay_ms")
                ?.toLongOrNull() ?: defaults.requestDelayMs,
            retryOn403 = param(params, "retryOn403", "retry_on_403")
                ?.toIntOrNull() ?: defaults.retryOn403,
            retryOn503 = param(params, "retryOn503", "retry_on_503")
                ?.toIntOrNull() ?: defaults.retryOn503,
            retryOn429 = param(params, "retryOn429", "retry_on_429")
                ?.toIntOrNull() ?: defaults.retryOn429,
            retryBackoffMs = param(params, "retryBackoffMs", "retry_backoff_ms")
                ?.toLongOrNull() ?: defaults.retryBackoffMs,
        )
    }

    private fun param(params: Map<String, String>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> params[key]?.trim()?.takeIf { it.isNotEmpty() } }

    const val INITMANGA: String = "initmanga"
    const val MADARA: String = "madara"
    const val MANGATHEMESIA: String = "mangathemesia"

    /**
     * Veri satırındaki `technique` değeri `madara_noajax`'tır (alt çizgi);
     * [MadaraNoAjaxEngine.id] ise `madara-noajax` yazar. Kayıt anahtarı veri
     * satırıdır, motor kimliği değil.
     */
    const val MADARA_NOAJAX: String = "madara_noajax"
    const val UZAYMANGA: String = "uzaymanga"
    const val DUCKSCANS: String = "duckscans"
    const val ZEISTMANGA: String = "zeistmanga"
    const val MANGAREADER: String = "mangareader"
    const val COMICIVIEWER: String = "comiciviewer"
    const val GIGAVIEWER: String = "gigaviewer"
    const val WEBTOONOKU: String = "webtoonoku"
    const val GENERIC_HTML: String = "generic-html"
    const val MANGATR: String = "mangatr"
    const val SEITOOON: String = "seitoon"
    const val OKUTOON: String = "okutoon"
    const val MANGITTO: String = "mangitto"
    const val HATTORI: String = "hattori"
    const val HATTORIMANGA: String = "hattorimanga"
    const val HENTAITURK: String = "hentaiturk"
}
