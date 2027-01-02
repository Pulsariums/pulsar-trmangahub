package tr.pulsar.v3.harness

import java.nio.file.Path

/** Audit koşusunun JSON/özet çıktısı. */
data class AuditReport(
    val startedAt: String,
    val finishedAt: String,
    val datasetPath: String,
    val indexPath: String?,
    val scope: String,
    val workers: Int,
    val timeoutMs: Long,
    val userAgent: String,
    val results: List<AuditResult>,
) {
    val gate: String
        get() = if (results.any { it.requiresVerification }) "FAIL" else "PASS"

    fun statusCounts(): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        for (status in AuditStatus.values()) out[status.name] = results.count { it.status == status }
        return out
    }

    fun reasonCounts(): Map<String, Int> {
        val out = sortedMapOf<String, Int>()
        for (result in results) {
            for (reason in result.mismatches) out[reason] = (out[reason] ?: 0) + 1
        }
        return out
    }

    private fun declaredCounts(selector: (DeclaredHealth) -> String?): Map<String, Int> {
        val out = sortedMapOf<String, Int>()
        for (result in results) {
            val declared = result.declared
            val value = if (!result.inDataset || declared == null) "missing" else selector(declared) ?: "missing"
            out[value] = (out[value] ?: 0) + 1
        }
        return out
    }

    fun summary(): Map<String, Any?> = linkedMapOf(
        "sources" to results.size,
        "in_dataset" to results.count { it.inDataset },
        "not_in_dataset" to results.count { !it.inDataset },
        "gate" to gate,
        "requires_verification" to results.count { it.requiresVerification },
        "by_status" to statusCounts(),
        "gate_reasons" to reasonCounts(),
        "declared_publish" to declaredCounts { it.publishState },
        "declared_health" to declaredCounts { it.healthState },
        "declared_evidence" to declaredCounts { it.evidenceLevel },
    )

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "schema_version" to 1,
        "tool" to "harness-audit",
        "started_at" to startedAt,
        "finished_at" to finishedAt,
        "dataset" to datasetPath,
        "index" to indexPath,
        "scope" to scope,
        "workers" to workers,
        "timeout_ms" to timeoutMs,
        "user_agent" to userAgent,
        "gate" to gate,
        "summary" to summary(),
        "results" to results.map { it.toJson() },
    )

    fun stdoutSummary(outDir: Path): String = buildString {
        appendLine("audit: ${results.size} kaynak (kapsam=$scope, worker=$workers, timeout=${timeoutMs}ms)")
        appendLine("durum: " + statusCounts().entries.joinToString(" ") { "${it.key}=${it.value}" })
        appendLine("gate: $gate (doğrulama gerekli=${results.count { it.requiresVerification }})")
        val reasons = reasonCounts()
        if (reasons.isNotEmpty()) {
            val shown = reasons.entries.take(12).joinToString(" ") { "${it.key}=${it.value}" }
            val suffix = if (reasons.size > 12) " ..." else ""
            appendLine("nedenler: $shown$suffix")
        }
        val bad = results.filter { it.status != AuditStatus.CANLI_200 }
        if (bad.isNotEmpty()) {
            appendLine("ilk hatalar:")
            for (result in bad.take(10)) {
                val detail = result.error?.category ?: result.httpStatus?.toString().orEmpty()
                appendLine("  ${result.key}\t${result.status}\t$detail")
            }
            if (bad.size > 10) appendLine("  ... +${bad.size - 10}")
        }
        append("kanıt: ${outDir.resolve("audit.json")} (özet: ${outDir.resolve("summary.md")})")
    }

    fun summaryMarkdown(): String = buildString {
        appendLine("# Kaynak denetimi")
        appendLine()
        appendLine("- başlangıç: $startedAt | bitiş: $finishedAt")
        appendLine("- veri seti: $datasetPath | index: ${indexPath ?: "yok"} | kapsam: $scope")
        appendLine("- worker: $workers | timeout: ${timeoutMs}ms")
        appendLine("- gate: $gate | doğrulama gerekli: ${results.count { it.requiresVerification }}/${results.size}")
        appendLine()
        appendLine("## Durum özeti")
        appendLine()
        appendLine("| Durum | Sayı |")
        appendLine("|---|---:|")
        for ((status, count) in statusCounts()) appendLine("| $status | $count |")
        appendLine()
        appendLine("## Kapı nedenleri")
        appendLine()
        val reasons = reasonCounts()
        if (reasons.isEmpty()) {
            appendLine("yok")
        } else {
            appendLine("| Neden | Sayı |")
            appendLine("|---|---:|")
            for ((reason, count) in reasons) appendLine("| ${md(reason)} | $count |")
        }
        appendLine()
        appendLine("## Kaynaklar (doğrulama gereken veya CANLI_200 olmayan)")
        appendLine()
        appendLine("| Durum | Kaynak | URL | HTTP | Kart/Link | Sağlık / Kanıt | Yayın | Doğrulama |")
        appendLine("|---|---|---|---:|---|---|---|---|")
        for (result in results.filter { it.requiresVerification || it.status != AuditStatus.CANLI_200 }) {
            val declared = result.declared
            val health = if (!result.inDataset) "veri setinde yok" else {
                "${declared?.healthState ?: "-"} / ${declared?.evidenceLevel ?: "-"}"
            }
            val publish = if (!result.inDataset) "-" else declared?.publishState ?: "-"
            val html = "${result.html.cards} kart / ${result.html.mangaLinks} manga link"
            appendLine(
                "| ${result.status} | ${md(result.key)} | ${md(result.url)} | ${result.httpStatus ?: "-"} | " +
                    "$html | ${md(health)} | ${md(publish)} | ${if (result.requiresVerification) "evet" else "hayır"} |",
            )
        }
        appendLine()
        appendLine("Tam sonuç: audit.json")
    }

    private fun md(raw: String): String = raw.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
}
