package tr.pulsar.v3.extension

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tr.pulsar.v3.core.DuckReaderCodec
import tr.pulsar.v3.core.HttpResponse
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ImageDecodeFailure
import tr.pulsar.v3.core.ImagePipeline
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.LoadedImage
import tr.pulsar.v3.core.NetKind
import tr.pulsar.v3.core.NetworkFailure
import tr.pulsar.v3.core.PulsarHttpSource
import tr.pulsar.v3.core.TileScramble
import tr.pulsar.v3.engines.mangatr.MtrWasm
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Görsel decode/dönüşüm havuzu: en fazla 2 eşzamanlı bitmap işi.
 *
 * Ayrı havuz, host'un `Dispatchers.IO` havuzundan bağımsızdır; thread'ler arka
 * plan önceliğinde çalışır. Böylece PNG sıkıştırma/piksel dönüşümü UI thread'i
 * ve host'un diğer IO işleriyle eşit CPU payı için yarışmaz.
 */
private val imageDecodePool = Executors.newFixedThreadPool(2) { runnable ->
    Thread({
        // Masaüstü harness'ta android.os.Process native değil; öncelik
        // ataması başarısız olsa da decode işçisi çalışmaya devam etmeli.
        runCatching {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        }
        runnable.run()
    }, "pulsar-img-decode").apply { isDaemon = true }
}
private val imageDecodeDispatcher = imageDecodePool.asCoroutineDispatcher()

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
    /** Veri satırındaki elle verilmiş `Cookie` başlığı; WebView çerezi bunu ezer. */
    val cookie: String? = null,
    /** 403/503 CF challenge'ında off-screen WebView çözücüsünü açar. */
    val cfWebview: Boolean = false,
    /** 401/403/login duvarında görünür WebView login ekranını açar. */
    val webviewLogin: Boolean = false,
    /**
     * OkHttp 403/503 veya ağ hatası verince isteği off-screen WebView ile
     * tekrarlar (DDoS-Guard/CF JavaScript kapısı). Varsayılan kapalıdır.
     */
    val webviewTransport: Boolean = false,
) {
    /** Aynı ağ profilini yeni UA ile kopyalar; `extraHeaders` içindeki UA da güncellenir. */
    fun withUserAgent(value: String): RuntimeNetwork {
        val headers = LinkedHashMap(extraHeaders)
        headers["User-Agent"] = value
        return RuntimeNetwork(
            userAgent = value,
            extraHeaders = headers,
            tlsFragment = tlsFragment,
            fragmentSizes = fragmentSizes,
            fragmentDelayMs = fragmentDelayMs,
            dohUrl = dohUrl,
            proxyUrl = proxyUrl,
            proxy = proxy,
            referer = referer,
            http1 = http1,
            cookie = cookie,
            cfWebview = cfWebview,
            webviewLogin = webviewLogin,
            webviewTransport = webviewTransport,
        )
    }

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
                cookie = field(spec.network, "cookie", "cookie").ifBlank { null },
                // Bayraklar endpoint `params`ında ya da `network` altında olabilir;
                // ikisi de kabul edilir, varsayılan kapalıdır.
                cfWebview = flag(spec, "cf_webview", "cfWebview"),
                webviewLogin = flag(spec, "webview_login", "webviewLogin"),
                webviewTransport = spec.webviewTransport ||
                    flag(spec, "webview_transport", "webviewTransport"),
            )
        }

        /** Veri satırı snake_case; camelCase de tolere edilir (RUNTIME-DESIGN §3). */
        private fun field(network: Map<String, String>, snake: String, camel: String): String =
            (network[snake] ?: network[camel]).orEmpty().trim()

        private fun parseBool(value: String): Boolean = when (value.lowercase()) {
            "true", "1", "yes", "on" -> true
            else -> false
        }

        /** `params` öncelikli, sonra `network`; anahtar snake_case/camelCase olabilir. */
        private fun flag(spec: SourceSpec, snake: String, camel: String): Boolean {
            val raw = spec.params[snake] ?: spec.params[camel]
                ?: spec.network[snake] ?: spec.network[camel]
            return parseBool(raw.orEmpty().trim())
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
    private val cf: CfWebViewSupport? = null,
    private val transport: WebViewTransport? = null,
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
            body,
        )
    }

    override suspend fun put(
        url: String,
        body: String,
        headers: Map<String, String>,
    ): HttpResponse {
        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?: "application/json; charset=UTF-8"
        return execute(
            Request.Builder()
                .url(url)
                .headers(mergeHeaders(headers).toHeaders())
                .put(body.toRequestBody(contentType.toMediaType()))
                .build(),
            body,
        )
    }

    /**
     * Tek HTTP kapısı. Sıra:
     *
     *  1. OkHttp isteği atılır, yanıt gövdesi okunur.
     *  2. `webviewTransport` açıksa ve sonuç 403/503 ya da ağ hatasıysa istek
     *     off-screen WebView'da (GET: gezinme, POST: origin + fetch) tekrarlanır.
     *     Yalnız 2xx WebView sonucu kabul edilir; 403 hâlâ 403 ise OkHttp
     *     yanıtı korunur (motorun `Blocked` eşlemesi değişmez).
     *  3. `cf_webview` açıksa ve yanıt CF challenge ise off-screen çözücü çalışır;
     *     `cf_clearance` alındıysa aynı istek bir kez daha atılır.
     *  4. `webview_login` açıksa ve sonuç 401/403/login duvarıysa görünür login
     *     ekranı açılır; kullanıcı bitirince istek bir kez daha atılır.
     *
     * Çözücü/login başarısız olursa ilk yanıt aynen döner (sonsuz döngü yok).
     * Başlık olarak `Cookie`, OkHttp `CookieJar`ından (WebView `CookieManager`)
     * eklenir; WebView taşıması da aynı çerez deposunu kullanır.
     */
    private suspend fun execute(request: Request, body: String? = null): HttpResponse {
        val first = try {
            perform(request)
        } catch (e: NetworkFailure) {
            // WAF bağlantıyı sıfırlayabilir: WebView yolu son şans.
            tryTransport(request, body, null)?.let { return it }
            throw e
        }
        val effective = if (
            network.webviewTransport &&
            (first.status == 403 || first.status == 503 || !first.ok)
        ) {
            tryTransport(request, body, first) ?: first
        } else {
            first
        }
        // WebView UA'sı isteğin UA'sı olmalı: CF çerezi UA'ya bağlanır.
        val requestUa = request.header("User-Agent").orEmpty().ifBlank { network.userAgent }
        val afterChallenge = if (
            network.cfWebview &&
            CfDetect.isChallenge(effective.status, effective.headers, effective.body) &&
            !CfDetect.isHardBlockResponse(effective.status, effective.headers, effective.body)
        ) {
            val solvedUa = try {
                cf?.solveChallenge(request.url.toString(), requestUa)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            // Çerez çözücünün WebView UA'sına bağlı: yeniden deneme aynı UA ile.
            if (solvedUa != null) {
                val retry = if (solvedUa == requestUa) {
                    request
                } else {
                    request.newBuilder().header("User-Agent", solvedUa).build()
                }
                perform(retry)
            } else {
                effective
            }
        } else {
            effective
        }
        val loginNeeded = network.webviewLogin && (
            CfDetect.isLoginWall(afterChallenge.status, afterChallenge.headers, afterChallenge.body) ||
                CfDetect.isChallenge(afterChallenge.status, afterChallenge.headers, afterChallenge.body)
            )
        return if (loginNeeded) {
            val loggedIn = try {
                cf?.login(request.url.toString(), requestUa) == true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (loggedIn) perform(request) else afterChallenge
        } else {
            afterChallenge
        }
    }

    /**
     * WebView taşıması yalnız kaynak bayrağı açıkken denenir. Sonuç 2xx
     * değilse ya da gövde OkHttp engel gövdesiyle aynıysa `null` döner;
     * çağıran mevcut OkHttp yanıtını/hatasını korur.
     */
    private suspend fun tryTransport(
        request: Request,
        body: String?,
        fallback: HttpResponse?,
    ): HttpResponse? {
        if (!network.webviewTransport) return null
        val webView = transport ?: return null
        val headers = request.headers.toMultimap()
            .mapValues { (_, values) -> values.firstOrNull().orEmpty() }
        return try {
            val result = if (request.method.equals("POST", ignoreCase = true)) {
                webView.post(request.url.toString(), body.orEmpty(), headers)
            } else {
                webView.get(request.url.toString(), headers)
            }
            if (result != null && result.status in 200..299 &&
                (fallback == null || result.body != fallback.body)
            ) {
                HttpResponse(
                    url = result.url.ifBlank { request.url.toString() },
                    status = result.status,
                    body = result.body,
                    headers = result.headers,
                )
            } else {
                null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun perform(request: Request): HttpResponse = withContext(Dispatchers.IO) {
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body
                val bytes = body?.bytes() ?: ByteArray(0)
                // KARAR 1: ikili panel yanıtı bayt-koruyan ISO-8859-1 taşınır; UTF-8
                // çözümü 0x80 üstü baytları bozar (mangatr `/reader/panel/`).
                val binary = response.header("Content-Type")
                    ?.substringBefore(';')?.trim()
                    ?.equals("application/octet-stream", ignoreCase = true) == true
                val charset = if (binary) {
                    Charsets.ISO_8859_1
                } else {
                    body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                }
                HttpResponse(
                    url = response.request.url.toString(),
                    status = response.code,
                    body = String(bytes, charset),
                    headers = response.headers.toMultimap()
                        .mapValues { (_, values) -> values.joinToString(", ") },
                )
            }
        } catch (e: IOException) {
            throw NetworkFailure(engineId, NetKind.RESET, e)
        }
    }

    /**
     * Çağrı başlıkları kaynağın başlıklarını ezer. `Cookie` için: `network.cookie`
     * varsa ve çağrı kendi `Cookie` başlığını vermediyse burada eklenir; ancak
     * asıl kaynak OkHttp `CookieJar`ıdır (WebView `CookieManager`). Jar çerez
     * döndürdüğünde OkHttp `BridgeInterceptor` bu başlığı jar içeriğiyle değiştirir.
     */
    private fun mergeHeaders(callHeaders: Map<String, String>): Map<String, String> =
        LinkedHashMap<String, String>(network.extraHeaders.size + callHeaders.size + 1).apply {
            putAll(network.extraHeaders)
            putAll(callHeaders)
            val hasCookie = callHeaders.keys.any { it.equals("Cookie", ignoreCase = true) }
            if (!hasCookie) {
                network.cookie?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            }
        }

    companion object {
        /**
         * Kaynak bazlı istemci: DPI/DoH/proxy `RuntimeNetwork`'den gelir.
         *
         * `tlsFragment` açıksa ClientHello parçalayan `SSLSocketFactory` kurulur;
         * güven yöneticisi her durumda sistem deposudur (trust-all yok).
         *
         * `cookieJar` WebView `CookieManager` köprüsüdür: CF çözücüsünün yazdığı
         * `cf_clearance` ve `network.cookie` tohumu OkHttp isteğine `Cookie`
         * başlığı olarak buradan eklenir (OkHttp `BridgeInterceptor`).
         */
        fun defaultClient(
            network: RuntimeNetwork,
            cookieJar: CookieJar = PulsarCookieJar(network.cookie),
        ): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .dns(DohResolver(network.dohUrl).dns)
                .cookieJar(cookieJar)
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
 * için pratikte `decode == NONE` gelir; diğer `ImageDecode` türleri bağlı değil.
 *
 * İç işaret başlıkları sunucuya gönderilmez:
 * - `X-Pulsar-Tile: <grid>:<seed>` → bitmap [TileScramble] ile birleştirilir.
 * - `X-Pulsar-Plan: mtrv1:idx:tk:ticket` → bitmap `mtr_plan` iki parçalı
 *   `drawImage` kuralıyla birleştirilir (docs/OKUYUCU-TEKNIKLERI.md §1).
 *
 * İki durumda da sonuç PNG olarak döner; işaret yoksa baytlar aynen geçer.
 */
internal class OkHttpImagePipeline(
    private val engineId: String,
    private val network: RuntimeNetwork,
    private val client: OkHttpClient,
) : ImagePipeline {

    private data class Fetched(
        val bytes: ByteArray,
        val mime: String?,
        val headers: Map<String, String> = emptyMap(),
    )

    /**
     * Aynı URL + tile/plan işareti için uçuştaki iş. İlk turda yalnız in-flight
     * dedupe vardır; LRU önbellek ölçümden sonraki tura bırakıldı.
     */
    private val inflight = ConcurrentHashMap<String, Deferred<ByteArray>>()
    private val dedupeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun load(request: ImageRequest): LoadedImage {
        if (request.decode == ImageDecode.DUCK_READER_V1) return loadDuckReader(request)
        if (request.decode != ImageDecode.NONE) {
            throw ImageDecodeFailure(
                engineId,
                request.url,
                UnsupportedOperationException("decode bağlı değil: ${request.decode}"),
            )
        }
        val tileHeader = request.headers.entries
            .firstOrNull { it.key.equals(TileScramble.HEADER, ignoreCase = true) }
            ?.value
        val tileSpec = TileScramble.parseHeader(tileHeader)
        val planHeader = request.headers.entries
            .firstOrNull { it.key.equals(MtrWasm.HEADER, ignoreCase = true) }
            ?.value
        val planRecipe = MtrWasm.parseRecipe(planHeader)
        val headers = LinkedHashMap<String, String>(network.extraHeaders)
        request.headers.forEach { (key, value) ->
            if (!key.equals(TileScramble.HEADER, ignoreCase = true) &&
                !key.equals(MtrWasm.HEADER, ignoreCase = true)
            ) {
                headers[key] = value
            }
        }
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
        if (tileSpec == null && planRecipe == null) {
            // Plan/decode yok: mevcut davranış, baytlar aynen geçer; re-encode yok.
            val fetched = fetchBytes(http, request.url)
            return LoadedImage(bytes = fetched.bytes, mime = fetched.mime)
        }
        val key = contentKey(request.url, tileHeader, planHeader)
        val bytes = loadInflight(key, http, request.url) { source ->
            when {
                tileSpec != null -> unscrambleTiles(engineId, request.url, source, tileSpec)
                else -> unscramblePlan(engineId, request.url, source, planRecipe!!)
            }
        }
        return LoadedImage(bytes = bytes, mime = "image/png")
    }

    /**
     * DuckScans v5 okuyucusu. Tarayıcı akışı: ECDH P-256 oturum anahtarı
     * (`X-Duck-Reader-Key`), `rk`/`cv` sorgu parametreleri, DRP1 gövdesi ve
     * `x-duck-scramble-version: 5` ise 4 satırlık oluklarla dilim geri dizme.
     */
    private suspend fun loadDuckReader(request: ImageRequest): LoadedImage {
        val key = request.decodeKey
            ?: throw ImageDecodeFailure(
                engineId,
                request.url,
                IllegalArgumentException("DUCK_READER_V1 için decodeKey yok"),
            )
        val headers = LinkedHashMap<String, String>(network.extraHeaders)
        request.headers.forEach { (header, value) -> headers[header] = value }
        if (headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
            network.referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
        }
        val http = Request.Builder()
            .url(request.url)
            .headers(headers.toHeaders())
            .get()
            .build()
        val fetched = fetchBytes(http, request.url)
        val plain = try {
            DuckReaderCodec.decrypt(fetched.bytes, key) { name ->
                fetched.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            }
        } catch (e: Exception) {
            throw ImageDecodeFailure(engineId, request.url, e)
        }
        val version = fetched.headers.entries
            .firstOrNull { it.key.equals(DUCK_SCRAMBLE_HEADER, ignoreCase = true) }
            ?.value
        val gutter = DuckReaderCodec.gutterRows(version)
        val seed = duckSeed(request.url)
        val mime = fetched.headers.entries
            .firstOrNull { it.key.equals("x-duck-original-type", ignoreCase = true) }
            ?.value
            ?: fetched.mime
            ?: "image/webp"
        if (gutter <= 0 || seed == null) return LoadedImage(plain, mime)
        val bytes = unscrambleDuckStrips(engineId, request.url, plain, seed, gutter)
        return LoadedImage(bytes, "image/png")
    }

    /** `k` (yoksa `s`) sorgu parametresi: dilim sırasının tohumu. */
    private fun duckSeed(url: String): String? = try {
        val parsed = url.toHttpUrlOrNull() ?: return null
        parsed.queryParameter("k") ?: parsed.queryParameter("s")
    } catch (_: Exception) {
        null
    }

    /** Dilimleri [DuckReaderCodec.stripOrder] sırasına göre yerine koyar. */
    private fun unscrambleDuckStrips(
        engineId: String,
        url: String,
        bytes: ByteArray,
        seed: String,
        gutter: Int,
    ): ByteArray = transformToPng(engineId, url, bytes) { pixels, width, height ->
        val pieces = DuckReaderCodec.pieceCount(seed)
        val usable = height - 2 * gutter * pieces
        if (usable < pieces) throw IllegalArgumentException("görsel dilim düzeninden küçük")
        val pieceHeight = usable / pieces
        val heights = IntArray(pieces) { if (it == pieces - 1) usable - it * pieceHeight else pieceHeight }
        val order = DuckReaderCodec.stripOrder(seed)
        val sourceOffsets = IntArray(pieces)
        var cursor = gutter
        for (index in 0 until pieces) {
            sourceOffsets[index] = cursor
            cursor += heights[order[index]] + 2 * gutter
        }
        val sourceY = IntArray(pieces)
        for (index in 0 until pieces) sourceY[order[index]] = sourceOffsets[index]
        val fixed = IntArray(width * height)
        var destY = gutter
        for (index in 0 until pieces) {
            for (row in 0 until heights[index]) {
                val sy = sourceY[index] + row
                val dy = destY + row
                if (sy in 0 until height && dy in 0 until height) {
                    System.arraycopy(pixels, sy * width, fixed, dy * width, width)
                }
            }
            destY += heights[index] + 2 * gutter
        }
        fixed
    }
    private suspend fun loadInflight(
        key: String,
        request: Request,
        url: String,
        transform: (ByteArray) -> ByteArray,
    ): ByteArray {
        val work = dedupeScope.async(start = CoroutineStart.LAZY) {
            val fetched = fetchBytes(request, url)
            withContext(imageDecodeDispatcher) { transform(fetched.bytes) }
        }
        val existing = inflight.putIfAbsent(key, work)
        if (existing != null) {
            work.cancel()
            return existing.await()
        }
        work.invokeOnCompletion { inflight.remove(key, work) }
        work.start()
        return work.await()
    }

    /**
     * Gövdeyi `use` içinde baytlara okur ve bağlantıyı serbest bırakır. Bitmap
     * decode/dönüşüm bu bloğun dışında, [imageDecodeDispatcher] üzerinde yapılır.
     */
    private suspend fun fetchBytes(request: Request, url: String): Fetched =
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw ImageDecodeFailure(
                            engineId,
                            url,
                            IOException("HTTP ${response.code}"),
                        )
                    }
                    val body = response.body
                    val declared = body?.contentLength() ?: -1L
                    if (declared > MAX_IMAGE_BYTES) {
                        throw ImageDecodeFailure(
                            engineId,
                            url,
                            IOException("görsel çok büyük: $declared"),
                        )
                    }
                    val bytes = body?.bytes() ?: ByteArray(0)
                    if (bytes.size.toLong() > MAX_IMAGE_BYTES) {
                        throw ImageDecodeFailure(
                            engineId,
                            url,
                            IOException("görsel çok büyük: ${bytes.size}"),
                        )
                    }
                    Fetched(
                        bytes,
                        body?.contentType()?.toString(),
                        response.headers.toMultimap()
                            .mapValues { (_, values) -> values.joinToString(", ") },
                    )
                }
            } catch (e: IOException) {
                throw ImageDecodeFailure(engineId, url, e)
            }
        }

    /** URL + tile/plan işaretinden içerik adresli anahtar (SHA-256, hex). */
    private fun contentKey(url: String, tileHeader: String?, planHeader: String?): String {
        val raw = "$url\n${tileHeader.orEmpty()}\n${planHeader.orEmpty()}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            if (value < 0x10) out.append('0')
            out.append(value.toString(16))
        }
        return out.toString()
    }

    /** Bitmap indirilen karışık görseli `tiled-v1` kurallarıyla birleştirir. */
    private fun unscrambleTiles(
        engineId: String,
        url: String,
        bytes: ByteArray,
        spec: TileScramble.Spec,
    ): ByteArray = transformToPng(engineId, url, bytes) { pixels, width, height ->
        TileScramble.unscramble(pixels, width, height, spec)
    }

    /**
     * `mtr_plan` iki parçalı `drawImage` kuralını uygular (docs/OKUYUCU-TEKNIKLERI.md §1).
     *
     * Her parça kaynak görselden `(sx, sy, sw, sh)` dikdörtgenini alır, `(dx, dy)`
     * hedefine `dw x dh` olarak çizer; `flipX/flipY` hedef dikdörtgeni kendi
     * ekseninde aynalar. Plan parçaları 1:1'dir; ölçek farkı olursa en yakın
     * komşu eşlemesi kullanılır. Parça yoksa [IllegalArgumentException].
     */
    private fun unscramblePlan(
        engineId: String,
        url: String,
        bytes: ByteArray,
        recipe: MtrWasm.Recipe,
    ): ByteArray = transformToPng(engineId, url, bytes) { pixels, width, height ->
        val parts = MtrWasm.planParts(recipe, width, height)
        if (parts.isEmpty()) throw IllegalArgumentException("plan parçası yok")
        val fixed = IntArray(width * height)
        for (part in parts) {
            if (part.dw <= 0 || part.dh <= 0 || part.sw <= 0 || part.sh <= 0) continue
            for (y in 0 until part.dh) {
                val dy = part.dy + y
                if (dy !in 0 until height) continue
                val sy = part.sy + sampleIndex(y, part.dh, part.sh, part.flipY)
                if (sy !in 0 until height) continue
                for (x in 0 until part.dw) {
                    val dx = part.dx + x
                    if (dx !in 0 until width) continue
                    val sx = part.sx + sampleIndex(x, part.dw, part.sw, part.flipX)
                    if (sx !in 0 until width) continue
                    fixed[dy * width + dx] = pixels[sy * width + sx]
                }
            }
        }
        fixed
    }

    /** `drawImage` hedef indeksini kaynak dilim indeksine çevirir; flip ters örnekler. */
    private fun sampleIndex(local: Int, destSize: Int, sourceSize: Int, flip: Boolean): Int {
        val scaled = (local.toLong() * sourceSize / destSize).toInt()
        return if (flip) sourceSize - 1 - scaled else scaled
    }

    /**
     * Bitmap'i ARGB_8888 olarak çözer, [transform] ile pikselleri yeniden kurar
     * ve PNG baytlarına çevirir. Çözme/sıkıştırma hataları [ImageDecodeFailure]'a sarılır.
     */
    private fun transformToPng(
        engineId: String,
        url: String,
        bytes: ByteArray,
        transform: (pixels: IntArray, width: Int, height: Int) -> IntArray,
    ): ByteArray = try {
        // Sınır kontrolü tam decode'dan önce: aşırı boyutlu bitmap belleğe alınmaz.
        ensureDecodableSize(bytes)
        // `inMutable` + ARGB_8888: getPixels() donanım bitmap'inde çalışmaz.
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IllegalArgumentException("bitmap çözülemedi")
        try {
            val width = source.width
            val height = source.height
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, 0, 0, width, height)
            val fixed = transform(pixels, width, height)
            if (fixed.size < width * height) {
                throw IllegalArgumentException("dönüşüm pikselleri kısa: ${fixed.size}")
            }
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                output.setPixels(fixed, 0, width, 0, 0, width, height)
                val stream = ByteArrayOutputStream()
                if (!output.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IllegalStateException("PNG sıkıştırma başarısız")
                }
                stream.toByteArray()
            } finally {
                output.recycle()
            }
        } finally {
            source.recycle()
        }
    } catch (e: ImageDecodeFailure) {
        throw e
    } catch (e: OutOfMemoryError) {
        // `catch (Exception)` OOM'ı yakalamaz; bitmap allocation hatası görsel
        // hatasına çevrilir, süreç düşmez ve tile yolu 502 döner.
        throw ImageDecodeFailure(engineId, url, e)
    } catch (e: Exception) {
        throw ImageDecodeFailure(engineId, url, e)
    }

    /**
     * Tam decode'dan önce piksel boyutunu okur. `Int` taşmasına karşı çarpım
     * `Long`'dur; sınırı aşan görsel belleğe alınmadan reddedilir.
     */
    private fun ensureDecodableSize(bytes: ByteArray) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            throw IllegalArgumentException("bitmap boyutu okunamadı")
        }
        val pixels = width.toLong() * height.toLong()
        if (width > MAX_DECODE_EDGE || height > MAX_DECODE_EDGE || pixels > MAX_DECODE_PIXELS) {
            throw IllegalArgumentException("görsel boyutu sınırı aşıyor: ${width}x$height")
        }
    }

    private companion object {
        /** DuckScans dilim sürümü başlığı (`5` → 4 satır oluk). */
        const val DUCK_SCRAMBLE_HEADER = "x-duck-scramble-version"

        /** Tek gövde üst sınırı; aşılırsa baytlar belleğe alınmadan reddedilir. */
        const val MAX_IMAGE_BYTES = 40L * 1_024L * 1_024L

        /** Decode edilecek bitmap piksel üst sınırı (bilinen sayfalar ~2 MP). */
        const val MAX_DECODE_PIXELS = 12_000_000L

        /** Tek kenar üst sınırı; aşırı uzun şeritlerde decode'u keser. */
        const val MAX_DECODE_EDGE = 12_000
    }
}

/** OkHttp 4 `Request.Builder.headers(...)` harita değil [Headers] ister. */
private fun Map<String, String>.toHeaders(): Headers =
    Headers.Builder().apply { forEach { (key, value) -> add(key, value) } }.build()
