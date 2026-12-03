# InitManga Motoru — Tasarım (slot 02)

Durum: tasarım, kod değil. Kaynak davranış: `v3/docs/PARADOX-BEHAVIOR.md` (ölçüm 2026-12-03)
ve `.work/v3/keiyoushi-source/.../initmanga/*.kt` (yalnız davranış referansı; kod alınmadı).
Site verisi: Paradox Scans (`https://paradoxscans.com`). Motor adı: `engine:initmanga`.

Bu belge kanonik `SourceEngine` sözleşmesini (`ENGINE-CONTRACT.md`, slot 01) esas alır;
InitManga'ya özgü yalnızca yapılandırma ve iç yardımcıları tanımlar. Çakışmada sözleşme
esastır; buradaki adlar kanonik yüzeye bağlanmıştır.

Kanıt etiketi: **[G]** = `PARADOX-BEHAVIOR.md` içinde ölçülmüş, **[K]** = Keiyoushi
kodundan okunan davranış (canlı doğrulanmadı), **[?]** = doğrulanmadı/varsayım.

---

## 1. İlke ve kapsam

- Motor, sitenin **kontrol akışını** taşır: HTML ayrıştırma, JSON uçları, challenge
  durum makinesi, AES çözme, canvas URL çözme. Siteye özel her değer `InitMangaConfig`
  satırındadır (slug, etiket, saat dilimi, seçici). Yeni bir InitManga sitesi = yeni
  config satırı; motor kodu değişmez.
- Motor ağ çağrısını doğrudan yapmaz; `EngineContext.http` üzerinden yapar. Böylece
  UA/çerez/proxy/TLS parçalama `NetworkProfile`'da kalır (V3-MIMARI §3).
- Motor UI bilmez: kilitli bölümü **tip** olarak döner, "gizle" kararı runtime'ındır.
- Eşzamanlılık: bölüm sayfaları en fazla 4 paralel; chapter-key istekleri **seri**
  (token sırası korunur).

Kapsam dışı: Cloudflare/WebView çözümü (runtime), görsel önbelleği, indirme yöneticisi.

---

## 2. Yapılandırma

```kotlin
data class InitMangaConfig(
    val baseUrl: String,                       // https://paradoxscans.com
    val popularSlug: String,                   // "manga-ranking"          [G]
    val latestSlug: String,                    // "recently-updated"       [G]
    val catalogSlug: String,                   // "seri"                   [G]
    val mangaDir: String = "seri",             // detay yolu kökü           [G]
    val siteZone: ZoneId = ZoneId.of("Europe/Istanbul"),
    val chapterDatePattern: String = "yyyy-MM-dd HH:mm:ss",
    val chapterPrefix: String = "Bölüm",
    val authorLabel: String = "Yazar",
    val artistLabel: String = "İllüstratör",
    val altTitleLabel: String = "Alternatif Başlık",
    val genreFilterName: String = "Kategoriler",
    val allGenresLabel: String = "Tümü",
    val searchPath: String = "/wp-json/initlise/v1/search",
    val searchPageSize: Int = 10,              // [G] sayfa başına 10
    val searchPostType: String = "manga",      // [G]
    val chapterApiPath: String = "/wp-json/initmanga/v1/chapters",
    val chapterKeyPath: String = "/wp-json/initmanga/v1/chapter-key",
    val chaptersPerPage: Int = 50,             // [G] sabit 50
    val cardSelectors: List<String> = listOf("div.uk-panel"),   // [G] manga-card yok
    val listPaginationSelector: String = "ul.uk-pagination",
    val hideLockedDefault: Boolean = false,
)
```

Paradox satırı (veri, kod değil):

```json
{
  "technique": "engine:initmanga",
  "base_url": "https://paradoxscans.com",
  "params": {
    "popularSlug": "manga-ranking",
    "latestSlug": "recently-updated",
    "catalogSlug": "seri",
    "siteZone": "UTC",
    "searchPath": "/wp-json/initlise/v1/search",
    "chaptersPerPage": 50
  }
}
```

`siteZone = UTC`: Keiyoushi Paradox alt sınıfı böyle sabitliyor **[K]**; ölçümde saat
dilimi kaydı yok **[?]**. Varsayılan (İstanbul) diğer InitManga siteleri içindir.

---

## 3. Motor yüzeyi

Kanonik yüzey `ENGINE-CONTRACT.md` §2.3'teki `SourceEngine`'dir; bu belge ayrı bir motor
arayüzü tanımlamaz. InitManga aşağıdaki üyeleri uygular:

```kotlin
class InitMangaEngine(...) : SourceEngine {
    override val id: EngineId = EngineId("initmanga")
    override suspend fun list(ctx: EngineContext, kind: ListKind, page: PageKey): MangaPage
    override suspend fun search(ctx: EngineContext, query: SearchQuery, page: PageKey): MangaPage
    override suspend fun filters(ctx: EngineContext): FilterSchema
    override suspend fun details(ctx: EngineContext, ref: MangaRef): MangaDetails
    override suspend fun chapters(ctx: EngineContext, ref: MangaRef, page: PageKey): ChapterPage
    override suspend fun pages(ctx: EngineContext, chapter: ChapterRef): ChapterReadResult
    override fun imageRequest(ctx: EngineContext, page: PageRef): ImageRequest
}
```

Siteye özgü kolaylıklar kanonik yüzeye şöyle oturur:

| Bu belgedeki ad | Kanonik karşılık |
|---|---|
| `popular(page)` / `latest(page)` / `catalog(page)` | `list(kind = POPULAR / LATEST / CATALOG)` |
| `search(query, page, filters)` | `search(SearchQuery(query, filters))` |
| `details(mangaUrl)` | `details(MangaRef(url))` |
| `chapters(mangaId, page)` / `chaptersAll(mangaId)` | `chapters(MangaRef(nativeId = mangaId))`; `chaptersAll` sayfa döngüsüdür |
| `read(chapter)` | `pages(chapter)` |
| `imageHeaders(page)` | `imageRequest(page)` (başlıklar `ImageRequest.headers`) |
| `filters()` | `filters()` |
| `resolveMangaUrl(url)` | motor içi yardımcı (sözleşme yüzeyi değil) |

`PageKey` 1 tabanlı sayı değil kanonik imleci taşır (`ENGINE-CONTRACT.md` §2.1);
`MangaPage.hasNext` sunucudan okunur, sayımdan türetilmez.

---

## 4. Liste sayfaları ve sayfalama

**İstek** (hepsi normal GET, `Fetch.DOCUMENT`):

| Metot | Yol | Örnek |
|---|---|---|
| popular | `/<popularSlug>/` + `page/N/` | `/manga-ranking/`, `/manga-ranking/page/2/` |
| latest | `/<latestSlug>/` + `page/N/` | `/recently-updated/` |
| catalog | `/<catalogSlug>/` + `page/N/` | `/seri/`, `/seri/page/2/` |

**Algoritma**

1. `url = base + "/" + slug + "/"`; `page > 1` ise `"page/$page/"` ekle.
2. Gövdeyi ayrıştır. Kart adayları: `cardSelectors` sırayla denenir, ilk dolu olan kullanılır.
3. Her kart için:
   - link: `h2 a, h3 a` (yoksa kart içindeki ilk `a[href]`),
   - `href` mutlaklaştırılır; yol `/seri/` ile başlamıyorsa kart atılır
     (reklam/öneri panelleri böyle elenir),
   - başlık: link metni, HTML entity'leri çözülür,
   - kapak: `img` → `data-original-src` → `data-src` → `src`; `data:` URL'leri atılır.
4. URL'ye göre tekilleştir (aynı kart iki kez görünebilir).
5. `hasNext`: `ul.uk-pagination` içinde `page/<n+1>` bağlantısı **veya** disabled olmayan
   `next` öğesi varsa `true`; yoksa `false`.

**Kenar durumlar**

- İlk sayfa 24 kart, 2. sayfa 24 kart (sayfadaki tüm panel 44) **[G]**: sabit sayfa boyutu varsayılmaz.
  `hasNext` yalnız DOM'dan okunur; `items.isEmpty()` ise `hasNext=false`.
- Son sayfa `page/N+1/` 200 ama boş liste dönebilir → boş sonuç `hasNext=false`.
- `div.manga-card` Paradox'ta yok; config'te yalnız `div.uk-panel` **[G]**. Başka
  InitManga siteleri için seçici config'e eklenir.

**Sonuç modeli**

```kotlin
data class MangaPage(val items: List<MangaCard>, val hasNext: Boolean)
data class MangaCard(val title: String, val url: String, val cover: String?)
```

---

## 5. Arama

**İstek**

```
GET {base}/wp-json/initlise/v1/search?term=<q>&page=<n>
X-Requested-With: XMLHttpRequest
```

200, JSON dizi, sayfa başına 10 **[G]**. Sorgu boşsa arama ucu çağrılmaz; filtre
varsa filtre yolu, yoksa katalog kullanılır.

**DTO (tel formatı)**

```kotlin
@Serializable
data class SearchHit(
    val title: String,
    val url: String,
    val thumb: String? = null,
    @SerialName("post_type") val postType: String,
)
```

`ignoreUnknownKeys = true`; alan adları snake_case olduğu gibi eşlenir.

**Eşleme**

- `postType != "manga"` olan kayıtlar elenir (sticker vb.) **[G]**.
- `title` HTML içerebilir → düz metne çevrilir.
- `url` mutlak URL'dir → `Uri.parse(url).encodedPath` saklanır (host/alias farkı
  veri katmanında normalize edilir).
- `thumb` olduğu gibi kapak olur.

**Sayfalama**

- `hasNext = rawCount == searchPageSize` (filtreleme sonrası sayı değil) **[K]**.
  Uç toplam sayı döndürmüyor **[G]**; sayfa boyutu değişirse config'ten güncellenir.
- Sonuç boşsa `hasNext=false`. Aynı `term` için tekilleştirme yapılmaz (sunucu sırası korunur).

**Filtreler**

- Katalog sayfası (`/seri/`) bir kez çekilir; `ul.uk-list.uk-text-small a` →
  `(ownText, encodedPath)` **[K]**. Sonuç oturum boyunca bellekte tutulur.
- Seçenek listesi başına `Tümü → null` eklenir.
- Seçili yol: `base.resolve(path)` + `page/N/`. Yolun `/seri/<tür>/` biçiminde olduğu
  canlı ölçülmedi **[?]**; motor yolu opak taşır, biçim varsaymaz.

---

## 6. Detay

**İstek:** `GET /seri/<slug>/` (`Fetch.DOCUMENT`).

**Çıkarım tablosu**

| Alan | Kaynak | Kural |
|---|---|---|
| postId | `body` class | `postid-(\d+)` regex; **zorunlu** (bölüm API'sinin anahtarı) **[G]** |
| başlık | `h1` | ilk `h1` metni |
| kapak | `meta[property=og:image]` | `content`; yoksa `a.story-cover img` |
| açıklama | `div#manga-description` | `p,h1..h6,li` metinleri `\n\n` ile; boşsa öğenin kendi metni |
| alternatif ad | `span#comic-othername` | varsa açıklamaya `\n\n<etiket>: <ad>` |
| yazar | `div.manga-info-details` | etiket düğümü tam `<etiket>:` olan satırın sonraki kardeşi |
| çizer | aynı | aynı yöntem |
| türler | `div#genre-tags a:not(.uk-disabled)` | metinler, `", "` ile |
| durum | ribbon → JSON-LD → `#manga-status` | aşağıdaki harita |
| ilgili | `div.manga-item-slider` | `a[href]`, `h3`, `img`; yetenek bayrağı `related` |

**Durum haritası**

```
ribbon-<key> sınıfı  →  JSON-LD "name":"status","value":"<key>"  →  #manga-status metni
key: ongoing | caught_up        → ONGOING
     completed                  → COMPLETED
     season_end | source_hiatus → ON_HIATUS
     dropped                    → CANCELLED
     diğer                      → UNKNOWN
```

Ribbon sınıfı önceliklidir; JSON-LD biçimi kırılgandır (boşluk/alan sırası) **[K]**.

**URL normalizasyonu (`resolveMangaUrl`)**

- Host config host'una eşit olmalı; yol parçaları `[mangaDir, slug, ...]` olmalı.
- Dönüş: `/<mangaDir>/<slug>/`. Sorgu ve fragment atılır.
- Bu, kullanıcı eski/uzun bir bölüm URL'si girdiğinde mangayı bulmak için kullanılır.

**Detay hatası:** `h1` veya `postid` yoksa `InitMangaError.DetailParse(missing)` —
sessiz boş detay dönülmez.

---

## 7. Bölüm listesi

**İstek**

```
GET {base}/wp-json/initmanga/v1/chapters?manga_id=<id>&per_page=50&paged=<n>
X-Requested-With: XMLHttpRequest
Referer: <detay veya bölüm URL'si>
```

**DTO (snake_case, tel formatı)**

```kotlin
@Serializable
data class ChapterFeed(
    val items: List<ChapterItem>,
    @SerialName("total_pages") val totalPages: Int,
    @SerialName("current_page") val currentPage: Int? = null,
)

@Serializable
data class ChapterItem(
    val slug: String,
    val number: Float,
    val title: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("lock_type") val lockType: String,
    @SerialName("is_purchased") val isPurchased: Boolean,
)
```

**Toplama**

1. `page=1` çekilir; `totalPages` okunur.
2. `2..totalPages` en fazla 4 eşzamanlı istekle çekilir; sonuçlar sayfa sırasına göre
   birleştirilir (async sonuç listesi indeksle tutulur).
3. `totalPages` güvenlik sınırı: `> 100` ise `Protocol(stage=CHAPTERS, "total_pages")`
   (sonsuz döngü/yanlış yanıt koruması). Normal değer 1–3.
4. Bir sayfa hata verirse: 5xx/timeout → 1 kez yeniden dene; yine olmazsa
   `Http(code, CHAPTERS)`. Kısmi liste döndürülmez (eksik bölüm sessizce kaybolmasın).

**Bölüm eşlemesi**

- `locked = lockType != "none" && !isPurchased` **[G]**.
- URL: `/seri/<slug>/<chapter.slug.trim('/')>/` (manga yolundan türetilir, `slug` zaten
  `bolum-N` biçiminde) **[G]**.
- `number`: `Float`; gösterimde `.0` kırpılır.
- Ad:
  - başlık `bölüm`/`chapter` ile başlıyorsa → başlık aynen,
  - değilse → `"<chapterPrefix> <number>"`, başlık varsa `" - <title>"` eklenir **[K]**,
  - kilitliyse başa kilit işareti `[K] ` konur **[K]** (Keiyoushi emoji kullanır; biz
    metin işareti seçtik, runtime ikonla değiştirebilir).
- Tarih: `created_at` → `chapterDatePattern`, `siteZone`; ayrıştırılamazsa `null`.

"Kilitliyi gizle" tercihi **motorda uygulanmaz**: motor tüm bölümleri `locked` bayrağıyla
döner; runtime `hideLocked = true` ise listeyi süzer. Böylece API çağrısı ve önbellek
paylaşılır, politika tek yerde kalır.

---

## 8. Okuyucu

### 8.1 Boru hattı

```
GET /seri/<slug>/<chapter-slug>/
  │
  ├─ div.lock-card var mı? ── evet ─► LOCKED (pages boş, tip döner)
  │
  ├─ script gövdelerini topla
  │    • <script src="data:text/javascript;base64,..."> → base64 çöz
  │    • <script>…</script> → ham içerik
  │
  ├─ "ciphertext" içeren literal → EncryptedChapterPayload
  │    ├─ yok → "decryption_key" yoksa düz okuyucu: div#chapter-content > img
  │    └─ var
  │         ├─ "decryption_key" içeren literal → ReaderData(nonce, decryptionKey)
  │         ├─ salt != null → PBKDF2 anahtarı (aşağıda, doğrulanmadı)
  │         └─ gated → chapter-key durum makinesi
  │
  ├─ AES-256-CBC/PKCS7(ciphertext, key, iv) → HTML parçası
  │
  └─ sayfalar: img[src/data-src/data-original-src] + canvas[data-enc]
```

**Payload (ölçülen örnek)** **[G]**

```json
{"v":2,"mode":"gated","cid":453,"e":20789,"g":"…","iv":"…","ciphertext":"…"}
```

```kotlin
@Serializable
data class EncryptedChapterPayload(
    val v: Int? = null,
    val mode: String? = null,
    val cid: Long? = null,
    val e: Long? = null,
    val g: String? = null,
    val iv: String,
    val ciphertext: String,
    val salt: String? = null,
)

@Serializable
data class ReaderData(
    @SerialName("decryption_key") val decryptionKey: String,
    val nonce: String? = null,
)
```

`mode` bilinmeyen bir değerse (ör. `"vault"`) → `Protocol(READER, "mode=$mode")`;
sessizce yanlış çözücü denenmez. `v` yalnız loglanır.

### 8.2 Anahtar çözümü: PBKDF2 dalı **[?]**

Örnek bölümde `decryption_key` boş geldiği için bu dal canlı doğrulanmadı **[G]**.

- `passphrase = base64(decryptionKey).decodeToString()`
- `salt = hex(payload.salt)`
- `PBKDF2WithHmacSHA512`, 999 iterasyon, 256 bit → 32 bayt anahtar.
- `decryptionKey` dolu ama `salt` yoksa: `Protocol(KEY, "salt missing")`.

### 8.3 Anahtar çözümü: chapter-key durum makinesi

**İstek gövdesi — snake_case zorunlu** **[G]** (camelCase → 400 `imc_bad_request`):

```json
{"chapter_id":453,"epoch":20789,"grant":"05180fa409d21fd7213a3a8cca0b5f90",
 "verdict":"pass","score":0,"codes":[],"challenge_token":""}
```

Başlıklar: `X-Requested-With: XMLHttpRequest`, `X-WP-Nonce: <nonce>` (nonce varsa),
`Referer: <bölüm URL'si>`. 403 yanıtı da JSON'dur; `ensureSuccess=false` ile okunur.

**Durumlar**

| Durum | Geçiş | Kural |
|---|---|---|
| `BUILD` | → `POST` | gövde yukarıdaki şekil; `challenge_token` başlangıçta `""` |
| `POST` | yanıt | tek HTTP çağrısı |
| `POST` → `CHALLENGE` | `code == imc_challenge_required` ve `data.token != null` | token saklanır, **500 ms** bekle, `POST` (token'lı) |
| `POST` → `NONCE_RETRY` | `code == rest_cookie_invalid_nonce` ve nonce dolu | nonce atılır, aynı token'la **bir kez** tekrar |
| `POST` → `READY` | `key != null` | `key` hex → 32 bayt |
| `POST` → `RATE_LIMITED` | `code == imc_rate_limited` | yeniden deneme yok; kullanıcıya "biraz bekle" |
| `POST` → `FAILED` | diğer kod / JSON değil | `KeyChallengeFailed(code)` / `Http(code)` |
| `guard` | herhangi | en fazla 3 POST, toplam 15 sn; aşılırsa `KeyChallengeFailed` |

Kurallar:

- Challenge token'ı istekler arası **taşınır**; nonce yenilemesi token'ı sıfırlamaz **[K]**.
- `data.token` yoksa yeniden deneme yok (sonsuz 403 koruması).
- 500 ms bekleme sitenin buton gecikmesini taklit eder **[K]**; ölçümde ~500 ms yeterli **[G]**.
- `key` 64 hex değilse `Protocol(KEY, "key length")`.
- Yanıt içerik tipi JSON değilse gövde okunmaz, `Http(code, KEY)`.

**Yanıt modeli**

```kotlin
@Serializable
data class ChapterKeyRequest(
    @SerialName("chapter_id") val chapterId: Long,
    val epoch: Long,
    val grant: String,
    val verdict: String = "pass",
    val score: Int = 0,
    val codes: List<String> = emptyList(),
    @SerialName("challenge_token") val challengeToken: String = "",
)

@Serializable
data class ChapterKeyResponse(
    val key: String? = null,
    val code: String? = null,
    val data: ChallengeData? = null,
)

@Serializable
data class ChallengeData(val token: String? = null)
```

Başarı yanıtındaki `"e"` alanı okunmaz (`ignoreUnknownKeys`).

### 8.4 Şifre çözme

```kotlin
fun decrypt(payload: EncryptedChapterPayload, key: ByteArray): String {
    require(key.size == 32)
    val iv = payload.iv.hexToBytes()                 // 16 bayt
    val ct = Base64.decode(payload.ciphertext)       // Base64.DEFAULT
    return AesCbc.decrypt(ct, key, iv)               // AES/CBC/PKCS5Padding
}
```

- Bozuk padding / `key.size != 32` / IV uzunluğu ≠ 16 → `Crypto(detail)`; anahtar
  önbellekten silinir ve **bir kez** yeni anahtarla tekrar denenir (token tazelenir).
- Çözülen içerik `baseUrl` tabanıyla HTML parçası olarak ayrıştırılır.

### 8.5 Sayfa çıkarma

- Seçim: `img, canvas[data-enc]` (belge sırası korunur).
- `canvas`: `data-enc` → Base64 çöz → **bayt dizisini ters çevir** → UTF-8 → URL **[G]**.
- `img`: `data-original-src` → `data-src` → `src`; `data:` ve boş atlanır.
- Sonuç boşsa `EmptyReader(chapterUrl)` — "0 sayfa" sessiz başarı sayılmaz.
- `PageRef.index` 0 tabanlı, belge sırasıyla atanır.
- Örnek: 11 canvas → 11 sayfa; URL biçimi `https://c1.skycdn.online/init-manga/init-manga/2469/2/0001.webp` **[G]**.

### 8.6 Görsel isteği

- `imageHeaders(page)`: `Accept: image/*`, `Referer: {base}/` (zorunlu değil; ölçümde
  referer'sız 200 **[G]**). 403/404 alınırsa runtime bir kez `Referer = chapterUrl` ile
  yeniden dener (motor `PageRef.referer` alanını doldurur).
- CDN host'u config host'undan farklıdır (`c1.skycdn.online`) **[G]**; çerez/UA taşınmaz,
  yalnız UA + referer.

### 8.7 Düz okuyucu (yedek dal) **[?]**

`ciphertext` yoksa: `div#chapter-content > img` doğrudan sayfa listesi olur **[K]**.
Paradox'un ücretsiz bölümünde bu dal gözlenmedi; başka InitManga siteleri için tutulur.
`div.imip-protected-gallery` (multipart vault) dalı Keiyoushi'de var **[K]**, Paradox
ölçümünde yok **[?]** — tasarımda **kapsam dışı** bırakıldı; görülürse `Protocol(READER,
"imip gallery")` hatası fırlatır; kanonik `ChapterReadResult` yalnız `Pages` ve `Locked`
taşır. Yanlış çözücüyle veri üretilmez.

---

## 9. Kilitli bölüm davranışı

| Durum | Tespit | Motor dönüşü | Runtime |
|---|---|---|---|
| `lock-card` | `div.lock-card` var **[G]** | `ChapterReadResult.Locked(chapterUrl)` | "Kilitli bölüm" kartı + WebView teklifi |
| Liste kaydı kilitli | `lock_type != none && !is_purchased` **[G]** | `ChapterRef.locked = true` | Başlıkta kilit işareti; tercih açıksa listeden gizle |
| Satın alınmış | `is_purchased == true` | `locked = false`, normal okuma | — |
| Kilit tipi bilinmeyen | `lock_type` yeni değer | `locked = true` (temkinli) | WebView |

- Kilitli bölümde `pages` **boş liste değil**, tipli sonuç döner; boş liste "bölüm boş"
  ile karışmaz.
- `read()` kilidi gördüğünde chapter-key **çağrılmaz** (gereksiz 403/rate-limit yok).
- Kilitli bölüm önbelleğe yazılmaz; aynı bölüm tekrar açılırsa yeniden kontrol edilir.

---

## 10. Kotlin sınıf ve veri modeli

```kotlin
package tr.pulsar.v3.core.initmanga

class InitMangaEngine(
    private val config: InitMangaConfig,
    private val crypto: AesCbc = AesCbc(),
    private val clock: Clock = Clock.systemUTC(),
) : InitMangaEngineContract {

    private val chapterKeyCache = ChapterKeyCache(ttl = 10.minutes, clock)
    private val genreCache = AtomicReference<List<GenreOption>?>(null)
}

// ---- domain ----
data class MangaPage(val items: List<MangaCard>, val hasNext: Boolean)
data class MangaCard(val title: String, val url: String, val cover: String?)

data class MangaDetails(
    val url: String,
    val postId: String?,
    val title: String,
    val cover: String?,
    val description: String?,
    val altTitle: String?,
    val author: String?,
    val artist: String?,
    val genres: List<String>,
    val status: PublicationStatus,
    val related: List<MangaCard>,
)

enum class PublicationStatus { ONGOING, COMPLETED, ON_HIATUS, CANCELLED, UNKNOWN }

data class ChapterRef(
    val url: String,
    val name: String,
    val number: Float,
    val uploadedAt: Instant?,
    val locked: Boolean,
    val lockType: String,
    val purchased: Boolean,
)

data class ChapterPage(val items: List<ChapterRef>, val page: Int, val totalPages: Int)

// PageRef ve ChapterReadResult burada tanımlanmaz; kanonik tanımlar
// ENGINE-CONTRACT.md §2.2'dedir. Kilit sonucu ChapterReadResult.Locked(chapterUrl);
// ayrı Ready/RequiresWebView yoktur.

data class GenreOption(val name: String, val path: String?)

// ---- errors ----
sealed class InitMangaError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Stage { LIST, SEARCH, DETAIL, CHAPTERS, READER, KEY, IMAGE }
    class DetailParse(val missing: String) : InitMangaError("detail missing: $missing")
    class Protocol(val stage: Stage, val detail: String) : InitMangaError("protocol $stage: $detail")
    class Http(val code: Int, val stage: Stage) : InitMangaError("http $code at $stage")
    class RateLimited(val attempts: Int) : InitMangaError("chapter-key rate limited")
    class KeyChallengeFailed(val code: String?, val attempts: Int) : InitMangaError("key failed: $code")
    class Crypto(val detail: String, cause: Throwable? = null) : InitMangaError("crypto: $detail", cause)
    class EmptyReader(val chapterUrl: String) : InitMangaError("no pages: $chapterUrl")
}

// ---- key state machine ----
internal class ChapterKeyResolver(
    private val http: EngineHttp,
    private val config: InitMangaConfig,
    private val cache: ChapterKeyCache,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun resolve(
        payload: EncryptedChapterPayload,
        nonce: String?,
        chapterUrl: String,
        ctx: EngineContext,
    ): ByteArray
}

internal class ChapterKeyCache(ttl: Duration, clock: Clock) {
    fun get(cid: Long, epoch: Long, grant: String): ByteArray?
    fun put(cid: Long, epoch: Long, grant: String, key: ByteArray)
    fun invalidate(cid: Long, epoch: Long, grant: String)
}

// ---- crypto / decode ----
internal object AesCbc {
    fun decrypt(ciphertext: ByteArray, key: ByteArray, iv: ByteArray): String
    fun passphraseKey(decryptionKeyB64: String, saltHex: String): ByteArray  // PBKDF2-SHA512, 999, 256
}

internal object CanvasDecoder {
    fun decode(dataEnc: String): String   // base64 → reversed bytes → UTF-8
}
```

`EngineHttp`, `EngineContext`, `FilterState`, `FilterDef`, `SourceEngine` slot 01/03
sözleşmesinden gelir; bu motor onlara yalnız bağımlıdır.

---

## 11. Hata eşlemesi

| Olay | Tespit | Motor hatası | Runtime davranışı |
|---|---|---|---|
| Detayda `h1`/`postid` yok | seçici boş | `DetailParse(field)` | "Kaynak değişmiş" + health `degraded` |
| Liste 0 kart | seçici boş, HTTP 200 | `Protocol(LIST, "no cards")` | Boş sayfa değil, uyarı |
| Arama JSON değil | content-type | `Http(code, SEARCH)` | Tekrar; sonra hata |
| Bölüm API 5xx | HTTP | `Http(5xx, CHAPTERS)` | 1 retry, sonra hata |
| `total_pages > 100` | DTO | `Protocol(CHAPTERS, "total_pages")` | Hata; veri yazılmaz |
| Bölüm API 200, `items` boş | DTO | `ChapterPage(empty)` (hata değil) | "Bölüm yok" |
| `lock-card` | DOM | `ChapterReadResult.Locked(chapterUrl)` (sonuç) | Kilit UI + WebView |
| `ciphertext` yok, düz img yok | DOM | `EmptyReader` | "Okuyucu değişmiş" |
| Payload'da `cid/e/g` eksik | DTO | `Protocol(READER, "gated fields")` | Hata |
| Challenge 403 | `imc_challenge_required` | **hata değil**, durum geçişi | — |
| Challenge token'sız | `data.token == null` | `KeyChallengeFailed(code, n)` | WebView teklifi |
| `rest_cookie_invalid_nonce` | kod | nonce'suz 1 retry | — |
| `imc_rate_limited` | kod | `RateLimited(n)` | "Biraz bekleyip tekrar dene" |
| `imc_bad_request` | kod | `Protocol(KEY, "bad request")` | Geliştirici hatası; health `broken` |
| Anahtar 64 hex değil | uzunluk | `Protocol(KEY, "key length")` | Hata |
| AES padding hatası | istisna | `Crypto` → 1 key refresh retry | Retry da olmazsa hata |
| Görsel 403/404 | HTTP | `Http(code, IMAGE)` | Referer=chapter ile 1 retry |
| Görsel `image/*` değil | content-type | `Protocol(IMAGE, "content-type")` | Önbelleğe yazma |

İlke: **sessiz boş sonuç yok.** Her boş liste ya `hasNext=false` (liste sonu) ya da
tipli bir hata/sonuçtur.

---

## 12. Önbellek, paralellik, limitler

| Öğe | Politika | Gerekçe |
|---|---|---|
| chapter-key | `(cid, epoch, grant)` → anahtar, TTL 10 dk | Aynı bölüm tekrar açılışında 403 döngüsü olmasın |
| challenge token | önbelleğe alınmaz | Tek kullanımlık olabilir **[?]** |
| tür listesi | oturum boyu | Katalog her aramada çekilmesin |
| bölüm sayfaları | 4 paralel, sıra korunur | 50×3 isteği hızlandırır |
| chapter-key | seri, en fazla 3 POST | Token sırası ve rate-limit |
| liste/detay | paralel yok | Tek istek |
| boş sonuç | önbelleğe yazılmaz | Geçici hata kalıcılaşmasın |

---

## 13. Doğrulanmayan varsayımlar

Bunlar tasarımı bloke etmez ama canlı testte ilk kontrol edileceklerdir:

1. `siteZone = UTC` (Keiyoushi override'ı; ölçümde zaman dilimi kaydı yok).
2. PBKDF2 `salt` dalı (`decryption_key` örnekte boş).
3. `div.imip-protected-gallery` (vault) dalının Paradox'ta hiç görünmemesi.
4. Tür filtresi yolunun `/seri/<tür>/` + `page/N/` biçimi.
5. Görsellerin referer olmadan da 200 dönmesi (ölçüldü) — 403 senaryosu denenmedi.
6. Challenge token'ının tek kullanımlık olup olmadığı; 10 dk anahtar TTL'i tahmin.
7. Arama `hasNext` eşiğinin her zaman 10 olması.
8. `created_at` biçiminin tüm bölümlerde `yyyy-MM-dd HH:mm:ss` olması.

---

## 14. Test senaryoları (JVM matrisi)

| Senaryo | Beklenen |
|---|---|
| `popular(1)` | ≥ 30 kart, hepsi `/seri/` yolu, `hasNext=true` |
| `popular(2)` | ilk sayfayla kesişim yok, kart sayısı 33 civarı **[G]** |
| `search("one",1)` | ≤ 10 kayıt, hepsi `post_type=manga` |
| `search("",1)` + tür | filtre yolu kullanılır |
| `details(/seri/infinite-evolution-starting-from-zero/)` | `postId=2469`, kapak `og:image` |
| `chapters(2469,1)` | 50 kayıt, ilk `bolum-142`, son `bolum-93` **[G]** |
| `chaptersAll(2469)` | `total_pages` sayısı kadar sayfa, tekrar yok |
| `read(bolum-2)` | 11 sayfa, canvas URL'leri `c1.skycdn.online` **[G]** |
| `read(bolum-142)` | `ChapterReadResult.Locked(chapterUrl)`, chapter-key çağrısı yok **[G]** |
| chapter-key challenge | 403 → token → 500 ms → 200 `key` |
| nonce hatası | nonce'suz tek retry, başarılı |
| bozuk ciphertext | 1 key refresh, sonra `Crypto` |
| `image(page0)` | 200, `image/webp` **[G]** |

---

## 15. Uygulama sırası (Faz 1)

1. `InitMangaConfig` + DTO'lar + `AesCbc`/`CanvasDecoder` (saf fonksiyonlar, JVM testi).
2. Liste + arama + detay (ağ yok, fixture HTML/JSON ile).
3. Bölüm toplama + `chaptersAll`.
4. `ChapterKeyResolver` durum makinesi (sahte HTTP ile tüm dallar).
5. `read()` boru hattı + kilit dalı.
6. Paradox config satırı, canlı probe, health kanıtı.

## 16. Hizalama

- 2026-12-03 — Doc Aligner: `package` satırı eski paket kökünden `tr.pulsar.v3.core.initmanga`ya alındı.
  §10 yerel `PageRef`/`ChapterReadResult` kısayolları kanonik ENGINE-CONTRACT §2.2 tiplerine
  bağlanmalıydı; `Ready`/`RequiresWebView` adları yerel tasarım adıydı (sonraki notta kapatıldı).
- 2026-12-03 — Son hizalama: §3 kanonik `SourceEngine` yüzeyine bağlandı; `Ready`/`RequiresWebView`
  kaldırıldı, sayfalar `ChapterReadResult.Pages`, kilit `ChapterReadResult.Locked(chapterUrl)`.
  §10 yerel `PageRef`/`ChapterReadResult`/`InitMangaError.Locked` tanımları silindi.
