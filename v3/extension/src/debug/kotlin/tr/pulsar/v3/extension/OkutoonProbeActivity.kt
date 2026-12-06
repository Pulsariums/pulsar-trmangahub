package tr.pulsar.v3.extension

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * DEBUG probe: Okutoon okuyucusunda WebView oturumunun OkHttp hattına geçip
 * geçmediğini ölçer.
 *
 * Akış:
 *  1. `WebViewLogin.open(url, ua, timeout=180 sn)` ile görünür CF/login ekranı
 *     açılır; kullanıcı doğrulamayı/girişi yapar.
 *  2. Aynı URL'ye `PulsarCookieJar` kullanan OkHttp istemcisiyle GET atılır.
 *  3. Sonuç `OkutoonProbe` etiketiyle logcat'e ve ekrana yazılır.
 *
 * Yalnız debug derlemesine girer (`src/debug`); release APK'sında yoktur.
 */
class OkutoonProbeActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val url = intent?.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (url.isBlank()) {
            Log.w(TAG, "url extra'sı yok; probe çalıştırılmadı")
            finish()
            return
        }
        val userAgent = intent?.getStringExtra(EXTRA_USER_AGENT)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_USER_AGENT

        statusView = TextView(this).apply {
            setPadding(32, 32, 32, 32)
            textSize = 14f
            text = "Okutoon probe\n$url"
        }
        setContentView(statusView)

        scope.launch {
            var modeResult = ""
            if (intent?.getStringExtra("mode") == "solver") {
                statusView.text = "Off-screen CF solver (45 sn) bekleniyor...\n$url"
                val solved = CfWebViewSolver(45_000L).solve(url, userAgent)
                modeResult = "solver=$solved"
                Log.i(TAG, modeResult)
                statusView.text = "$modeResult\nOkHttp isteği atılıyor..."
            } else {
                statusView.text = "WebView login/CF ekranı bekleniyor...\n$url"
                val login = WebViewLogin.open(url, userAgent, LOGIN_TIMEOUT_MS)
                modeResult = "login=$login"
                Log.i(TAG, modeResult)
                statusView.text = "$modeResult\nOkHttp isteği atılıyor..."
            }
            val result = withContext(Dispatchers.IO) { fetch(url, userAgent) }
            Log.i(
                TAG,
                "status=${result.status} bytes=${result.bytes} has_reader=${result.hasReader}",
            )
            statusView.text = buildString {
                append("url: ").append(url).append('\n')
                append(modeResult).append('\n')
                append("status: ").append(result.status).append('\n')
                append("bytes: ").append(result.bytes).append('\n')
                append("has_reader: ").append(result.hasReader).append('\n')
                if (result.error != null) append("error: ").append(result.error)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun fetch(url: String, userAgent: String): ProbeResult = runCatching {
        val client = OkHttpClient.Builder()
            .cookieJar(PulsarCookieJar())
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.bytes() ?: ByteArray(0)
            val body = String(raw, Charsets.UTF_8)
            ProbeResult(
                status = response.code,
                bytes = raw.size,
                hasReader = body.contains("reader", ignoreCase = true),
            )
        }
    }.getOrElse { error ->
        Log.w(TAG, "OkHttp isteği başarısız", error)
        ProbeResult(status = 0, bytes = 0, hasReader = false, error = error.message)
    }

    private data class ProbeResult(
        val status: Int,
        val bytes: Int,
        val hasReader: Boolean,
        val error: String? = null,
    )

    companion object {
        private const val TAG = "OkutoonProbe"

        /** Görünür login ekranı için geniş süre (WebViewLogin varsayılanı 120 sn). */
        private const val LOGIN_TIMEOUT_MS = 180_000L
        private const val TIMEOUT_SECONDS = 30L

        private const val EXTRA_URL = "url"
        private const val EXTRA_USER_AGENT = "ua"
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
