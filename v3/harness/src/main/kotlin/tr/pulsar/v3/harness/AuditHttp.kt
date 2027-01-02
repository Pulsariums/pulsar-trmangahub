package tr.pulsar.v3.harness

import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Audit HTTP hattı: gerçek GET, yönlendirme takibi, mobil Chrome UA,
 * 15 sn call timeout (varsayılan), sınırlı gövde okuma ve ağ hatalarını
 * denetim durumlarına eşleme. LiveRunner hattından ayrıdır; challenge/CF
 * başlıklarını ve yönlendirme zincirini doğrudan görmek için OkHttp kullanılır.
 */
internal object AuditHttp {

    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 16; SM-A356E Build/BP4A.251205.006) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.8127.92 Mobile Safari/537.36"

    private const val MAX_BODY_BYTES: Long = 512L * 1024L

    fun client(workers: Int, timeoutMs: Long): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = workers
                    maxRequestsPerHost = minOf(2, workers).coerceAtLeast(1)
                },
            )
            .build()

    fun probe(client: OkHttpClient, target: AuditTarget, timeoutMs: Long, userAgent: String): AuditResult {
        val startedNs = System.nanoTime()
        val url = normalizeUrl(target.url)
            ?: return failure(
                target,
                AuditStatus.ERROR,
                "URL",
                "InvalidUrl",
                "geçersiz veya boş base_url: ${target.url}",
                0,
            )
        val request = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8")
                .get()
                .build()
        } catch (e: Exception) {
            return failure(target, AuditStatus.ERROR, "URL", e.javaClass.simpleName, AuditErrors.message(e), elapsed(startedNs))
        }
        return try {
            client.newCall(request).execute().use { response ->
                val httpStatus = response.code
                val hops = redirectHops(response)
                val initial = initialStatus(response)
                val finalUrl = response.request.url.toString()
                val redirected = hops > 0 || httpStatus in 300..399
                val contentType = response.header("Content-Type").orEmpty()
                val charset = response.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                val peek = response.peekBody(MAX_BODY_BYTES)
                val bytes = peek.bytes()
                val text = String(bytes, charset)
                val bodyBytes = response.body?.contentLength()?.takeIf { it >= 0 } ?: bytes.size.toLong()
                val cf = HtmlHeuristics.cfMarkers(headerMap(response), text)
                val hints = HtmlHeuristics.analyze(text)
                val status = when {
                    cf.isBlocked(httpStatus) -> AuditStatus.CF_403
                    httpStatus in 400..499 -> AuditStatus.HTTP_4XX_OTHER
                    redirected -> AuditStatus.REDIRECT
                    httpStatus in 200..299 -> AuditStatus.CANLI_200
                    else -> AuditStatus.ERROR
                }
                val reasons = AuditGate.reasons(target, status)
                AuditResult(
                    key = target.key,
                    name = target.name,
                    url = target.url,
                    inIndex = target.inIndex,
                    packages = target.packages,
                    inDataset = target.inDataset,
                    datasetKey = target.datasetKey,
                    status = status,
                    httpStatus = httpStatus,
                    initialStatus = initial,
                    finalUrl = finalUrl,
                    redirected = redirected,
                    redirectHops = hops,
                    elapsedMs = elapsed(startedNs),
                    contentType = contentType.takeIf { it.isNotBlank() },
                    bodyBytes = bodyBytes,
                    title = hints.title.takeIf { it.isNotBlank() },
                    cfChallenge = cf.challenge,
                    cfMitigated = cf.mitigated,
                    cfHint = target.cfHint,
                    html = hints,
                    declared = target.declared,
                    error = if (status == AuditStatus.ERROR) {
                        AuditError("HTTP", "Http$httpStatus", "HTTP $httpStatus")
                    } else {
                        null
                    },
                    mismatches = reasons,
                    requiresVerification = reasons.isNotEmpty(),
                )
            }
        } catch (e: Exception) {
            val (status, category) = AuditErrors.classify(e)
            failure(target, status, category, AuditErrors.typeName(e), AuditErrors.message(e), elapsed(startedNs))
        }
    }

    fun failure(
        target: AuditTarget,
        status: AuditStatus,
        category: String,
        type: String,
        message: String,
        elapsedMs: Long,
    ): AuditResult {
        val reasons = AuditGate.reasons(target, status)
        return AuditResult(
            key = target.key,
            name = target.name,
            url = target.url,
            inIndex = target.inIndex,
            packages = target.packages,
            inDataset = target.inDataset,
            datasetKey = target.datasetKey,
            status = status,
            httpStatus = null,
            initialStatus = null,
            finalUrl = null,
            redirected = false,
            redirectHops = 0,
            elapsedMs = elapsedMs,
            contentType = null,
            bodyBytes = 0,
            title = null,
            cfChallenge = false,
            cfMitigated = null,
            cfHint = target.cfHint,
            html = HtmlHints(0, 0, 0, 0, "", false),
            declared = target.declared,
            error = AuditError(category, type, message),
            mismatches = reasons,
            requiresVerification = reasons.isNotEmpty(),
        )
    }

    private fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return withScheme.toHttpUrlOrNull()?.toString()
    }

    private fun redirectHops(response: Response): Int {
        var hops = 0
        var prior = response.priorResponse
        while (prior != null && hops < 20) {
            hops++
            prior = prior.priorResponse
        }
        return hops
    }

    private fun initialStatus(response: Response): Int {
        var current = response
        while (true) {
            val prior = current.priorResponse ?: return current.code
            current = prior
        }
    }

    private fun headerMap(response: Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in response.headers.names()) {
            out[name] = response.headers.values(name).joinToString(", ")
        }
        return out
    }

    private fun elapsed(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000
}
