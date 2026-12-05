package tr.pulsar.v3.extension

import android.os.Process
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import tr.pulsar.v3.core.ImageDecode
import tr.pulsar.v3.core.ImagePipeline
import tr.pulsar.v3.core.ImageRequest
import tr.pulsar.v3.core.TileScramble
import tr.pulsar.v3.engines.mangatr.MtrWasm

/**
 * `tiled-v1` / `mtr_plan` görselleri için 127.0.0.1 HTTP köprüsü.
 *
 * Mihon okuyucusu görseli kendi OkHttp istemcisiyle indirir; `OkHttpImagePipeline`
 * yalnız motorun `ctx.images.load` yolunda çalışır. Bu yüzden eklentinin
 * `imageRequest` tarifine çözülmüş baytları koyacak bir yüzey yoktur. Köprü,
 * Mihon'un indireceği URL'yi loopback'e çevirir: istek buraya gelir, motorun
 * görsel hattı uzak URL'yi tile/plan işaretiyle indirip birleştirir ve
 * PNG olarak yanıtlanır. Sunucu yalnız 127.0.0.1'e bağlanır; dışarıya açılmaz.
 *
 * @property pipeline motorun görsel hattı (`EngineContext.images`).
 */
internal class TileHttpServer(
    private val pipeline: ImagePipeline,
) {

    /** Tek bir sayfanın uzak isteği: URL + başlıklar (tile işareti dâhil). */
    private data class Job(val url: String, val headers: Map<String, String>)

    private val jobs = ConcurrentHashMap<String, Job>()

    /**
     * Sabit 2 işçi + 6 bekleyen istek. Prefetch kaç sayfa isterse istesin aynı
     * anda en fazla 2 görsel hattı çalışır; kuyruk taşarsa bağlantı 503 alır.
     * İşçi thread'leri arka plan önceliğindedir: PNG/decode işi UI thread'iyle
     * eşit CPU payı için yarışmaz.
     */
    private val executor = ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(6),
        { runnable ->
            Thread({
                // Masaüstü/JVM koşucusunda android.os.Process native değil;
                // öncelik ipucu başarısız olsa da işçi thread'i yaşamalı.
                runCatching {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                }
                runnable.run()
            }, "pulsar-tile-http").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    /**
     * Kuyruk taştığında 503 yazacak tek thread. Accept döngüsü socket I/O
     * beklemez; yazma burada yapılır. Bu kuyruk da dolarsa bağlantı kapatılır.
     */
    private val busyResponder = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2),
        { runnable -> Thread(runnable, "pulsar-tile-busy").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private val serverSocket: ServerSocket? = try {
        ServerSocket().apply {
            // 127.0.0.1 sabit: `getLoopbackAddress()` bazı cihazlarda ::1 döner,
            // OkHttp isteği ise 127.0.0.1'e gider.
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), BACKLOG)
        }
    } catch (_: IOException) {
        // Port açılamadıysa çağıran doğrudan (karışık) yola düşer.
        null
    }

    init {
        val server = serverSocket
        if (server != null) {
            Thread({ acceptLoop(server) }, "pulsar-tile-accept").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * İşi kaydeder ve Mihon'un indireceği yerel URL'yi döner.
     * Sunucu açılamadıysa `null` döner.
     */
    fun submit(url: String, headers: Map<String, String>): String? {
        val server = serverSocket ?: return null
        val token = tokenOf(url, headers)
        remember(token, Job(url, LinkedHashMap(headers)))
        return "http://127.0.0.1:${server.localPort}/t/$token"
    }

    private fun remember(token: String, job: Job) {
        jobs[token] = job
        if (jobs.size > MAX_JOBS) {
            // Eski kayıtları at; okuyucu aynı sayfayı yeniden isterse imageRequest
            // işi yeniden kurar, bu yüzden kayıp veri değildir.
            val iterator = jobs.keys.iterator()
            while (jobs.size > MAX_JOBS && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            try {
                executor.execute { handle(client) }
            } catch (_: RejectedExecutionException) {
                // Kuyruk dolu. Accept döngüsü burada socket yazmayı beklemesin:
                // 503 ayrı tek thread'de yazılır, o da doluysa bağlantı kapanır.
                try {
                    busyResponder.execute { respondBusy(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }
    }

    /** Kuyruk taşmasında `503 Service Unavailable` + `Retry-After: 1` yazar. */
    private fun respondBusy(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = BUSY_READ_TIMEOUT_MS
                val input = BufferedInputStream(socket.getInputStream())
                readLine(input) ?: return
                // İstek başlıklarını tüket; GET gövdesi yok.
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }
                val output = BufferedOutputStream(socket.getOutputStream())
                respond(
                    output,
                    503,
                    "text/plain; charset=utf-8",
                    "busy".toByteArray(),
                    retryAfterSeconds = 1,
                )
            }
        } catch (_: IOException) {
            // İstemci bağlantıyı kapattı; yanıt yok.
        }
    }

    private fun handle(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = READ_TIMEOUT_MS
                val input = BufferedInputStream(socket.getInputStream())
                val requestLine = readLine(input) ?: return
                // Başlıkları tüket; GET gövdesi yok.
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }
                val path = requestLine.split(' ').getOrNull(1).orEmpty()
                val token = path.substringBefore('?').removePrefix("/t/")
                val output = BufferedOutputStream(socket.getOutputStream())
                val job = jobs[token]
                if (job == null) {
                    respond(output, 404, "text/plain; charset=utf-8", "not found".toByteArray())
                    return
                }
                try {
                    val image = runBlocking {
                        pipeline.load(
                            ImageRequest(
                                url = job.url,
                                headers = job.headers,
                                decode = ImageDecode.NONE,
                            ),
                        )
                    }
                    respond(output, 200, image.mime ?: "image/png", image.bytes)
                } catch (t: Throwable) {
                    val message = "tile: " + (t.message ?: t.javaClass.simpleName)
                    respond(output, 502, "text/plain; charset=utf-8", message.toByteArray())
                }
            }
        } catch (_: IOException) {
            // İstemci bağlantıyı kapattı; yanıt yok.
        }
    }

    /** `\r\n` (veya `\n`) sonuna kadar okur; sınır aşılırsa `null`. */
    private fun readLine(input: BufferedInputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (buffer.size() < MAX_LINE_BYTES) {
            val value = input.read()
            if (value == -1) {
                return if (buffer.size() == 0) null else String(buffer.toByteArray(), Charsets.ISO_8859_1)
            }
            if (value == '\n'.code) {
                return String(buffer.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }
            buffer.write(value)
        }
        return null
    }

    private fun respond(
        output: BufferedOutputStream,
        code: Int,
        mime: String,
        body: ByteArray,
        retryAfterSeconds: Int? = null,
    ) {
        val reason = when (code) {
            200 -> "OK"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "Bad Gateway"
        }
        val retryAfter = retryAfterSeconds?.let { "Retry-After: $it\r\n" }.orEmpty()
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            retryAfter +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    /**
     * Token uzak URL + iç işaretlerden (tile/plan) türetilir: aynı sayfa aynı
     * token'a düşer, böylece sayfa listesi önbellekten gelse bile iş yeniden
     * kurulabilir. Plan `tk`/`ticket` ile değişebildiği için token'a dâhildir;
     * aksi halde aynı URL'nin farklı planlı iki isteği birbirinin işini ezer.
     */
    private fun tokenOf(url: String, headers: Map<String, String>): String {
        val markers = headers.entries
            .filter {
                it.key.equals(TileScramble.HEADER, ignoreCase = true) ||
                    it.key.equals(MtrWasm.HEADER, ignoreCase = true)
            }
            .sortedBy { it.key.lowercase() }
            .joinToString("\n") { "${it.key.lowercase()}=${it.value}" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$url\n$markers".toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            if (value < 0x10) out.append('0')
            out.append(value.toString(16))
        }
        return out.substring(0, TOKEN_LENGTH)
    }

    private companion object {
        const val MAX_JOBS = 1024
        const val MAX_LINE_BYTES = 8192
        const val READ_TIMEOUT_MS = 30_000
        const val BUSY_READ_TIMEOUT_MS = 5_000
        const val BACKLOG = 16
        const val TOKEN_LENGTH = 32
    }
}
