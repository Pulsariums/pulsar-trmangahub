# Paradox Scans — davranış sözleşmesi (Phase 0)

Kaynak: canlı site + Keiyoushi `initmanga` motorunun davranışı (kod kopyalanmadı).
Ölçüm tarihi: 2026-12-03. Kanıt dosyaları: `.work/v3/paradox/`.

Base: `https://paradoxscans.com`
UA: Chrome 124 masaüstü. Liste/detay istekleri normal GET; API istekleri `X-Requested-With: XMLHttpRequest`.

## 1. Liste

| Ne | İstek | Sonuç |
|---|---|---|
| Popüler | `GET /manga-ranking/` | 200, 415 KB, 24 kart |
| Güncel | `GET /recently-updated/` | 200, 497 KB, 24 kart |
| Katalog | `GET /seri/` | 200, 500 KB, 24 kart |
| Sayfa 2 | `GET /manga-ranking/page/2/` | 200, 385 KB, 24 kart, farklı slug'lar |

- Kart seçici: `div.manga-item-grid` (24 kart); her grid tam 1 `div.uk-panel` içerir.
  Sayfada toplam **44** `uk-panel`, bunların **34**'ü `/seri/` linklidir (20'si liste dışı:
  menü/yan panel). `div.manga-card` **yok** (V2 config'inin birinci hatası).
- Başlık/link: kart içinde `h2 a, h3 a`; kapak: `img` (`data-src`/`data-original-src`/`src`).
- Sayfalama: `ul.uk-pagination` var; sonraki sayfa `page/N/` yolu.

## 2. Arama

```
GET /wp-json/initlise/v1/search?term=<q>&page=<n>
X-Requested-With: XMLHttpRequest
```

- 200, JSON dizi; sayfa başına 10.
- Alanlar: `title`, `url`, `thumb`, `post_type`.
- `post_type == "manga"` olmayanlar (sticker vb.) elenir.

## 3. Detay

`GET /seri/<slug>/`

- `body` class'ında `postid-<id>` (ör. `postid-2469`).
- Başlık `h1`; kapak `meta[property=og:image]`; açıklama `div#manga-description`;
  durum `div.story-cover-wrap span.manga-status-ribbon` / JSON-LD.
- Bölüm yolları: `/seri/<slug>/<chapter-slug>/`.

## 4. Bölüm listesi

```
GET /wp-json/initmanga/v1/chapters?manga_id=<id>&per_page=50&paged=<n>
X-Requested-With: XMLHttpRequest
Referer: <detay veya bölüm URL'si>
```

- 200; gövde: `{ "items": [...], "total_pages": N, "current_page": N }` (**snake_case**).
- `items[]`: `slug`, `number`, `title`, `created_at`, `lock_type`, `is_purchased`.
- Örnek: manga_id 2469 → 50 kayıt/sayfa; ilk kayıt `bolum-142`, son `bolum-93`.
- `lock_type != "none" && !is_purchased` → kilitli bölüm.

## 5. Okuyucu

`GET /seri/<slug>/<chapter-slug>/`

- Kilitli bölümde `div.lock-card` var (ör. `bolum-142`); sayfa listesi boş döner.
- Ücretsiz bölümde okuyucu içeriği **şifreli**:
  - `div#chapter-content` içinde base64 `data:text/javascript;base64,...` script'i.
  - Çözülünce: `var InitMangaEncryptedChapter={"v":2,"mode":"gated","cid":453,"e":20789,"g":"...","iv":"...","ciphertext":"..."}`.
  - Sayfadaki `InitMangaData` içinde `nonce` (ör. `026ba34955`) ve `decryption_key` (bu sayfada boş).
- Görseller `canvas.imc-protected-canvas[data-enc]`; çözüm: `base64(data-enc)` → ters çevir → URL.

## 6. Anahtar alma (iki adımlı)

`POST /wp-json/initmanga/v1/chapter-key`

Gövde (snake_case! camelCase 400 `imc_bad_request` verir):

```json
{"chapter_id":453,"epoch":20789,"grant":"05180fa409d21fd7213a3a8cca0b5f90",
 "verdict":"pass","score":0,"codes":[],"challenge_token":""}
```

1. İlk istek: `403 imc_challenge_required`, `data.token` döner
   (ör. `1796280063.453.c958e4590c57afe66e618e5c8873a3d7`).
2. ~500 ms sonra aynı gövde + `challenge_token` ile tekrar: `200 {"key":"<64 hex>","e":"20789"}`.
3. `key` hex → 32 bayt AES anahtarı.

## 7. Şifre çözme

- Algoritma: AES-256-CBC, PKCS7. Anahtar: chapter-key'den; IV: payload `iv` (hex).
- `ciphertext` base64 → binary → decrypt → HTML parçası.
- Sonuç: 11 `canvas[data-enc]` (örnek bölüm). Her `data-enc`: base64 → ters çevir → CDN URL'si.
- Örnek URL: `https://c1.skycdn.online/init-manga/init-manga/2469/2/0001.webp`
- `GET` → 200, `image/webp`, 1.184.168 bayt, 1920x1080.

## 8. V2 neden kırıktı (kanıt)

V2 kaydı: `engine: custom`, `listPath: /seri/`,
`readerSelector: div.page-break img, div#readerarea img, #init-manga-single-chapter img`.

- Liste kartı `div.uk-panel`; V2 seçicisi `div.manga-item-grid` bekliyordu.
- Okuyucu CSS değil: AES + chapter-key challenge + canvas `data-enc`. Hiçbir CSS seçicisi bunu çözemez.
- Bu yüzden V3 kuralı: motor kod, site veri.

## 9. Phase 1 için gereken motor yüzeyi

- `popular(page)`, `latest(page)`, `catalog(page)`, `search(query,page)`, `filters(genre)`.
- `details(url)`, `chapters(mangaId, page)` (50'lik sayfalama).
- `pages(chapterUrl)` → kilit kontrolü → payload → chapter-key (challenge retry) → AES → canvas decode.
- `image(url)` → referer + `--ssl-no-revoke` benzeri sertifika toleransı (uygulamada OkHttp).
- `mirrors` ve `network` alanları veri satırından gelir.
