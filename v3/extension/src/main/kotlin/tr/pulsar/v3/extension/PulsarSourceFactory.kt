package tr.pulsar.v3.extension

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory

/**
 * Kotatsu katmanı yayın kapısı. 1.6.902'de test edilmeden açıldı ve tr18'de
 * 18/18 kaynak düştü; doğrulanmış PASS listesi oluşana kadar kapalıdır.
 */
private const val KOTATSU_LAYER_ENABLED = false

/**
 * V3 Mihon eklenti fabrikası.
 *
 * Kaynaklar `dataset.json` asset'inden, flavor süzgeciyle üretilir:
 *  1. `BuildConfig.PULSAR_LANG` / `PULSAR_NSFW` -> [Flavor].
 *  2. [DatasetLoader] asset'i okur, her satırı izole eder.
 *  3. Her kaynak için `technique`ten çıkan motor [EngineRegistry]'de aranır.
 *  4. Motor yoksa (ör. henüz bağlanmamış `madara`) kaynak sessizce atlanır;
 *     tek kaynak tüm fabrikayı düşürmez.
 *  5. Aynı flavor'a uyan Kotatsu-Redo parser kaynakları ([KotatsuSources])
 *     veri seti kaynaklarına EKLENİR; host dedupe yapılmaz (v2 deseni).
 *
 * Liste `by lazy`: `createSources()` ilk çağrıda kurulur, sonra aynı örnekler
 * döner. Ağ/parse işi yine de kaynak açıldığında motor çağrısıyla yapılır.
 */
class PulsarSourceFactory : SourceFactory {

    private val sources: List<Source> by lazy { buildSources() }

    override fun createSources(): List<Source> = sources

    private fun buildSources(): List<Source> {
        EngineRegistry.registerBuiltins()

        val flavor = Flavor.fromBuildConfig(BuildConfig.PULSAR_LANG, BuildConfig.PULSAR_NSFW)
        // Veri dex'e gömülüdür; host Context/asset erişimi gerekmez (V2 PulsarData deseni).
        val specs = runCatching { DatasetLoader().load(flavor) }.getOrDefault(emptyList())

        val datasetSources = specs.mapNotNull { spec ->
            runCatching {
                val engine = EngineRegistry.create(spec)
                    ?: error("motor kayıtlı değil: ${spec.engineId}")
                EngineSource(spec, engine)
            }.getOrNull()
        }

        // Kotatsu-Redo katmanı: enum 1300+ kaynağı taşır; parser'lar lazy,
        // yalnız kaynak açılınca kurulur. Enum yüklenemezse veri seti yine çalışır.
        //
        // YAYIN KAPISI: 1.6.902'de bu katman canlı test edilmeden paketlendi;
        // tr18'de 18 Kotatsu kaynağının tamamı düştü (reset/ölü alan adı/giriş
        // duvarı). DPI taşıması eklendi ama kaynak seti doğrulanana kadar kapalı.
        // Açmak için aşağıdaki sabiti true yap ve önce canlı PASS listesi üret.
        val kotatsuSources = if (KOTATSU_LAYER_ENABLED) {
            runCatching { KotatsuSources.build(flavor) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        return datasetSources + kotatsuSources
    }
}
