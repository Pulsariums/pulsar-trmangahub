package tr.pulsar.v3.extension

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Host süreçte (Mihon/Kototoro) çalışan eklenti kodunun `Application` nesnesi.
 *
 * Mihon eklentileri ayrı APK'dır fakat host süreçte yüklenir; `Context` hiçbir
 * API'den geçmez. Bilinen yol `ActivityThread.currentApplication()`dur. Bu bir
 * gizli (greylist) API'dir: ROM/Android sürümüne göre engellenebilir. Alınamazsa
 * WebView yolu kapalı kalır (mevcut 403 davranışı korunur).
 */
internal object HostContext {

    @Volatile
    private var cached: Application? = null

    fun application(): Application? {
        cached?.let { return it }
        val app = runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            val direct = activityThread
                .getMethod("currentApplication")
                .invoke(null) as? Application
            direct ?: runCatching {
                val current = activityThread
                    .getMethod("currentActivityThread")
                    .invoke(null)
                activityThread.getMethod("getApplication").invoke(current) as? Application
            }.getOrNull()
        }.getOrNull()
        if (app != null) cached = app
        return app
    }
}

/**
 * OkHttp ↔ Android WebView çerez köprüsü.
 *
 * WebView `CookieManager` süreç-geneli tek depodur; çözücü WebView'i aynı süreçte
 * açtığı için `cf_clearance` buradan görünür. OkHttp `CookieJar`ları aynı depoya
 * yazar/okur; `BridgeInterceptor` istek başlığına `Cookie` başlığını bu jar'dan
 * ekler. `network.cookie` verisi (varsa) tohum olarak okunur; WebView değeri aynı
 * adlı tohumu ezer.
 */
internal class PulsarCookieJar(
    private val seedCookie: String? = null,
) : CookieJar {

    // Lazy: istemci kurulurken WebView sağlayıcısı yoksa süreç düşmesin.
    private val manager: CookieManager? by lazy {
        runCatching {
            CookieManager.getInstance().also { it.setAcceptCookie(true) }
        }.getOrNull()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val merged = LinkedHashMap<String, Cookie>()
        parse(seedCookie, url).forEach { merged[it.name] = it }
        val raw = runCatching { manager?.getCookie(url.toString()) }.getOrNull().orEmpty()
        parse(raw, url).forEach { merged[it.name] = it }
        return merged.values.toList()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val target = manager ?: return
        val now = System.currentTimeMillis()
        cookies.forEach { cookie ->
            // Cookie.toString() yalnız `ad=değer` döndürür; Path/Domain/Secure/HttpOnly
            // kaybolursa CookieManager çerezi istek yoluna (`/api`) kapsar ve sonraki
            // sayfa isteklerinde (`/manga/...`) göndermez (ör. yaş kapısı PUT çerezi).
            val header = buildString {
                append(cookie.name).append('=').append(cookie.value)
                if (cookie.persistent) {
                    val maxAge = ((cookie.expiresAt - now) / 1000L).coerceAtLeast(0)
                    append("; Max-Age=").append(maxAge)
                }
                append("; Path=").append(cookie.path.ifBlank { "/" })
                if (cookie.domain.isNotBlank()) append("; Domain=").append(cookie.domain)
                if (cookie.secure) append("; Secure")
                if (cookie.httpOnly) append("; HttpOnly")
            }
            runCatching { target.setCookie(url.toString(), header) }
        }
    }

    /** `a=1; b=2` biçimini [Cookie] listesine çevirir; bozuk parçalar atlanır. */
    private fun parse(raw: String?, url: HttpUrl): List<Cookie> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';')
            .mapNotNull { part -> runCatching { Cookie.parse(url, part.trim()) }.getOrNull() }
    }
}

/**
 * Cloudflare/login duvarı işaretleri.
 *
 * Sunucu başlığı tek başına yetmez: `server: cloudflare` her sayfada olabilir;
 * bu yüzden yalnız 403/503 + gövde işareti birlikte challenge sayılır. Hard block
 * (`blocked_why_headline`, `cf-error-details`) challenge değildir; çözücü ve login
 * bu durumda çağrılmaz.
 */
internal object CfDetect {

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun isChallenge(status: Int, headers: Map<String, String>, body: String): Boolean {
        if (status != 403 && status != 503) return false
        val mitigated = header(headers, "cf-mitigated").orEmpty()
        if (mitigated.contains("challenge", ignoreCase = true)) return true
        val isCloudflare = header(headers, "cf-ray") != null ||
            header(headers, "server").orEmpty().contains("cloudflare", ignoreCase = true)
        if (!isCloudflare) return false
        return hasChallengeBody(body)
    }

    fun isHardBlock(body: String): Boolean {
        val lower = body.take(HARD_BLOCK_SCAN_LIMIT).lowercase()
        return lower.contains("blocked_why_headline") ||
            lower.contains("cf-error-details") ||
            lower.contains("attention required")
    }

    /**
     * WAF hard-block yanıtı: gerçek challenge akışı yok, "Sorry, you have been
     * blocked" imzası var ve yanıtta `Cf-Mitigated`/`Set-Cookie` yok.
     *
     * Sadscans gibi bloklarda gövdede `challenge-platform` precursor'ı bulunur;
     * `isChallenge` bunu challenge sanar. Bu kontrol çözücüden **önce** çalışır:
     * hard block'ta WebView açılmaz, 403 gövdesi aynen döner. `Cf-Mitigated:
     * challenge` veya `Set-Cookie` taşıyan gerçek challenge (Ragnar/Seitoon)
     * hard block sayılmaz; çözücü çalışmaya devam eder.
     */
    fun isHardBlockResponse(status: Int, headers: Map<String, String>, body: String): Boolean {
        if (status != 403 && status != 503) return false
        if (header(headers, "cf-mitigated") != null) return false
        if (header(headers, "set-cookie") != null) return false
        if (hasChallengeFlow(body)) return false
        val lower = body.take(HARD_BLOCK_SCAN_LIMIT).lowercase()
        return lower.contains("sorry, you have been blocked") ||
            lower.contains("blocked_why_headline") ||
            lower.contains("cf-error-details") ||
            lower.contains("attention required")
    }

    /** Gövdede gerçek bir CF challenge akışının güçlü işaretleri. */
    private fun hasChallengeFlow(body: String): Boolean {
        val lower = body.take(CHALLENGE_SCAN_LIMIT).lowercase()
        return lower.contains("just a moment") ||
            lower.contains("cf_chl") ||
            lower.contains("cf-browser-verification")
    }

    fun isLoginWall(status: Int, headers: Map<String, String>, body: String): Boolean {
        if (status == 401) return true
        if (status == 403) {
            if (isChallenge(status, headers, body) || isHardBlock(body)) return false
            return true
        }
        // 200 + parola formu: init-manga teması login modalını HER sayfaya
        // gömüyor; parola alanı tek başına login duvarı kanıtı değil.
        val lower = body.take(PASSWORD_SCAN_LIMIT).lowercase()
        val lockCard = lower.contains("lock-card") &&
            (lower.contains("kilitli bölüm") || lower.contains("giriş yapınız"))
        if (lockCard) return true
        return lower.contains("wp-login.php") &&
            (lower.contains("type=\"password\"") || lower.contains("type='password'"))
    }

    private fun hasChallengeBody(body: String): Boolean {
        val lower = body.take(CHALLENGE_SCAN_LIMIT).lowercase()
        return lower.contains("just a moment") ||
            lower.contains("cf_chl") ||
            lower.contains("__cf_chl_opt") ||
            lower.contains("challenge-platform") ||
            lower.contains("cf-browser-verification") ||
            lower.contains("challenge-error-text") ||
            lower.contains("challenge-error-title")
    }

    private const val CHALLENGE_SCAN_LIMIT = 200_000
    private const val HARD_BLOCK_SCAN_LIMIT = 100_000
    private const val PASSWORD_SCAN_LIMIT = 200_000
}

/**
 * Kototoro `WebViewClearanceSolver` modelinin minimal portu.
 *
 * - WebView yalnız ana iş parçacığında oluşturulur/yok edilir; UA isteğin UA'sıdır
 *   (WebView'un `; wv` eklemesi engellenir).
 * - Eski `cf_clearance` silinir; yeni `cf_clearance` görülünce başarı, süre dolarsa
 *   başarısızlık döner. Challenge sayfası bitse de cookie yoksa tekrar denenmez.
 * - Aynı host için tek uçuş vardır; farklı hostlar global kilit nedeniyle sırayla
 *   çözülür (birden çok WebView açılmaz).
 */
internal class CfWebViewSolver(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {

    /** Deneme sonucu; `Skipped` cooldown yazmaz (çözücü hiç açılmadı). */
    private sealed interface SolveOutcome {
        /** Başarılı çözüm ve WebView'a gerçekten uygulanan UA. */
        data class Solved(val userAgent: String) : SolveOutcome
        object Failed : SolveOutcome
        object Skipped : SolveOutcome
    }

    private val flights = ConcurrentHashMap<String, Deferred<SolveOutcome>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()

    /** Host → cooldown bitişi (`elapsedRealtime`). Başarısız çözümde 10 dk. */
    private val cooldowns = ConcurrentHashMap<String, Long>()

    /**
     * CF challenge'ını çözer. Başarıda WebView'a uygulanan UA'yı döndürür:
     * `cf_clearance` UA'ya bağlıdır, yeniden deneme bu UA ile atılmalıdır.
     * `null` = çözüm yok (cooldown/başarısızlık).
     */
    suspend fun solve(url: String, userAgent: String): String? {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase()
        if (host.isNullOrBlank()) return null
        if (coolingDown(host)) return null
        if (!isForeground()) return null
        val flight = flights[host] ?: run {
            val created = scope.async { solveOnce(url, userAgent) }
            val existing = flights.putIfAbsent(host, created)
            if (existing != null) {
                created.cancel()
                existing
            } else {
                created.invokeOnCompletion { flights.remove(host, created) }
                created
            }
        }
        return try {
            when (val outcome = flight.await()) {
                is SolveOutcome.Solved -> {
                    markCooldown(host, SUCCESS_COOLDOWN_MS)
                    outcome.userAgent
                }
                SolveOutcome.Failed -> {
                    // Gerçek deneme başarısız (timeout/WebView hatası): aynı
                    // hostta 10 dk boyunca tekrar 22 s harcanmaz.
                    markCooldown(host, FAIL_COOLDOWN_MS)
                    null
                }
                // Ön plan değil / Application alınamadı: deneme yapılmadı,
                // cooldown yazılmaz; kullanıcı ön plana dönünce çözülebilir.
                SolveOutcome.Skipped -> null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            markCooldown(host, FAIL_COOLDOWN_MS)
            null
        }
    }

    private suspend fun solveOnce(url: String, userAgent: String): SolveOutcome = gate.withLock {
        // Çözücü tile/decode kuyruğuyla kilit paylaşmaz; yalnız kendi `gate`
        // mutex'ini tutar. WebView açmadan önce ön plan kontrolü yapılır.
        if (!isForeground()) return@withLock SolveOutcome.Skipped
        val app = HostContext.application() ?: run {
            Log.w(TAG, "WebView çözücü: host Application alınamadı")
            return@withLock SolveOutcome.Skipped
        }
        withContext(Dispatchers.Main) {
            val web = runCatching { WebView(app) }.getOrNull() ?: run {
                Log.w(TAG, "WebView oluşturulamadı (sağlayıcı yok)")
                return@withContext SolveOutcome.Failed
            }
            val manager = runCatching { CookieManager.getInstance() }.getOrNull()
            if (manager == null) {
                runCatching { web.destroy() }
                return@withContext SolveOutcome.Failed
            }
            val origin = url.substringBefore('#')
            // WebView'a uygulanan gerçek UA; çerez bu değere bağlanır.
            val effectiveUa = sanitizeUserAgent(userAgent)
            val previousClearance = clearanceValue(manager, origin)
            try {
                web.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    // Açıkça istek UA'sı: WebView aksi halde sona "; wv" ekler.
                    userAgentString = effectiveUa
                }
                manager.setAcceptCookie(true)
                manager.setAcceptThirdPartyCookies(web, true)
                // Challenge yüklemesi de DPI parçalama proxy'sinden geçsin;
                // kurulamazsa çözücü eskisi gibi doğrudan ağa çıkar.
                WebViewProxy.ensure()
                removeClearance(manager, origin)
                val solved = withTimeoutOrNull(timeoutMs) {
                    awaitClearance(web, manager, origin, previousClearance)
                } ?: run {
                    Log.w(TAG, "WebView çözücü: cf_clearance gelmedi ($origin)")
                    false
                }
                // Çerez süreç ömründen uzun yaşasın: WebView deposunu diske yaz.
                if (solved) runCatching { manager.flush() }
                if (solved) SolveOutcome.Solved(effectiveUa) else SolveOutcome.Failed
            } finally {
                runCatching {
                    web.stopLoading()
                    web.loadUrl("about:blank")
                    web.destroy()
                }
            }
        }
    }

    /** Host cooldown'ı aktifse çözücü hiç açılmaz. */
    private fun coolingDown(host: String): Boolean {
        val until = cooldowns[host] ?: return false
        if (until <= SystemClock.elapsedRealtime()) {
            cooldowns.remove(host, until)
            return false
        }
        return true
    }

    private fun markCooldown(host: String, durationMs: Long) {
        cooldowns[host] = SystemClock.elapsedRealtime() + durationMs
    }

    /**
     * Süreç ön planda mı? Kütüphane güncellemesi/arka plan senkronizasyonu
     * sırasında WebView açılmasını engeller. Ölçülemezse muhafazakâr davranır:
     * `false` döner, mevcut 403 davranışı korunur.
     */
    private fun isForeground(): Boolean {
        val app = HostContext.application() ?: return false
        return try {
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * `onPageFinished` her sayfada çağrılır; cookie tabanlı başarı için ayrıca
     * 500 ms'lik yoklama vardır (challenge bazen sayfa bitmeden cookie yazar).
     */
    private suspend fun awaitClearance(
        web: WebView,
        manager: CookieManager,
        url: String,
        previousClearance: String?,
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val settled = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        val poll = object : Runnable {
            override fun run() {
                if (!continuation.isActive) return
                if (isFreshClearance(manager, url, previousClearance)) {
                    if (settled.compareAndSet(false, true)) continuation.resume(true)
                    return
                }
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                if (isFreshClearance(manager, url, previousClearance) && settled.compareAndSet(false, true)) {
                    continuation.resume(true)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                // API 23+: ana çerçevede 403/503 challenge sayfasıdır, JS beklenir.
                // Diğer hatalar (ör. 404) burada çözülemez; erken başarısızlık.
                if (request?.isForMainFrame != true) return
                val status = errorResponse?.statusCode ?: 0
                if (status != 403 && status != 503 && settled.compareAndSet(false, true)) {
                    continuation.resume(false)
                }
            }
        }
        continuation.invokeOnCancellation {
            settled.set(true)
            handler.removeCallbacksAndMessages(null)
        }
        handler.postDelayed(poll, POLL_INTERVAL_MS)
        if (runCatching { web.loadUrl(url) }.isFailure &&
            settled.compareAndSet(false, true)
        ) {
            continuation.resume(false)
        }
    }

    private fun clearanceValue(manager: CookieManager, url: String): String? {
        val raw = runCatching { manager.getCookie(url) }.getOrNull().orEmpty()
        return raw.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith(CF_CLEARANCE + "=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Eski `cf_clearance` silinememiş olabilir; bu yüzden "çerez var mı" değil
     * "değer değişti mi" bakılır. Aksi hâlde çözücü challenge'ı hiç yüklemeden
     * eski (farklı UA'ya bağlı) çerezle başarı dönüyordu.
     */
    private fun isFreshClearance(manager: CookieManager, url: String, previous: String?): Boolean {
        val current = clearanceValue(manager, url) ?: return false
        return previous.isNullOrBlank() || current != previous
    }

    /**
     * Eski clearance'ı hem host-only hem alan adı kapsamlı kopyalarıyla siler.
     * `CookieManager.getCookie` yalnız `ad=değer` verdiği için path/domain
     * nitelikleri geri okunamaz; olası her kimlik ayrı ayrı sona erdirilir.
     */
    private fun removeClearance(manager: CookieManager, url: String) {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return
        val tombstones = buildList {
            add("$CF_CLEARANCE=; Max-Age=0; Path=/; Secure")
            for (domain in cookieDomains(host)) {
                add("$CF_CLEARANCE=; Max-Age=0; Path=/; Domain=$domain; Secure")
                add("$CF_CLEARANCE=; Max-Age=0; Path=/; Domain=.$domain; Secure")
            }
        }
        tombstones.forEach { tombstone ->
            runCatching { manager.setCookie(url, tombstone) }
        }
    }

    /** `www.site.com` → [www.site.com, site.com]; `.com.tr` gibi çift uzantı korunur. */
    private fun cookieDomains(host: String): List<String> {
        val parts = host.split('.')
        if (parts.size < 2) return emptyList()
        val lastTwo = parts.takeLast(2).joinToString(".")
        val lastThree = if (parts.size >= 3) parts.takeLast(3).joinToString(".") else lastTwo
        val secondLast = parts[parts.size - 2]
        val last = parts.last()
        val isDoubleTld = secondLast in DOUBLE_TLD && last.length == 2
        return listOf(host, if (isDoubleTld) lastThree else lastTwo).distinct()
    }

    /** UA birebir korunur; default WebView UA'sındaki `; wv` de gerekir. */
    private fun sanitizeUserAgent(ua: String): String = ua.trim()

    companion object {
        private const val TAG = "PulsarCfWebView"

        /** Okutoon gibi Turnstile'ı 20-30 sn süren siteler için 45 sn. */
        const val DEFAULT_TIMEOUT_MS: Long = 45_000L

        /** Başarısız çözümden sonra aynı hostta 10 dk yeni WebView açılmaz. */
        private const val FAIL_COOLDOWN_MS: Long = 10L * 60L * 1_000L

        /** Başarılı çözümden sonra çerez taze; kısa koruma yeter. */
        private const val SUCCESS_COOLDOWN_MS: Long = 60L * 1_000L

        private const val POLL_INTERVAL_MS = 500L
        private const val CF_CLEARANCE = "cf_clearance"
        private val DOUBLE_TLD = setOf("com", "co", "org", "net", "edu", "gov")
    }
}

/**
 * Kaynak bazlı WebView desteği: off-screen CF çözücü ve görünür login yolu.
 *
 * İki yol ayrıdır: çözücü cookie üretir; login kullanıcının hesabına girer.
 * Her ikisi de `network` bayraklarıyla kapalıdır (varsayılan false).
 */
internal class CfWebViewSupport(
    private val network: RuntimeNetwork,
) {

    private val solver by lazy { CfWebViewSolver() }

    /** Başarıda WebView'a uygulanan UA'yı döndürür; çerez bu UA'ya bağlıdır. */
    suspend fun solveChallenge(url: String, userAgent: String): String? =
        if (!network.cfWebview) null else solver.solve(url, userAgent)

    suspend fun login(url: String, userAgent: String): Boolean =
        if (!network.webviewLogin) false else WebViewLogin.open(url, userAgent)
}
