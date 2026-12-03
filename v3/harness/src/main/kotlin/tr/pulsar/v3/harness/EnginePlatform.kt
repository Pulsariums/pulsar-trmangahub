package tr.pulsar.v3.harness

import java.util.concurrent.ConcurrentHashMap

/**
 * HARNESS-JVM §2.2: motor Android tiplerini görmez, bu dar platform yüzeyini görür.
 * Uygulamada AndroidPlatform, harness'ta JvmPlatform.
 */
interface KeyValueStore {
    fun getString(key: String, def: String? = null): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
    fun keys(): Set<String>
}

/** SharedPreferences'ın bellek içi karşılığı (getString / edit().putString().apply()). */
class MapKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    private val map = ConcurrentHashMap<String, String>(initial)

    override fun getString(key: String, def: String?): String? = map[key] ?: def

    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun remove(key: String) {
        map.remove(key)
    }

    override fun keys(): Set<String> = map.keys.toSet()
}

interface EnginePlatform {
    fun prefs(name: String): KeyValueStore
    fun cookies(): MutableMap<String, String>
    val userAgent: String
    fun nowMs(): Long
    fun log(tag: String, msg: String, t: Throwable? = null)
    fun webViewChallenge(url: String): Boolean
}

/**
 * JVM platformu: prefs/cookie bellek içi, WebView yok, log stderr.
 * Saat ve log akışı testte sabitlenebilir; replay deterministik kalır.
 */
class JvmPlatform(
    override val userAgent: String = DEFAULT_USER_AGENT,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val logSink: (String) -> Unit = { line -> System.err.println(line) },
) : EnginePlatform {

    private val stores = ConcurrentHashMap<String, KeyValueStore>()
    private val cookieJar = ConcurrentHashMap<String, String>()

    override fun prefs(name: String): KeyValueStore =
        stores.computeIfAbsent(name) { MapKeyValueStore() }

    override fun cookies(): MutableMap<String, String> = cookieJar

    override fun nowMs(): Long = clockMs()

    override fun log(tag: String, msg: String, t: Throwable?) {
        val suffix = if (t == null) "" else " (${t.javaClass.simpleName}: ${t.message})"
        logSink("$tag: $msg$suffix")
    }

    /** JVM'de cihaz doğrulaması yok; senaryo sahibi cihaz probe'udur. */
    override fun webViewChallenge(url: String): Boolean = false

    companion object {
        const val DEFAULT_USER_AGENT = "PulsarHarness/0.1 (JVM; offline fixture replay)"
    }
}
