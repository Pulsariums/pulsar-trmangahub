package tr.pulsar.v3.harness

/** Denetim sonuç sınıfları; JSON'da adları aynen yazılır. */
enum class AuditStatus {
    CANLI_200,
    CF_403,
    HTTP_4XX_OTHER,
    DNS_FAIL,
    TIMEOUT,
    REDIRECT,
    ERROR,
}

/** `sources.json` satırından okunan yayın/sağlık beyanı. */
data class DeclaredHealth(
    val publishState: String?,
    val publishReasons: List<String>,
    val healthState: String?,
    val evidenceLevel: String?,
    val healthReason: String?,
)

/** Tek denetlenecek kaynak: index (yayın) ve/veya veri seti satırı birleşimi. */
data class AuditTarget(
    val key: String,
    val name: String?,
    val url: String,
    val inIndex: Boolean,
    val packages: List<String>,
    val inDataset: Boolean,
    val datasetKey: String?,
    val declared: DeclaredHealth?,
    val cfHint: Boolean,
)

/** HTML sezgisi: sayfada kart/link var mı (tam parser değil, kaba gösterge). */
data class HtmlHints(
    val links: Int,
    val mangaLinks: Int,
    val cards: Int,
    val images: Int,
    val title: String,
    val cardSignal: Boolean,
)

/** Cloudflare engeli işaretleri; `challenge` gövde/başlık, `blockPage` doğrudan engel. */
data class CfMarkers(
    val mitigated: String?,
    val server: String?,
    val cfRay: Boolean,
    val challenge: Boolean,
    val blockPage: Boolean,
) {
    /**
     * CF sayfası 200 dönebilir (JS challenge / interstitial); yalnız koda bakmak yetmez.
     * 403 + cloudflare başlığı da CF engeli sayılır.
     */
    fun isBlocked(status: Int): Boolean {
        if (blockPage) return true
        if (challenge && (status == 200 || status == 403 || status == 503)) return true
        if (status == 403 && (server?.contains("cloudflare", ignoreCase = true) == true || cfRay)) return true
        return false
    }
}

data class AuditError(
    val category: String,
    val type: String,
    val message: String,
)

data class AuditResult(
    val key: String,
    val name: String?,
    val url: String,
    val inIndex: Boolean,
    val packages: List<String>,
    val inDataset: Boolean,
    val datasetKey: String?,
    val status: AuditStatus,
    val httpStatus: Int?,
    val initialStatus: Int?,
    val finalUrl: String?,
    val redirected: Boolean,
    val redirectHops: Int,
    val elapsedMs: Long,
    val contentType: String?,
    val bodyBytes: Long,
    val title: String?,
    val cfChallenge: Boolean,
    val cfMitigated: String?,
    val cfHint: Boolean,
    val html: HtmlHints,
    val declared: DeclaredHealth?,
    val error: AuditError?,
    val mismatches: List<String>,
    val requiresVerification: Boolean,
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "key" to key,
        "name" to name,
        "url" to url,
        "in_index" to inIndex,
        "packages" to packages,
        "in_dataset" to inDataset,
        "dataset_key" to datasetKey,
        "status" to status.name,
        "http_status" to httpStatus,
        "initial_status" to initialStatus,
        "final_url" to finalUrl,
        "redirected" to redirected,
        "redirect_hops" to redirectHops,
        "elapsed_ms" to elapsedMs,
        "content_type" to contentType,
        "body_bytes" to bodyBytes,
        "title" to title,
        "cf_challenge" to cfChallenge,
        "cf_mitigated" to cfMitigated,
        "cf_hint" to cfHint,
        "html" to linkedMapOf(
            "links" to html.links,
            "manga_links" to html.mangaLinks,
            "cards" to html.cards,
            "images" to html.images,
            "card_signal" to html.cardSignal,
        ),
        "declared" to declared?.let { d ->
            linkedMapOf(
                "publish_state" to d.publishState,
                "publish_reasons" to d.publishReasons,
                "health_state" to d.healthState,
                "evidence_level" to d.evidenceLevel,
                "health_reason" to d.healthReason,
            )
        },
        "mismatches" to mismatches,
        "requires_verification" to requiresVerification,
        "error" to error?.let { e ->
            linkedMapOf(
                "category" to e.category,
                "type" to e.type,
                "message" to e.message,
            )
        },
    )
}
