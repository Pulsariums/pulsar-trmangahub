package tr.pulsar.v3.core

import java.util.Locale

/**
 * Ortak kaynak politikaları: arama alaka süzgeci ve okuyucu kilit tespiti.
 *
 * Bu dosya `MOTOR-MIMARISI.md` §2.4 PolicyFabric'in ilk adımıdır. Motorlar
 * kendi kopyalarını taşımak yerine buradaki fonksiyonları çağırır; böylece
 * arama ve kilit düzeltmeleri tüm kaynaklara aynı davranışla yayılır.
 * Jsoup'a bağlı değildir; yalnız metin ve `MangaSummary` ile çalışır.
 */

/** Türkçe küçük harf: `İ` → `i`, `I` → `ı`, sonra [Locale.ROOT] ile küçültme. */
fun normalizeTr(value: String): String =
    value.replace('İ', 'i').replace('I', 'ı').lowercase(Locale.ROOT)

/**
 * Sorguyu boşluklardan böler, Türkçe küçük harfe çevirir ve en az 3
 * karakterlik parçaları döndürür. Sıra korunur; tekrarlar ayıklanmaz.
 */
fun searchTokens(query: String): List<String> =
    normalizeTr(query)
        .split(Regex("\\s+"))
        .filter { it.length >= 3 }

/**
 * Arama sonuçlarını sorguyla başlık üzerinden süzer: normalize edilmiş
 * başlık, sorgunun tokenlarından en az birini içermelidir. Token yoksa
 * süzgeç uygulanmaz (liste aynen döner); hiçbir öğe eşleşmezse boş liste
 * döner — bu hata değildir, site "eşleşme yok" demektir.
 */
fun filterSearchRelevant(items: List<MangaSummary>, query: String): List<MangaSummary> {
    val tokens = searchTokens(query)
    if (tokens.isEmpty()) return items
    return items.filter { item ->
        val title = normalizeTr(item.title)
        tokens.any { title.contains(it) }
    }
}

/**
 * Okuyucu kapsayıcısında üyelik/premium duvarını gösteren metin işaretleri.
 *
 * İlk sekiz işaret ortak politika listesidir (Tamir 19 dersleri: ghostoon,
 * tonizu, outcatscans, tuhafscans, merlinmanga, strayfansub). Son üç işaret
 * GenericHtml'in mevcut davranışını korumak için listede tutulur; yeni
 * kaynaklarda yanlış pozitif üretmemesi için görsel/payload koşulu vardır.
 */
val LOCK_MARKERS: List<String> = listOf(
    "Premium Chapter",
    "message-login",
    "members-access-error",
    "login-required",
    "Bu bölüm üyelere özel",
    "Kilitli Bölüm",
    "tuhaf-lock__card",
    "content-blocked",
    "ACCESS_DENIED",
    "Satın Al",
    "giriş yap",
)

/** Okuyucu JSON'unda `"isLocked": true` (kaçışlı tırnaklar dahil) işareti. */
private val LOCKED_JSON_REGEX = Regex("""["']?isLocked["']?\s*:\s*true""", RegexOption.IGNORE_CASE)

/**
 * Okuyucu kapsayıcısında kilit olup olmadığını belirler.
 *
 * Görsel veya payload varsa içerik erişilebilir demektir; kilit sayılmaz.
 * İkisi de yoksa [containerText] içinde [LOCK_MARKERS] işaretlerinden biri
 * ya da `isLocked: true` aranır. Metindeki JSON kaçışları (`\"`, `\/`)
 * arama öncesi düzleştirilir.
 */
fun hasReaderLock(containerText: String, hasImages: Boolean, hasPayload: Boolean): Boolean {
    if (hasImages || hasPayload) return false
    val text = containerText.replace("\\\"", "\"").replace("\\/", "/")
    return LOCK_MARKERS.any { text.contains(it, ignoreCase = true) } ||
        LOCKED_JSON_REGEX.containsMatchIn(text)
}
