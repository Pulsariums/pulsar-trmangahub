/*
 * Pulsar V3 — Görsel Çözüm Hattı (Image Pipeline).
 *
 * Kaynak tasarım: `v3/docs/IMAGE-PIPELINE.md` §2-§7 ve `v3/docs/PARADOX-BEHAVIOR.md`.
 *
 * Kapsam: tipler, resolver arayüzleri, doğrulayıcı ve saf JVM yardımcıları. HTTP taşıma,
 * önbellek ve WebView köprüsü bu dosyanın dışındadır; bu dosya yalnız sözleşmeyi ve
 * doğrulanabilir yardımcıları tanımlar.
 *
 * Bağlayıcı kurallar:
 * - Saf Kotlin/JVM: `android.*` importu yok. Yalnız `java.*` ve `javax.crypto.*`.
 * - `ByteArray` alanları oluşturulurken savunmacı kopyalanır (tasarım §7).
 * - Null/boş girdi istisna fırlatmaz; `Result` veya `PageListResult.Failed` döner.
 * - S4 doğrulaması atlanamaz: sihirli bayt + MIME + boyut + piksel + sha256.
 *
 * Paket notu: Bu dosya görev gereği `tr/pulsar/v3/core/` altında üretildi; ancak aynı
 * dizindeki `EngineContract.kt` `tr.pulsar.v3.core` paketinde `PageRef` ve `ImagePipeline`
 * adlarını tanımlıyor. Aynı pakette yeniden tanımlamak redeclaration hatası olurdu. Bu yüzden
 * görsel hattı kendi `tr.pulsar.v3.core.image` ad alanında tutuldu. Entegrasyonda ya
 * `EngineContract.kt` kendi sözleşmesindeki `app.pulsar.engine` paketine taşınmalı ya da bu
 * dosya `core/image/` dizinine alınmalıdır; ikisi aynı pakette birleştirilmemelidir.
 */
package tr.pulsar.v3.core.image

import tr.pulsar.v3.core.PageRef
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ------------------------------------------------------------------------------------------------
// Sınırlar (tasarım §5 — politika değerleri, ölçüm değil)
// ------------------------------------------------------------------------------------------------

/** Kesin alt sınır: bu değer veya altı placeholder sayılır. */
const val MIN_IMAGE_BYTES: Long = 1_024L

/** Uyarı eşiği: altında kalan görsel reddedilmez, `SMALL_BODY` uyarısı alır. */
const val WARN_IMAGE_BYTES: Long = 32L * 1_024L

/** Üst sınır: aşılırsa gövde okunmaz. */
const val MAX_IMAGE_BYTES: Long = 40L * 1_024L * 1_024L

/** Politika: en az bir kenar bu değerin altındaysa `LOW_RESOLUTION` uyarısı. */
const val MIN_EDGE_PX: Int = 200

// ------------------------------------------------------------------------------------------------
// Evreler ve hata sınıfları (tasarım §2, §6)
// ------------------------------------------------------------------------------------------------

enum class PipelineStage { NORMALIZE, REQUEST, TRANSPORT, DECODE, VALIDATE, PUBLISH }

/**
 * Boru hattı hatası. Her alt tip tek bir [code] taşır; `warning = true` olanlar akışı
 * durdurmaz, sağlık bulgusu olarak raporlanır.
 */
sealed class ImageFailure(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    abstract val stage: PipelineStage
    abstract val code: String
    abstract val retryable: Boolean
    open val needsWebView: Boolean get() = false
    open val warning: Boolean get() = false
}

class UrlInvalid(detail: String, cause: Throwable? = null) :
    ImageFailure("URL_INVALID: $detail", cause) {
    override val stage: PipelineStage = PipelineStage.NORMALIZE
    override val code: String = "URL_INVALID"
    override val retryable: Boolean = false
}

class PolicyBlocked(detail: String) :
    ImageFailure("POLICY_BLOCKED: $detail") {
    override val stage: PipelineStage = PipelineStage.REQUEST
    override val code: String = "POLICY_BLOCKED"
    override val retryable: Boolean = false
}

class HttpStatus(val status: Int, detail: String = "") :
    ImageFailure("HTTP_STATUS[$status]" + (if (detail.isBlank()) "" else ": $detail")) {
    override val stage: PipelineStage = PipelineStage.TRANSPORT
    override val code: String = "HTTP_STATUS"
    override val retryable: Boolean
        get() = status >= 500 || status == 401 || status == 403 || status == 429
}

class TlsFailure(detail: String, cause: Throwable? = null) :
    ImageFailure("TLS_FAIL: $detail", cause) {
    override val stage: PipelineStage = PipelineStage.TRANSPORT
    override val code: String = "TLS_FAIL"
    override val retryable: Boolean = true
}

class TimeoutFailure(detail: String, cause: Throwable? = null) :
    ImageFailure("TIMEOUT: $detail", cause) {
    override val stage: PipelineStage = PipelineStage.TRANSPORT
    override val code: String = "TIMEOUT"
    override val retryable: Boolean = true
}

class ChallengeRequiredFailure(detail: String) :
    ImageFailure("CHALLENGE_REQUIRED: $detail") {
    override val stage: PipelineStage = PipelineStage.DECODE
    override val code: String = "CHALLENGE_REQUIRED"
    override val retryable: Boolean = true
}

class KeyExpired(detail: String) :
    ImageFailure("KEY_EXPIRED: $detail") {
    override val stage: PipelineStage = PipelineStage.DECODE
    override val code: String = "KEY_EXPIRED"
    override val retryable: Boolean = true
}

class RateLimitedFailure(val retryAfterMs: Long = 0L) :
    ImageFailure("RATE_LIMITED: ${retryAfterMs}ms bekle") {
    override val stage: PipelineStage = PipelineStage.DECODE
    override val code: String = "RATE_LIMITED"
    override val retryable: Boolean = false
}

class DecryptFailed(detail: String, cause: Throwable? = null) :
    ImageFailure("DECRYPT_FAILED: $detail", cause) {
    override val stage: PipelineStage = PipelineStage.DECODE
    override val code: String = "DECRYPT_FAILED"
    override val retryable: Boolean = false
    override val needsWebView: Boolean = true
}

class ChecksumFailed(detail: String, cause: Throwable? = null) :
    ImageFailure("CHECKSUM_FAILED: $detail", cause) {
    override val stage: PipelineStage = PipelineStage.DECODE
    override val code: String = "CHECKSUM_FAILED"
    override val retryable: Boolean = false
    override val needsWebView: Boolean = true
}

class ResolverMismatch(detail: String) :
    ImageFailure("RESOLVER_MISMATCH: $detail") {
    override val stage: PipelineStage = PipelineStage.DECODE
    override val code: String = "RESOLVER_MISMATCH"
    override val retryable: Boolean = false
    override val needsWebView: Boolean = true
}

class NotImage(detail: String) :
    ImageFailure("NOT_IMAGE: $detail") {
    override val stage: PipelineStage = PipelineStage.VALIDATE
    override val code: String = "NOT_IMAGE"
    override val retryable: Boolean = false
}

class TruncatedBody(val expectedBytes: Long, val actualBytes: Long) :
    ImageFailure("TRUNCATED_BODY: beklenen $expectedBytes, gelen $actualBytes bayt") {
    override val stage: PipelineStage = PipelineStage.VALIDATE
    override val code: String = "TRUNCATED_BODY"
    override val retryable: Boolean = true
}

class SizeTooSmall(val actualBytes: Long, val minimumBytes: Long) :
    ImageFailure("SIZE_TOO_SMALL: $actualBytes <= $minimumBytes bayt") {
    override val stage: PipelineStage = PipelineStage.VALIDATE
    override val code: String = "SIZE_TOO_SMALL"
    override val retryable: Boolean = false
}

class BodyTooLarge(val actualBytes: Long, val maximumBytes: Long) :
    ImageFailure("BODY_TOO_LARGE: $actualBytes > $maximumBytes bayt") {
    override val stage: PipelineStage = PipelineStage.VALIDATE
    override val code: String = "BODY_TOO_LARGE"
    override val retryable: Boolean = false
}

class HashDuplicate(detail: String) :
    ImageFailure("HASH_DUPLICATE: $detail") {
    override val stage: PipelineStage = PipelineStage.PUBLISH
    override val code: String = "HASH_DUPLICATE"
    override val retryable: Boolean = false
    override val warning: Boolean = true
}

class PageCountMismatch(val expectedPages: Int, val actualPages: Int) :
    ImageFailure("PAGE_COUNT_MISMATCH: beklenen $expectedPages, çözülen $actualPages") {
    override val stage: PipelineStage = PipelineStage.PUBLISH
    override val code: String = "PAGE_COUNT_MISMATCH"
    override val retryable: Boolean = false
    override val warning: Boolean = true
}

// ------------------------------------------------------------------------------------------------
// Sözleşme tipleri (tasarım §7)
// ------------------------------------------------------------------------------------------------

typealias ResolverId = String

/**
 * Sayfa değerinin hangi kaynaktan geldiğini belirtir; S0 normalizasyonunu seçer.
 * `PageRef` tipi sözleşmeden (`tr.pulsar.v3.core.PageRef`) gelir.
 */
enum class PageRefSource { CANVAS_DATA_ENC, IMG_ATTR, PLAIN }

/**
 * S0 sonrası, taşımaya hazır görsel isteği.
 *
 * @property key fragment'tan ayrılan içerik anahtarı (varsa); istek nesnesine bağlanır.
 * @property resolverChain veriden gelen resolver sırası; runtime yalnız kayıt defterinden çözer.
 */
class ImageRequestSpec(
    val url: String,
    val referer: String,
    key: ByteArray? = null,
    val resolverChain: List<ResolverId> = emptyList(),
) {
    /** Savunmacı kopya: çağıranın dizisi sonradan değişse bile spec etkilenmez. */
    val key: ByteArray? = key?.copyOf()

    val hasKey: Boolean get() = key?.isNotEmpty() == true

    companion object {
        /** Null/boş URL'de istisna yerine [Result] döner. */
        fun of(
            url: String?,
            referer: String?,
            key: ByteArray? = null,
            resolverChain: List<ResolverId> = emptyList(),
        ): Result<ImageRequestSpec> {
            if (url.isNullOrBlank()) return Result.failure(UrlInvalid("görsel URL'si boş"))
            val safeReferer = referer?.takeIf { it.isNotBlank() } ?: url
            return Result.success(ImageRequestSpec(url, safeReferer, key, resolverChain.toList()))
        }
    }
}

/**
 * S3 çıktısı: çözülmüş gövde.
 *
 * @property derived şerit geri dizme gibi kayıplı bir işlemden geçtiyse `true`; sha256 türev
 * üzerinden hesaplanır.
 */
class ImageBlob(
    bytes: ByteArray,
    val declaredMime: String? = null,
    val derived: Boolean = false,
) {
    val bytes: ByteArray = bytes.copyOf()

    val size: Int get() = bytes.size

    /** Yeni bir türev gövde üretir; girdi dizisini mutasyona uğratmaz. */
    fun derive(newBytes: ByteArray): ImageBlob =
        ImageBlob(newBytes, declaredMime, derived = true)

    /** Türev gövdeyi açık MIME ile üretir. */
    fun deriveAs(newBytes: ByteArray, mime: String?): ImageBlob =
        ImageBlob(newBytes, mime, derived = true)
}

/**
 * S4 çıktısı: doğrulanmış görsel. `mime` her zaman sihirli bayttan türetilir; başlık
 * çelişkisi yalnız uyarı üretir (tasarım §5).
 */
class VerifiedImage(
    bytes: ByteArray,
    val mime: String,
    val width: Int?,
    val height: Int?,
    val sha256: String,
    val warnings: Set<ImageWarning> = emptySet(),
    val suspect: Boolean = false,
) {
    val bytes: ByteArray = bytes.copyOf()

    val size: Int get() = bytes.size

    val lowResolution: Boolean get() = ImageWarning.LOW_RESOLUTION in warnings
}

enum class ImageWarning {
    MIME_UNEXPECTED,
    MIME_MAGIC_CONFLICT,
    SMALL_BODY,
    LOW_RESOLUTION,
    DERIVED_CONTENT,
    HASH_DUPLICATE,
    PAGE_COUNT_MISMATCH,
}

/** `pageUrls` sonucu. Kilitli bölüm istisna değil, [Locked] döner (tasarım §7). */
sealed interface PageListResult {
    object Locked : PageListResult
    data class Pages(val pages: List<PageRef>) : PageListResult
    data class Failed(val error: ImageFailure) : PageListResult
}

// ------------------------------------------------------------------------------------------------
// Resolver arayüzleri (tasarım §3)
// ------------------------------------------------------------------------------------------------

interface ImageResolver {
    val id: ResolverId
    val stage: PipelineStage
}

/** Sayfa → görsel adresi (`page.img-attr`, `page.canvas-b64-reverse`, `page.plain-img`). */
interface UrlProducer : ImageResolver {
    override val stage: PipelineStage get() = PipelineStage.NORMALIZE

    fun accepts(ref: PageRef): Boolean

    /** Başarısızlık istisna değil [Result] ile taşınır. */
    fun produce(ref: PageRef): Result<List<String>>
}

/** Gövde → görsel (`body.identity`, `body.imip-protector`, `body.imip-strips`). */
interface BodyResolver : ImageResolver {
    override val stage: PipelineStage get() = PipelineStage.DECODE

    fun accepts(blob: ImageBlob): Boolean

    fun resolve(blob: ImageBlob): Result<ImageBlob>
}

/** Bölüm → anahtar (`key.pbkdf2`, `key.chapter-challenge`, `key.vault-unlock`). */
interface KeyResolver : ImageResolver {
    override val stage: PipelineStage get() = PipelineStage.DECODE

    suspend fun resolve(payload: ChapterPayload, ctx: KeyContext): Result<ChapterKey>
}

class ChapterKey(keyBytes: ByteArray) {
    val bytes: ByteArray = keyBytes.copyOf()

    val size: Int get() = bytes.size
}

/**
 * Çözülmüş bölüm payload'ı. Alanlar `InitMangaEncryptedChapter` objesinden gelir; motor
 * yüzeyinde tutulur, siteye özel dallanma yapılmaz.
 */
data class ChapterPayload(
    val ciphertextBase64: String,
    val ivHex: String,
    val cid: Long,
    val e: Long,
    val g: String? = null,
    val nonce: String? = null,
    val decryptionKey: String? = null,
    val saltHex: String? = null,
) {
    fun hasSalt(): Boolean = !saltHex.isNullOrBlank()
}

/** Anahtar çözücüye taşınan istek bağlamı; ağ kapısı runtime'dadır. */
data class KeyContext(
    val chapterUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val timeoutMs: Long = 15_000L,
)

// ------------------------------------------------------------------------------------------------
// S4 doğrulayıcı (tasarım §5)
// ------------------------------------------------------------------------------------------------

interface ImageValidator {
    fun validate(blob: ImageBlob?): Result<VerifiedImage>
}

/**
 * Görsel doğrulayıcı. Dört kontrolü de uygular: sihirli bayt/MIME, boyut, piksel, sha256.
 * Hiçbir hata istisna olarak fırlatılmaz; tümü `Result.failure(ImageFailure)` olur.
 *
 * @param priorHashes aynı bölümde daha önce kabul edilen sha256 değerleri; eşleşme
 * [ImageWarning.HASH_DUPLICATE] uyarısı ve `suspect = true` üretir.
 */
class ImageVerifier(
    private val minBytes: Long = MIN_IMAGE_BYTES,
    private val warnBytes: Long = WARN_IMAGE_BYTES,
    private val maxBytes: Long = MAX_IMAGE_BYTES,
    private val minEdgePx: Int = MIN_EDGE_PX,
) : ImageValidator {

    override fun validate(blob: ImageBlob?): Result<VerifiedImage> =
        verify(blob = blob, contentLength = null, priorHashes = emptySet())

    fun verify(
        blob: ImageBlob?,
        contentLength: Long? = null,
        priorHashes: Set<String> = emptySet(),
    ): Result<VerifiedImage> {
        if (blob == null) return Result.failure(NotImage("gövde yok"))
        val bytes = blob.bytes
        if (bytes.isEmpty()) return Result.failure(NotImage("gövde boş"))

        val actualSize = bytes.size.toLong()
        if (actualSize > maxBytes) return Result.failure(BodyTooLarge(actualSize, maxBytes))
        if (contentLength != null && contentLength >= 0L && contentLength != actualSize) {
            return Result.failure(TruncatedBody(contentLength, actualSize))
        }

        val magic = sniffMagic(bytes)
        val declared = normalizeMime(blob.declaredMime)
        if (magic == ImageFormat.UNKNOWN) {
            val detail = if (declared != null && isBlockedMime(declared)) {
                "Content-Type görsel değil: $declared"
            } else {
                "görsel sihirli baytı yok"
            }
            return Result.failure(NotImage(detail))
        }

        if (actualSize <= minBytes) return Result.failure(SizeTooSmall(actualSize, minBytes))

        val warnings = linkedSetOf<ImageWarning>()
        if (blob.derived) warnings += ImageWarning.DERIVED_CONTENT
        if (declared != null) {
            when {
                !declared.startsWith("image/") -> warnings += ImageWarning.MIME_UNEXPECTED
                declared != magic.mime -> warnings += ImageWarning.MIME_MAGIC_CONFLICT
            }
        }
        if (actualSize < warnBytes) warnings += ImageWarning.SMALL_BODY

        val dimensions = readDimensions(bytes, magic)
        val width = dimensions?.first
        val height = dimensions?.second
        if (width != null && height != null && (width <= 0 || height <= 0)) {
            return Result.failure(NotImage("piksel boyutu geçersiz"))
        }
        if (width != null && height != null && maxOf(width, height) < minEdgePx) {
            warnings += ImageWarning.LOW_RESOLUTION
        }

        val hash = sha256Hex(bytes)
        val duplicate = hash in priorHashes
        if (duplicate) warnings += ImageWarning.HASH_DUPLICATE

        return Result.success(
            VerifiedImage(
                bytes = bytes,
                mime = magic.mime,
                width = width,
                height = height,
                sha256 = hash,
                warnings = warnings,
                suspect = duplicate,
            ),
        )
    }
}

// ------------------------------------------------------------------------------------------------
// Boru hattı kapısı
// ------------------------------------------------------------------------------------------------

/**
 * Runtime görsel hattı.
 *
 * Tasarım §7 `fetch` için `VerifiedImage` ve istisna öngörür; bu dosyada görev kuralı gereği
 * başarısızlık `Result<VerifiedImage>` ile taşınır ve `Result.exceptionOrNull()` her zaman bir
 * [ImageFailure]'dır. `pageUrls` kilitli bölümde istisna fırlatmaz.
 */
interface ImagePipeline {
    suspend fun pageUrls(chapterUrl: String): PageListResult

    suspend fun fetch(spec: ImageRequestSpec): Result<VerifiedImage>
}

// ------------------------------------------------------------------------------------------------
// Yardımcılar
// ------------------------------------------------------------------------------------------------

/**
 * `canvas.imc-protected-canvas[data-enc]` değerini görsel URL'sine çevirir:
 * base64 çöz → baytları ters çevir → katı UTF-8 oku.
 *
 * Boş/geçersiz girdi istisna fırlatmaz; [Result.failure] içinde [UrlInvalid] döner.
 */
fun decodeCanvasEnc(encoded: String?): Result<String> {
    val raw = encoded?.trim()
    if (raw.isNullOrEmpty()) return Result.failure(UrlInvalid("data-enc boş"))

    val decoded = try {
        base64Decode(raw)
    } catch (e: IllegalArgumentException) {
        return Result.failure(UrlInvalid("data-enc base64 çözülemedi", e))
    }
    if (decoded.isEmpty()) return Result.failure(UrlInvalid("data-enc boş gövde"))

    val url = try {
        strictUtf8(decoded.reversedArray())
    } catch (e: CharacterCodingException) {
        return Result.failure(UrlInvalid("data-enc UTF-8 değil", e))
    }
    if (url.isBlank()) return Result.failure(UrlInvalid("data-enc boş URL"))
    return Result.success(url)
}

/**
 * AES-CBC/PKCS7 çözme. Varsayılan dönüşüm `AES/CBC/PKCS5Padding`; JCE'de PKCS5 ve PKCS7
 * aynı padding uygulamasıdır. Anahtar 16/24/32 bayt, IV hex olarak 16 bayt olmalıdır.
 *
 * Tüm hatalar [Result.failure] içinde [DecryptFailed] olarak döner; istisna fırlatılmaz.
 */
fun aesCbcDecrypt(
    ciphertext: ByteArray?,
    key: ByteArray?,
    ivHex: String?,
    transformation: String = "AES/CBC/PKCS5Padding",
): Result<ByteArray> {
    if (ciphertext == null || ciphertext.isEmpty()) {
        return Result.failure(DecryptFailed("şifreli gövde boş"))
    }
    if (key == null || (key.size != 16 && key.size != 24 && key.size != 32)) {
        return Result.failure(DecryptFailed("AES anahtarı 16/24/32 bayt olmalı"))
    }
    val iv = hexToBytes(ivHex) ?: return Result.failure(DecryptFailed("IV hex geçersiz"))
    if (iv.size != 16) {
        return Result.failure(DecryptFailed("IV 16 bayt olmalı, ${iv.size} geldi"))
    }

    return try {
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        Result.success(cipher.doFinal(ciphertext))
    } catch (e: GeneralSecurityException) {
        Result.failure(DecryptFailed("AES-CBC çözme başarısız", e))
    } catch (e: IllegalArgumentException) {
        Result.failure(DecryptFailed("AES dönüşümü geçersiz: $transformation", e))
    }
}

/** Hex metni bayta çevirir; geçersiz/boş/tek uzunlukta `null` döner (istisna yok). */
fun hexToBytes(hex: String?): ByteArray? {
    val value = hex?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return null
    if (value.isEmpty() || value.length % 2 != 0) return null
    val out = ByteArray(value.length / 2)
    for (i in out.indices) {
        val high = Character.digit(value[i * 2], 16)
        val low = Character.digit(value[i * 2 + 1], 16)
        if (high < 0 || low < 0) return null
        out[i] = ((high shl 4) or low).toByte()
    }
    return out
}

/** İlk 12 bayttan biçim çıkarır. Null/boş/kısa/unknown girdide [ImageFormat.UNKNOWN] döner. */
fun sniffMagic(bytes: ByteArray?): ImageFormat {
    if (bytes == null || bytes.size < 3) return ImageFormat.UNKNOWN

    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF

    if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return ImageFormat.JPEG
    if (bytes.size >= 4 && b0 == 0x89 && matchesAscii(bytes, 1, "PNG")) return ImageFormat.PNG
    if (bytes.size >= 4 && matchesAscii(bytes, 0, "GIF8")) return ImageFormat.GIF
    if (bytes.size >= 12 && matchesAscii(bytes, 0, "RIFF") && matchesAscii(bytes, 8, "WEBP")) {
        return ImageFormat.WEBP
    }
    if (bytes.size >= 12 && matchesAscii(bytes, 4, "ftyp")) {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII)
        if (brand == "avif" || brand == "avis" || brand == "av01") return ImageFormat.AVIF
    }
    return ImageFormat.UNKNOWN
}

/**
 * Başlıktan piksel boyutu okur. Okunamazsa `null` döner; bu hata değildir (tasarım §5.3).
 * AVIF için `ispe` kutusu ayrıştırması kapsam dışıdır → `null`.
 */
fun readDimensions(bytes: ByteArray?, format: ImageFormat?): Pair<Int, Int>? {
    if (bytes == null || format == null || bytes.isEmpty()) return null
    return when (format) {
        ImageFormat.JPEG -> jpegDimensions(bytes)
        ImageFormat.PNG -> pngDimensions(bytes)
        ImageFormat.GIF -> gifDimensions(bytes)
        ImageFormat.WEBP -> webpDimensions(bytes)
        ImageFormat.AVIF -> null
        ImageFormat.UNKNOWN -> null
    }
}

enum class ImageFormat(val mime: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
    GIF("image/gif"),
    WEBP("image/webp"),
    AVIF("image/avif"),
    UNKNOWN("application/octet-stream");

    val isImage: Boolean get() = this != UNKNOWN

    companion object {
        fun fromMime(mime: String?): ImageFormat {
            val value = mime?.substringBefore(';')?.trim()?.lowercase() ?: return UNKNOWN
            return when (value) {
                "image/jpeg", "image/jpg", "image/pjpeg" -> JPEG
                "image/png" -> PNG
                "image/gif" -> GIF
                "image/webp" -> WEBP
                "image/avif" -> AVIF
                else -> UNKNOWN
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------
// İç yardımcılar
// ------------------------------------------------------------------------------------------------

private fun base64Decode(value: String): ByteArray {
    val cleaned = value.filterNot { it.isWhitespace() }
    return try {
        Base64.getDecoder().decode(cleaned)
    } catch (first: IllegalArgumentException) {
        Base64.getUrlDecoder().decode(cleaned)
    }
}

private fun strictUtf8(bytes: ByteArray): String {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return decoder.decode(ByteBuffer.wrap(bytes)).toString()
}

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val digits = "0123456789abcdef"
    val out = CharArray(digest.size * 2)
    for (i in digest.indices) {
        val value = digest[i].toInt() and 0xFF
        out[i * 2] = digits[value ushr 4]
        out[i * 2 + 1] = digits[value and 0x0F]
    }
    return String(out)
}

private fun normalizeMime(raw: String?): String? {
    val value = raw?.substringBefore(';')?.trim()?.lowercase()
    return if (value.isNullOrEmpty()) null else value
}

private fun isBlockedMime(mime: String): Boolean =
    mime.startsWith("text/") ||
        mime == "application/json" ||
        mime == "application/xml" ||
        mime == "application/xhtml+xml"

private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 4) return null
    var i = 2
    while (i + 3 < bytes.size) {
        if ((bytes[i].toInt() and 0xFF) != 0xFF) {
            i++
            continue
        }
        val marker = bytes[i + 1].toInt() and 0xFF
        if (marker == 0xFF) {
            i++
            continue
        }
        if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
            i += 2
            continue
        }
        if (marker == 0xD9 || marker == 0xDA) return null

        val segmentLength = readUShortBE(bytes, i + 2)
        if (segmentLength < 2) return null

        val isStartOfFrame = marker in 0xC0..0xC3 ||
            marker in 0xC5..0xC7 ||
            marker in 0xC9..0xCB ||
            marker in 0xCD..0xCF
        if (isStartOfFrame) {
            if (i + 8 >= bytes.size) return null
            val height = readUShortBE(bytes, i + 5)
            val width = readUShortBE(bytes, i + 7)
            return if (width > 0 && height > 0) width to height else null
        }
        i += 2 + segmentLength
    }
    return null
}

private fun pngDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 24) return null
    if (!matchesAscii(bytes, 12, "IHDR")) return null
    val width = readIntBE(bytes, 16)
    val height = readIntBE(bytes, 20)
    return if (width > 0 && height > 0) width to height else null
}

private fun gifDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 10) return null
    val width = readUShortLE(bytes, 6)
    val height = readUShortLE(bytes, 8)
    return if (width > 0 && height > 0) width to height else null
}

private fun webpDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 30) return null
    return when {
        matchesAscii(bytes, 12, "VP8 ") -> {
            val width = readUShortLE(bytes, 26) and 0x3FFF
            val height = readUShortLE(bytes, 28) and 0x3FFF
            if (width > 0 && height > 0) width to height else null
        }
        matchesAscii(bytes, 12, "VP8L") -> {
            val b1 = bytes[21].toInt() and 0xFF
            val b2 = bytes[22].toInt() and 0xFF
            val b3 = bytes[23].toInt() and 0xFF
            val b4 = bytes[24].toInt() and 0xFF
            val width = 1 + ((b1 or (b2 shl 8)) and 0x3FFF)
            val height = 1 + (((b2 ushr 6) or (b3 shl 2) or (b4 shl 10)) and 0x3FFF)
            width to height
        }
        matchesAscii(bytes, 12, "VP8X") -> {
            val width = 1 + readUInt24LE(bytes, 24)
            val height = 1 + readUInt24LE(bytes, 27)
            width to height
        }
        else -> null
    }
}

private fun readIntBE(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

private fun readUShortBE(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or
        (bytes[offset + 1].toInt() and 0xFF)

private fun readUShortLE(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readUInt24LE(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16)

private fun matchesAscii(bytes: ByteArray, offset: Int, expected: String): Boolean {
    if (offset < 0 || offset + expected.length > bytes.size) return false
    for (i in expected.indices) {
        if ((bytes[offset + i].toInt() and 0xFF) != expected[i].code) return false
    }
    return true
}
