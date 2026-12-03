# Görsel Çözüm Hattı (Image Pipeline)

Sorumlu rol: 04 Image Pipeline. Kaynak: `v3/docs/PARADOX-BEHAVIOR.md` (ölçüm 2026-12-03) ve
`.work/v3/keiyoushi-source/lib-multisrc/initmanga/` (davranış referansı, kod kopyalanmadı).

Bu belge **tasarım sözleşmesidir**. Ölçülmüş değerler "kanıt", tasarım kararları "politika" etiketiyle ayrılır.
Kanıtı olmayan her satır `DOĞRULANMADI` yazar.

## 1. Paradox canvas akışı (kanıt)

Örnek bölüm: `manga_id 2469`, 11 canvas. Uçtan uca gözlenen yol:

```text
GET /seri/<slug>/<chapter-slug>/                    200, HTML
  └─ div#chapter-content içinde <script src="data:text/javascript;base64,...">
       └─ base64 çöz → JS metni
            └─ obje literali: {"v":2,"mode":"gated","cid":453,"e":20789,"g":"...","iv":"...","ciphertext":"..."}
  └─ sayfadaki InitMangaData: nonce="026ba34955", decryption_key="" (boş)

ANAHTAR
  ├─ salt alanı VAR ise  → PBKDF2(decryption_key, salt)          [motor yüzeyi; Paradox'ta DOĞRULANMADI]
  └─ salt YOK ise        → chapter-key challenge (aşağıda)        [Paradox'ta kanıtlandı]

POST /wp-json/initmanga/v1/chapter-key   (snake_case gövde, X-WP-Nonce)
  └─ 403 imc_challenge_required + data.token
       └─ ~500 ms bekle → aynı gövde + challenge_token
            └─ 200 {"key":"<64 hex>","e":20789} → 32 bayt AES anahtarı

ÇÖZME
  ciphertext(base64) ──AES-256-CBC/PKCS7── iv(hex) ──> HTML parçası
  HTML parçası → seç: canvas.imc-protected-canvas[data-enc]  |  img
    canvas → base64(data-enc) → baytları TERS ÇEVİR → UTF-8 CDN URL'si
    img    → data-original-src → data-src → src (data: ile başlayanı atla)

GÖRSEL
  GET https://c1.skycdn.online/init-manga/init-manga/2469/2/0001.webp
    → 200, image/webp, 1.184.168 bayt, 1920x1080        [kanıt: tek örnek]
```

Not: Örnek bölümde gövde **ham webp** döndü; görsel düzeyinde ek şifreleme yoktu. Motorda ayrıca
`imip-protected-gallery` / `imip_gate_unlock` dalı ve `#imip-key` fragment'ı ile tetiklenen bayt düzeyi
koruyucu vardır; **Paradox üzerinde gözlenmedi → DOĞRULANMADI**.

## 2. Genel boru hattı — evreler

Her evre tek sorumluluk taşır, bir sonrakine tipli nesne geçirir; hata evre etiketiyle fırlatılır.

| Evre | Ad | Girdi → Çıktı | Sorumluluk | Hata sınıfı |
|---|---|---|---|---|
| S0 | Normalize | `PageRef` → `ImageRequestSpec` | `data-enc` çöz, göreli yolu base'e göre mutlaklaştır, `#fragment` anahtarını ayır, `\u0026`/`&amp;` kaçışını aç | `URL_INVALID` |
| S1 | İstek kur | spec → `HttpRequest` | Referer (bölüm URL'si), UA, kaynak başına ek başlık; `NetworkProfile` seçimi | `POLICY_BLOCKED` |
| S2 | Taşıma | request → `RawBody` | OkHttp; TLS parçalama; sertifika toleransı; redirect politikası | `TLS_FAIL`, `HTTP_STATUS`, `TIMEOUT` |
| S3 | Çöz | `RawBody` + resolver zinciri → `ImageBlob` | Sırayla resolver dener; ilk `resolved` kazanır; hiçbiri → `RESOLVER_MISMATCH` | `DECRYPT_FAILED`, `CHECKSUM_FAILED` |
| S4 | Doğrula | bytes → `VerifiedImage` | sihirli bayt + MIME + boyut + piksel + sha256 | `NOT_IMAGE`, `SIZE_TOO_SMALL`, `TRUNCATED_BODY` |
| S5 | Yayınla | `VerifiedImage` → cache/okuyucu | içerik adresi (sha256) anahtarıyla yaz, istatistik güncelle | `HASH_DUPLICATE` (uyarı) |

Kurallar:

- S0–S2 site-bağımsızdır; yalnız `NetworkProfile` ve `Source` verisinden beslenir.
- S3 resolver'ları **veri** olarak seçilir: sayfa üreticisi hangi resolver zincirini gerektiğini bildirir,
  runtime sırayı uygular. Yeni şifreleme = yeni resolver kaydı; motor dallanması değil.
- S4 asla atlanmaz. Şifre çözme "başarılı" olsa bile çıktı görsel değilse yayınlanmaz.
- Bir evre başarısızsa üst evreye **kısmi gövde verilmez**; yarım görsel önbelleğe yazılmaz.

## 3. Resolver kayıt defteri

Her resolver: `id`, `accepts(ctx)`, `input`, `output`, `fail` davranışı, `idempotent` bayrağı.
Zincir sırası sabittir; `accepts` yanlışsa sessizce atlanır, loglanır.

### 3.1 URL üreticileri (sayfa → görsel adresi)

| id | Girdi | Çıktı | Davranış | Kaynak |
|---|---|---|---|---|
| `page.img-attr` | `Element` `<img>` | mutlak URL | `data-original-src` → `data-src` → `src`; `data:` şeması reddedilir | kanıt |
| `page.canvas-b64-reverse` | `canvas[data-enc]` | mutlak URL | base64 çöz → bayt dizisini ters çevir → UTF-8 oku → mutlaklaştır | kanıt |
| `page.plain-img` | `div#chapter-content > img` | mutlak URL | payload yoksa doğrudan `img` seç | kanıt (motor dalı) |

Çıkış her zaman **absolutize edilmiş, fragment'ı ayrıştırılmış** URL'dir. Fragment varsa `imageKey`
alanına taşınır, URL'de bırakılmaz.

### 3.2 İçerik çözücüleri (gövde → görsel)

| id | Girdi | Çıktı | Kabul koşulu / doğrulama | Kanıt |
|---|---|---|---|---|
| `body.identity` | gövde | gövde | İlk baytlar görsel sihirli baytıyla eşleşiyor | kanıt |
| `body.imip-protector` | gövde + 32 baytlık anahtar | görsel baytları | Uzunluk ≥ 68; son-3/son-2 bayt `0x38 0x7E`; son bayt `0x91` (düz) veya `0x92` (şerit karışık); son-4 bayt XOR `0xA5` = başlık sağlaması. Başarısızsa resolver reddeder, gövde kimliğe düşer | motor yüzeyi, Paradox'ta DOĞRULANMADI |
| `body.imip-strips` | `0x92` işaretli gövde | JPEG | Üst 16 şerit anahtardan türeyen permütasyonla geri dizilir; genişlik < 64 veya şerit yüksekliği < 16 ise **karıştırma atlanır** ve gövde olduğu gibi döner | motor yüzeyi, DOĞRULANMADI |

Şerit geri dizme kayıplıdır (JPEG yeniden kodlama). Bu yüzden `body.imip-strips` çıktısı
**orijinal değil türev** olarak işaretlenir ve `sha256` bu türev üzerinden hesaplanır.

### 3.3 Anahtar çözücüleri (bölüm → anahtar)

Zincir: `key.chapter-challenge` → başarısızsa hata; `key.pbkdf2` yalnız `salt` alanı doluysa denenir.

| id | Girdi | Çıktı | Davranış |
|---|---|---|---|
| `key.pbkdf2` | `decryption_key` (base64), `salt` (hex) | 32 bayt | base64 → parola; PBKDF2-HMAC-SHA512, 999 iterasyon, 256 bit |
| `key.chapter-challenge` | `cid`, `e`, `g`, `nonce` | 32 bayt | POST `chapter-key`; `403 imc_challenge_required` → `data.token` → **500 ms** → `challenge_token` ile tekrar; `200 key` hex → 32 bayt |
| `key.vault-unlock` | `nonce`, `tok`, `cid`, `data-g`, `data-e` | `(key, urls)` | `multipart/form-data` POST `admin-ajax`; `action=imip_gate_unlock`; sunucu `k`/`s`/`u` döner; akış anahtarı `token + "_" + cid (+ "_" + s)` tohumundan türetilir; `k` ve `u` bu akışla maskelenmiş gelir; `u` açılınca JSON **URL dizisi** olur |

`key.vault-unlock` çıktısındaki her URL'ye anahtar, istek fragment'ına değil **istek nesnesine**
`headers`/`tag` olarak bağlanır; böylece S1'de kaybolmaz.

### 3.4 Sayfa çözücüleri (HTML → payload)

| id | Girdi | Çıktı | Davranış |
|---|---|---|---|
| `chapter.payload-aes` | `div#chapter-content` script'leri | HTML parçası | `ciphertext` içeren obje literalini bul → base64 gövde + hex IV → AES-256-CBC/PKCS7 |
| `chapter.gate-check` | bölüm HTML'i | `Locked` \| `Free` | `div.lock-card` var → `ChapterReadResult.Locked` döner (hata veya boş liste değil) |
| `chapter.script-src` | `<script>` | JS metni | `src="data:text/javascript;base64,..."` ise base64 çöz, değilse `data()` |

## 4. İstek politikası (S1)

| Alan | Değer | Gerekçe |
|---|---|---|
| `Referer` | Bölüm URL'si; yoksa detay URL'si | CDN sıcak bağlantı kontrolü |
| `User-Agent` | Kaynak verisindeki UA; yoksa Chrome 124 masaüstü | Kanıt: UA Chrome 124 |
| `X-Requested-With` | Yalnız API/challenge isteklerinde `XMLHttpRequest` | Kanıt |
| `X-WP-Nonce` | `nonce` doluysa gönder | Motor davranışı |
| `Accept` | `image/avif,image/webp,image/*;q=0.8` | Format pazarlığı |
| Sertifika | `NetworkProfile` toleransı (OkHttp) | Kanıt: site tarafı sertifika zinciri sorunlu |
| Redirect | En fazla 3; hedef host CDN ise Referer korunur | Tasarım |
| Eşzamanlılık | Kaynak başına 3 paralel istek, görsel başına 1 deneme + 2 tekrar | Tasarım |

`Retry-After`, `403` challenge, `429` ve `5xx` için üstel geri çekilme (500 ms → 1 s → 2 s); `404` tekrar edilmez.

## 5. Başarı ölçütleri (S4)

Görsel ancak dört kontrolü de geçerse `VerifiedImage` olur.

1. **MIME**
   - Sihirli bayt: `FF D8 FF` (JPEG), `89 50 4E 47` (PNG), `47 49 46 38` (GIF), `52 49 46 46 .... 57 45 42 50` (WebP),
     `66 74 79 70 61 76 69 66` (AVIF) — ilk 12 baytta aranır.
   - `Content-Type` `image/*` olmalı. Sihirli bayt ile başlık çelişirse **sihirli bayt kazanır**, uyarı loglanır.
   - `text/html`, `application/json`, `text/plain` gövde → `NOT_IMAGE` (Cloudflare/engel sayfası tipik).
2. **Boyut**
   - Kesin alt sınır: `> 1 KiB`. Bunun altı placeholder/ikon sayılır → `SIZE_TOO_SMALL`.
   - Politika uyarı eşiği: `< 32 KiB` (log, reddetme yok).
   - Üst sınır: 40 MiB; aşılırsa akış kesilir → `BODY_TOO_LARGE`.
   - `Content-Length` ile alınan bayt sayısı eşleşmezse → `TRUNCATED_BODY`.
3. **Piksel**
   - Başlıktan boyut okunur (PNG IHDR, JPEG SOFn, WebP VP8/VP8L/VP8X). Okunamazsa `null`, hata değil.
   - `width == 0 || height == 0` → `NOT_IMAGE`.
   - Politika: en az bir kenar ≥ 200 px beklenir; altındaysa kabul + `low_resolution` uyarısı.
     (Paradox kanıtı 1920x1080; alt sınır **politika**, gözlem değil.)
4. **Hash**
   - `sha256(bytes)` her kabulde hesaplanır; önbellek anahtarı ve tekilleştirme bunun üzerinden yürür.
   - Aynı bölümde iki farklı sayfa aynı sha256 → `HASH_DUPLICATE` uyarısı, ikinci sayfa `suspect` işaretlenir.

Ek tutarlılık: beklenen sayfa sayısı ile çözülen URL sayısı karşılaştırılır. Eksikse
`PAGE_COUNT_MISMATCH` (hata değil, sağlık bulgusu); okuyucuya kısmi liste verilir ve durum raporlanır.

## 6. Hata sınıfları

| Kod | Evre | Tekrar | Kullanıcı mesajı (TR) |
|---|---|---|---|
| `URL_INVALID` | S0 | hayır | Görsel adresi çözülemedi |
| `HTTP_STATUS` (4xx) | S2 | 404/410 hayır; 401/403 bir kez | Sunucu görseli vermedi |
| `HTTP_STATUS` (5xx) | S2 | 2 kez | Sunucu hatası, tekrar deneniyor |
| `TLS_FAIL` | S2 | 1 kez (parçalama profili değişir) | Güvenli bağlantı kurulamadı |
| `TIMEOUT` | S2 | 2 kez | Zaman aşımı |
| `CHALLENGE_REQUIRED` | S3 | evet (500 ms sonra) | Bölüm anahtarı isteniyor |
| `KEY_EXPIRED` | S3 | 1 kez (nonce'suz tekrar) | Anahtar süresi doldu |
| `RATE_LIMITED` | S3 | hayır, bekleme öner | Çok hızlı yükleniyor, biraz bekleyin |
| `DECRYPT_FAILED` | S3 | hayır | İçerik çözülemedi |
| `CHECKSUM_FAILED` | S3 | hayır | Görsel bütünlüğü bozuk |
| `RESOLVER_MISMATCH` | S3 | hayır | Desteklenmeyen görsel biçimi |
| `NOT_IMAGE` | S4 | hayır | Sunucu görsel yerine sayfa döndürdü |
| `TRUNCATED_BODY` | S4 | 1 kez | İndirme yarım kaldı |
| `SIZE_TOO_SMALL` | S4 | hayır | Görsel çok küçük |
| `BODY_TOO_LARGE` | S4 | hayır | Görsel beklenenden büyük |
| `HASH_DUPLICATE` | S5 | — (uyarı) | — |
| `PAGE_COUNT_MISMATCH` | S5 | — (bulgu) | Bazı sayfalar eksik olabilir |

Sınıflandırma kuralı: ağ hataları `retryable=true`, çözme/bütünlük hataları `retryable=false` +
`needsWebView=true` (motor çözemediyse WebView yoluna düşülür).

## 7. Kotlin imzaları

```kotlin
enum class PipelineStage { NORMALIZE, REQUEST, TRANSPORT, DECODE, VALIDATE, PUBLISH }

sealed class ImageFailure(message: String?) : Exception(message) {
    abstract val stage: PipelineStage
    abstract val code: String
    abstract val retryable: Boolean
    open val needsWebView: Boolean get() = false
}

// `PageRef` kanoniktir: ENGINE-CONTRACT §2.2 (index, url, decode, referer, headers).
// Bu belge yerel PageRef tanımlamaz; eski `rawUrl`/`source`/`chapterUrl` alanları kanonik
// `url`/`decode`/`referer` karşılıklarıdır (eşleme: ENGINE-CONTRACT §2.2 tablosu).

data class ImageRequestSpec(
    val url: String,
    val referer: String,
    val key: ByteArray? = null,   // fragment'tan ayrılan içerik anahtarı
    val resolverChain: List<ResolverId>,
)

data class ImageBlob(
    val bytes: ByteArray,
    val declaredMime: String?,
    val derived: Boolean = false, // şerit geri dizme gibi türevler
)

data class VerifiedImage(
    val bytes: ByteArray,
    val mime: String,
    val width: Int?,
    val height: Int?,
    val sha256: String,
    val warnings: Set<ImageWarning>,
)

interface UrlProducer {
    val id: ResolverId
    fun accepts(ref: PageRef): Boolean
    fun produce(ref: PageRef): List<String>          // canvas → ters çevrilmiş URL
}

interface BodyResolver {
    val id: ResolverId
    fun accepts(blob: ImageBlob): Boolean
    fun resolve(blob: ImageBlob): ImageBlob           // başarısızsa ImageFailure
}

interface KeyResolver {
    val id: ResolverId
    suspend fun resolve(payload: ChapterPayload, ctx: KeyContext): ChapterKey
}

data class ChapterKey(val bytes: ByteArray)

interface ImagePipeline {
    suspend fun pageUrls(chapterUrl: String): ChapterReadResult   // kanonik: ENGINE-CONTRACT §2.2
    suspend fun fetch(spec: ImageRequestSpec): VerifiedImage
}

interface ImageValidator {
    fun validate(blob: ImageBlob): VerifiedImage
}
```

Sözleşmeler:

- `pageUrls` kilitli bölümde `ChapterReadResult.Locked` döner; boş `Pages` dönmez, istisna fırlatmaz.
- `fetch` yalnız `VerifiedImage` döner; her başarısızlık `ImageFailure` alt tipidir.
- `ByteArray` alanları savunmacı kopyalanır; resolver'lar girdiyi mutasyona uğratmaz (`ImageBlob` immutable kabul edilir).
- Resolver zinciri `List<ResolverId>` olarak veriden gelir; runtime yalnız kayıt defterinden çözer.

## 8. Doğrulanmayanlar

- `imip` bayt düzeyi koruyucu ve 16 şerit geri dizme: motor kodunda var, Paradox örnek bölümünde tetiklenmedi.
- `key.pbkdf2` dalı: `salt` alanı Paradox örnek payload'unda yoktu.
- `key.vault-unlock` (admin-ajax `imip_gate_unlock`): Paradox'ta gözlenmedi.
- Minimum boyut / piksel eşikleri ve eşzamanlılık sayıları bu belgenin politikasıdır, ölçüm değildir.

## 9. Hizalama

- 2026-12-03 — Doc Aligner: §7 yerel `PageRef` tanımı kaldırıldı; kanonik tanım
  ENGINE-CONTRACT §2.2. `pageUrls` dönüşü eski dönüş tipi yerine `ChapterReadResult`; §3.4
  kilit dalı "boş liste" → `ChapterReadResult.Locked`. Paket adı `tr.pulsar.v3.core`.
