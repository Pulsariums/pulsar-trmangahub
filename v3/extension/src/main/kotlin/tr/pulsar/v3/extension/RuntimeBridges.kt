package tr.pulsar.v3.extension

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
) {
    companion object {
        fun from(spec: SourceSpec): RuntimeNetwork {
            val raw = spec.network["user_agent"].orEmpty().trim()
            val ua = when {
                raw.isEmpty() -> tr.pulsar.v3.core.NetworkProfile.DEFAULT_USER_AGENT
                raw.contains("Mozilla", ignoreCase = true) -> raw
                else -> tr.pulsar.v3.core.NetworkProfile.DEFAULT_USER_AGENT
            }
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = ua
            // `xhr_header` bir varlık işaretidir; değerin kendisi başlık adıdır.
            val xhr = spec.network["xhr_header"].orEmpty().trim()
            if (xhr.isNotEmpty() && !xhr.equals("none", ignoreCase = true)) {
                headers[xhr] = "XMLHttpRequest"
            }
            return RuntimeNetwork(userAgent = ua, extraHeaders = headers)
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
    private val client: OkHttpClient = defaultClient(),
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
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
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
