package org.skepsun.kototoro.parsers.model

/**
 * Plugin-local source enum mirroring the KSP-generated ABI described by
 * kototoro-parsers ParserProcessor (title, locale, contentType, isBroken).
 */
public enum class ContentParserSource(
    public val title: String,
    override val locale: String,
    override val contentType: ContentType,
    public val isBroken: Boolean,
) : ContentSource {
    LNMAKINECEVIRI("Türkçe Novel Makine Çeviri", "tr", ContentType.NOVEL, false),
    REZEROTURKCE("Re:Zero Türkçe", "tr", ContentType.NOVEL, false),
    WEBNOVELOKU("Web Novel Oku", "tr", ContentType.NOVEL, false),
    SUNLIGHTNOVELS("Sunlight Novels", "tr", ContentType.NOVEL, false),
}
