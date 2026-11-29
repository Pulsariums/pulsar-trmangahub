package eu.kanade.tachiyomi.extension.all.pulsar.native

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Base64
import eu.kanade.tachiyomi.extension.all.pulsar.PulsarSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.floor

/**
 * 禁漫天堂 / Jinman Tiantang (jmcomic, 18comic) — Keiyoushi kaynağının native portu.
 *
 * Keiyoushi sürümü `eu.kanade.tachiyomi.extension.zh.jinmantiantang` v1.6.65
 * (kaynak kodu kamuya açık). API sözleşmesi:
 *  - Sunucu listesi şifreli metinden alınır (`newsvr-2025.txt`), alınamazsa sabit liste.
 *  - Her istekte `Token = md5(<ts> + TOKEN_SECRET)`, `Tokenparam = "<ts>,2.1.12"`.
 *  - Yanıt gövdesi Base64 + AES-256-ECB; anahtar `md5(<ts> + TOKEN_SECRET)` (hex ASCII).
 *  - Sayfa görselleri `media/photos` altında ve aid >= 220980 için **satır permütasyonu**
 *    ile karıştırılmış; `DescrambleInterceptor` çözer (GIF'ler dokunulmadan geçer).
 *
 * Web siteleri (18comic.vip vb.) bu ağda Cloudflare arkasında; API düğümleri değil.
 * Uygulamada istekler konak istemciden geçtiği için CF çözücüsü devreye girer.
 */
class JinmanSource(
    rawConfig: JSONObject,
    lang: String,
) : PulsarSource(rawConfig, lang) {

    private val hostIndex = AtomicInteger(0)

    private fun currentHost(): String = HOSTS[hostIndex.get() % HOSTS.size]

    private fun rotateHost() {
        hostIndex.incrementAndGet()
    }

    /** Karıştırılmış sayfa görsellerini çözen istemci. */
    override val client: OkHttpClient by lazy {
        super.client.newBuilder().addInterceptor(DescrambleInterceptor()).build()
    }

    // ---- Liste -------------------------------------------------------------

    override fun popularMangaRequest(page: Int): Request =
        apiRequest("categories/filter", "page" to page.toString(), "c" to "0", "o" to "mv")

    override fun popularMangaParse(response: Response): MangasPage = listParse(response)

    override fun latestUpdatesRequest(page: Int): Request =
        apiRequest("categories/filter", "page" to page.toString(), "c" to "0", "o" to "mr")

    override fun latestUpdatesParse(response: Response): MangasPage = listParse(response)

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        if (query.isBlank()) return popularMangaRequest(page)
        // "JM123" ya da saf sayı: doğrudan albüm
        val numeric = query.removePrefix("JM").removePrefix(":").trim()
        if (query.startsWith("JM", true) || query.all { it.isDigit() }) {
            return apiRequest("album", "id" to numeric)
        }
        return apiRequest(
            "search",
            "search_query" to URLEncoder.encode(query, "UTF-8"),
            "o" to "mr",
            "search_type" to "name",
            "page" to page.toString(),
        )
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val data = decode(response) ?: return MangasPage(emptyList(), false)
        if (data.has("id")) {
            return MangasPage(listOfNotNull(albumToManga(data)), false)
        }
        return listParse(data)
    }

    private fun listParse(response: Response): MangasPage {
        val data = decode(response) ?: return MangasPage(emptyList(), false)
        return listParse(data)
    }

    private fun listParse(data: JSONObject): MangasPage {
        val arr = data.optJSONArray("content") ?: JSONArray()
        val out = ArrayList<SManga>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) continue
            out.add(
                SManga.create().apply {
                    url = "/album/$id/"
                    title = unescape(o.optString("name", "")).ifBlank { "?" }
                    author = o.optString("author", "").trim().ifBlank { null }
                    genre = listOfNotNull(
                        o.optJSONObject("category")?.optString("title")?.takeIf { it.isNotBlank() },
                        o.optJSONObject("category_sub")?.optString("title")?.takeIf { it.isNotBlank() },
                    ).distinct().joinToString(", ").ifBlank { null }
                    thumbnail_url = coverUrl(id)
                },
            )
        }
        return MangasPage(out, arr.length() >= PAGE_SIZE)
    }

    // ---- Detay / bölümler --------------------------------------------------

    override fun mangaDetailsRequest(manga: SManga): Request {
        val id = pathId(manga.url)
        return apiRequest("album", "id" to id)
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val data = decode(response) ?: throw IOException("禁漫: albüm verisi yok")
        return albumToManga(data) ?: throw IOException("禁漫: albüm bulunamadı")
    }

    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun chapterListParse(response: Response): List<SChapter> {
        val data = decode(response) ?: return emptyList()
        val updated = data.optString("addtime", "").toLongOrNull()?.times(1000) ?: 0L
        val series = data.optJSONArray("series") ?: JSONArray()
        if (series.length() == 0) {
            val id = data.optString("id", pathId(response.request.url.encodedPath))
            return listOf(
                SChapter.create().apply {
                    url = "/photo/$id"
                    name = "单章节"
                    date_upload = updated
                },
            )
        }
        val out = ArrayList<SChapter>(series.length())
        for (i in 0 until series.length()) {
            val o = series.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) continue
            val rawName = o.optString("name", "").trim()
            val pos = i + 1
            val prefix = "第${pos}话"
            out.add(
                SChapter.create().apply {
                    url = "/photo/$id"
                    name = if (rawName.isBlank()) prefix else if (rawName.startsWith(prefix)) rawName else "$prefix $rawName"
                    date_upload = if (i == series.length() - 1) updated else 0L
                },
            )
        }
        // Mihon en yeniyi başta bekler.
        return out.asReversed()
    }

    // ---- Okuyucu -----------------------------------------------------------

    override fun pageListRequest(chapter: SChapter): Request {
        val id = pathId(chapter.url)
        return apiRequest("comic_read", "id" to id, "express" to "")
    }

    override fun pageListParse(response: Response): List<Page> {
        val data = decode(response) ?: return emptyList()
        val images = data.optJSONArray("images") ?: return emptyList()
        val out = ArrayList<Page>(images.length())
        for (i in 0 until images.length()) {
            val o = images.optJSONObject(i) ?: continue
            val url = o.optString("image", "").trim()
            if (url.startsWith("http")) out.add(Page(i, url, url))
        }
        return out
    }

    override fun imageUrlParse(response: Response): String = response.request.url.toString()

    // ---- API çekirdeği -----------------------------------------------------

    private fun apiRequest(path: String, vararg params: Pair<String, String>): Request {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val builder = StringBuilder("https://").append(currentHost()).append('/').append(path)
        val sep = StringBuilder("?")
        for ((k, v) in params) {
            builder.append(sep).append(k).append('=').append(v)
            sep.setLength(0)
            sep.append('&')
        }
        builder.append(sep).append("lang=CN")
        return Request.Builder()
            .url(builder.toString())
            .header("Token", md5(ts + TOKEN_SECRET))
            .header("Tokenparam", "$ts,$APP_VERSION")
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0")
            .build()
    }

    /** Yanıtı çözer: `{code, data}`; data metinse AES ile açılır. Hata/503'te host döner. */
    private fun decode(response: Response): JSONObject? {
        val ts = response.request.header("Tokenparam")?.substringBefore(',') ?: return null
        val body = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
        val root = runCatching { JSONObject(body) }.getOrNull()
        if (root == null) {
            rotateHost()
            return null
        }
        if (root.optInt("code", 0) != 200) {
            rotateHost()
            return null
        }
        val raw = root.opt("data")
        val text = when (raw) {
            is String -> runCatching { decrypt(raw, ts + TOKEN_SECRET) }.getOrNull() ?: return null
            is JSONObject -> raw.toString()
            else -> return null
        }
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun albumToManga(data: JSONObject): SManga? {
        val id = data.optString("id", "").trim()
        if (id.isEmpty()) return null
        return SManga.create().apply {
            url = "/album/$id/"
            title = unescape(data.optString("name", "")).ifBlank { "?" }
            author = data.optJSONArray("author")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                    .joinToString(", ").ifBlank { null }
            }
            val tags = data.optJSONArray("tags")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            }.orEmpty()
            genre = tags.joinToString(", ").ifBlank { null }
            status = when {
                tags.any { it.contains("连载") } -> SManga.ONGOING
                tags.any { it.contains("完结") } -> SManga.COMPLETED
                else -> SManga.UNKNOWN
            }
            description = data.optString("description", "").trim().ifBlank { null }
            thumbnail_url = coverUrl(id)
        }
    }

    private fun coverUrl(id: String): String = "https://cdn-msp.$BASE_HOST/media/albums/${id}_3x4.jpg"

    private fun pathId(url: String): String =
        url.trim('/').substringAfterLast('/').substringBefore('?')

    private fun unescape(v: String): String =
        runCatching { Parser.unescapeEntities(v, false) }.getOrDefault(v).trim()

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(b.toInt() and 0xff))
        return sb.toString()
    }

    /** Base64 + AES-256-ECB; anahtar `md5(secret)` hex metninin ASCII baytları. */
    private fun decrypt(data: String, secret: String): String {
        val cipherText = Base64.decode(data, Base64.DEFAULT)
        val key = md5(secret).toByteArray(Charsets.US_ASCII)
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return String(cipher.doFinal(cipherText), Charsets.UTF_8)
    }

    /**
     * Karıştırılmış sayfa görselini çözer (site `scramble_image` algoritması):
     * satır sayısı `2 * (md5(aid + index)[-1] % modulus) + 2`, satırlar ters sırayla
     * yer değiştirir. GIF'ler karıştırılmamıştır, dokunulmaz.
     */
    private class DescrambleInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val url = request.url
            val response = chain.proceed(request)
            val path = url.toString()
            if (!path.contains("media/photos", ignoreCase = true)) return response
            if (path.contains("_3x4.jpg", ignoreCase = true)) return response
            val segments = url.pathSegments
            val aid = segments.getOrNull(segments.size - 2)?.toIntOrNull() ?: return response
            if (aid < SCRAMBLE_ID) return response
            val bytes = runCatching { response.body?.bytes() }.getOrNull() ?: return response
            if (bytes.size >= 3 && bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
            ) {
                return response.newBuilder()
                    .body(ResponseBody.create("image/gif".toMediaType(), bytes))
                    .build()
            }
            val bitmap = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            if (bitmap == null) {
                // Masaüstü çalışma zamanında görsel çözücü yok ("no reader for image"):
                // ham gövde döndürülür, istek düşmez (cihazda çözücü var).
                return response.newBuilder()
                    .body(ResponseBody.create(response.body?.contentType(), bytes))
                    .build()
            }
            val rows = rowsFor(aid, segments.lastOrNull()?.substringBefore('.') ?: "1")
            val fixed = runCatching { descramble(bitmap, rows) }.getOrNull()
            if (fixed == null) {
                return response.newBuilder()
                    .body(ResponseBody.create(response.body?.contentType(), bytes))
                    .build()
            }
            val out = java.io.ByteArrayOutputStream()
            fixed.compress(Bitmap.CompressFormat.JPEG, 90, out)
            fixed.recycle()
            bitmap.recycle()
            return response.newBuilder()
                .body(ResponseBody.create("image/jpeg".toMediaType(), out.toByteArray()))
                .build()
        }

        private fun md5LastChar(value: String): Int {
            val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
            val last = digest.last().toInt() and 0xff
            return last.toString(16).last().code
        }

        private fun rowsFor(aid: Int, index: String): Int {
            val modulus = when {
                aid >= 421926 -> 8
                aid >= 268850 -> 10
                else -> 10
            }
            return 2 * (md5LastChar(aid.toString() + index) % modulus) + 2
        }

        private fun descramble(source: Bitmap, rows: Int): Bitmap {
            val height = source.height
            val width = source.width
            val remainder = height % rows
            val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            for (x in 0 until rows) {
                var copyH = floor(height / rows.toDouble()).toInt()
                var py = copyH * x
                val y = height - (copyH * (x + 1)) - remainder
                if (x == 0) {
                    copyH += remainder
                } else {
                    py += remainder
                }
                val from = Rect(0, y, width, y + copyH)
                val to = Rect(0, py, width, py + copyH)
                canvas.drawBitmap(source, from, to, null)
            }
            return result
        }

        private companion object {
            const val SCRAMBLE_ID = 220980
        }
    }

    private companion object {
        const val APP_VERSION = "2.1.12"
        const val TOKEN_SECRET = "185Hcomic3PAPP7R"
        const val PAGE_SIZE = 80
        const val BASE_HOST = "18comic.vip"

        /** API düğümleri (Keiyoushi yedek listesi); ilk çalışan kullanılır ve hata olursa döner. */
        val HOSTS = listOf(
            "www.cdnhjk.net",
            "www.cdnutc.cc",
            "www.cdngwc.net",
            "www.cdngwc.club",
        )
    }
}
