package tr.pulsar.v3.core

/**
 * MangaDenizi okuyucusunun `tiled-v1` görsel karıştırmasını çözer.
 *
 * Site görseli `grid x grid` karelere böler, kare sırasını iki xorshift32
 * permütasyonuyla karıştırır ve tuvalde bu sırayla çizer. Bu nesne, çizim
 * sonucunu (yani kullanıcının gördüğü düzgün görseli) sunucu tarafında üretir:
 * kaynak bitmapten kareyi alır, hedef konuma kopyalar.
 *
 * Algoritma sitedeki `/_nuxt/CrIS_oa-.js` dosyasından birebir çıkarıldı:
 * - `Zt(a,b) = ((a^b)>>>0) || 2463534242`
 * - `Qt(seed)` xorshift32; sıfır tohum 2463534242'ye düşer.
 * - `shuffle(n, seed)` Fisher-Yates; `rng() % (i+1)`.
 * - `segments(total, parts)` oransal `floor` sınırları (aşağıdaki [segments]).
 * - Sütun sırası `Zt(seed, 2246822507)`, satır sırası `Zt(seed, 2654435769)`.
 *
 * Saf Kotlin'dir (görsel kütüphanesi yok); JVM testte `IntArray` ile, Android'de
 * `Bitmap.getPixels/setPixels` ile aynı kod çalışır.
 */
object TileScramble {

    /** Görsel isteğinde taşınan iç başlık; sunucuya gönderilmez. */
    const val HEADER: String = "X-Pulsar-Tile"

    private const val XORSHIFT_DEFAULT = 2_463_534_242L

    /** Sütun permütasyonu `d = shuffle(grid, Zt(seed, Yt))` — JS `Yt`. */
    private const val COLUMN_SALT = 2_246_822_507L

    /** Satır permütasyonu `f = shuffle(grid, Zt(seed, Jt))` — JS `Jt`. */
    private const val ROW_SALT = 2_654_435_769L

    private const val U32_MASK = 0xFFFF_FFFFL
    private val HEADER_REGEX = Regex("""^\s*(\d+)\s*:\s*(\d+)\s*$""")

    /** Başlıktaki `grid:seed` çifti. Seed uint32 aralığındadır. */
    data class Spec(val grid: Int, val seed: Long) {
        init {
            require(grid >= 1) { "grid >= 1 olmalı: $grid" }
            require(seed in 0..U32_MASK) { "seed uint32 olmalı: $seed" }
        }

        /** `X-Pulsar-Tile` değeri. */
        fun headerValue(): String = "$grid:$seed"
    }

    /** `"10:4006204392"` → [Spec]; biçim/aralık hatalıysa `null`. */
    fun parseHeader(value: String?): Spec? {
        val match = HEADER_REGEX.matchEntire(value?.trim().orEmpty()) ?: return null
        val grid = match.groupValues[1].toIntOrNull() ?: return null
        val seed = match.groupValues[2].toLongOrNull() ?: return null
        if (grid < 1 || seed > U32_MASK) return null
        return Spec(grid, seed)
    }

    /** Tek bir kare dilimi: kaynak/hedef içindeki `offset`, `length`. */
    data class Segment(val offset: Int, val length: Int)

    /**
     * `total` pikseli `parts` parçaya oransal olarak böler (JS `nn`).
     *
     * JS `Math.floor(i*n/r)` sınırlarını kullanır; kalan tek bir yere yığılmaz,
     * kare boyları komşuları arasında 1 piksel oynayabilir. Örn. 1277/10:
     * `0..126, 127..254, 255..382, 383..509, ...`.
     */
    fun segments(total: Int, parts: Int): List<Segment> {
        val n = maxOf(1, total)
        val count = maxOf(1, minOf(parts, n))
        return List(count) { i ->
            val start = (i.toLong() * n / count).toInt()
            val end = ((i + 1).toLong() * n / count).toInt()
            Segment(start, maxOf(1, end - start))
        }
    }

    /** JS `c = max(1, min(floor(grid), width, height))`. */
    fun effectiveGrid(width: Int, height: Int, grid: Int): Int =
        maxOf(1, minOf(grid, width, height))

    /** `d` — sütunların kaynak sırası. */
    fun columnOrder(grid: Int, seed: Long): IntArray = shuffle(grid, harbor(seed, COLUMN_SALT))

    /** `f` — satırların kaynak sırası. */
    fun rowOrder(grid: Int, seed: Long): IntArray = shuffle(grid, harbor(seed, ROW_SALT))

    /**
     * Karışık [pixels] (ARGB, satır satır) dizisinden düzgün görsel üretir.
     *
     * @param width görsel genişliği (piksel)
     * @param height görsel yüksekliği (piksel)
     * @param spec `grid:seed`; gerçek ızgara `min(grid, width, height)` olur.
     */
    fun unscramble(pixels: IntArray, width: Int, height: Int, spec: Spec): IntArray {
        require(width > 0 && height > 0) { "geçersiz boyut: ${width}x$height" }
        require(pixels.size >= width * height) {
            "piksel dizisi kısa: ${pixels.size} < ${width * height}"
        }
        val grid = effectiveGrid(width, height, spec.grid)
        val columns = segments(width, grid)
        val rows = segments(height, grid)
        val columnOrder = columnOrder(grid, spec.seed)
        val rowOrder = rowOrder(grid, spec.seed)
        val columnSource = prefixOffsets(columns, columnOrder)
        val rowSource = prefixOffsets(rows, rowOrder)
        val out = IntArray(width * height)

        // JS: for n in 0..grid-1 { destY=rows[f[n]]; srcY=rowOff[n]
        //         for m in 0..grid-1 { destX=cols[d[m]]; srcX=colOff[m]
        //             drawImage(...srcX,srcY,width,height -> destX,destY,width,height) } }
        for (n in 0 until grid) {
            val destRow = rows[rowOrder[n]]
            val srcY = rowSource[n]
            for (m in 0 until grid) {
                val destColumn = columns[columnOrder[m]]
                val srcX = columnSource[m]
                val rowBytes = destColumn.length
                for (y in 0 until destRow.length) {
                    System.arraycopy(
                        pixels,
                        (srcY + y) * width + srcX,
                        out,
                        (destRow.offset + y) * width + destColumn.offset,
                        rowBytes,
                    )
                }
            }
        }
        return out
    }

    private fun prefixOffsets(segments: List<Segment>, order: IntArray): IntArray {
        val offsets = IntArray(order.size)
        var offset = 0
        for (i in order.indices) {
            offsets[i] = offset
            offset += segments[order[i]].length
        }
        return offsets
    }

    /** `shuffle(n, seed)`: 0..n-1 dizisini xorshift32 Fisher-Yates ile karıştırır. */
    private fun shuffle(count: Int, seed: Long): IntArray {
        val n = maxOf(1, count)
        val values = IntArray(n) { it }
        val rng = XorShift32(seed)
        for (i in n - 1 downTo 1) {
            val j = (rng.next() % (i + 1).toLong()).toInt()
            val tmp = values[i]
            values[i] = values[j]
            values[j] = tmp
        }
        return values
    }

    /** `Zt(a,b)`: 32 bit XOR; sonuç 0 ise varsayılan tohum. */
    private fun harbor(a: Long, b: Long): Long {
        val mixed = ((a and U32_MASK) xor (b and U32_MASK)) and U32_MASK
        return if (mixed != 0L) mixed else XORSHIFT_DEFAULT
    }

    /** JS `Qt(seed)`; her adımda 32 bite maskelenir (`>>> 0`). */
    private class XorShift32(seed: Long) {
        private var state: Long =
            (seed and U32_MASK).takeIf { it != 0L } ?: XORSHIFT_DEFAULT

        fun next(): Long {
            var value = state
            value = (value xor ((value shl 13) and U32_MASK)) and U32_MASK
            value = (value xor (value ushr 17)) and U32_MASK
            value = (value xor ((value shl 5) and U32_MASK)) and U32_MASK
            state = value
            return value
        }
    }
}
