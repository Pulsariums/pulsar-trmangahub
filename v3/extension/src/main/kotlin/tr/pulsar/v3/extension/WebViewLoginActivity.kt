package tr.pulsar.v3.extension

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * Görünür WebView login/CF ekranı (Kototoro `CloudFlareActivity` modeli).
 *
 * Eklenti APK'sı ayrı bir paket olduğu için bu Activity **eklenti paketinin**
 * sürecinde çalışır; WebView çerez deposu da o paketin `app_webview` dizinidir.
 * Host sürecin `CookieManager` deposuyla otomatik paylaşılmaz. Bu yüzden giriş
 * bitince çerezler `Messenger` (Binder) ile host sürece geri gönderilir; host
 * tarafı bunları kendi `CookieManager`'ına yazar (bkz. [WebViewLogin.open]).
 *
 * `android:exported="true"` zorunludur: host UID'si farklı olduğundan
 * exported olmayan bir Activity'yi başlatamaz. Riskler `webview-cozum.md`de.
 */
class WebViewLoginActivity : Activity() {

    private val proxyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var webView: WebView? = null
    private var messenger: Messenger? = null
    private var targetUrl: String? = null
    private var sent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val url = intent?.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (!url.startsWith("https://", ignoreCase = true) &&
            !url.startsWith("http://", ignoreCase = true)
        ) {
            finish()
            return
        }
        targetUrl = url
        @Suppress("DEPRECATION")
        val reply: Messenger? = intent?.getParcelableExtra<Messenger>(EXTRA_REPLY)
        messenger = reply

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val hint = TextView(this).apply {
            text = "Giriş yapın / doğrulamayı tamamlayın; reklam kapısı çıkarsa " +
                "\"Reklama geç ve oku\" adımlarını geçip bölümü açın. Bitince aşağıdaki düğmeye basın."
            setPadding(24, 24, 24, 12)
        }
        root.addView(hint, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        val web = WebView(this)
        root.addView(
            web,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        val done = Button(this).apply { text = "Tamamla" }
        root.addView(done, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setContentView(root)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            val ua = intent?.getStringExtra(EXTRA_USER_AGENT).orEmpty()
            if (ua.isNotBlank()) userAgentString = ua.trim()
        }
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(web, true) }
        web.webViewClient = WebViewClient()
        // Proxy override WebView yüklemesinden ÖNCE kurulur; kurulamazsa
        // login ekranı eskisi gibi doğrudan ağa çıkar.
        proxyScope.launch {
            WebViewProxy.ensure()
            if (!isFinishing && !isDestroyed) web.loadUrl(url)
        }
        webView = web

        done.setOnClickListener {
            runCatching {
                (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(web.windowToken, 0)
            }
            finishWithCookies()
        }
    }

    /**
     * Çerezleri `flush()` ile diske yazar, host'a ve Activity sonucuna verir.
     * İkinci kez çağrılırsa yalnız `finish()` eder.
     */
    private fun finishWithCookies() {
        if (sent) {
            finish()
            return
        }
        sent = true
        val url = targetUrl.orEmpty()
        val manager = runCatching { CookieManager.getInstance() }.getOrNull()
        runCatching { manager?.flush() }
        val raw = cookiesFor(manager, url, webView?.url)
        // Kök (origin) çerezleri de birleştir: oturum + bölüm kilidi farklı
        // path'lerde (ör. / ve /api/ouo) olabilir; hepsi host deposuna gitsin.
        messenger?.let { reply ->
            runCatching {
                val message = Message.obtain(null, MSG_COOKIES)
                message.data.putString(KEY_URL, url)
                message.data.putString(KEY_COOKIES, raw)
                reply.send(message)
            }
        }
        setResult(RESULT_OK, Intent().putExtra(KEY_COOKIES, raw))
        finish()
    }

    /** Hedef URL, sayfanın son URL'si ve origin için tüm çerezleri ad bazında birleştirir. */
    private fun cookiesFor(manager: CookieManager?, target: String, current: String?): String {
        if (manager == null) return ""
        val urls = linkedSetOf<String>()
        if (target.isNotBlank()) {
            urls += target
            originOf(target)?.let { urls += it }
        }
        if (!current.isNullOrBlank() && current.startsWith("http")) {
            urls += current
            originOf(current)?.let { urls += it }
        }
        val merged = LinkedHashMap<String, String>()
        for (page in urls) {
            val raw = runCatching { manager.getCookie(page) }.getOrNull().orEmpty()
            raw.split(';').forEach { part ->
                val pair = part.trim()
                val name = pair.substringBefore('=')
                if (pair.isNotEmpty() && name.isNotEmpty()) merged[name] = pair
            }
        }
        return merged.values.joinToString("; ")
    }

    private fun originOf(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme ?: return@runCatching null
        val host = uri.host ?: return@runCatching null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        "$scheme://$host$port/"
    }.getOrNull()

    override fun onDestroy() {
        proxyScope.cancel()
        val web = webView
        webView = null
        if (web != null) {
            runCatching {
                web.stopLoading()
                web.loadUrl("about:blank")
                web.destroy()
            }
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "tr.pulsar.v3.extension.login.url"
        const val EXTRA_USER_AGENT = "tr.pulsar.v3.extension.login.ua"
        const val EXTRA_REPLY = "tr.pulsar.v3.extension.login.reply"

        const val MSG_COOKIES = 1
        const val KEY_URL = "url"
        const val KEY_COOKIES = "cookies"
    }
}

/**
 * Host süreçten görünür login ekranını açar ve çerezleri host deposuna aktarır.
 *
 * Akış:
 *  1. Host `Application` alınır ([HostContext]); yoksa false.
 *  2. Eklenti paketindeki [WebViewLoginActivity] `BuildConfig.APPLICATION_ID` ile
 *     açıkça başlatılır (`FLAG_ACTIVITY_NEW_TASK`).
 *  3. Activity kapanınca `Messenger` ile gelen çerez metni host
 *     `CookieManager.setCookie` ile yazılır ve `flush()` edilir.
 *  4. Yalnız bir kez tekrar denenir; kullanıcı iptal ederse/çerez boşsa false.
 */
internal object WebViewLogin {

    suspend fun open(
        url: String,
        userAgent: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Boolean {
        val context = HostContext.application() ?: return false
        val thread = HandlerThread("pulsar-webview-login").apply { start() }
        try {
            val result = CompletableDeferred<String?>()
            val handler = Handler(thread.looper) { message ->
                if (message.what == WebViewLoginActivity.MSG_COOKIES) {
                    result.complete(message.data.getString(WebViewLoginActivity.KEY_COOKIES))
                }
                true
            }
            val intent = Intent().apply {
                setClassName(
                    BuildConfig.APPLICATION_ID,
                    WebViewLoginActivity::class.java.name,
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(WebViewLoginActivity.EXTRA_URL, url)
                putExtra(WebViewLoginActivity.EXTRA_USER_AGENT, userAgent)
                putExtra(WebViewLoginActivity.EXTRA_REPLY, Messenger(handler))
            }
            if (runCatching { context.startActivity(intent) }.isFailure) return false

            val raw = withTimeoutOrNull(timeoutMs) { result.await() }.orEmpty()
            if (raw.isBlank()) return false

            val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
            // Path niteliği taşınmadığı için çerez, URL'nin dizin yoluna yazılmasın:
            // origin (`https://host/`) üzerinden yazılır, varsayılan yol "/" olur.
            val origin = originOf(url)
            raw.split(';').forEach { part ->
                val pair = part.trim()
                if (pair.isNotEmpty()) runCatching { manager.setCookie(origin, pair) }
            }
            runCatching { manager.flush() }
            return true
        } finally {
            thread.quitSafely()
        }
    }

    /** `https://www.site.com/manga/1` → `https://www.site.com/` (port korunur). */
    private fun originOf(url: String): String = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme ?: return@runCatching url
        val host = uri.host ?: return@runCatching url
        val port = if (uri.port > 0) ":${uri.port}" else ""
        "$scheme://$host$port/"
    }.getOrDefault(url)

    /** Kullanıcı görünür ekranda giriş yapacağı için süre geniştir. */
    const val DEFAULT_TIMEOUT_MS: Long = 120_000L
}
