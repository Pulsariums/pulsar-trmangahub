package tr.pulsar.v3.harness

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tr.pulsar.v3.core.DuckReaderCodec
import tr.pulsar.v3.core.HttpResponse
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ImagePipeline
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.LoadedImage
import tr.pulsar.v3.core.NetKind
import tr.pulsar.v3.core.NetworkFailure
import tr.pulsar.v3.core.NetworkProfile
import tr.pulsar.v3.core.PulsarHttpSource
import java.util.concurrent.ConcurrentHashMap

/**
 * Android'siz JVM HTTP köprüsü: `PulsarHttpSource` + görsel kapısı tek OkHttp
 * istemcisi üzerinden. Her istek [HttpRecord] olarak kanıta yazılır; gövde
 * saklanmaz, yalnız bayt ve süre tutulur (HARNESS-JVM §3).
 *
 * Runtime'ın ağ katmanı burada taklit edilir (RUNTIME-DESIGN §3/§4):
 * - `network.dohUrl` dolu ya da boşsa sistem DNS `UnknownHostException` verince
 *   Cloudflare DoH'a düşülür; `"off"` yalnız sistem DNS demektir.
 * - `network.tlsFragment` açıksa ClientHello ilk TCP parçaları `fragmentSizes`
 *   boyutlarında, aralarda `fragmentDelayMs` bekleyerek yazılır (DPI).
 */
class JvmHttpBridge(
    private val engineId: String,
    private val network: NetworkProfile,
    private val records: MutableList<HttpRecord>,
) : PulsarHttpSource, ImagePipeline {

    private val resolver = DohResolver(network.dohUrl)

    /**
     * Runtime ile aynı davranış: yanıtın `Set-Cookie` başlıkları saklanır ve sonraki
     * isteklerde gönderilir. Seitoon manifest çerezi (`seitoon_reader_id`) ve DuckScans
     * `dsv` çerezi olmadan görsel uçları 403 döner.
     */
    private val cookieJar = InMemoryCookieJar()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(network.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(network.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .callTimeout(network.callTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .cookieJar(cookieJar)
        .dns(resolver.dns)
        .apply {
            if (network.tlsFragment) {
                sslSocketFactory(
                    FragmentedSslSocketFactory(
                        systemSslContext().socketFactory,
                        network.fragmentSizes,
                        network.fragmentDelayMs,
                    ),
                    systemTrustManager(),
                )
            }
        }
        .build()

    private val defaultHeaders: Map<String, String> = LinkedHashMap<String, String>().apply {
        put("User-Agent", network.userAgent)
        put("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8")
        network.cookie?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
        network.referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
        for ((key, value) in network.headers) put(key, value)
    }

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        execute("GET", url, null, headers)

    override suspend fun post(url: String, body: String, headers: Map<String, String>): HttpResponse =
        execute("POST", url, body, headers)

    override suspend fun put(url: String, body: String, headers: Map<String, String>): HttpResponse =
        execute("PUT", url, body, headers)

    /** Görsel indirme; `ImagePipeline.load` kapısı. `decode` tarifi uygulanır. */
    override suspend fun load(request: ImageRequest): LoadedImage {
        if (request.decode == ImageDecode.DUCK_READER_V1) return loadDuckReader(request)
        val started = System.nanoTime()
        val call = client.newCall(buildRequest("GET", request.url, null, request.headers))
        try {
            call.execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val contentType = response.header("Content-Type")
                record("GET", request.url, response.code, bytes.size.toLong(), started, contentType)
                if (response.code !in 200..299) {
                    throw NetworkFailure(
                        engineId,
                        httpKind(response.code),
                        IOException("görsel HTTP ${response.code}: ${request.url}"),
                    )
                }
                if (bytes.isEmpty()) {
                    throw NetworkFailure(
                        engineId,
                        NetKind.RESET,
                        IOException("görsel gövdesi boş: ${request.url}"),
                    )
                }
                return LoadedImage(bytes, contentType)
            }
        } catch (e: IOException) {
            record("GET", request.url, 0, 0L, started, null)
            throw NetworkFailure(engineId, netKindOf(e), e)
        }
    }

    /**
     * DuckScans v5 okuyucusu: `X-Duck-Reader-Key` ile ECDH anahtarı, `rk` sorgusu ve
     * `dsv` çerezi gönderilir; gövde DRP1 zarfından çözülür. Dönen baytlar WebP'dir
     * (dilim sırası çözülmez; harness magic/boyut doğrular).
     */
    private fun loadDuckReader(request: ImageRequest): LoadedImage {
        val key = request.decodeKey
            ?: throw IllegalArgumentException("DUCK_READER_V1 için decodeKey yok: ${request.url}")
        val started = System.nanoTime()
        val call = client.newCall(buildRequest("GET", request.url, null, request.headers))
        try {
            call.execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val contentType = response.header("Content-Type")
                record("GET", request.url, response.code, bytes.size.toLong(), started, contentType)
                if (response.code !in 200..299) {
                    throw NetworkFailure(
                        engineId,
                        httpKind(response.code),
                        IOException("görsel HTTP ${response.code}: ${request.url}"),
                    )
                }
                val headers = response.headers.toMultimap()
                    .mapValues { (_, values) -> values.firstOrNull().orEmpty() }
                val plain = try {
                    DuckReaderCodec.decrypt(bytes, key) { name ->
                        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                    }
                } catch (e: Exception) {
                    throw NetworkFailure(
                        engineId,
                        NetKind.RESET,
                        IOException("DRP1 çözülemedi: ${e.message}", e),
                    )
                }
                val mime = headers.entries
                    .firstOrNull { it.key.equals("x-duck-original-type", ignoreCase = true) }
                    ?.value
                    ?: "image/webp"
                return LoadedImage(plain, mime)
            }
        } catch (e: IOException) {
            record("GET", request.url, 0, 0L, started, null)
            throw NetworkFailure(engineId, netKindOf(e), e)
        }
    }

    private fun execute(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): HttpResponse {
        val started = System.nanoTime()
        val call = client.newCall(buildRequest(method, url, body, headers))
        try {
            call.execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val contentType = response.header("Content-Type")
                record(method, url, response.code, bytes.size.toLong(), started, contentType)
                // KARAR 1: ikili panel yanıtı bayt-koruyan ISO-8859-1 taşınır; UTF-8 çözümü
                // 0x80 üstü baytları bozar (mangatr `/reader/panel/`).
                val binary = contentType
                    ?.substringBefore(';')?.trim()
                    ?.equals("application/octet-stream", ignoreCase = true) == true
                val charset = if (binary) {
                    Charsets.ISO_8859_1
                } else {
                    contentType
                        ?.toMediaTypeOrNull()
                        ?.charset(Charsets.UTF_8)
                        ?: Charsets.UTF_8
                }
                return HttpResponse(
                    url = response.request.url.toString(),
                    status = response.code,
                    body = String(bytes, charset),
                    headers = responseHeaders(response),
                )
            }
        } catch (e: IOException) {
            record(method, url, 0, 0L, started, null)
            throw NetworkFailure(engineId, netKindOf(e), e)
        }
    }

    private fun buildRequest(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): Request {
        val builder = Request.Builder().url(url)
        val merged = LinkedHashMap<String, String>(defaultHeaders)
        merged.putAll(headers)
        for ((key, value) in merged) {
            builder.header(key, value)
        }
        if (method.equals("POST", ignoreCase = true) || method.equals("PUT", ignoreCase = true)) {
            val defaultType = if (method.equals("PUT", ignoreCase = true)) {
                "application/json; charset=UTF-8"
            } else {
                "application/x-www-form-urlencoded; charset=UTF-8"
            }
            val mediaType = merged.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value
                ?.toMediaTypeOrNull()
                ?: defaultType.toMediaTypeOrNull()
            val requestBody = (body ?: "").toRequestBody(mediaType)
            if (method.equals("PUT", ignoreCase = true)) {
                builder.put(requestBody)
            } else {
                builder.post(requestBody)
            }
        } else {
            builder.get()
        }
        return builder.build()
    }

    private fun record(
        method: String,
        url: String,
        status: Int,
        bytes: Long,
        startedNs: Long,
        contentType: String?,
    ) {
        val ms = (System.nanoTime() - startedNs) / 1_000_000
        records.add(HttpRecord(method, url, status, bytes, ms, contentType))
    }

    private fun responseHeaders(response: okhttp3.Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in response.headers.names()) {
            out[name] = response.headers.values(name).joinToString(", ")
        }
        return out
    }

    /**
     * Ağ hatasını sınıflandırır. `UnknownHostException` artık `RESET` değil `DNS`:
     * NXDOMAIN/çözülemeyen CDN host'u ile gerçek TCP reset ayrılsın diye.
     */
    private fun netKindOf(e: IOException): NetKind = when (e) {
        is UnknownHostException -> NetKind.DNS
        is SocketTimeoutException -> NetKind.TIMEOUT
        is SSLException -> NetKind.TLS
        else -> NetKind.RESET
    }

    private fun httpKind(status: Int): NetKind = when {
        status == 408 || status == 504 -> NetKind.TIMEOUT
        else -> NetKind.RESET
    }

    /** Kanıt satırlarında UA gibi sabit başlıkların sırasını korumak için. */
    fun profileSummary(): String =
        "${network.userAgent.substringBefore(' ')}, http1=${network.http1}, " +
            "tlsFragment=${network.tlsFragment}"

    private companion object {
        /** Sistem güven depoları; trust-all yok (RUNTIME-DESIGN §4). */
        fun systemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        fun systemSslContext(): SSLContext {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(systemTrustManager()), null)
            return context
        }
    }
}

/**
 * Süreç içi çerez sepeti. Yalnız geçerli (süresi dolmamış, host/yol/secure eşleşen)
 * çerezler gönderilir; aynı ad+domain+yol yeniden yazılır.
 */
private class InMemoryCookieJar : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return store.values.asSequence()
            .flatten()
            .filter { it.expiresAt > now && it.matches(url) }
            .distinctBy { Triple(it.name, it.domain, it.path) }
            .toList()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) {
            val list = store.getOrPut(cookie.domain) { mutableListOf() }
            synchronized(list) {
                list.removeAll { it.name == cookie.name && it.path == cookie.path }
                list.add(cookie)
            }
        }
    }
}

/**
 * Önce sistem DNS; `UnknownHostException` alınırsa DoH ucu (varsayılan Cloudflare,
 * JSON API) denenir. `dohUrl == "off"` ise yalnız sistem DNS kullanılır.
 */
private class DohResolver(dohUrl: String?) {

    private val endpoint: String? = when {
        dohUrl == null -> DEFAULT_ENDPOINT
        dohUrl.equals("off", ignoreCase = true) -> null
        dohUrl.isBlank() -> DEFAULT_ENDPOINT
        else -> dohUrl
    }

    /** DoH istemcisi kendi içinde sistem DNS'ini kullanır: önyükleme döngüsü yok. */
    private val dohClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    val dns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = try {
            Dns.SYSTEM.lookup(hostname)
        } catch (e: UnknownHostException) {
            val resolved = endpoint?.let { resolve(it, hostname) }.orEmpty()
            if (resolved.isEmpty()) throw e
            resolved
        }
    }

    private fun resolve(doh: String, hostname: String): List<InetAddress> =
        try {
            val url = doh.toHttpUrl().newBuilder()
                .addQueryParameter("name", hostname)
                .addQueryParameter("type", "A")
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .get()
                .build()
            dohClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val root = jsonMap(MiniJson.parse(response.body?.string().orEmpty()))
                val answers = jsonList(root["Answer"])
                answers.mapNotNull { row ->
                    val answer = jsonMap(row)
                    val type = (answer["type"] as? Number)?.toInt() ?: return@mapNotNull null
                    if (type != 1) return@mapNotNull null
                    val data = answer["data"] as? String ?: return@mapNotNull null
                    runCatching { InetAddress.getByName(data) }.getOrNull()
                }
            }
        } catch (e: IOException) {
            emptyList()
        }

    private companion object {
        const val DEFAULT_ENDPOINT: String = "https://cloudflare-dns.com/dns-query"
    }
}

/**
 * İlk TLS kaydını (ClientHello) `sizes` baytlık parçalara böler; parçalar arasında
 * `delayMs` bekler. JSSE el sıkışma baytlarını alttaki `Socket.getOutputStream()`
 * üzerinden yazdığı için sarmalayıcı soket yeterlidir (HARNESS-JVM §2.1).
 */
private class FragmentedSslSocketFactory(
    private val delegate: SSLSocketFactory,
    sizes: List<Int>,
    private val delayMs: Int,
) : SSLSocketFactory() {

    private val sizes: List<Int> = sizes.filter { it in 1..64 }.ifEmpty { listOf(1, 2) }.take(4)
    private val delay: Int = delayMs.coerceIn(0, 100)

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        delegate.createSocket(FragmentingSocket(s, sizes, delay), host, port, autoClose)

    override fun createSocket(host: String, port: Int): Socket {
        val raw = Socket(host, port)
        return delegate.createSocket(FragmentingSocket(raw, sizes, delay), host, port, true)
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
        val raw = Socket(host, port, localHost, localPort)
        return delegate.createSocket(FragmentingSocket(raw, sizes, delay), host, port, true)
    }

    override fun createSocket(host: InetAddress, port: Int): Socket {
        val raw = Socket(host, port)
        return delegate.createSocket(FragmentingSocket(raw, sizes, delay), host.hostAddress, port, true)
    }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
        val raw = Socket(address, port, localAddress, localPort)
        return delegate.createSocket(
            FragmentingSocket(raw, sizes, delay),
            address.hostAddress,
            port,
            true,
        )
    }
}

/** Tüm soket işlerini alttaki sokete devreder; yalnız çıkış akışını sarar. */
private class FragmentingSocket(
    private val underlying: Socket,
    private val sizes: List<Int>,
    private val delayMs: Int,
) : Socket() {

    private var fragmenting: OutputStream? = null

    override fun getOutputStream(): OutputStream =
        fragmenting ?: FragmentingOutputStream(underlying.getOutputStream(), sizes, delayMs)
            .also { fragmenting = it }

    override fun getInputStream(): InputStream = underlying.getInputStream()

    override fun connect(endpoint: SocketAddress, timeout: Int) = underlying.connect(endpoint, timeout)

    override fun connect(endpoint: SocketAddress) = underlying.connect(endpoint)

    override fun bind(bindpoint: SocketAddress) = underlying.bind(bindpoint)

    override fun close() = underlying.close()

    override fun isClosed(): Boolean = underlying.isClosed

    override fun isConnected(): Boolean = underlying.isConnected

    override fun isBound(): Boolean = underlying.isBound

    override fun getInetAddress(): InetAddress? = underlying.inetAddress

    override fun getLocalAddress(): InetAddress = underlying.localAddress

    override fun getPort(): Int = underlying.port

    override fun getLocalPort(): Int = underlying.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = underlying.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = underlying.localSocketAddress

    override fun setSoTimeout(timeout: Int) {
        underlying.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = underlying.soTimeout

    override fun setTcpNoDelay(on: Boolean) {
        underlying.tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean = underlying.tcpNoDelay

    override fun setKeepAlive(on: Boolean) {
        underlying.keepAlive = on
    }

    override fun getKeepAlive(): Boolean = underlying.keepAlive

    override fun setSoLinger(on: Boolean, linger: Int) = underlying.setSoLinger(on, linger)

    override fun getSoLinger(): Int = underlying.soLinger

    override fun setSendBufferSize(size: Int) {
        underlying.sendBufferSize = size
    }

    override fun getSendBufferSize(): Int = underlying.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        underlying.receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int = underlying.receiveBufferSize

    override fun setReuseAddress(on: Boolean) {
        underlying.reuseAddress = on
    }

    override fun getReuseAddress(): Boolean = underlying.reuseAddress

    override fun setTrafficClass(tc: Int) {
        underlying.trafficClass = tc
    }

    override fun getTrafficClass(): Int = underlying.trafficClass

    override fun shutdownInput() = underlying.shutdownInput()

    override fun shutdownOutput() = underlying.shutdownOutput()

    override fun isInputShutdown(): Boolean = underlying.isInputShutdown

    override fun isOutputShutdown(): Boolean = underlying.isOutputShutdown

    override fun toString(): String = underlying.toString()
}

/**
 * İlk ~600 baytı (ClientHello) parçalar. JSSE kayıt başlığını ayrı yazarsa
 * bütçe sayesinde takip eden gövde parçası da bölünür.
 */
private class FragmentingOutputStream(
    private val out: OutputStream,
    private val sizes: List<Int>,
    private val delayMs: Int,
) : OutputStream() {

    private var budget: Int = 600

    override fun write(b: Int) {
        out.write(b)
        out.flush()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (budget <= 0 || len <= sizes.sum()) {
            out.write(b, off, len)
            out.flush()
            budget -= len
            return
        }
        budget -= len
        var cursor = off
        var remaining = len
        for (size in sizes) {
            if (remaining <= 0) break
            val chunk = minOf(size, remaining)
            out.write(b, cursor, chunk)
            out.flush()
            cursor += chunk
            remaining -= chunk
            if (delayMs > 0 && remaining > 0) Thread.sleep(delayMs.toLong())
        }
        if (remaining > 0) {
            out.write(b, cursor, remaining)
            out.flush()
        }
    }

    override fun flush() = out.flush()

    override fun close() = out.close()
}
