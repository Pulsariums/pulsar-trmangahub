package tr.pulsar.v3.extension

import tr.pulsar.v3.core.SourceEngine
import tr.pulsar.v3.engines.initmanga.InitMangaConfig
import tr.pulsar.v3.engines.initmanga.InitMangaEngine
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
 * `initmanga` [registerBuiltins] ile kaydedilir.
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
     * Yalnız `initmanga` kayıtlıdır: bu APK'nın hedefi `tr`/Paradox hattıdır.
     * `madara`, `mangathemesia`, `uzaymanga` satırları veri setinde durur ama
     * motorları bağlanana kadar fabrika tarafından sessizce atlanır.
     */
    @Synchronized
    fun registerBuiltins() {
        if (factories.containsKey(INITMANGA)) return
        register(INITMANGA) { spec -> InitMangaEngine(initMangaConfig(spec)) }
    }

    /**
     * `sources.json` endpoint `params` alanı snake_case'tir; [InitMangaConfig]
     * camelCase bekler. Eşleme burada, tek yerde yapılır.
     */
    private fun initMangaConfig(spec: SourceSpec): InitMangaConfig {
        val defaults = InitMangaConfig()
        val params = spec.params
        val zone = params["time_zone"]
            ?.takeIf { it.isNotBlank() }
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
        )
    }

    private fun param(params: Map<String, String>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> params[key]?.trim()?.takeIf { it.isNotEmpty() } }

    const val INITMANGA: String = "initmanga"
}
