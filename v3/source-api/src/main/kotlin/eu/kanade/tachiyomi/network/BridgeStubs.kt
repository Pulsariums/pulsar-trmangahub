package eu.kanade.tachiyomi.network

import okhttp3.Call
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable

/**
 * Yalnız DERLEME içindir (compileOnly vendor modülü).
 *
 * Bu dosya Mihon `core/common` içindeki yardımcıların asgari imza kopyasıdır.
 * Modül `compileOnly` tüketildiği için bu gövdeler APK'ya girmez; çalışma
 * anında host (Mihon/Kototoro) kendi sınıflarını sağlar. Amaç, vendored
 * `HttpSource`'un kaynak kodunu Kotlin 2.1 ile derleyebilmektir.
 */
fun GET(url: String, headers: Headers): Request =
    Request.Builder().url(url).headers(headers).build()

interface ProgressListener {
    fun update(bytesRead: Long, contentLength: Long, done: Boolean)
}

class NetworkHelper {
    val client: OkHttpClient get() = OkHttpClient()

    fun defaultUserAgentProvider(): String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
}

fun Call.asObservableSuccess(): Observable<Response> =
    throw UnsupportedOperationException("vendor stub: host sağlar")

suspend fun Call.awaitSuccess(): Response =
    throw UnsupportedOperationException("vendor stub: host sağlar")

fun OkHttpClient.newCachelessCallWithProgress(
    request: Request,
    page: ProgressListener,
    existingSize: Long,
): Call = newCall(request)
