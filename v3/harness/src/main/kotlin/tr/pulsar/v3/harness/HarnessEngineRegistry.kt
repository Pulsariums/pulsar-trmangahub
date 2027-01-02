package tr.pulsar.v3.harness

import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.engines.duckscans.DuckScansEngine
import tr.pulsar.v3.engines.generichtml.GenericHtmlEngine
import tr.pulsar.v3.engines.gigaviewer.GigaViewerEngine
import tr.pulsar.v3.engines.initmanga.InitMangaConfig
import tr.pulsar.v3.engines.initmanga.InitMangaEngine
import tr.pulsar.v3.engines.madara.MadaraEngine
import tr.pulsar.v3.engines.madara.MadaraNoAjaxEngine
import tr.pulsar.v3.engines.mangathemesia.MangaThemesiaEngine
import tr.pulsar.v3.engines.mangatr.MangaTrEngine
import tr.pulsar.v3.engines.okutoon.OkutoonEngine
import tr.pulsar.v3.engines.mangitto.MangittoEngine
import tr.pulsar.v3.engines.seitoon.SeitoonEngine
import tr.pulsar.v3.engines.hattori.HattoriEngine
import tr.pulsar.v3.engines.hattorimanga.HattoriMangaEngine
import tr.pulsar.v3.engines.hentaiturk.HentaiTurkEngine
import tr.pulsar.v3.engines.uzaymanga.UzaymangaEngine
import tr.pulsar.v3.engines.webtoonoku.WebtoonOkuEngine
import tr.pulsar.v3.engines.zeistmanga.ZeistmangaEngine
import java.time.ZoneId

/**
 * Canlı koşu için motor kayıt defteri (HARNESS-JVM §1.1).
 *
 * Yankıma/otomatik keşif yoktur; beş motor açıkça kaydedilir. `sources.json`
 * `technique` alanı `engine:<id>` biçimindedir; `madara_noajax` gibi alt
 * varyantlar şu an aynı `madara` motoruna bağlanmaz (ayrı sınıf).
 */
object HarnessEngineRegistry {

    /** Kayıtlı motor kimlikleri, kanıt sırasında sabit. */
    val ids: List<String> = listOf(
        "initmanga",
        "madara",
        "madara_noajax",
        "mangathemesia",
        "uzaymanga",
        "duckscans",
        "zeistmanga",
        "mangatr",
        "okutoon",
        "mangitto",
        "seitoon",
        "hattori",
        "hattorimanga",
        "hentaiturk",
        "generic-html",
        "webtoonoku",
        "gigaviewer",
    )

    /** `engine:madara` → `madara`; kayıtlı değilse `null`. */
    fun engineIdOf(technique: String?): String? {
        val raw = technique?.trim().orEmpty()
        val id = if (raw.startsWith("engine:")) raw.removePrefix("engine:") else raw
        return id.takeIf { it in ids }
    }

    /**
     * Veri satırı parametreleriyle motor örneği kurar.
     *
     * `initmanga` yapılandırmayı yapıcıdan alır; diğer motorlar site farklarını
     * `EngineContext.endpoint.params` üzerinden okur (LiveRunner normalizes eder).
     */
    fun create(engineId: String, params: Map<String, String>): SourceEngine? = when (engineId) {
        "initmanga" -> InitMangaEngine(initMangaConfig(params))
        "madara" -> MadaraEngine()
        "madara_noajax" -> MadaraNoAjaxEngine()
        "mangathemesia" -> MangaThemesiaEngine()
        "uzaymanga" -> UzaymangaEngine()
        "duckscans" -> DuckScansEngine()
        "zeistmanga" -> ZeistmangaEngine()
        "mangatr" -> MangaTrEngine()
        "okutoon" -> OkutoonEngine()
        "mangitto" -> MangittoEngine()
        "seitoon" -> SeitoonEngine()
        "hattori" -> HattoriEngine()
        "hattorimanga" -> HattoriMangaEngine()
        "hentaiturk" -> HentaiTurkEngine()
        "generic-html" -> GenericHtmlEngine()
        "webtoonoku" -> WebtoonOkuEngine()
        "gigaviewer" -> GigaViewerEngine()
        else -> null
    }

    private fun initMangaConfig(params: Map<String, String>): InitMangaConfig {
        val defaults = InitMangaConfig()
        val zoneRaw = param(params, "time_zone", "timeZone", "siteZone")
        val zone = zoneRaw
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { ZoneId.of(raw) }.getOrNull() }
            ?: defaults.siteZone
        return defaults.copy(
            popularSlug = param(params, "popular_url_slug", "popularUrlSlug", "popularSlug")
                ?: defaults.popularSlug,
            latestSlug = param(params, "latest_url_slug", "latestUrlSlug", "latestSlug")
                ?: defaults.latestSlug,
            catalogSlug = param(params, "catalog_slug", "catalogSlug", "manga_url_directory")
                ?: defaults.catalogSlug,
            mangaDir = param(params, "manga_dir", "mangaDir", "manga_url_directory")
                ?: defaults.mangaDir,
            siteZone = zone,
            chapterDatePattern = param(params, "chapter_date_pattern", "chapterDatePattern")
                ?: defaults.chapterDatePattern,
            chapterPrefix = param(params, "chapter_prefix", "chapterPrefix") ?: defaults.chapterPrefix,
            chaptersPerPage = param(params, "chapters_per_page", "chaptersPerPage")
                ?.toIntOrNull() ?: defaults.chaptersPerPage,
        )
    }

    private fun param(params: Map<String, String>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> params[key]?.trim()?.takeIf { it.isNotEmpty() } }
}
