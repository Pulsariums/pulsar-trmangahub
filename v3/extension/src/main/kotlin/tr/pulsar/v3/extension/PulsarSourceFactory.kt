package tr.pulsar.v3.extension

import android.app.Application
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * V3 Mihon eklenti fabrikası.
 *
 * Kaynaklar `dataset.json` asset'inden, flavor süzgeciyle üretilir:
 *  1. `BuildConfig.PULSAR_LANG` / `PULSAR_NSFW` -> [Flavor].
 *  2. [DatasetLoader] asset'i okur, her satırı izole eder.
 *  3. Her kaynak için `technique`ten çıkan motor [EngineRegistry]'de aranır.
 *  4. Motor yoksa (ör. henüz bağlanmamış `madara`) kaynak sessizce atlanır;
 *     tek kaynak tüm fabrikayı düşürmez.
 *
 * Liste `by lazy`: `createSources()` ilk çağrıda kurulur, sonra aynı örnekler
 * döner. Ağ/parse işi yine de kaynak açıldığında motor çağrısıyla yapılır.
 */
class PulsarSourceFactory : SourceFactory {

    private val sources: List<Source> by lazy { buildSources() }

    override fun createSources(): List<Source> = sources

    private fun buildSources(): List<Source> {
        EngineRegistry.registerBuiltins()

        val app = runCatching { Injekt.get<Application>() }.getOrNull() ?: return emptyList()

        val flavor = Flavor.fromBuildConfig(BuildConfig.PULSAR_LANG, BuildConfig.PULSAR_NSFW)
        val specs = runCatching { DatasetLoader(app).load(flavor) }.getOrDefault(emptyList())

        return specs.mapNotNull { spec ->
            runCatching {
                val engine = EngineRegistry.create(spec)
                    ?: error("motor kayıtlı değil: ${spec.engineId}")
                EngineSource(spec, engine)
            }.getOrNull()
        }
    }
}
