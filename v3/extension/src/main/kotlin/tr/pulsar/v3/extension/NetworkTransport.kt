package tr.pulsar.v3.extension

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * DPI (TLS ClientHello parçalama) + DoH + proxy taşıma katmanı.
 *
 * Bu dosya `v3/harness/.../JvmHttpBridge.kt` (F2 referansı) ile aynı davranışı
 * Android runtime'ına taşır. Kurallar RUNTIME-DESIGN §3/§4:
 * - `tlsFragment` açıksa ClientHello `sizes` baytlık parçalarla, aralarda
 *   `delayMs` beklenerek yazılır.
 * - DoH yalnız sistem DNS `UnknownHostException` verince devreye girer; uç
 *   Cloudflare JSON API (varsayılan) ya da `dohUrl` ile verilen uçtur.
 * - **Trust-all yok**: sistem güven depoları kullanılır.
 */
internal class DohResolver(dohUrl: String?) {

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

    private fun resolve(doh: String, hostname: String): List<InetAddress> = try {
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
            if (!response.isSuccessful) {
                emptyList()
            } else {
                val root = JSONObject(response.body?.string().orEmpty())
                val answers = root.optJSONArray("Answer")
                if (answers == null) {
                    emptyList()
                } else {
                    (0 until answers.length()).mapNotNull { i ->
                        val answer = answers.optJSONObject(i) ?: return@mapNotNull null
                        if (answer.optInt("type", -1) != 1) return@mapNotNull null
                        val data = answer.optString("data").takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        runCatching { InetAddress.getByName(data) }.getOrNull()
                    }
                }
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    private companion object {
        const val DEFAULT_ENDPOINT: String = "https://cloudflare-dns.com/dns-query"
    }
}

/** `proxyUrl` → [Proxy]. Şema `socks*` → SOCKS; port yoksa 1080, aksi halde 8080. */
internal fun parseProxy(raw: String?): Proxy? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value.equals("off", ignoreCase = true)) return null
    return runCatching {
        val uri = URI(if (value.contains("://")) value else "http://$value")
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val scheme = uri.scheme.orEmpty().lowercase()
        val type = if (scheme.startsWith("socks")) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val port = if (uri.port > 0) uri.port else if (type == Proxy.Type.SOCKS) 1080 else 8080
        Proxy(type, InetSocketAddress(host, port))
    }.getOrNull()
}

/** Sistem güven depoları; trust-all yok (RUNTIME-DESIGN §4). */
internal fun systemTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
}

internal fun systemSslContext(): SSLContext {
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(systemTrustManager()), null)
    return context
}

/**
 * İlk TLS kaydını (ClientHello) `sizes` baytlık parçalara böler; parçalar arasında
 * `delayMs` bekler. JSSE el sıkışma baytlarını alttaki `Socket.getOutputStream()`
 * üzerinden yazdığı için sarmalayıcı soket yeterlidir (HARNESS-JVM §2.1).
 */
internal class FragmentedSslSocketFactory(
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
internal class FragmentingOutputStream(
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
