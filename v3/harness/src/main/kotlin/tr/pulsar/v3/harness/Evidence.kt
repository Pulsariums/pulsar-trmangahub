package tr.pulsar.v3.harness

import java.security.MessageDigest
import java.util.Locale

/**
 * Kanıt katmanı: JSON yazıcı/okuyucu, NDJSON satırı, redaksiyon ve kanonik run_sha.
 *
 * Bağımlılık yok: kotlinx.serialization yerine küçük ve deterministik bir JSON
 * yazıcı/ayrıştırıcı kullanılır. Böylece fixture replay, harici kütüphane
 * çözülmeden de derlenebilir (HARNESS-JVM §2.1 tablosundaki saf JVM hedefi).
 */
object Json {

    fun write(value: Any?): String {
        val sb = StringBuilder(256)
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(value.toString())
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> sb.append(formatDouble(value))
            is Float -> sb.append(formatDouble(value.toDouble()))
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, v)
                }
                sb.append(']')
            }
            is Array<*> -> writeValue(sb, value.toList())
            else -> writeString(sb, value.toString())
        }
    }

    private fun formatDouble(d: Double): String {
        if (d.isNaN() || d.isInfinite()) return "null"
        return if (d == Math.floor(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch < ' ') {
                    sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }
}

/**
 * Fixture JSON'u için en küçük ayrıştırıcı.
 * Dönüş tipleri: Map<String, Any?>, List<Any?>, String, Long, Double, Boolean, null.
 */
object MiniJson {

    fun parse(text: String): Any? = Parser(text).parseValue()

    private class Parser(private val s: String) {
        private var i = 0

        fun parseValue(): Any? {
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("json: beklenmeyen son")
            return when (s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expectLiteral("true"); true
                }
                'f' -> {
                    expectLiteral("false"); false
                }
                'n' -> {
                    expectLiteral("null"); null
                }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            val map = linkedMapOf<String, Any?>()
            expectRaw('{')
            skipWs()
            if (peek() == '}') {
                i++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expectRaw(':')
                map[key] = parseValue()
                skipWs()
                when (peek()) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return map
                    }
                    else -> throw IllegalArgumentException("json: nesne ayrıştırılamadı")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            val list = mutableListOf<Any?>()
            expectRaw('[')
            skipWs()
            if (peek() == ']') {
                i++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                when (peek()) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return list
                    }
                    else -> throw IllegalArgumentException("json: dizi ayrıştırılamadı")
                }
            }
        }

        private fun parseString(): String {
            expectRaw('"')
            val sb = StringBuilder()
            while (i < s.length) {
                val ch = s[i++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("json: kaçış sonu")
                        when (s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("json: unicode kaçışı kısa")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("json: bilinmeyen kaçış")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("json: kapanmayan string")
        }

        private fun parseNumber(): Any {
            val start = i
            while (i < s.length) {
                val c = s[i]
                if (c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E' || c.isDigit()) i++ else break
            }
            if (start == i) throw IllegalArgumentException("json: sayı bekleniyordu")
            val raw = s.substring(start, i)
            return if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
                raw.toDouble()
            } else {
                raw.toLongOrNull() ?: raw.toDouble()
            }
        }

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun peek(): Char = if (i < s.length) s[i] else '\u0000'

        private fun expectRaw(c: Char) {
            if (i >= s.length || s[i] != c) throw IllegalArgumentException("json: '$c' bekleniyordu")
            i++
        }

        private fun expectLiteral(literal: String) {
            if (!s.startsWith(literal, i)) throw IllegalArgumentException("json: $literal bekleniyordu")
            i += literal.length
        }
    }
}

internal fun jsonMap(v: Any?): Map<String, Any?> = v as? Map<String, Any?> ?: emptyMap()

internal fun jsonList(v: Any?): List<Any?> = v as? List<Any?> ?: emptyList()

internal fun jsonStr(v: Any?): String? = v as? String

internal fun jsonDouble(v: Any?): Double? = (v as? Number)?.toDouble() ?: (v as? String)?.toDoubleOrNull()

internal fun jsonInt(v: Any?): Int? = jsonDouble(v)?.toInt()

internal fun jsonLong(v: Any?): Long? = jsonDouble(v)?.toLong()

internal fun jsonBool(v: Any?): Boolean? = v as? Boolean

/** HARNESS-JVM §4: secret alanlar değer yerine "<redacted:len=N>" taşır. */
object Redaction {

    private val secretNames = setOf(
        "key", "challenge_token", "decryption_key", "cookie", "set-cookie",
        "authorization", "proxy-authorization", "token", "password",
    )

    private val inline = Regex(
        "(?i)(chapter_key|decryption_key|challenge_token|authorization|cookie|token|key)\\s*[=:]\\s*\"?([^\\s,;\"]+)",
    )

    fun isSecretName(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        return secretNames.any { n == it || n.contains(it) }
    }

    fun mask(value: String): String = "<redacted:len=${value.length}>"

    fun headerValue(name: String, value: String): String =
        if (isSecretName(name)) mask(value) else value

    fun headers(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (k, v) -> headerValue(k, v) }

    /** Sorgu parametresi adı secret ise yalnız değeri maskelenir; URL yolu korunur. */
    fun url(raw: String): String {
        val q = raw.indexOf('?')
        if (q < 0) return raw
        val hash = raw.indexOf('#', q)
        val base = raw.substring(0, q)
        val query = if (hash >= 0) raw.substring(q + 1, hash) else raw.substring(q + 1)
        val tail = if (hash >= 0) raw.substring(hash) else ""
        val parts = query.split('&').map { part ->
            val eq = part.indexOf('=')
            if (eq > 0 && isSecretName(part.substring(0, eq))) {
                part.substring(0, eq + 1) + mask(part.substring(eq + 1))
            } else {
                part
            }
        }
        return base + "?" + parts.joinToString("&") + tail
    }

    /** Hata mesajlarında gömülü "key=..." kalıplarını maskeler. */
    fun text(raw: String): String = inline.replace(raw) { m ->
        val name = m.groupValues[1]
        val value = m.groupValues[2]
        "$name=<redacted:len=${value.length}>"
    }
}

object Sha256 {
    fun hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) out.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
        return out.toString()
    }

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))
}

data class HttpRecord(
    val method: String,
    val url: String,
    val status: Int,
    val bytes: Long,
    val ms: Long,
    val contentType: String?,
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "method" to method,
        "url" to Redaction.url(url),
        "status" to status,
        "bytes" to bytes,
        "ms" to ms,
        "content_type" to contentType,
    )
}

data class Assertion(
    val name: String,
    val ok: Boolean,
    val expected: Any?,
    val actual: Any?,
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "ok" to ok,
        "expected" to expected,
        "actual" to actual,
    )
}

/**
 * Hata sınıfı sabitleri (HARNESS-JVM §4).
 *
 * `BLOCKED_AUTH`: site üyelik/giriş duvarı veya 401/403/WAF/Cloudflare gibi
 * oturum/cihaz gerektiren engel. Bu sınıf "bozuk motor" değildir; kapıda FAIL
 * değil BLOCKED sayılır ve ayrı `blocked` sayacına yazılır.
 */
object ErrorKind {
    const val BLOCKED_AUTH = "BLOCKED_AUTH"

    /** Eski kanıtlar `AUTH` yazar; geriye dönük uyum için BLOCKED sayılır. */
    val BLOCKED: Set<String> = setOf(BLOCKED_AUTH, "AUTH", "LOGIN", "BLOCKED")

    fun isBlocked(kind: String?): Boolean = kind != null && kind in BLOCKED
}

data class ScenarioError(
    val kind: String,
    val message: String,
    val detail: String? = null,
    val stackHash: String? = null,
) {
    fun toJson(): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>(
            "kind" to kind,
            "message" to Redaction.text(message),
        )
        if (detail != null) m["detail"] = detail
        if (stackHash != null) m["stack_hash"] = stackHash
        return m
    }
}

data class ScenarioEvidence(
    val id: String,
    val status: String,
    val durationMs: Long,
    val attempts: Int,
    val http: List<HttpRecord>,
    val metrics: Map<String, Any?>,
    val assertions: List<Assertion>,
    val sample: List<Map<String, Any?>> = emptyList(),
    val redactions: List<String> = emptyList(),
    val artifacts: List<String> = emptyList(),
    val error: ScenarioError? = null,
    val skipReason: String? = null,
    val warnings: List<String> = emptyList(),
) {
    fun toJson(): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>(
            "id" to id,
            "status" to status,
            "duration_ms" to durationMs,
            "attempts" to attempts,
            "http" to http.map { it.toJson() },
            "metrics" to metrics,
            "assertions" to assertions.map { it.toJson() },
            "sample" to sample,
            "warnings" to warnings,
        )
        if (redactions.isNotEmpty()) m["redactions"] = redactions
        if (artifacts.isNotEmpty()) m["artifacts"] = artifacts
        if (error != null) m["error"] = error.toJson()
        if (skipReason != null) m["skip_reason"] = skipReason
        return m
    }
}

data class EngineInfo(val id: String, val version: String, val commit: String)

data class SourceInfo(val key: String, val baseUrl: String, val profile: String)

data class EnvInfo(val jdk: String, val os: String, val offline: Boolean)

data class ScenarioVerdict(
    val id: String,
    val status: String,
    val errorKind: String?,
    val errorDetail: String?,
    val skipReason: String?,
)

data class RunEvidence(
    val runId: String,
    val startedAt: String,
    val finishedAt: String,
    val level: String,
    val engine: EngineInfo,
    val source: SourceInfo,
    val env: EnvInfo,
    val scenarios: List<ScenarioEvidence>,
    val gate: String = "",
    val gateReasons: List<String> = emptyList(),
    val runSha: String = "",
) {
    fun verdicts(): List<ScenarioVerdict> = scenarios.map {
        ScenarioVerdict(it.id, it.status, it.error?.kind, it.error?.detail, it.skipReason)
    }

    fun summary(): Map<String, Any?> {
        val pass = scenarios.count { it.status == "PASS" }
        val fail = scenarios.count { it.status == "FAIL" }
        val skip = scenarios.count { it.status == "SKIP" }
        val blocked = scenarios.count {
            it.status == "BLOCKED" ||
                (it.status == "ERROR" && ErrorKind.isBlocked(it.error?.kind))
        }
        val error = scenarios.count {
            it.status == "ERROR" && !ErrorKind.isBlocked(it.error?.kind)
        }
        val warnings = scenarios.flatMap { s -> s.warnings.map { "${s.id}:$it" } }
        return linkedMapOf(
            "pass" to pass,
            "fail" to fail,
            "skip" to skip,
            "blocked" to blocked,
            "error" to error,
            "gate" to gate,
            "gate_reasons" to (gateReasons + warnings).distinct(),
        )
    }

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "schema_version" to 1,
        "run_id" to runId,
        "started_at" to startedAt,
        "finished_at" to finishedAt,
        "level" to level,
        "engine" to linkedMapOf(
            "id" to engine.id,
            "version" to engine.version,
            "commit" to engine.commit,
        ),
        "source" to linkedMapOf(
            "key" to source.key,
            "base_url" to source.baseUrl,
            "profile" to source.profile,
        ),
        "env" to linkedMapOf(
            "jdk" to env.jdk,
            "os" to env.os,
            "offline" to env.offline,
        ),
        "summary" to summary(),
        "scenarios" to scenarios.map { it.toJson() },
        "run_sha" to runSha,
    )
}

data class GateResult(val gate: String, val reasons: List<String>)

/**
 * HARNESS-JVM §5.3. Offline replay'te "fixture yok" kaynaklı ENV/SKIP kapıyı
 * düşürmez; koşu canlı iddiası taşımadığı için bu durum uyarı olarak yazılır.
 * Diğer her ERROR (canlı modda dahil) FAIL'dir.
 */
object Gate {

    private val allowedSkipReasons = setOf(
        "capability_absent", "jvm_unsupported", "no_free_chapter",
        "no_alternate_host", "fixture_absent",
    )

    fun evaluate(verdicts: List<ScenarioVerdict>, offline: Boolean): GateResult {
        val reasons = mutableListOf<String>()
        var hardFail = false
        for (v in verdicts) {
            when (v.status) {
                "FAIL" -> {
                    hardFail = true
                    reasons.add("fail:${v.id}")
                }
                "ERROR" -> {
                    if (ErrorKind.isBlocked(v.errorKind)) {
                        // AUTH/giriş duvarı "bozuk" değil: FAIL değil, ayrı blocked.
                        reasons.add("blocked:${v.id}:${v.errorKind}")
                    } else {
                        val replayMissing = offline && v.errorKind == "ENV" && v.errorDetail == "fixture_absent"
                        if (replayMissing) {
                            reasons.add("replay_missing_fixture:${v.id}")
                        } else {
                            hardFail = true
                            reasons.add("error:${v.id}:${v.errorKind ?: "?"}")
                        }
                    }
                }
                "BLOCKED" -> {
                    val kind = v.errorKind ?: ErrorKind.BLOCKED_AUTH
                    reasons.add("blocked:${v.id}:$kind")
                }
                "SKIP" -> {
                    val reason = v.skipReason ?: "unspecified"
                    if (reason in allowedSkipReasons) {
                        reasons.add("skip:${v.id}:$reason")
                    } else {
                        hardFail = true
                        reasons.add("invalid_skip:${v.id}:$reason")
                    }
                }
            }
        }
        val pass = verdicts.count { it.status == "PASS" }
        val gate = when {
            hardFail -> "FAIL"
            pass == 0 -> "SKIP"
            else -> "PASS"
        }
        return GateResult(gate, reasons.distinct())
    }

    fun fromEvidence(root: Map<String, Any?>, offline: Boolean): GateResult {
        val verdicts = jsonList(root["scenarios"]).map { raw ->
            val m = jsonMap(raw)
            val err = jsonMap(m["error"])
            ScenarioVerdict(
                id = jsonStr(m["id"]) ?: "?",
                status = jsonStr(m["status"]) ?: "ERROR",
                errorKind = jsonStr(err["kind"]),
                errorDetail = jsonStr(err["detail"]),
                skipReason = jsonStr(m["skip_reason"]),
            )
        }
        return evaluate(verdicts, offline)
    }
}

/** run_sha yalnız id/status/metrics/assertions + engine.commit üzerinden hesaplanır. */
fun canonicalPayload(run: RunEvidence): String {
    val scenarioMaps = run.scenarios.sortedBy { it.id }.map { s ->
        linkedMapOf<String, Any?>(
            "id" to s.id,
            "status" to s.status,
            "metrics" to s.metrics.toSortedMap(),
            "assertions" to s.assertions.sortedBy { it.name }.map { a ->
                linkedMapOf<String, Any?>(
                    "name" to a.name,
                    "ok" to a.ok,
                    "expected" to a.expected,
                    "actual" to a.actual,
                )
            },
        )
    }
    return Json.write(
        linkedMapOf(
            "engine_commit" to run.engine.commit,
            "scenarios" to scenarioMaps,
        ),
    )
}

/** QA-MATRIX §6.1 biçimine yakın, satır başına bir senaryo. */
fun ndjson(run: RunEvidence): String = run.scenarios.joinToString("\n") { s ->
    val failed = s.assertions.count { !it.ok }
    Json.write(
        linkedMapOf(
            "run_id" to run.runId,
            "scenario" to s.id,
            "status" to s.status,
            "duration_ms" to s.durationMs,
            "attempts" to s.attempts,
            "assertions_total" to s.assertions.size,
            "assertions_failed" to failed,
            "http" to s.http.map { it.toJson() },
            "metrics" to s.metrics,
            "error" to s.error?.toJson(),
            "skip_reason" to s.skipReason,
        ),
    )
}
