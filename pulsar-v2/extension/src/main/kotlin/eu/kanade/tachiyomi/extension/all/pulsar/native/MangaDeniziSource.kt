package eu.kanade.tachiyomi.extension.all.pulsar.native

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * MangaDenizi (mangadenizi.net) — native kaynak (2026-11-30 ölçümü).
 *
 * Nuxt 3 sitesi: bölüm listesi HTML'de `<a>` olarak yok. Detay yanıtındaki
 * `<script id="__NUXT_DATA__">` gövdesi **devalue** biçiminde: düz bir dizi;
 * konteynerlerin (obje/dizi) çocukları diziye **indeks**tir, ilkel değerler
 * indekste durur. Kök zinciri `data` -> `{manga: ...}` -> `chapters` taşır.
 * Bölüm sayfası da aynı biçimde `pages` dizisini veriyor; her sayfa
 * `tiled-v1` ile karıştırılmış (grid x grid blok permütasyonu) ve `seed` taşır.
 * Bu yüzden sayfa görselleri istemcide (bu sınıfta) çözülüyor.
 */
class MangaDeniziSource(
    rawConfig: JSONObject,
    lang: String,
) : PulsarSource(rawConfig, lang) {

    /** Karıştırılmış sayfa görselleri: url -> (grid, seed). pageListParse doldurur. */
    @Volatile
    private var scrambleByUrl: Map<String, Pair<Int, Long>> = emptyMap()

    /** tiled-v1 görsellerini çözen istemci; diğer istekler aynen geçer. */
    override val client: OkHttpClient by lazy {
        super.client.newBuilder().addInterceptor(TiledInterceptor()).build()
    }

    // ---- Liste -------------------------------------------------------------

    override fun popularMangaRequest(page: Int): Request = listRequest(page)

    override fun popularMangaParse(response: Response): MangasPage = parseList(doc(response))

    override fun latestUpdatesRequest(page: Int): Request = listRequest(page)

    override fun latestUpdatesParse(response: Response): MangasPage = parseList(doc(response))

    private fun listRequest(page: Int): Request {
        val url = if (page > 1) "$baseUrl/manga?page=$page" else "$baseUrl/manga"
        return Request.Builder().url(url).headers(headers).build()
    }

    private fun parseList(document: Document): MangasPage {
        val cards = document.select("article.manga-card")
        val out = ArrayList<SManga>(cards.size)
        for (card in cards) {
            val links = card.select("a[href*=\"/manga/\"]")
            val href = links.firstOrNull {
                val h = it.attr("href").trim()
                h.contains("/manga/") && h.trimEnd('/') != "/manga"
            }?.attr("href")?.trim() ?: continue
            // Kapak bağlantısının metni yok, başlık ikinci bağlantıda; aria-label yedek.
            val cardTitle = links.asSequence()
                .map { it.text().trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: card.selectFirst("a[aria-label]")?.attr("aria-label")?.trim().orEmpty()
            out.add(
                SManga.create().apply {
                    url = pathOf(href)
                    title = cardTitle.ifBlank { "?" }
                    thumbnail_url = card.selectFirst("img[src*=\"/storage/manga/\"]")?.attr("src")
                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
                },
            )
        }
        // Ölçüm: sayfa başına 15 kart; "dolu sayfa = devamı var" varsayımı güvenli.
        return MangasPage(out, out.isNotEmpty())
    }

    // ---- Arama -------------------------------------------------------------

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val q = query.trim()
        if (q.isEmpty()) return popularMangaRequest(page)
        return Request.Builder()
            .url("$baseUrl/api/search?q=" + URLEncoder.encode(q, "UTF-8"))
            .headers(headers)
            .header("Accept", "application/json")
            .build()
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val text = response.body?.string().orEmpty()
        // Boş sorgu popüler listeye düşer ve HTML döner.
        if (!text.trimStart().startsWith("{")) return parseList(Jsoup.parse(text, baseUrl))
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return MangasPage(emptyList(), false)
        val arr = root.optJSONArray("results") ?: return MangasPage(emptyList(), false)
        val out = ArrayList<SManga>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val href = o.optString("href", "").trim()
            if (!href.contains("/manga/")) continue
            out.add(
                SManga.create().apply {
                    url = pathOf(href)
                    title = o.optString("title", "").trim().ifBlank { "?" }
                    thumbnail_url = o.optString("cover_url", "").trim()
                        .takeIf { it.isNotEmpty() }?.let { absolute(it) }
                },
            )
        }
        return MangasPage(out, false)
    }

    // ---- Detay / bölümler --------------------------------------------------

    override fun mangaDetailsRequest(manga: SManga): Request =
        Request.Builder().url(absolute(manga.url)).headers(headers).build()

    override fun mangaDetailsParse(response: Response): SManga {
        val document = doc(response)
        return SManga.create().apply {
            url = pathOf(response.request.url.encodedPath)
            title = document.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
                ?: document.title().trim().ifBlank { "?" }
            thumbnail_url = document.selectFirst("img[src*=\"/storage/manga/\"]")?.attr("src")
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { absolute(it) }
            description = (document.selectFirst("#detail-panel-intro p")
                ?: document.selectFirst("p.line-clamp-3"))?.text()?.trim()?.ifBlank { null }
        }
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = doc(response)
        val payload = nuxtPayload(document) ?: return emptyList()
        val holder = findEntry(payload, "chapters") ?: return emptyList()
        val arr = arrayAt(payload, holder, "chapters") ?: return emptyList()
        val mangaSlug = response.request.url.encodedPath.trim('/').substringAfterLast('/')
        if (mangaSlug.isEmpty()) return emptyList()
        val out = ArrayList<SChapter>(arr.length())
        for (i in 0 until arr.length()) {
            val o = resolve(payload, arr.opt(i)) as? JSONObject ?: continue
            val slug = o.optString("slug", "").trim()
            if (slug.isEmpty()) continue
            val number = o.optDouble("number", -1.0)
            val rawTitle = o.optString("title", "").trim()
            out.add(
                SChapter.create().apply {
                    url = "/read/$mangaSlug/$slug"
                    name = rawTitle.ifBlank {
                        if (number >= 0.0) "Bölüm ${trimNumber(number)}" else "Bölüm"
                    }
                    chapter_number = number.toFloat()
                    date_upload = isoToMillis(o.optString("published_at", ""))
                },
            )
        }
        // Payload zaten yeniden eskiye sıralı (1193 -> 762); olduğu gibi bırakılır.
        return out.distinctBy { it.url }
    }

    // ---- Okuyucu -----------------------------------------------------------

    override fun pageListRequest(chapter: SChapter): Request =
        Request.Builder().url(absolute(chapter.url)).headers(headers).build()

    override fun pageListParse(response: Response): List<Page> {
        val document = doc(response)
        val payload = nuxtPayload(document) ?: return emptyList()
        val holder = findEntry(payload, "pages") ?: return emptyList()
        val arr = arrayAt(payload, holder, "pages") ?: return emptyList()
        val items = ArrayList<ScrambledPage>(arr.length())
        for (i in 0 until arr.length()) {
            val o = resolve(payload, arr.opt(i)) as? JSONObject ?: continue
            val url = o.optString("image_url", "").trim()
            if (!url.startsWith("http")) continue
            var grid = 0
            var seed = 0L
            val scramble = o.optJSONObject("scramble")
            if (scramble != null && scramble.optString("method", "").trim() == "tiled-v1") {
                grid = scramble.optInt("grid", 0)
                seed = scramble.optLong("seed", 0L)
            }
            items.add(ScrambledPage(o.optInt("page_number", i + 1), url, grid, seed))
        }
        items.sortBy { it.number }

        val scrambled = LinkedHashMap<String, Pair<Int, Long>>()
        val pages = items.mapIndexed { index, item ->
            if (item.grid > 1) scrambled[item.url] = item.grid to item.seed
            Page(index, item.url, item.url)
        }
        // Bölüm değişimi önceki girdileri düşürmesin (indirme/önbellek); üst sınır korunur.
        val merged = LinkedHashMap(scrambleByUrl)
        merged.putAll(scrambled)
        while (merged.size > SCRAMBLE_CACHE_MAX) {
            val oldest = merged.keys.firstOrNull() ?: break
            merged.remove(oldest)
        }
        scrambleByUrl = merged
        return pages
    }

    override fun imageUrlParse(response: Response): String = response.request.url.toString()

    // ---- devalue (Nuxt) çözücü ---------------------------------------------

    private fun nuxtPayload(document: Document): JSONArray? {
        val script = document.selectFirst("script#__NUXT_DATA__") ?: return null
        return runCatching { JSONArray(script.data()) }.getOrNull()
    }

    /** Değeri çözer: Int/Long payload indeksidir, String/Boolean/Double kendisidir. */
    private fun resolve(payload: JSONArray, value: Any?): Any? = when (value) {
        // Dizi/nesne çocukları indekstir: önce payload'da o indekse bakılır.
        is Number -> resolveRef(payload, value, 0)
        is JSONArray, is JSONObject -> resolveValue(payload, value, 0)
        else -> value
    }

    private fun resolveValue(payload: JSONArray, value: Any?, depth: Int): Any? {
        if (depth > MAX_DEPTH) return null
        return when (value) {
            // ["ShallowReactive", n] / ["Reactive", n] / ["Ref", n] ...: ikinci eleman asıl değer.
            is JSONArray -> {
                if (value.length() == 2 && value.opt(0) is String) {
                    resolveRef(payload, value.opt(1), depth + 1)
                } else {
                    val out = JSONArray()
                    for (i in 0 until value.length()) {
                        out.put(resolveRef(payload, value.opt(i), depth + 1) ?: JSONObject.NULL)
                    }
                    out
                }
            }
            is JSONObject -> {
                val out = JSONObject()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out.put(k, resolveRef(payload, value.opt(k), depth + 1) ?: JSONObject.NULL)
                }
                out
            }
            else -> value
        }
    }

    private fun resolveRef(payload: JSONArray, ref: Any?, depth: Int): Any? {
        if (depth > MAX_DEPTH) return null
        val idx = (ref as? Number)?.toInt() ?: return ref
        if (idx < 0 || idx >= payload.length()) return null
        return resolveValue(payload, payload.opt(idx), depth)
    }

    /** Kök `data` zincirini genişlik-öncelikli gezip `key` taşıyan nesneyi bulur. */
    private fun findEntry(payload: JSONArray, key: String): JSONObject? {
        val seen = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        queue.add(0)
        var steps = 0
        while (queue.isNotEmpty() && steps < MAX_WALK_STEPS) {
            steps++
            val idx = queue.removeFirst()
            if (!seen.add(idx)) continue
            val node = payload.opt(idx) ?: continue
            when (node) {
                is JSONObject -> {
                    if (node.has(key)) return node
                    val keys = node.keys()
                    while (keys.hasNext()) enqueueIndex(payload, node.opt(keys.next()), queue)
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) enqueueIndex(payload, node.opt(i), queue)
                }
            }
        }
        return null
    }

    private fun enqueueIndex(payload: JSONArray, value: Any?, queue: ArrayDeque<Int>) {
        val idx = (value as? Number)?.toInt() ?: return
        if (idx >= 0 && idx < payload.length()) queue.add(idx)
    }

    /** [holder]'ın [key] alanı dizinin kendisi ya da diziye indeks olabilir. */
    private fun arrayAt(payload: JSONArray, holder: JSONObject, key: String): JSONArray? {
        val ref = holder.opt(key)
        if (ref is JSONArray) return ref
        val idx = (ref as? Number)?.toInt() ?: return null
        if (idx < 0 || idx >= payload.length()) return null
        return payload.opt(idx) as? JSONArray
    }

    // ---- tiled-v1 çözücü ---------------------------------------------------

    private inner class TiledInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            if (!response.isSuccessful) return response
            val key = request.url.toString()
            val info = scrambleByUrl[key] ?: scrambleByUrl[key.substringBefore('?')] ?: return response
            val contentType = response.body?.contentType()
            if (contentType?.subtype?.contains("gif", ignoreCase = true) == true) return response
            val body = response.body ?: return response
            val bytes = runCatching { body.bytes() }.getOrNull() ?: return response
            // GIF'ler karıştırılmamıştır; ayrıca ne okunabilen ne çözülebilen gövde
            // olduğu gibi döner (istek düşmez). inSampleSize YOK: çözünürlük korunur.
            if (bytes.size < 4 || isGif(bytes)) {
                return response.newBuilder().body(ResponseBody.create(contentType, bytes)).build()
            }
            val source = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                .getOrNull()
                ?: return response.newBuilder()
                    .body(ResponseBody.create(contentType, bytes))
                    .build()
            val fixed = runCatching { descramble(source, info.first, info.second) }.getOrNull()
            if (fixed == null) {
                source.recycle()
                return response.newBuilder()
                    .body(ResponseBody.create(contentType, bytes))
                    .build()
            }
            val out = ByteArrayOutputStream(bytes.size)
            fixed.compress(Bitmap.CompressFormat.PNG, 100, out)
            fixed.recycle()
            source.recycle()
            return response.newBuilder()
                .removeHeader("Content-Type")
                .header("Content-Type", "image/png")
                .body(ResponseBody.create("image/png".toMediaType(), out.toByteArray()))
                .build()
        }
    }

    /**
     * `grid x grid` blok karıştırmasını geri alır. Sütun/satır sayısı
     * `c = min(grid, W, H)`; blok genişlikleri `i*W/c` sınırlarından gelir
     * (son blok kalanı alır, böylece toplam tam W/H olur). Kaynak blokları
     * permütasyon sırasıyla sırayla okunur, kendi doğal konumuna yazılır.
     */
    private fun descramble(source: Bitmap, grid: Int, seed: Long): Bitmap? {
        val width = source.width
        val height = source.height
        if (width < 2 || height < 2) return null
        val c = minOf(grid, width, height)
        if (c < 2) return null

        val colOff = IntArray(c)
        val colLen = IntArray(c)
        for (i in 0 until c) {
            val start = i * width / c
            val end = (i + 1) * width / c
            colOff[i] = start
            colLen[i] = end - start
        }
        val rowOff = IntArray(c)
        val rowLen = IntArray(c)
        for (i in 0 until c) {
            val start = i * height / c
            val end = (i + 1) * height / c
            rowOff[i] = start
            rowLen[i] = end - start
        }

        val mixed = seed.toInt()
        val columns = perm(c, mixed xor 0x85EBCA6B.toInt())
        val rows = perm(c, mixed xor 0x9E3779B9.toInt())

        val px = IntArray(c)
        val pw = IntArray(c)
        var acc = 0
        for (k in 0 until c) {
            px[k] = acc
            pw[k] = colLen[columns[k]]
            acc += colLen[columns[k]]
        }
        val py = IntArray(c)
        val ph = IntArray(c)
        acc = 0
        for (n in 0 until c) {
            py[n] = acc
            ph[n] = rowLen[rows[n]]
            acc += rowLen[rows[n]]
        }

        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        for (n in 0 until c) {
            for (k in 0 until c) {
                val w = pw[k]
                val h = ph[n]
                if (w <= 0 || h <= 0) continue
                canvas.drawBitmap(
                    source,
                    Rect(px[k], py[n], px[k] + w, py[n] + h),
                    Rect(colOff[columns[k]], rowOff[rows[n]], colOff[columns[k]] + w, rowOff[rows[n]] + h),
                    null,
                )
            }
        }
        return out
    }

    /** Fisher-Yates; xorshift32 ile üretilen 32 bit değerler kullanılır. */
    private fun perm(n: Int, seed: Int): IntArray {
        val a = IntArray(n) { it }
        var t = if (seed == 0) 0x92D68CA2.toInt() else seed
        for (i in n - 1 downTo 1) {
            t = xorshift32(t)
            val j = ((t.toLong() and 0xFFFFFFFFL) % (i + 1)).toInt()
            val tmp = a[i]
            a[i] = a[j]
            a[j] = tmp
        }
        return a
    }

    private fun xorshift32(value: Int): Int {
        var t = value
        t = t xor (t shl 13)
        t = t xor (t ushr 17)
        t = t xor (t shl 5)
        return t
    }

    private fun isGif(bytes: ByteArray): Boolean =
        bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()

    // ---- yardımcılar -------------------------------------------------------

    private fun doc(response: Response): Document =
        Jsoup.parse(response.body?.string().orEmpty(), baseUrl)

    private fun pathOf(href: String): String = when {
        href.startsWith("http") -> href.substringAfter(baseUrl.trimEnd('/'), href)
        href.startsWith("/") -> href
        else -> "/$href"
    }

    private fun absolute(u: String): String = when {
        u.startsWith("http") -> u
        u.startsWith("//") -> "https:$u"
        u.startsWith("/") -> baseUrl + u
        else -> "$baseUrl/$u"
    }

    private fun trimNumber(value: Double): String =
        if (value >= 0 && value % 1.0 == 0.0) value.toLong().toString() else value.toString()

    private fun isoToMillis(raw: String): Long {
        val text = raw.trim()
        if (text.length < 19) return 0L
        return runCatching {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.parse(text.substring(0, 19))?.time ?: 0L
        }.getOrDefault(0L)
    }

    private data class ScrambledPage(
        val number: Int,
        val url: String,
        val grid: Int,
        val seed: Long,
    )

    private companion object {
        /** Devalue sarmal/indeks zinciri için döngü koruması. */
        const val MAX_DEPTH = 32

        /** Kök payload'da gezinme sınırı (payload ~9k eleman). */
        const val MAX_WALK_STEPS = 20000

        /** scramble bilgisi bellekte tutulacak en fazla URL sayısı. */
        const val SCRAMBLE_CACHE_MAX = 2000
    }
}
