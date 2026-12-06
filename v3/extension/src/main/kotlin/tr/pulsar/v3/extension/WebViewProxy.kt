package tr.pulsar.v3.extension

import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * WebView trafiğini [DpiProxyServer] üzerinden geçirir.
 *
 * `ProxyController` süreç genelindedir: bir kez kurulduktan sonra süreç
 * ömrü boyunca açık kalır (`clearProxyOverride` çağrılmaz). Kurulum başarısız
 * olursa `ensure()` false döner ve çağıran mevcut davranışı bozmadan devam eder.
 * `PROXY_OVERRIDE` desteklenmeyen eski WebView'larda da false döner; APK
 * derlenir, yalnız proxy devre dışı kalır.
 */
internal object WebViewProxy {

    private const val TAG = "PulsarWebViewProxy"

    /** Callback gecikirse WebView yüklemesini süresiz bloke etmemek için. */
    private const val CALLBACK_TIMEOUT_MS = 5_000L

    private val mutex = Mutex()

    @Volatile
    private var installed = false

    @Volatile
    private var unsupported = false

    /** Callback'i ana thread'den ayırır; daemon thread süreç kapanışını tutmaz. */
    private val callbackExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pulsar-webview-proxy-cb").apply { isDaemon = true }
    }

    /**
     * Proxy override'ı kurar; idempotent ve eşzamanlı çağrılara karşı korumalı.
     * Başarılıysa bir daha kurmaz. `false` → WebView proxy'siz çalışmaya devam eder.
     */
    suspend fun ensure(): Boolean {
        if (installed) return true
        if (unsupported) return false
        return mutex.withLock {
            if (installed) return@withLock true
            if (unsupported) return@withLock false

            val supported = runCatching {
                WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
            }.getOrDefault(false)
            if (!supported) {
                unsupported = true
                Log.i(TAG, "PROXY_OVERRIDE desteklenmiyor; proxy kurulmadı")
                return@withLock false
            }

            val port = runCatching { DpiProxyServer.start() }.getOrDefault(0)
            if (port <= 0) {
                Log.w(TAG, "yerel DPI proxy başlatılamadı")
                return@withLock false
            }

            val config = ProxyConfig.Builder()
                .addProxyRule("http://127.0.0.1:$port")
                .addBypassRule("<local>")
                .addBypassRule("127.0.0.1")
                .addBypassRule("localhost")
                .build()

            val applied = withTimeoutOrNull(CALLBACK_TIMEOUT_MS) {
                applyOverride(config)
            } ?: false

            if (applied) {
                installed = true
                Log.i(TAG, "proxy kuruldu: 127.0.0.1:$port")
            } else {
                Log.w(TAG, "proxy kurulamadı; WebView doğrudan ağa devam eder")
            }
            applied
        }
    }

    /**
     * `ProxyController.setProxyOverride` callback'i bir `Runnable`dır; başarı
     * bilgisi taşımaz. Çağrı tamamlanınca true'ya çevirir. Çağrı ana thread'de
     * yapılır (API sözleşmesi); callback ayrı daemon executor'da koşar.
     */
    private suspend fun applyOverride(config: ProxyConfig): Boolean =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                try {
                    ProxyController.getInstance().setProxyOverride(
                        config,
                        callbackExecutor,
                    ) {
                        if (continuation.isActive) continuation.resume(true)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "setProxyOverride hatası", e)
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        }
}
