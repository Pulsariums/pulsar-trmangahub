package tr.pulsar.v3.extension

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Yerel TLS parçalama proxy'si (WebView için).
 *
 * Android WebView, OkHttp hattındaki [FragmentedSslSocketFactory]'yi kullanmaz.
 * `okutoon.net` gibi SNI tabanlı RST uygulayan hostlarda WebView isteği
 * `ERR_CONNECTION_RESET` ile düşer. Bu proxy, WebView trafiğini `127.0.0.1`
 * üzerinden alır ve **yalnız hedef hostlarda** istemci→sunucu yönünün ilk
 * yazımını (TLS ClientHello) [FragmentingOutputStream] ile parçalar.
 *
 * Protokol desteği:
 * - `CONNECT host:port` → tünel; iki yön ham aktarılır.
 * - Düz HTTP absolute-form (`GET http://host/path`) → origin-form'a çevrilir;
 *   istek gövdesi (Content-Length/chunked) aktarılır, yanıt ham döner.
 * - Diğer istek satırları → `405 Method Not Allowed` ve bağlantı kapanır.
 *
 * Kural: tek örnek (object); [start] idempotenttir ve dinlenen portu döndürür.
 */
internal object DpiProxyServer {

    private const val TAG = "PulsarDpiProxy"

    /** Bağlantı kurma ve başlık okuma üst sınırı. Aktarımda timeout kapatılır. */
    private const val TIMEOUT_MS = 30_000

    /** Parçalar arası bekleme: mevcut OkHttp hattıyla aynı 10 ms. */
    private const val FRAGMENT_DELAY_MS = 10

    /** İlk bayt 1, sonra 2, sonra kalan (mevcut FragmentingOutputStream davranışı). */
    private val FRAGMENT_SIZES = listOf(1, 2)

    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val COPY_BUFFER_BYTES = 16 * 1024

    private val running = AtomicBoolean(false)
    private val clients = Collections.synchronizedSet(HashSet<Socket>())

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    /** Proxy'yi başlatır (idempotent) ve dinlenen portu döndürür; hata → 0. */
    @Synchronized
    fun start(): Int {
        if (running.get()) return port
        return try {
            val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            // accept döngüsü kapanışı görebilsin diye kısa timeout.
            server.soTimeout = 1_000
            serverSocket = server
            port = server.localPort
            running.set(true)
            Thread({ acceptLoop(server) }, "pulsar-dpi-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "dinleniyor: 127.0.0.1:$port")
            port
        } catch (e: Exception) {
            Log.w(TAG, "proxy başlatılamadı", e)
            port = 0
            0
        }
    }

    /** Dinleyiciyi ve açık istemci soketlerini kapatır. */
    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(clients) {
            clients.forEach { runCatching { it.close() } }
            clients.clear()
        }
        port = 0
    }

    // ------------------------------------------------------------ accept

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "accept hatası", e)
                break
            }
            clients.add(client)
            Thread({ handle(client) }, "pulsar-dpi-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    // ------------------------------------------------------------ istek

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val head = readHead(input) ?: return
            val parts = head.requestLine.split(' ')
            if (parts.size < 2) {
                respond(client, "400 Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]

            if (method == "CONNECT") {
                val (host, targetPort) = parseAuthority(target) ?: run {
                    respond(client, "400 Bad Request")
                    return
                }
                // WebView bazen kendi loopback'ine CONNECT dener; proxy'ye geri
                // dönüp 30 sn beklemesin.
                if (isLoopbackHost(host)) {
                    respond(client, "502 Bad Gateway")
                    return
                }
                upstream = connect(host, targetPort)
                client.getOutputStream().apply {
                    write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
                // Soket timeout'u yalnız el sıkışma/başlık içindi; tünelde kapat.
                client.soTimeout = 0
                upstream.soTimeout = 0
                val toUpstream = outputFor(upstream, host)
                tunnel(client, input, upstream, toUpstream)
                return
            }

            val request = parseAbsolute(target) ?: run {
                respond(client, "405 Method Not Allowed")
                return
            }
            val (host, targetPort, path) = request
            upstream = connect(host, targetPort)
            upstream.soTimeout = 0
            val toUpstream = outputFor(upstream, host)
            toUpstream.write(buildOriginRequest(method, path, head.headers))
            toUpstream.flush()
            forwardBody(input, toUpstream, head.headers)
            toUpstream.flush()
            copyTo(upstream.getInputStream(), client.getOutputStream())
            client.getOutputStream().flush()
        } catch (e: Exception) {
            Log.d(TAG, "bağlantı kapandı: ${e.message}")
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
            clients.remove(client)
        }
    }

    private fun connect(host: String, port: Int): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), TIMEOUT_MS)
        socket.soTimeout = TIMEOUT_MS
        return socket
    }

    /**
     * İstemci→sunucu çıkışı. Yalnız hedef hostta ilk yazım parçalanır; diğer
     * hostlarda düz akış kullanılır.
     */
    private fun outputFor(upstream: Socket, host: String): OutputStream =
        if (isTargetHost(host)) {
            FragmentingOutputStream(
                upstream.getOutputStream(),
                FRAGMENT_SIZES,
                FRAGMENT_DELAY_MS,
            )
        } else {
            upstream.getOutputStream()
        }

    /** `okutoon.net` ve tüm alt alanları (`*.okutoon.net`). */
    private fun isTargetHost(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase()
        return normalized == TARGET_HOST || normalized.endsWith(".$TARGET_HOST")
    }

    /** WebView'ın kendi loopback istekleri proxy'ye geri dönmesin. */
    private fun isLoopbackHost(host: String): Boolean {
        val normalized = host.trim().trim('[', ']').lowercase()
        return normalized == "localhost" ||
            normalized == "::1" ||
            normalized.startsWith("127.")
    }

    // ------------------------------------------------------------ CONNECT

    /**
     * İki yönlü ham aktarım. İstemci→sunucu yönü ayrı daemon thread'de koşar;
     * iki taraftan biri kapanınca diğer soket de kapanır (çağıran `finally`).
     */
    private fun tunnel(
        client: Socket,
        clientIn: InputStream,
        upstream: Socket,
        upstreamOut: OutputStream,
    ) {
        val worker = Thread({
            try {
                copyTo(clientIn, upstreamOut)
                upstreamOut.flush()
            } catch (_: Exception) {
            } finally {
                // Karşı yöne EOF bildir; kapanışı `handle` finally'si yapar.
                runCatching { upstream.shutdownOutput() }
            }
        }, "pulsar-dpi-tunnel-up").apply {
            isDaemon = true
            start()
        }
        try {
            copyTo(upstream.getInputStream(), client.getOutputStream())
            client.getOutputStream().flush()
        } catch (_: Exception) {
        }
        runCatching { upstream.close() }
        runCatching { client.close() }
        worker.interrupt()
    }

    // ------------------------------------------------------------ düz HTTP

    /**
     * Absolute-form isteği origin-form'a çevirir. `Connection` başlığı
     * "close" ile değiştirilir; yanıtın sonu EOF ile belirlenir.
     */
    private fun buildOriginRequest(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
    ): ByteArray {
        val builder = StringBuilder()
        builder.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
        for ((name, value) in headers) {
            when (name.lowercase()) {
                "proxy-connection", "connection" -> continue
                else -> builder.append(name).append(": ").append(value).append("\r\n")
            }
        }
        builder.append("Connection: close\r\n\r\n")
        return builder.toString().toByteArray(Charsets.ISO_8859_1)
    }

    /** Content-Length veya chunked gövdeyi olduğu gibi aktarır. */
    private fun forwardBody(
        input: InputStream,
        out: OutputStream,
        headers: List<Pair<String, String>>,
    ) {
        val transferEncoding = headerValue(headers, "transfer-encoding").orEmpty()
        if (transferEncoding.contains("chunked", ignoreCase = true)) {
            forwardChunked(input, out)
            return
        }
        val length = headerValue(headers, "content-length")?.trim()?.toLongOrNull()
        if (length != null && length > 0) {
            copyBytes(input, out, length)
            out.flush()
        }
    }

    private fun forwardChunked(input: InputStream, out: OutputStream) {
        while (true) {
            val line = readLine(input) ?: return
            out.write((line + "\r\n").toByteArray(Charsets.ISO_8859_1))
            val size = line.substringBefore(';').trim().toLongOrNull(16) ?: return
            if (size == 0L) {
                // Son chunk: trailer satırları boş satıra kadar aynen geçer.
                while (true) {
                    val trailer = readLine(input) ?: break
                    out.write((trailer + "\r\n").toByteArray(Charsets.ISO_8859_1))
                    if (trailer.isEmpty()) break
                }
                out.flush()
                return
            }
            copyBytes(input, out, size)
            val crlf = ByteArray(2)
            if (readFully(input, crlf) != 2) return
            out.write(crlf)
        }
    }

    // ------------------------------------------------------------ IO yardımcıları

    private class Head(
        val requestLine: String,
        val headers: List<Pair<String, String>>,
    )

    private fun readHead(input: InputStream): Head? {
        val requestLine = readLine(input)?.takeIf { it.isNotBlank() } ?: return null
        var total = requestLine.length
        val headers = ArrayList<Pair<String, String>>()
        while (true) {
            val line = readLine(input) ?: return null
            total += line.length + 2
            if (total > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers.add(line.substring(0, colon).trim() to line.substring(colon + 1).trim())
        }
        return Head(requestLine, headers)
    }

    /** CRLF/LF sonlandırmalı satır okur; EOF'ta kalan kısmi satırı döndürür. */
    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val text = buffer.toString("ISO-8859-1")
                return if (text.endsWith('\r')) text.dropLast(1) else text
            }
            if (buffer.size() >= MAX_HEADER_BYTES) return null
            buffer.write(b)
        }
    }

    private fun headerValue(headers: List<Pair<String, String>>, name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    private fun copyTo(input: InputStream, out: OutputStream) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
            val read = try {
                input.read(buffer)
            } catch (e: SocketTimeoutException) {
                continue
            }
            if (read < 0) return
            if (read > 0) {
                out.write(buffer, 0, read)
                out.flush()
            }
        }
    }

    private fun copyBytes(input: InputStream, out: OutputStream, length: Long) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) return
            if (read > 0) {
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    private fun readFully(input: InputStream, target: ByteArray): Int {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) break
            offset += read
        }
        return offset
    }

    private fun respond(client: Socket, status: String) {
        runCatching {
            client.getOutputStream().apply {
                write(
                    "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1),
                )
                flush()
            }
        }
    }

    // ------------------------------------------------------------ ayrıştırma

    /** `host:port`; IPv6 köşeli parantez biçimi de desteklenir. */
    private fun parseAuthority(authority: String): Pair<String, Int>? {
        val value = authority.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end < 0) return null
            val host = value.substring(1, end)
            val port = if (end + 1 < value.length && value[end + 1] == ':') {
                value.substring(end + 2).toIntOrNull()
            } else {
                443
            }
            return if (port == null) null else host to port
        }
        val colon = value.lastIndexOf(':')
        if (colon <= 0 || colon == value.length - 1) return value to 443
        val port = value.substring(colon + 1).toIntOrNull() ?: return null
        return value.substring(0, colon) to port
    }

    /** `http://host:port/path?q` → (host, port, origin-form). */
    private fun parseAbsolute(target: String): Triple<String, Int, String>? = runCatching {
        val uri = URI(target)
        val scheme = uri.scheme?.lowercase() ?: return@runCatching null
        if (scheme != "http" && scheme != "https") return@runCatching null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            else -> 80
        }
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        Triple(host, port, path)
    }.getOrNull()

    private const val TARGET_HOST = "okutoon.net"
}
