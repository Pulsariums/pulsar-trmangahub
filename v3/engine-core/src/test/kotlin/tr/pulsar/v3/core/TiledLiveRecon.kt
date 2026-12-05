package tr.pulsar.v3.core

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Canlı `tiled-v1` doğrulama aracı (JVM/ImageIO).
 *
 * Girdi dizininde `seeds.txt` ve `raw-<ad>.png` dosyaları beklenir. `seeds.txt`
 * satırları: `<ad> <seed> [grid]`. Çıktı: `decoded-<ad>.png`.
 *
 * Çalıştırma:
 * `gradle :engine-core:tiledLiveRecon -PliveInput=<dir> -PliveOut=<dir>`
 */
fun main(args: Array<String>) {
    val inputDir = File(args.getOrNull(0)?.takeIf { it.isNotBlank() } ?: error("liveInput yok"))
    val outputDir = File(args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: error("liveOut yok"))
    outputDir.mkdirs()
    val manifest = File(inputDir, "seeds.txt")
    require(manifest.isFile) { "seeds.txt bulunamadı: ${manifest.absolutePath}" }

    var ok = 0
    var failed = 0
    manifest.readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .forEach { line ->
            val parts = line.split(Regex("\\s+"))
            val name = parts[0]
            val seed = parts.getOrNull(1)?.toLongOrNull()
            val grid = parts.getOrNull(2)?.toIntOrNull() ?: 10
            if (seed == null) {
                println("HATA $name: seed okunamadı")
                failed++
                return@forEach
            }
            val sourceFile = File(inputDir, "raw-$name.png")
            val image = ImageIO.read(sourceFile)
            if (image == null) {
                println("HATA $name: PNG çözülemedi (${sourceFile.name})")
                failed++
                return@forEach
            }
            val width = image.width
            val height = image.height
            val pixels = IntArray(width * height)
            image.getRGB(0, 0, width, height, pixels, 0, width)
            val fixed = TileScramble.unscramble(pixels, width, height, TileScramble.Spec(grid, seed))
            val output = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            output.setRGB(0, 0, width, height, fixed, 0, width)
            val target = File(outputDir, "decoded-$name.png")
            ImageIO.write(output, "png", target)
            println("OK $name ${width}x$height grid=$grid seed=$seed -> ${target.name}")
            ok++
        }
    println("SONUC $ok OK, $failed HATA")
    if (failed != 0 || ok == 0) kotlin.system.exitProcess(1)
}
