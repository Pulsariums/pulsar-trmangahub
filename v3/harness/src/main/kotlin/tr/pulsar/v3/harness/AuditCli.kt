package tr.pulsar.v3.harness

import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * `audit --dataset <sources.json> --index <index.min.json> --out <dir>
 *        [--workers 6] [--timeout-ms 15000] [--scope published|dataset|all]
 *        [--gate] [--ua <ua>]`
 *
 * Varsayılan kapsam: index verilmişse `published` (index'teki yayın kaynakları,
 * veri seti satırı id veya host eşleşmesiyle birleştirilir); yoksa `dataset`.
 * `--gate` açıksa doğrulama gereken kaynak varsa exit 1 döner.
 */
internal object AuditCli {

    fun run(parsed: Args): Int {
        val dataset = Paths.get(parsed.value("dataset") ?: Paths.get("v3", "data", "sources.json").toString())
        if (!Files.exists(dataset)) throw EnvironmentException("veri seti yok: $dataset")

        val explicitIndex = parsed.value("index")
        val defaultIndex = Paths.get("manga", "v3", "index.min.json")
        val indexPath: java.nio.file.Path? = when {
            explicitIndex != null -> Paths.get(explicitIndex).also {
                if (!Files.exists(it)) throw EnvironmentException("index yok: $it")
            }
            Files.exists(defaultIndex) -> defaultIndex
            else -> null
        }

        val scope = parsed.value("scope") ?: if (indexPath != null) "published" else "dataset"
        if (scope !in setOf("published", "dataset", "all")) {
            throw UsageException("geçersiz --scope: $scope")
        }
        if (scope == "published" && indexPath == null) {
            throw UsageException("--scope published için --index gerekli")
        }
        val workers = parseRange(parsed.value("workers") ?: "6", "--workers", 1..32)
        val timeoutMs = parseRange(parsed.value("timeout-ms") ?: "15000", "--timeout-ms", 1000..60000).toLong()
        val userAgent = parsed.value("ua")?.takeIf { it.isNotBlank() } ?: AuditHttp.DEFAULT_UA
        val outDir = Paths.get(parsed.value("out") ?: defaultOutDir())

        val report = AuditRunner.run(dataset, indexPath, scope, workers, timeoutMs, userAgent)
        Files.createDirectories(outDir)
        Files.writeString(outDir.resolve("audit.json"), Json.write(report.toJson()) + "\n", Charsets.UTF_8)
        Files.writeString(outDir.resolve("summary.md"), report.summaryMarkdown(), Charsets.UTF_8)
        println(report.stdoutSummary(outDir))
        return if (parsed.flag("gate") && report.gate == "FAIL") 1 else 0
    }

    private fun parseRange(raw: String, name: String, range: IntRange): Int {
        val value = raw.trim().toIntOrNull() ?: throw UsageException("$name sayı olmalı: $raw")
        if (value !in range) throw UsageException("$name aralık dışı: $value (${range.first}..${range.last})")
        return value
    }

    private fun defaultOutDir(): String {
        val formatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        return Paths.get(".work", "v3", "audit", formatter.format(Instant.now())).toString()
    }
}
