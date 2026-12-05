package tr.pulsar.v3.extension

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * `dataset.json` içindeki tek kaynağın motora verilecek saf yapılandırması.
 *
 * Bu sınıf Mihon tipi taşımaz; Android `Context` yalnız asset okumak için
 * kullanılır. İş mantığı engine-core'dadır (ENGINE-CONTRACT.md §1).
 */
internal data class SourceSpec(
    val sourceKey: String,
    val id: Long,
    val name: String,
    val lang: String,
    val nsfw: Boolean,
    val engineId: String,
    val endpointId: String,
    val baseUrl: String,
    val mirrors: List<String>,
    val params: Map<String, String>,
    val network: Map<String, String>,
    val capabilities: Set<String>,
    /**
     * OkHttp 403/503/ağ hatası verince isteği off-screen WebView ile tekrarlar.
     * `params`/`network` içinde `webview_transport` (veya camelCase) ile açılır;
     * varsayılan kapalıdır.
     */
    val webviewTransport: Boolean = false,
)

/**
 * Flavor = (dil, nsfw) süzgeci; PACKAGING.md §1.
 *
 * [lang] `tr` ise yalnız `lang == "tr"` kaynaklar; `all` ise yalnız TR dışı
 * kaynaklar (kaynak `lang == "all"` çok dilli sayılır ve global'e girer).
 * [nsfw] eşitliktir, kapsama değil: 18+ paket SFW kaynak taşımaz.
 */
internal data class Flavor(
    val id: String,
    val lang: String,
    val nsfw: Boolean,
) {
    companion object {
        fun fromBuildConfig(lang: String, nsfw: Boolean): Flavor {
            val id = when {
                lang == "tr" && nsfw -> "tr18"
                lang == "tr" -> "tr"
                nsfw -> "global18"
                else -> "global"
            }
            return Flavor(id = id, lang = lang, nsfw = nsfw)
        }
    }
}

/**
 * Dex'e gömülü veri setini (`DatasetData`) okur ve flavor süzgecinden geçirir.
 *
 * V2 `PulsarData` deseni: veri build zamanı Kotlin sabitine gömülür; böylece
 * eklenti host Context'ine veya asset erişimine muhtaç kalmaz. Beklenen
 * sarmalayıcı DATASET-MODEL.md §3 ile aynıdır:
 * `{ "schema_version": 2, "flavors": [...], "sources": [...] }`.
 *
 * Her kaynak satırı ayrı `runCatching` ile izole edilir: tek bozuk satır tüm
 * listeyi düşürmez. Gömülü veri yoksa/parse edilemezse boş liste döner.
 */
internal class DatasetLoader {

    fun load(flavor: Flavor): List<SourceSpec> {
        val text = runCatching { readEmbedded() }.getOrNull() ?: return emptyList()

        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val rows = root.optJSONArray("sources") ?: return emptyList()

        val out = ArrayList<SourceSpec>(rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            runCatching { parseSource(row, flavor) }
                .getOrNull()
                ?.let(out::add)
        }
        return out
    }

    private fun readEmbedded(): String {
        val compressed = Base64.decode(DatasetData.B64, Base64.DEFAULT)
        return GZIPInputStream(ByteArrayInputStream(compressed))
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    }

    private fun parseSource(row: JSONObject, flavor: Flavor): SourceSpec? {
        val lang = row.optString("lang").trim().lowercase()
        if (lang.isBlank()) return null
        val nsfw = row.optBoolean("nsfw", false)

        // PACKAGING.md §1: dil ve nsfw süzgeci; `flavors` türetilmiş alansa
        // ayrıca üyelik doğrulanır (build ile runtime aynı kararı vermeli).
        if (!langMatches(lang, flavor.lang)) return null
        if (nsfw != flavor.nsfw) return null
        val derivedFlavors = row.optJSONArray("flavors")
        // `flavors` varsa üyelik zorunludur; boş dizi "hiçbir pakete girme"
        // anlamına gelir (kayıt korunur, yayına girmez).
        if (derivedFlavors != null && !derivedFlavors.hasString(flavor.id)) {
            return null
        }

        val endpoints = row.optJSONArray("endpoints") ?: return null
        if (endpoints.length() == 0) return null
        val endpoint = selectEndpoint(endpoints, row.optString("primary")) ?: return null

        // technique: "engine:initmanga" -> "initmanga"; "hook:*" bu iskelette
        // kaynak üretmez (hook'lu siteler engine-core bağlanınca ele alınacak).
        val engineId = engineIdOf(endpoint.optString("technique")) ?: return null

        val baseUrl = endpoint.optString("base_url").trim().trimEnd('/')
        if (baseUrl.isBlank()) return null

        val sourceKey = row.optString("source_key").trim()
            .ifBlank { endpoint.optString("id").trim() }
        if (sourceKey.isBlank()) return null

        val params = endpoint.optJSONObject("params").toStringMap()
        val network = endpoint.optJSONObject("network").toStringMap()
        return SourceSpec(
            sourceKey = sourceKey,
            id = stableSourceId(sourceKey),
            name = row.optString("name").trim().ifBlank { sourceKey },
            lang = lang,
            nsfw = nsfw,
            engineId = engineId,
            endpointId = endpoint.optString("id").trim(),
            baseUrl = baseUrl,
            mirrors = endpoint.optJSONArray("mirrors").toStringList(),
            params = params,
            network = network,
            capabilities = endpoint.optJSONArray("capabilities").toStringSet(),
            // `params` öncelikli, sonra `network`; anahtar snake_case/camelCase olabilir.
            webviewTransport = parseFlag(
                params["webview_transport"]
                    ?: params["webviewTransport"]
                    ?: network["webview_transport"]
                    ?: network["webviewTransport"],
            ),
        )
    }

    /** `primary` id'sini, yoksa `role == "primary"` olanı, yoksa ilk endpoint'i seçer. */
    private fun selectEndpoint(endpoints: JSONArray, primaryId: String): JSONObject? {
        val list = (0 until endpoints.length()).mapNotNull { endpoints.optJSONObject(it) }
        if (list.isEmpty()) return null
        if (primaryId.isNotBlank()) {
            list.firstOrNull { it.optString("id") == primaryId }?.let { return it }
        }
        return list.firstOrNull { it.optString("role") == "primary" } ?: list.first()
    }

    private fun langMatches(sourceLang: String, flavorLang: String): Boolean =
        if (flavorLang == "tr") sourceLang == "tr" else sourceLang != "tr"

    private fun engineIdOf(technique: String): String? {
        val value = technique.trim().lowercase()
        if (value.isBlank() || value.startsWith("hook:")) return null
        return if (value.startsWith("engine:")) {
            value.removePrefix("engine:").trim().ifBlank { null }
        } else {
            value
        }
    }

    /**
     * Mihon `Source.id` kararlı olmalı (yeniden kurulumda değişmez).
     *
     * TODO(runtime): Nihai kimlik `source_map.json` / engine-core kayıt
     * defterinden gelmeli; buradaki FNV-1a yalnız iskeletin deterministik
     * kimliğidir.
     */
    private fun stableSourceId(key: String): Long {
        var hash = -3750763034362895579L // FNV-1a 64 offset basis
        for (ch in key) {
            hash = hash xor ch.code.toLong()
            hash *= 1099511628211L // FNV prime
        }
        val positive = hash and Long.MAX_VALUE
        return if (positive == 0L) 1L else positive
    }

    private fun parseFlag(value: String?): Boolean = when (value?.trim()?.lowercase()) {
        "true", "1", "yes", "on" -> true
        else -> false
    }

    companion object {
        const val ASSET: String = "dataset.json"
    }
}

private fun JSONArray.hasString(value: String): Boolean {
    for (i in 0 until length()) {
        if (optString(i) == value) return true
    }
    return false
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { i ->
        optString(i).takeIf { it.isNotBlank() }
    }
}

private fun JSONArray?.toStringSet(): Set<String> = toStringList().toSet()

private fun JSONObject?.toStringMap(): Map<String, String> {
    if (this == null) return emptyMap()
    val out = LinkedHashMap<String, String>(length())
    val keys = keys()
    while (keys.hasNext()) {
        val key = keys.next()
        out[key] = optString(key, "")
    }
    return out
}
