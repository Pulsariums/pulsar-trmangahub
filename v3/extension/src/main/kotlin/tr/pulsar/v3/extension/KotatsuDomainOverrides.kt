package tr.pulsar.v3.extension

/**
 * Kotatsu parser enum adı → güncel domain eşlemesi.
 * Kaynak: .work/v3/domain/sonuc.json REDIRECT satırları (2026-12-31 DoH+curl taraması).
 * Parser'ın ConfigKey.Domain değeri bu tabloyla değiştirilir; source kimliği (enum) değişmez.
 */
internal object KotatsuDomainOverrides {
    private val MAP: Map<String, String> = mapOf(
        "ANZMANGASHD" to "www.anzmanga25.com",
        "BACAKOMIK" to "bacakomik.cx",
        "KOMIKINDO_CH" to "komikindo.to",
        "MANGAFREAK" to "ww3.mangafreak.me",
        "MANGAOWL_IO" to "mangaowl.site",
        "READONEPIECE" to "ww13.readonepiece.com",
        "SHOJOSCANS" to "violetmanga.com",
        "TEAMXNOVEL" to "fareeqx.com",
        "HENTAI3ZCC" to "18porncomic.com",
        "KOMBATCH" to "kumapoi.cc",
        "NTRMANGA" to "www.ntr-manga.net",
    )

    fun domainFor(sourceName: String): String? = MAP[sourceName]
}
