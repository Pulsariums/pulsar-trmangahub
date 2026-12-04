package tr.pulsar.v3.extension

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tr.pulsar.v3.core.HttpResponse
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ImageDecodeFailure
import tr.pulsar.v3.core.ImagePipeline
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.LoadedImage
import tr.pulsar.v3.core.NetKind
import tr.pulsar.v3.core.NetworkFailure
import tr.pulsar.v3.core.PulsarHttpSource
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * `SourceSpec.network` alanının motor/runtime köprüsünde kullanılan izdüşümü.
 *
 * Veri satırındaki değerler insan-okur kısaltmalardır (`chrome-desktop`,
 * `X-Requested-With`); runtime somut başlığa burada çevirir.
 */
internal class RuntimeNetwork(
    val userAgent: String,
    val extraHeaders: Map<String, String>,
    val tlsFragment: Boolean = false,
    val fragmentSizes: List<Int> = listOf(1, 2),
    val fragmentDelayMs: Int = 10,
    val dohUrl: String? = null,
    val proxyUrl: String? = null,
    val proxy: java.net.Proxy? = null,
    val referer: String? = null,
    val http1: Boolean = false,
) {
    companion object {
        fun from(spec: SourceSpec): RuntimeNetwork {
            val raw = field(spec.network, "user_agent", "userAgent")
            val ua = when {
                raw.isEmpty() -> tr.pulsar.v3.core.NetworkProfile.DEFAULT_USER_AGENT
                raw.contains("Mozilla", ignoreCase = true) -> raw
                else -> tr.pulsar.v3.core.NetworkProfile.DEFAULT_USER_AGENT
            }
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = ua
            // `xhr_header` bir varlık işaretidir; değerin kendisi başlık adıdır.
            val xhr = field(spec.network, "xhr_header", "xhrHeader")
            if (xhr.isNotEmpty() && !xhr.equals("none", ignoreCase = true)) {
                headers[xhr] = "XMLHttpRequest"
            }
            val fragmentSizes = parseFragmentSizes(
                field(spec.network, "fragment_sizes", "fragmentSizes"),
            )
            val fragmentDelay = field(spec.network, "fragment_delay", "fragmentDelay")
                .toIntOrNull()
                ?.coerceIn(0, 100)
                ?: 10
            val dohUrl = field(spec.network, "doh_url", "dohUrl").ifBlank { null }
            val proxyUrl = field(spec.network, "proxy_url", "proxyUrl").ifBlank { null }
            val referer = field(spec.network, "referer", "refererUrl")
                .ifBlank { spec.baseUrl.trimEnd('/') + "/" }
            return RuntimeNetwork(
                userAgent = ua,
                extraHeaders = headers,
                tlsFragment = parseBool(field(spec.network, "tls_fragment", "tlsFragment")),
                fragmentSizes = fragmentSizes,
                fragmentDelayMs = fragmentDelay,
                dohUrl = dohUrl,
                proxyUrl = proxyUrl,
                proxy = parseProxy(proxyUrl),
                referer = referer,
                http1 = parseBool(field(spec.network, "http1", "http_1")),
            )
        }

        /** Veri satırı snake_case; camelCase de tolere edilir (RUNTIME-DESIGN §3). */
        private fun field(network: Map<String, String>, snake: String, camel: String): String =
            (network[snake] ?: network[camel]).orEmpty().trim()

        private fun parseBool(value: String): Boolean = when (value.lowercase()) {
            "true", "1", "yes", "on" -> true
            else -> false
        }

        /** `"1,2"` ya da `"[1,2]"`; geçersizler atlanır, hiç geçerli yoksa `[1,2]`. */
        private fun parseFragmentSizes(value: String): List<Int> {
            if (value.isEmpty()) return listOf(1, 2)
            return value.trim().removePrefix("[").removeSuffix("]")
                .split(',', ';', ' ')
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..64 }
                .take(4)
                .ifEmpty { listOf(1, 2) }
        }
    }
}

/**
 * ENGINE-CONTRACT §2.3 tek HTTP kapısı: OkHttp üzerinden `get`/`post`.
 *
 * 2xx dışı yanıtlar istisna değildir; gövde ve durum aynen döner (chapter-key
 * 403 gövdesi motorda okunur). Yalnız taşıma hataları [NetworkFailure]'a eşlenir.
 */
internal class OkHttpPulsarHttpSource(
    private val engineId: String,
    private val network: RuntimeNetwork,
    private val client: OkHttpClient = defaultClient(network),
) : PulsarHttpSource {

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        execute(
            Request.Builder()
                .url(url)
                .headers(mergeHeaders(headers).toHeaders())
                .get()
                .build(),
        )

    override suspend fun post(
        url: String,
        body: String,
        headers: Map<String, String>,
    ): HttpResponse {
        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?: "application/x-www-form-urlencoded; charset=UTF-8"
        return execute(
            Request.Builder()
                .url(url)
                .headers(mergeHeaders(headers).toHeaders())
                .post(body.toRequestBody(contentType.toMediaType()))
                .build(),
        )
    }

    private suspend fun execute(request: Request): HttpResponse = withContext(Dispatchers.IO) {
        try {
            client.newCall(request).execute().use { response ->
                HttpResponse(
                    url = response.request.url.toString(),
                    status = response.code,
                    body = response.body?.string().orEmpty(),
                    headers = response.headers.toMultimap()
                        .mapValues { (_, values) -> values.joinToString(", ") },
                )
            }
        } catch (e: IOException) {
            throw NetworkFailure(engineId, NetKind.RESET, e)
        }
    }

    private fun mergeHeaders(callHeaders: Map<String, String>): Map<String, String> =
        LinkedHashMap<String, String>(network.extraHeaders.size + callHeaders.size).apply {
            putAll(network.extraHeaders)
            putAll(callHeaders)
        }

    companion object {
        /**
         * Kaynak bazlı istemci: DPI/DoH/proxy `RuntimeNetwork`'den gelir.
         *
         * `tlsFragment` açıksa ClientHello parçalayan `SSLSocketFactory` kurulur;
         * güven yöneticisi her durumda sistem deposudur (trust-all yok).
         */
        fun defaultClient(network: RuntimeNetwork): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .dns(DohResolver(network.dohUrl).dns)
            network.proxy?.let(builder::proxy)
            if (network.tlsFragment) {
                builder.sslSocketFactory(
                    FragmentedSslSocketFactory(
                        systemSslContext().socketFactory,
                        network.fragmentSizes,
                        network.fragmentDelayMs,
                    ),
                    systemTrustManager(),
                )
            }
            if (network.http1) {
                builder.protocols(listOf(Protocol.HTTP_1_1))
            }
            return builder.build()
        }
    }
}

/**
 * Motorun gördüğü dar görsel kapısı. `initmanga` çözümü motor içinde yaptığı
 * için pratikte `decode == NONE` gelir; diğer çözüm türleri henüz bağlı değil.
 */
internal class OkHttpImagePipeline(
    private val engineId: String,
    private val network: RuntimeNetwork,
    private val client: OkHttpClient,
) : ImagePipeline {

    override suspend fun load(request: ImageRequest): LoadedImage {
        if (request.decode != ImageDecode.NONE) {
            throw ImageDecodeFailure(
                engineId,
                request.url,
                UnsupportedOperationException("decode bağlı değil: ${request.decode}"),
            )
        }
        val headers = LinkedHashMap<String, String>(network.extraHeaders)
        headers.putAll(request.headers)
        // Referer yoksa profil varsayılanı (site kökü) eklenir; motor/çağrı
        // başlığı her zaman kazanır.
        if (headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
            network.referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
        }
        val http = Request.Builder()
            .url(request.url)
            .headers(headers.toHeaders())
            .get()
            .build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(http).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw ImageDecodeFailure(
                            engineId,
                            request.url,
                            IOException("HTTP ${response.code}"),
                        )
                    }
                    LoadedImage(
                        bytes = response.body?.bytes() ?: ByteArray(0),
                        mime = response.body?.contentType()?.toString(),
                    )
                }
            } catch (e: IOException) {
                throw ImageDecodeFailure(engineId, request.url, e)
            }
        }
    }
}

/** OkHttp 4 `Request.Builder.headers(...)` harita değil [Headers] ister. */
private fun Map<String, String>.toHeaders(): Headers =
    Headers.Builder().apply { forEach { (key, value) -> add(key, value) } }.build()
