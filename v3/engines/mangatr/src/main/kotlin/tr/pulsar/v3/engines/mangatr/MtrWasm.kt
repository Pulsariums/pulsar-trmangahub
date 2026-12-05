package tr.pulsar.v3.engines.mangatr

/**
 * `mtr.wasm` (805 B, exports `mtr_plan` + `mtr_sign`) portu.
 *
 * Kanıt: `.work/v3/tamir/mangatr/mtr_plan_vectors.json` (24 vektör, WASM ile 24/24),
 * `.work/v3/tamir/mangatr/mtr_sign_vectors.json` (37 vektör, 37/37).
 *
 * Taşma notu: iki fonksiyon da 32 bit modüler aritmetiktir. Kotlin'de [UInt] çarpımı
 * doğal olarak mod 2^32'dir; `mtr_plan` ara hash'i her bayttan sonra 16 bite maskeler.
 */
object MtrWasm {

    /** Görsel isteğinde plan reçetesini taşıyan iç başlık; sunucuya gönderilmez. */
    const val HEADER: String = "X-Pulsar-Plan"

    // FNV-1a 32 sabitleri (hex, bilerek).
    private const val FNV_OFFSET: UInt = 0x811C9DC5u
    private const val FNV_PRIME: UInt = 0x01000193u

    /** mtr_sign'ın son parçası; WASM veri bölümünde 300..325 aralığında durur. */
    private const val SHIELD: String = "MangaTR_Wasm_Shield_2026!"

    // mtr_plan sabitleri (WASM i32.const değerleri).
    private const val PLAN_LOW_MASK: UInt = 0x3FFFu
    private const val PLAN_LOW_MIN: Int = 2000
    private const val PLAN_LOW_MAX: Int = 8000
    private const val PLAN_LOW_FALLBACK: Int = 5000
    private const val PLAN_SCALE: Int = 5000
    private const val PLAN_DIVISOR: Int = 10000
    private const val PLAN_EDGE_CAP: Int = 10
    private const val PLAN_FLAG_THRESHOLD: UInt = 9u

    /**
     * `mtr_sign(ticket, ts)` — FNV-1a 32.
     *
     * Girdi: `ticket + ":" + decimal(ts) + ":" + SHIELD` (UTF-8). `ts > 0` olmalıdır;
     * WASM'de `ts == 0` bellek kalıntısına bağlıdır, bu port onu kullanmaz.
     */
    fun mtrSign(ticket: String, ts: Long): UInt {
        val input = ticket + ":" + ts.toString() + ":" + SHIELD
        var h = FNV_OFFSET
        for (b in input.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and 0xFF).toUInt()
            h *= FNV_PRIME
        }
        return h
    }

    /**
     * `mtr_plan(idx, tk, ticketPtr, ticketLen, w, h, outPtr)` portu.
     *
     * WASM çıktısı 7 int32: `[w1, w2, flip1, flip2, flag, sx1, sx2]`.
     * - `idx`: 0 tabanlı sayfa indeksi (WASM'de `decimal(idx)` hash'e girer).
     * - `tk`: panel yanıtındaki sayfa anahtarı (u32).
     * - `ticket`: `MTR_BATCH_TICKETS[floor(idx/3)]`; ASCII hex string.
     * - `w`, `h`: çözülmüş görsel boyutu. **`h` algoritmada kullanılmaz** (WASM okumaz).
     *
     * Algoritma (WASM fonksiyon #1 + yardımcı #0):
     * ```
     * key = FNV1a16(decimal(idx) + ":" + ticket)
     * mix = tk XOR key
     * hi  = mix >>> 14
     * low = mix AND 0x3FFF
     * if (low < 2000 || low > 8000) low = 5000
     * w1  = (w * low + 5000) / 10000          // i32.div_u
     * edge = min(w / 2, 10)
     * w1  = clamp(w1, edge, w - edge)
     * w2  = w - w1
     * flip1 = hi % 3 + 1
     * flip2 = (hi / 3) % 3 + 1
     * flag  = hi >= 9
     * sx1 = flag ? w2 : 0 ; sx2 = flag ? 0 : w1
     * ```
     */
    fun mtrPlan(idx: Int, tk: UInt, ticket: String, w: Int, h: Int): IntArray {
        // h bilerek okunmaz: WASM gövdesi arg5'i hiç yüklemez (kanıt: vektörlerde
        // aynı (idx, tk, ticket, w) farklı h ile aynı çıktıyı verir).

        val key = fnv1a16((idx.toString() + ":" + ticket).toByteArray(Charsets.UTF_8))
        val mix = tk xor key
        val hi = mix shr 14
        var low = (mix and PLAN_LOW_MASK).toInt()
        if (low < PLAN_LOW_MIN || low > PLAN_LOW_MAX) low = PLAN_LOW_FALLBACK

        var w1 = ((w.toUInt() * low.toUInt() + PLAN_SCALE.toUInt()) / PLAN_DIVISOR.toUInt()).toInt()
        val edge = minOf(w.toUInt() / 2u, PLAN_EDGE_CAP.toUInt()).toInt()
        if (w1 < edge) w1 = edge
        if (w1 > w - edge) w1 = w - edge
        val w2 = w - w1

        val flip1 = (hi % 3u).toInt() + 1
        val flip2 = ((hi / 3u) % 3u).toInt() + 1
        val flag = if (hi >= PLAN_FLAG_THRESHOLD) 1 else 0
        val sx1 = if (flag == 1) w2 else 0
        val sx2 = if (flag == 1) 0 else w1

        return intArrayOf(w1, w2, flip1, flip2, flag, sx1, sx2)
    }

    /**
     * Görev sözleşmesindeki `mtrPlan(w, h)` imzası.
     *
     * Sabit nötr argümanlar kullanır (`idx=0`, `tk=0`, `ticket=""`). Gerçek sayfa planı
     * için [mtrPlan] tam imzası kullanılır; çünkü plan `tk` ve `ticket`'a da bağlıdır
     * (WASM'de 7 argümandan `h` dışındakiler okunur).
     */
    fun mtrPlan(w: Int, h: Int): IntArray = mtrPlan(0, 0u, "", w, h)

    /** Plan başlığında taşınan ham reçete; genişlik çözümden sonra bilinir. */
    fun planRecipe(idx: Int, tk: UInt, ticket: String): String =
        "mtrv1:$idx:${tk.toString()}:$ticket"

    /** 7 int'i başlık değerine çevirir: `w1,w2,flip1,flip2,flag,sx1,sx2`. */
    fun planVector(plan: IntArray): String = plan.joinToString(",")

    /** `mtrv1:idx:tk:ticket` reçetesi. */
    data class Recipe(val idx: Int, val tk: UInt, val ticket: String)

    /**
     * Görsel hattının `X-Pulsar-Plan` başlığından okuduğu reçeteyi çözer.
     *
     * Boş, yanlış sürüm, negatif indeks veya sayısal olmayan `tk`/`idx` için `null`.
     * `ticket` ASCII hex string'idir; ':' içermez, bu yüzden `limit = 4` güvenlidir.
     */
    fun parseRecipe(value: String?): Recipe? {
        val fields = value?.trim()?.split(':', limit = 4) ?: return null
        if (fields.size != 4 || fields[0] != "mtrv1") return null
        val idx = fields[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val tk = fields[2].toUIntOrNull() ?: return null
        val ticket = fields[3]
        if (ticket.isEmpty()) return null
        return Recipe(idx, tk, ticket)
    }

    /**
     * Canvas `drawPart` çağrılarının piksel eşlemesi (docs/OKUYUCU-TEKNIKLERI.md §1).
     *
     * WASM 7'lisini iki hedef parçaya açar:
     * - parça 1: `sx = sx1`, `sw = w1`, `dx = 0`
     * - parça 2: `sx = sx2`, `sw = w2`, `dx = w1`
     *
     * `flip1`/`flip2` bit0 = X, bit1 = Y aynası. `dw = sw`, `dh = sh = h`.
     */
    fun planParts(recipe: Recipe, w: Int, h: Int): List<PlanPart> {
        if (w <= 0 || h <= 0) return emptyList()
        val plan = mtrPlan(recipe.idx, recipe.tk, recipe.ticket, w, h)
        val first = PlanPart(
            sx = plan[5], sy = 0, sw = plan[0], sh = h,
            dx = 0, dy = 0, dw = plan[0], dh = h,
            flipX = (plan[2] and 1) != 0, flipY = (plan[2] and 2) != 0,
        )
        val second = PlanPart(
            sx = plan[6], sy = 0, sw = plan[1], sh = h,
            dx = plan[0], dy = 0, dw = plan[1], dh = h,
            flipX = (plan[3] and 1) != 0, flipY = (plan[3] and 2) != 0,
        )
        return listOf(first, second).filter { it.sw > 0 && it.sh > 0 }
    }

    /** Tek `drawImage` dilimi; kaynak ve hedef dikdörtgenleri + ayna bayrakları. */
    data class PlanPart(
        val sx: Int,
        val sy: Int,
        val sw: Int,
        val sh: Int,
        val dx: Int,
        val dy: Int,
        val dw: Int,
        val dh: Int,
        val flipX: Boolean,
        val flipY: Boolean,
    )

    /** FNV-1a 16: her bayttan sonra `AND 0xFFFF` (WASM yardımcı fonksiyonu #0). */
    private fun fnv1a16(bytes: ByteArray): UInt {
        var h = FNV_OFFSET
        for (b in bytes) {
            h = h xor (b.toInt() and 0xFF).toUInt()
            h *= FNV_PRIME
            h = h and 0xFFFFu
        }
        return h
    }
}
