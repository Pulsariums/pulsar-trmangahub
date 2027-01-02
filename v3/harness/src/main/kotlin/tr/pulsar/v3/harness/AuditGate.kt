package tr.pulsar.v3.harness

/**
 * Kaynak başına yayın kapısı değerlendirmesi.
 *
 * Kural: `CANLI_200` dışındaki her durum, `test-only` yayın veya
 * `upstream-only`/`none`/eksik kanıt doğrulama gerektirir. Veri setinde
 * olmayan yayın kaynağı da (`dataset-missing`) doğrulanmamış sayılır.
 */
internal object AuditGate {

    fun reasons(target: AuditTarget, status: AuditStatus): List<String> {
        val out = LinkedHashSet<String>()
        val declared = target.declared
        if (!target.inDataset || declared == null) {
            out += "dataset-missing"
        } else {
            when (declared.publishState) {
                null -> out += "publish-missing"
                "test-only" -> out += "publish-test-only"
            }
            when (declared.evidenceLevel) {
                null -> out += "evidence-missing"
                "upstream-only" -> out += "evidence-upstream-only"
                "none" -> out += "evidence-none"
            }
            when (declared.healthState) {
                null -> out += "health-missing"
                "unknown" -> out += "health-unknown"
            }
            val live = status == AuditStatus.CANLI_200
            val declaredLive = declared.publishState == "verified"
            val declaredRuntime =
                declared.evidenceLevel == "runtime" || declared.healthState == "verified"
            if (live && declaredLive && !declaredRuntime) out += "live-unverified"
            if (!live && declaredLive && declaredRuntime) out += "verified-not-live"
            val publish = declared.publishState
            if (live && (publish == "blocked" || publish == "unpublishable")) {
                out += "live-but-$publish"
            }
        }
        if (status != AuditStatus.CANLI_200) out += "status-${status.name.lowercase()}"
        return out.toList()
    }
}
