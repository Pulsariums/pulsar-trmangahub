package tr.pulsar.v3.extension

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Off-screen WebView isteğinin sonucu. `null` dönüşlerde istek yapılmamış sayılır. */
internal data class WebViewResult(
    val url: String,
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * HTTP/WAF 403 duvarını **gerçek WebView ağıyla** aşan taşıma katmanı.
 *
 * OkHttp aynı isteği atamadığında (403/503 veya ağ hatası) istek off-screen
 * WebView içinde tekrarlanır. WebView, DDoS-Guard/Cloudflare JavaScript
 * kapılarını çalıştırır; çerezler süreç-geneli `CookieManager` üzerinden
 * `PulsarCookieJar` ile paylaşılır. Ana kurallar:
 *
 * - WebView yalnız **ana iş parçacığında** oluşturulur, yüklenir ve yok edilir.
 * - GET: `loadUrl(url, headers)` → `onPageFinished` → `outerHTML` (JSON ise
 *   `innerText`). HTTP durumu `onReceivedHttpError` (API 23+) ile yakalanır.
 * - POST: istek URL'sinin origin'i gerçek ağdan yüklenir (challenge JS burada
 *   çalışır), sonra sayfa içinde `fetch(..., credentials:'include')` çağrılır;
 *   durum/gövde `@JavascriptInterface` köprüsüyle geri gelir.
 * - Aynı host için tek WebView (host başına `Mutex`), aynı istek için tek uçuş.
 * - Timeout 25 sn; WebView yok, timeout, JS hatası veya boş sonuç → `null`.
 */
internal class WebViewTransport(
    private val userAgent: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flights = ConcurrentHashMap<String, Deferred<WebViewResult?>>()
    private val hostGates = ConcurrentHashMap<String, Mutex>()

    /** Sayfayı gerçek WebView ağıyla indirir; gövde HTML (JSON'da metin) olur. */
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): WebViewResult? =
        fetch(GET, url, null, headers)

    /** Origin'i yükleyip aynı origin içinde `fetch` ile POST atar. */
    suspend fun post(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): WebViewResult? = fetch(POST, url, body, headers)

    private suspend fun fetch(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): WebViewResult? {
        val host = hostOf(url) ?: return null
        val key = requestKey(method, url, body)
        val flight = flights[key] ?: run {
            // LAZY: aynı istek zaten uçuştaysa gereksiz WebView açılmaz.
            val created = scope.async(start = CoroutineStart.LAZY) {
                gateFor(host).withLock {
                    if (method == POST) {
                        loadPost(url, body.orEmpty(), headers)
                    } else {
                        loadGet(url, headers)
                    }
                }
            }
            val existing = flights.putIfAbsent(key, created)
            if (existing != null) {
                created.cancel()
                existing
            } else {
                created.invokeOnCompletion { flights.remove(key, created) }
                created.start()
                created
            }
        }
        return try {
            flight.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "WebView taşıma başarısız: $url", e)
            null
        }
    }

    // ------------------------------------------------------------- GET

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun loadGet(
        url: String,
        headers: Map<String, String>,
    ): WebViewResult? = withContext(Dispatchers.Main) {
        val app = HostContext.application() ?: run {
            Log.w(TAG, "WebView taşıma: host Application alınamadı")
            return@withContext null
        }
        val web = runCatching { WebView(app) }.getOrNull() ?: run {
            Log.w(TAG, "WebView taşıma: WebView oluşturulamadı")
            return@withContext null
        }
        try {
            configure(web)
            // WebView trafiği DPI parçalama proxy'sinden geçsin; proxy
            // kurulamazsa mevcut doğrudan ağ davranışı aynen korunur.
            WebViewProxy.ensure()
            // OkHttp jar'ındaki/`network.cookie` tohumu WebView deposuna geçsin.
            seedCookies(url, header(headers, "Cookie"))
            val result = withTimeoutOrNull(timeoutMs) {
                awaitPage(web, url, sanitize(headers))
            }
            flushCookies()
            result
        } finally {
            destroy(web)
        }
    }

    /**
     * Ana çerçeve yüklemesini bekler. `onPageFinished` sonrası DOM okunur;
     * 4xx/5xx durumu API 23+'ta `onReceivedHttpError` ile alınır.
     */
    private suspend fun awaitPage(
        web: WebView,
        url: String,
        headers: Map<String, String>,
    ): WebViewResult? = suspendCancellableCoroutine { continuation ->
        val settled = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        var status = 200
        /** Ana çerçevenin ilk yanıtı `cf-mitigated: challenge` mıydı? */
        var mitigatedChallenge = false
        var deadline = 0L
        var generation = 0
        var pendingProbe: Runnable? = null

        fun finish(result: WebViewResult?) {
            if (continuation.isActive && settled.compareAndSet(false, true)) {
                continuation.resume(result)
            }
        }

        fun readDom(finishedUrl: String?) {
            if (!continuation.isActive || settled.get()) return
            web.evaluateJavascript(PAGE_JS) { raw ->
                if (!continuation.isActive || settled.get()) return@evaluateJavascript
                val payload = decodeJsString(raw)
                val parsed = runCatching { JSONObject(payload.orEmpty()) }.getOrNull()
                val body = parsed?.optString("body").orEmpty()
                val contentType = parsed?.optString("contentType").orEmpty()
                val outHeaders = if (contentType.isNotBlank()) {
                    mapOf("Content-Type" to contentType)
                } else {
                    emptyMap()
                }
                finish(
                    WebViewResult(
                        url = finishedUrl ?: url,
                        status = effectiveStatus(status, body, mitigatedChallenge),
                        body = body,
                        headers = outHeaders,
                    ),
                )
            }
        }

        /**
         * Challenge sayfasındaysa 500 ms'de bir yoklar; challenge çözülünce
         * (işaretler kaybolunca) DOM okunur. Sabit oturma süresi yerine durum
         * yoklaması, yavaş JS kapılarında da 9 sn'ye kadar bekler.
         */
        fun scheduleProbe(finishedUrl: String?) {
            pendingProbe?.let { handler.removeCallbacks(it) }
            val gen = generation
            lateinit var task: Runnable
            task = object : Runnable {
                override fun run() {
                    if (gen != generation) return
                    if (!continuation.isActive || settled.get()) return
                    web.evaluateJavascript(PROBE_JS) { raw ->
                        if (gen != generation) return@evaluateJavascript
                        if (!continuation.isActive || settled.get()) return@evaluateJavascript
                        val waiting = isChallengeState(decodeJsString(raw))
                        if (waiting && SystemClock.elapsedRealtime() < deadline) {
                            handler.postDelayed(task, PROBE_INTERVAL_MS)
                        } else {
                            readDom(finishedUrl)
                        }
                    }
                }
            }
            pendingProbe = task
            handler.postDelayed(task, PROBE_INTERVAL_MS)
        }

        web.webViewClient = object : WebViewClient() {
            // Challenge JS'i 403 sayfasından tekrar yükleyebilir: her ana çerçeve
            // gezinmesinde durum ve bekleme süresi sıfırlanır.
            override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: android.graphics.Bitmap?) {
                status = 200
                mitigatedChallenge = false
                deadline = 0L
                generation++
                pendingProbe?.let { handler.removeCallbacks(it) }
                pendingProbe = null
            }

            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                if (!continuation.isActive || settled.get()) return
                deadline = SystemClock.elapsedRealtime() + CHALLENGE_WAIT_MS
                scheduleProbe(finishedUrl)
            }

            // API 23+. API 21-22'de çağrılmaz; gövde işareti sezgiseli devreye girer.
            @TargetApi(23)
            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: return
                if (code > 0) status = code
                // Çözüm aynı belgede olursa `onPageStarted` gelmez; ilk 403'ün
                // challenge olduğunu bu başlıktan hatırla.
                mitigatedChallenge = (code == 403 || code == 503) &&
                    errorResponse?.responseHeaders?.entries?.any { (name, value) ->
                        name.equals("cf-mitigated", ignoreCase = true) &&
                            value.contains("challenge", ignoreCase = true)
                    } == true
            }

            // API 23+: ana çerçevede taşıma hatası → WebView yolu başarısız.
            @TargetApi(23)
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) finish(null)
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?,
            ) {
                finish(null)
            }
        }

        continuation.invokeOnCancellation {
            settled.set(true)
            handler.removeCallbacksAndMessages(null)
        }
        val loaded = runCatching {
            if (headers.isEmpty()) web.loadUrl(url) else web.loadUrl(url, headers)
        }
        if (loaded.isFailure) finish(null)
    }

    // ------------------------------------------------------------- POST

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun loadPost(
        url: String,
        body: String,
        headers: Map<String, String>,
    ): WebViewResult? = withContext(Dispatchers.Main) {
        val app = HostContext.application() ?: run {
            Log.w(TAG, "WebView taşıma: host Application alınamadı")
            return@withContext null
        }
        val web = runCatching { WebView(app) }.getOrNull() ?: run {
            Log.w(TAG, "WebView taşıma: WebView oluşturulamadı")
            return@withContext null
        }
        try {
            configure(web)
            seedCookies(url, header(headers, "Cookie"))
            // Origin'i gerçekten yükle: DDoS-Guard/CF challenge JS'i burada çalışır,
            // `cf_clearance` gibi çerezler fetch'ten önce depoya yazılır.
            val origin = originOf(url) ?: return@withContext null
            // Toplam süre tek bütçe: origin yüklemesi + fetch birlikte 25 sn.
            val result = withTimeoutOrNull(timeoutMs) {
                if (!awaitPreload(web, origin)) return@withTimeoutOrNull null
                awaitFetch(web, url, body, sanitize(headers))
            }
            flushCookies()
            result
        } finally {
            destroy(web)
        }
    }

    /** Origin sayfasını yükler; HTTP 4xx/5xx olsa bile challenge JS'i çalışmış sayılır. */
    private suspend fun awaitPreload(web: WebView, url: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val settled = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            var deadline = 0L
            var generation = 0
            var pendingProbe: Runnable? = null

            fun finish(ok: Boolean) {
                if (continuation.isActive && settled.compareAndSet(false, true)) {
                    continuation.resume(ok)
                }
            }

            // Challenge işaretleri kaybolana kadar yokla; süre dolarsa fetch yine denenir.
            fun scheduleProbe() {
                pendingProbe?.let { handler.removeCallbacks(it) }
                val gen = generation
                lateinit var task: Runnable
                task = object : Runnable {
                    override fun run() {
                        if (gen != generation) return
                        if (!continuation.isActive || settled.get()) return
                        web.evaluateJavascript(PROBE_JS) { raw ->
                            if (gen != generation) return@evaluateJavascript
                            if (!continuation.isActive || settled.get()) return@evaluateJavascript
                            val waiting = isChallengeState(decodeJsString(raw))
                            if (waiting && SystemClock.elapsedRealtime() < deadline) {
                                handler.postDelayed(task, PROBE_INTERVAL_MS)
                            } else {
                                finish(true)
                            }
                        }
                    }
                }
                pendingProbe = task
                handler.postDelayed(task, PROBE_INTERVAL_MS)
            }

            web.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    // Challenge yeniden yüklediyse ilk sayfanın beklemesi iptal edilir.
                    deadline = 0L
                    generation++
                    pendingProbe?.let { handler.removeCallbacks(it) }
                    pendingProbe = null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!continuation.isActive || settled.get()) return
                    deadline = SystemClock.elapsedRealtime() + PRELOAD_CHALLENGE_WAIT_MS
                    scheduleProbe()
                }

                @TargetApi(23)
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true) finish(false)
                }

                @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?,
                ) {
                    finish(false)
                }
            }

            continuation.invokeOnCancellation {
                settled.set(true)
                handler.removeCallbacksAndMessages(null)
            }
            if (runCatching { web.loadUrl(url) }.isFailure) finish(false)
        }

    /**
     * Sayfa içinde `fetch` çalıştırır. Köprü adı ve token istek başına rastgeledir;
     * sayfadaki başka bir script aynı sonucu üretemez (tek seferlik `settled`).
     */
    private suspend fun awaitFetch(
        web: WebView,
        url: String,
        body: String,
        headers: Map<String, String>,
    ): WebViewResult? = suspendCancellableCoroutine { continuation ->
        val settled = AtomicBoolean(false)
        val token = UUID.randomUUID().toString().replace("-", "")
        val interfaceName = BRIDGE_PREFIX + token

        val bridge = FetchBridge(token) { payload ->
            if (continuation.isActive && settled.compareAndSet(false, true)) {
                val parsed = runCatching { JSONObject(payload) }.getOrNull()
                val status = parsed?.optInt("status", 0) ?: 0
                if (parsed == null || status <= 0) {
                    continuation.resume(null)
                } else {
                    val contentType = parsed.optString("contentType").orEmpty()
                    val outHeaders = if (contentType.isNotBlank()) {
                        mapOf("Content-Type" to contentType)
                    } else {
                        emptyMap()
                    }
                    continuation.resume(
                        WebViewResult(
                            url = parsed.optString("url").ifBlank { url },
                            status = status,
                            body = parsed.optString("body"),
                            headers = outHeaders,
                        ),
                    )
                }
            }
        }

        web.addJavascriptInterface(bridge, interfaceName)
        continuation.invokeOnCancellation {
            settled.set(true)
            // WebView çağrıları UI thread'de olmalı; iptal herhangi bir thread'den gelebilir.
            Handler(Looper.getMainLooper()).post {
                runCatching { web.removeJavascriptInterface(interfaceName) }
            }
        }

        web.evaluateJavascript(buildFetchScript(interfaceName, token, url, body, headers)) { raw ->
            // Script çalışmadıysa (sayfa değişti/yok edildi) köprü hiç çağrılmaz.
            if (raw == null || raw == "null") {
                if (continuation.isActive && settled.compareAndSet(false, true)) {
                    continuation.resume(null)
                }
            }
        }
    }

    // ------------------------------------------------------------- ortak

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(web: WebView) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            // Açıkça istek UA'sı: WebView aksi halde sona "; wv" ekler.
            userAgentString = sanitizeUserAgent(userAgent)
        }
        val manager = runCatching { CookieManager.getInstance() }.getOrNull()
        runCatching { manager?.setAcceptCookie(true) }
        if (manager != null) {
            runCatching { manager.setAcceptThirdPartyCookies(web, true) }
        }
    }

    /**
     * GET'te `Cookie` başlığı `loadUrl`a verilmez; WebView kendi deposundan ekler.
     * OkHttp jar'ı tohum çerezleri buraya yazılır, böylece iki taraf aynı çerezleri görür.
     */
    private fun seedCookies(url: String, raw: String?) {
        if (raw.isNullOrBlank()) return
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val origin = originOf(url) ?: return
        raw.split(';').forEach { part ->
            val pair = part.trim()
            if (pair.isNotEmpty()) {
                runCatching { manager.setCookie(origin, pair) }
            }
        }
    }

    private fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
    }

    private fun destroy(web: WebView) {
        runCatching {
            web.stopLoading()
            web.loadUrl("about:blank")
            web.destroy()
        }
    }

    /** Sunucuya gitmeyen/çakışan başlıklar ayıklanır; `Cookie` ayrıca tohumlanır. */
    private fun sanitize(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.trim().lowercase() !in FORBIDDEN_HEADERS }

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun sanitizeUserAgent(ua: String): String =
        ua.replace("; wv", "", ignoreCase = true)
            .replace(";wv", "", ignoreCase = true)
            .replace(" wv", "", ignoreCase = true)
            .trim()

    private fun gateFor(host: String): Mutex {
        hostGates[host]?.let { return it }
        val created = Mutex()
        return hostGates.putIfAbsent(host, created) ?: created
    }

    private fun requestKey(method: String, url: String, body: String?): String =
        "$method\n$url\n${body?.hashCode() ?: 0}:${body?.length ?: 0}"

    private fun hostOf(url: String): String? = runCatching { URI(url).host }
        .getOrNull()
        ?.lowercase()
        ?.takeIf { it.isNotBlank() }

    private fun originOf(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return@runCatching null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        "$scheme://$host$port/"
    }.getOrNull()

    /**
     * API 21-22'de `onReceivedHttpError` çağrılmaz; 200 görünen bir engel sayfası
     * 403 sayılır ki `execute` mevcut Blocked davranışını korusun.
     *
     * Ters yön de gerekir: CF challenge aynı belgede çözülünce ilk 403 durumu
     * kalır; gövde artık gerçek sayfaysa (challenge ve hard-block işareti yok)
     * durum 200'e çekilir. Aksi halde `tryTransport` çözülmüş sayfayı reddeder.
     */
    private fun effectiveStatus(status: Int, body: String, mitigatedChallenge: Boolean): Int {
        val lower = body.take(BLOCK_SCAN_LIMIT).lowercase()
        if (status == 200) {
            return if (BLOCK_MARKERS.any { lower.contains(it) }) 403 else 200
        }
        if ((status == 403 || status == 503) && mitigatedChallenge &&
            WAIT_MARKERS.none { lower.contains(it) } &&
            HARD_BLOCK_MARKERS.none { lower.contains(it) }
        ) {
            return 200
        }
        return status
    }

    /** `evaluateJavascript` sonucu JSON ile kodlanmış string'dir. */
    private fun decodeJsString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    /** Probe yanıtındaki başlık/gövde hâlâ çözülebilir challenge işareti taşıyor mu? */
    private fun isChallengeState(payload: String?): Boolean {
        if (payload.isNullOrBlank()) return false
        val parsed = runCatching { JSONObject(payload) }.getOrNull() ?: return false
        val probe = (parsed.optString("title") + "\n" + parsed.optString("text")).lowercase()
        return WAIT_MARKERS.any { probe.contains(it) }
    }

    private fun buildFetchScript(
        interfaceName: String,
        token: String,
        url: String,
        body: String,
        headers: Map<String, String>,
    ): String {
        val headerObject = JSONObject()
        headers.forEach { (key, value) -> headerObject.put(key, value) }
        return """
            (function() {
              var done = function(payload) {
                try {
                  window.$interfaceName.postResult(${JSONObject.quote(token)}, JSON.stringify(payload));
                } catch (e) {}
              };
              try {
                fetch(${JSONObject.quote(url)}, {
                  method: 'POST',
                  headers: $headerObject,
                  body: ${JSONObject.quote(body)},
                  credentials: 'include',
                  redirect: 'follow',
                  cache: 'no-store'
                }).then(function(response) {
                  return response.text().then(function(text) {
                    done({
                      status: response.status,
                      url: response.url || '',
                      contentType: response.headers.get('content-type') || '',
                      body: text
                    });
                  });
                }).catch(function(error) {
                  done({status: 0, url: '', contentType: '', body: '', error: String(error)});
                });
              } catch (error) {
                done({status: 0, url: '', contentType: '', body: '', error: String(error)});
              }
              return 'started';
            })()
        """.trimIndent()
    }

    private class FetchBridge(
        private val token: String,
        private val onPayload: (String) -> Unit,
    ) {
        @JavascriptInterface
        fun postResult(token: String, payload: String) {
            if (token != this.token) return
            onPayload(payload)
        }
    }

    companion object {
        private const val TAG = "PulsarWebViewTransport"

        /** GET yüklemesi + POST origin yüklemesi + fetch için toplam üst sınır. */
        const val DEFAULT_TIMEOUT_MS: Long = 25_000L

        private const val GET = "GET"
        private const val POST = "POST"
        private const val BRIDGE_PREFIX = "PulsarTransport_"
        private const val BLOCK_SCAN_LIMIT = 200_000

        /** Challenge durumu yoklama aralığı. */
        private const val PROBE_INTERVAL_MS = 500L

        /** GET'te challenge işaretleri kaybolmazsa en fazla bu kadar beklenir. */
        private const val CHALLENGE_WAIT_MS = 9_000L

        /** POST origin ön yüklemesinde challenge için ayrılan süre. */
        private const val PRELOAD_CHALLENGE_WAIT_MS = 9_000L

        /** `Cookie` ayrı tohumlanır; kalanlar WebView/fetch tarafından yasaklıdır. */
        private val FORBIDDEN_HEADERS = setOf(
            "cookie",
            "host",
            "content-length",
            "connection",
            "user-agent",
            "accept-encoding",
            "origin",
        )

        private val BLOCK_MARKERS = listOf(
            "just a moment",
            "cf_chl",
            "challenge-platform",
            "cf-browser-verification",
            "ddos-guard",
            "checking your browser",
            "sorry, you have been blocked",
            "blocked_why_headline",
            "cf-error-details",
            "attention required",
        )

        /** Çözülebilir JS challenge işaretleri: bunlar varken DOM okunmaz, beklenir. */
        private val WAIT_MARKERS = listOf(
            "just a moment",
            "cf_chl",
            "challenge-platform",
            "cf-browser-verification",
            "ddos-guard",
            "checking your browser",
        )

        /** Challenge dışı kalıcı engel işaretleri: 403 asla 200'e çekilmez. */
        private val HARD_BLOCK_MARKERS = BLOCK_MARKERS - WAIT_MARKERS.toSet()

        /** Challenge durumunu hafifçe yoklar; tam DOM yalnız temizlenince okunur. */
        private const val PROBE_JS =
            "(function(){try{var b=document.body?(document.body.innerText||''):'';" +
                "return JSON.stringify({title:document.title||'',text:b.slice(0,4000)});}" +
                "catch(e){return JSON.stringify({title:'',text:''});}})()"

        /**
         * JSON yanıtında `outerHTML` yerine görünür metin alınır (Chrome JSON
         * görüntüleyicisi JSON'u `<pre>` içine sarar).
         */
        private const val PAGE_JS =
            "(function(){try{var ct=(document.contentType||'').toLowerCase();" +
                "var b='';if(ct.indexOf('json')>=0&&document.body){b=document.body.innerText||'';}" +
                "else if(document.documentElement){b=document.documentElement.outerHTML||'';}" +
                "return JSON.stringify({contentType:ct,body:b});}" +
                "catch(e){return JSON.stringify({contentType:'',body:''});}})()"
    }
}
