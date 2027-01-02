package tr.pulsar.v3.harness

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/** `sources.json` ve yayın index'ini denetim hedeflerine birleştirir. */
internal object AuditInputs {

    data class DatasetInfo(
        val key: String,
        val name: String?,
        val baseUrl: String,
        val declared: DeclaredHealth,
        val cfHint: Boolean,
    )

    data class IndexEntry(
        val id: String,
        val name: String?,
        val baseUrl: String,
        val packages: List<String>,
    )
    fun loadDataset(path: Path): List<DatasetInfo> {
        val root = try {
            jsonMap(MiniJson.parse(Files.readString(path, Charsets.UTF_8)))
        } catch (e: Exception) {
            throw EnvironmentException("veri seti okunamadı: ${e.message}", e)
        }
        return jsonList(root["sources"]).mapNotNull { raw ->
            val source = jsonMap(raw)
            val key = jsonStr(source["source_key"])?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val endpoints = jsonList(source["endpoints"]).map { jsonMap(it) }
            val primaryId = jsonStr(source["primary"])
            val primary = endpoints.firstOrNull {
                jsonStr(it["id"]) == primaryId || jsonStr(it["endpoint_key"]) == primaryId
            } ?: endpoints
                .filter { jsonBool(it["retired"]) != true }
                .sortedWith(compareBy({ jsonInt(it["priority"]) ?: 100 }, { jsonStr(it["id"]) ?: "" }))
                .firstOrNull()
                ?: endpoints.firstOrNull()
            val identity = jsonMap(source["identity"])
            val baseUrl = jsonStr(primary?.get("base_url"))?.trim().orEmpty().ifBlank {
                jsonStr(identity["canonical_host"])?.let { "https://$it" }.orEmpty()
            }
            val health = jsonMap(primary?.get("health"))
            val network = jsonMap(primary?.get("network"))
            val publish = jsonMap(source["publish"])
            val cfHint = jsonBool(primary?.get("cf")) == true ||
                truthy(network["cfWebview"]) ||
                jsonStr(publish["state"]) == "cf"
            DatasetInfo(
                key = key,
                name = jsonStr(source["name"]),
                baseUrl = baseUrl,
                cfHint = cfHint,
                declared = DeclaredHealth(
                    publishState = jsonStr(publish["state"]),
                    publishReasons = jsonList(publish["reasons"]).mapNotNull { jsonStr(it) },
                    healthState = jsonStr(health["state"]),
                    evidenceLevel = jsonStr(health["evidence_level"]),
                    healthReason = jsonStr(health["reason"]),
                ),
            )
        }
    }

    /**
     * Index biçimi: paket listesi `[{name, sources:[{id,name,baseUrl,lang}]}]`.
     * Aynı id birden çok pakette görünürse tek satırda birleştirilir.
     */
    fun loadIndex(path: Path): List<IndexEntry> {
        val root = try {
            MiniJson.parse(Files.readString(path, Charsets.UTF_8))
        } catch (e: Exception) {
            throw EnvironmentException("index okunamadı: ${e.message}", e)
        }
        val merged = LinkedHashMap<String, IndexEntry>()
        for ((pkgName, pkg) in packagesOf(root)) {
            for (raw in jsonList(pkg["sources"])) {
                val source = jsonMap(raw)
                val id = jsonStr(source["id"])?.takeIf { it.isNotBlank() } ?: continue
                val baseUrl = (jsonStr(source["baseUrl"]) ?: jsonStr(source["base_url"])).orEmpty().trim()
                val name = jsonStr(source["name"])
                val previous = merged[id]
                merged[id] = if (previous == null) {
                    IndexEntry(id, name, baseUrl, listOf(pkgName))
                } else {
                    previous.copy(packages = (previous.packages + pkgName).distinct())
                }
            }
        }
        return merged.values.toList()
    }

    fun buildTargets(dataset: List<DatasetInfo>, index: List<IndexEntry>, scope: String): List<AuditTarget> {
        val datasetByKey = HashMap<String, DatasetInfo>()
        for (item in dataset) {
            datasetByKey[item.key] = item
            datasetByKey.putIfAbsent(item.key.lowercase(Locale.ROOT), item)
        }
        val datasetByHost = dataset
            .filter { it.baseUrl.isNotBlank() }
            .groupBy { hostOf(it.baseUrl) }
            .filter { it.key != null && it.value.size == 1 }
            .mapValues { it.value.first() }

        fun matchDataset(id: String, url: String): DatasetInfo? =
            datasetByKey[id] ?: datasetByKey[id.lowercase(Locale.ROOT)] ?: hostOf(url)?.let { datasetByHost[it] }

        val targets = mutableListOf<AuditTarget>()
        val matchedDatasetKeys = mutableSetOf<String>()
        if (scope != "dataset") {
            for (entry in index) {
                val ds = matchDataset(entry.id, entry.baseUrl)
                if (ds != null) matchedDatasetKeys += ds.key
                val url = entry.baseUrl.ifBlank { ds?.baseUrl.orEmpty() }
                targets += AuditTarget(
                    key = entry.id,
                    name = entry.name ?: ds?.name,
                    url = url,
                    inIndex = true,
                    packages = entry.packages,
                    inDataset = ds != null,
                    datasetKey = ds?.key,
                    declared = ds?.declared,
                    cfHint = ds?.cfHint ?: false,
                )
            }
        }
        if (scope == "dataset" || scope == "all") {
            for (ds in dataset) {
                if (scope == "all" && ds.key in matchedDatasetKeys) continue
                targets += AuditTarget(
                    key = ds.key,
                    name = ds.name,
                    url = ds.baseUrl,
                    inIndex = false,
                    packages = emptyList(),
                    inDataset = true,
                    datasetKey = ds.key,
                    declared = ds.declared,
                    cfHint = ds.cfHint,
                )
            }
        }
        return targets
    }
    fun hostOf(url: String): String? {
        val raw = url.trim()
        if (raw.isEmpty()) return null
        val withScheme = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
            raw
        } else {
            "https://$raw"
        }
        return try {
            URI(withScheme).host
                ?.lowercase(Locale.ROOT)
                ?.removePrefix("www.")
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }
    private fun packagesOf(root: Any?): List<Pair<String, Map<String, Any?>>> {
        val out = mutableListOf<Pair<String, Map<String, Any?>>>()
        when (root) {
            is List<*> -> for (item in root) {
                val pkg = jsonMap(item)
                out += (jsonStr(pkg["name"]) ?: "paket") to pkg
            }
            is Map<*, *> -> {
                val map = jsonMap(root)
                val packages = jsonList(map["packages"])
                if (packages.isNotEmpty()) {
                    for (item in packages) {
                        val pkg = jsonMap(item)
                        out += (jsonStr(pkg["name"]) ?: "paket") to pkg
                    }
                } else {
                    out += (jsonStr(map["name"]) ?: "paket") to map
                }
            }
        }
        return out
    }

    private fun truthy(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is String -> value.equals("true", ignoreCase = true) || value == "1"
        is Number -> value.toInt() != 0
        else -> false
    }
}
