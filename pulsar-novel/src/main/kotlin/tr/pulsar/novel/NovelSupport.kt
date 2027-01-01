package tr.pulsar.novel

import org.skepsun.kototoro.parsers.ContentLoaderContext

internal fun String.toDataUrl(context: ContentLoaderContext): String {
    val encoded = context.encodeBase64(toByteArray(Charsets.UTF_8))
    return "data:text/html;charset=utf-8;base64,$encoded"
}

/** Stable per-source id; mirrors the generateUid contract (source name + key) locally. */
internal fun localUid(sourceName: String, key: String): Long {
    var h = 1125899906842597L
    sourceName.forEach { c -> h = 31 * h + c.code }
    key.forEach { c -> h = 31 * h + c.code }
    return h
}

internal fun normalizeKey(value: String?): String =
    value.orEmpty().lowercase().replace(Regex("[^0-9A-Za-zÇĞİÖŞÜçğıöşü]+"), "")
