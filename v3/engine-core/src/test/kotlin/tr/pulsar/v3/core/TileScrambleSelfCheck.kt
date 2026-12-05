package tr.pulsar.v3.core

import kotlin.system.exitProcess

/**
 * `TileScramble` öz-denetimi (JUnit bağımlılığı yok).
 *
 * Vektörler sitedeki `/_nuxt/CrIS_oa-.js` algoritmasının Node kopyasından
 * üretildi; karşılaştırma birebir permütasyon ve piksel dizisi üzerinden yapılır.
 * Çalıştırma: `gradle :engine-core:tileVectorCheck`.
 */
private var checks = 0
private var failures = 0

private fun expect(label: String, actual: Any?, expected: Any?) {
    checks++
    if (actual != expected) {
        failures++
        println("FAIL $label\n  beklenen: $expected\n  gelen:    $actual")
    } else {
        println("PASS $label")
    }
}

private fun expectArray(label: String, actual: IntArray, expected: IntArray) {
    checks++
    if (!actual.contentEquals(expected)) {
        failures++
        println("FAIL $label\n  beklenen: ${expected.contentToString()}\n  gelen:    ${actual.contentToString()}")
    } else {
        println("PASS $label")
    }
}

private fun expectSegments(label: String, actual: List<TileScramble.Segment>, expected: IntArray) {
    val flat = actual.flatMap { listOf(it.offset, it.length) }.toIntArray()
    expectArray(label, flat, expected)
}

fun main() {
    // Node: d = shuffle(grid, Zt(seed, 2246822507)); f = shuffle(grid, Zt(seed, 2654435769))
    val headerCases = listOf(
        longArrayOf(4006204392L, 10),
        longArrayOf(1026275713L, 10),
        longArrayOf(0L, 10),
        longArrayOf(4294967295L, 10),
    )
    val expectedD = listOf(
        intArrayOf(1, 8, 3, 9, 2, 6, 0, 5, 7, 4),
        intArrayOf(0, 9, 2, 7, 4, 5, 1, 8, 3, 6),
        intArrayOf(7, 9, 0, 1, 8, 5, 4, 3, 6, 2),
        intArrayOf(3, 5, 2, 8, 1, 6, 7, 0, 4, 9),
    )
    val expectedF = listOf(
        intArrayOf(2, 1, 6, 3, 5, 0, 9, 4, 8, 7),
        intArrayOf(5, 8, 4, 9, 0, 1, 6, 2, 3, 7),
        intArrayOf(6, 7, 4, 0, 5, 1, 8, 2, 9, 3),
        intArrayOf(2, 7, 3, 4, 5, 6, 0, 9, 1, 8),
    )
    for (i in headerCases.indices) {
        val seed = headerCases[i][0]
        expectArray("d seed=$seed", TileScramble.columnOrder(10, seed), expectedD[i])
        expectArray("f seed=$seed", TileScramble.rowOrder(10, seed), expectedF[i])
    }

    // Node: segments(total, 10)
    expectSegments(
        "segments 1277/10",
        TileScramble.segments(1277, 10),
        intArrayOf(0, 127, 127, 128, 255, 128, 383, 127, 510, 128, 638, 128, 766, 127, 893, 128, 1021, 128, 1149, 128),
    )
    expectSegments(
        "segments 850/10",
        TileScramble.segments(850, 10),
        intArrayOf(0, 85, 85, 85, 170, 85, 255, 85, 340, 85, 425, 85, 510, 85, 595, 85, 680, 85, 765, 85),
    )
    expectSegments(
        "segments 13/10",
        TileScramble.segments(13, 10),
        intArrayOf(0, 1, 1, 1, 2, 1, 3, 2, 5, 1, 6, 1, 7, 2, 9, 1, 10, 1, 11, 2),
    )
    expectSegments(
        "segments 11/10",
        TileScramble.segments(11, 10),
        intArrayOf(0, 1, 1, 1, 2, 1, 3, 1, 4, 1, 5, 1, 6, 1, 7, 1, 8, 1, 9, 2),
    )

    expect("grid 800x800/10", TileScramble.effectiveGrid(800, 800, 10), 10)
    expect("grid 8x8/10", TileScramble.effectiveGrid(8, 8, 10), 8)
    expect("grid 800x800/1", TileScramble.effectiveGrid(800, 800, 1), 1)

    expect("parseHeader 10:4006204392", TileScramble.parseHeader("10:4006204392"), TileScramble.Spec(10, 4006204392L))
    expect("parseHeader bos", TileScramble.parseHeader(""), null)
    expect("parseHeader aralik", TileScramble.parseHeader("10:4294967296"), null)
    expect("parseHeader negatif", TileScramble.parseHeader("10:-1"), null)

    // Node'un 10x10 grid=10 seed=4006204392 için ürettiği karışık piksel dizisi.
    val scrambled = intArrayOf(
        21, 28, 23, 29, 22, 26, 20, 25, 27, 24,
        11, 18, 13, 19, 12, 16, 10, 15, 17, 14,
        61, 68, 63, 69, 62, 66, 60, 65, 67, 64,
        31, 38, 33, 39, 32, 36, 30, 35, 37, 34,
        51, 58, 53, 59, 52, 56, 50, 55, 57, 54,
        1, 8, 3, 9, 2, 6, 0, 5, 7, 4,
        91, 98, 93, 99, 92, 96, 90, 95, 97, 94,
        41, 48, 43, 49, 42, 46, 40, 45, 47, 44,
        81, 88, 83, 89, 82, 86, 80, 85, 87, 84,
        71, 78, 73, 79, 72, 76, 70, 75, 77, 74,
    )
    val fixed = TileScramble.unscramble(scrambled, 10, 10, TileScramble.Spec(10, 4006204392L))
    expectArray("10x10 pixel", fixed, IntArray(100) { it })

    // 13x11, grid=10: kare boyları eşit değil. Sitenin çizim yönüyle karıştır,
    // çözücünün aynı görseli geri verdiğini doğrula.
    val w = 13
    val h = 11
    val original = IntArray(w * h) { it + 1 }
    val spec = TileScramble.Spec(10, 4006204392L)
    val grid = TileScramble.effectiveGrid(w, h, spec.grid)
    val cols = TileScramble.segments(w, grid)
    val rows = TileScramble.segments(h, grid)
    val d = TileScramble.columnOrder(grid, spec.seed)
    val f = TileScramble.rowOrder(grid, spec.seed)
    val colOff = IntArray(grid).also { out ->
        var o = 0
        for (i in 0 until grid) { out[i] = o; o += cols[d[i]].length }
    }
    val rowOff = IntArray(grid).also { out ->
        var o = 0
        for (i in 0 until grid) { out[i] = o; o += rows[f[i]].length }
    }
    val scrambledSmall = IntArray(w * h)
    for (n in 0 until grid) {
        val destY = rows[f[n]].offset
        val srcY = rowOff[n]
        for (m in 0 until grid) {
            val destX = cols[d[m]].offset
            val srcX = colOff[m]
            // Karıştırma yönü: dosyadaki kare (src) hedefteki kareyi (dest) taşır.
            for (y in 0 until rows[f[n]].length) {
                System.arraycopy(
                    original, (destY + y) * w + destX,
                    scrambledSmall, (srcY + y) * w + srcX,
                    cols[d[m]].length,
                )
            }
        }
    }
    val restored = TileScramble.unscramble(scrambledSmall, w, h, spec)
    expectArray("13x11 donusum", restored, original)

    println("SONUC ${checks - failures}/$checks" + if (failures == 0) " PASS" else " FAIL ($failures)")
    if (failures != 0) exitProcess(1)
}
