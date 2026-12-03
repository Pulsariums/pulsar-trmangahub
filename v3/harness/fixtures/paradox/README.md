# Paradox V3 test korpusu

`paradoxscans.com` (motor: `engine:initmanga`, kaynak anahtarı `paradoxscans|tr|manga`)
üzerinden 2026-12-03 sabahı alınmış gerçek yanıtlardan oluşan, ağsız tekrar oynatılabilir
(replay) korpus. Amaç, V3 JVM harness'inin liste, arama, detay, bölüm ve okuyucu
senaryolarını canlı siteye çıkmadan aynı girdilerle koşabilmesidir. HTML/JSON dosyaları
olduğu gibi kopyalandı; hiçbir alan kırpılmadı veya yeniden biçimlendirilmedi.

## Dosya eşlemesi

| Fixture | Kaynak dosya | Temsil ettiği |
|---|---|---|
| `listing-manga-ranking.html` | `home_manga-ranking.html` | Popüler liste, sayfa 1 (24 kart) |
| `listing-page2.html` | `ranking-p2.html` | Popüler liste, sayfa 2 (24 kart) |
| `search-one.json` | `search.json` | `initlise/v1/search` yanıtı, 10 sonuç |
| `detail-infinite-evolution.html` | `detail.html` | Seri detayı (`/seri/infinite-evolution-starting-from-zero/`) |
| `chapters-2469-p1.json` | `chapters.json` | Bölüm listesi, manga 2469, sayfa 1 (50 öğe, 142→93) |
| `reader-bolum-2.html` | `ch-bolum-2.html` | Bölüm 2 okuyucu HTML'i (şifreli payload + canvas iskeleti) |
| `decrypted-bolum-2.html` | `ch2.html` | Çözülmüş bölüm HTML'i, 11 `imc-protected-canvas` |
| `pages-bolum-2.json` | `ch2-pages.json` | Bölüm 2 sayfa URL listesi (11 adet, `c1.skycdn.online`) |
| `page1.webp` | `page1.webp` | Bölüm 2 ilk sayfa görseli, VP8X 1920×1080 |

## Hangi harness senaryolarında kullanılır

`v3/docs/HARNESS-JVM.md` §4 senaryo numaralarıyla:

- **1 `home.popular`**, **3 `home.scroll`** — iki liste fixture'ı; sayfa 2'de yeni URL oranı
  ve `listing-manga-ranking.html` ile örtüşme ölçümü.
- **4 `search.query`** — `search-one.json`; `post_type=="manga"` süzgeci ve alan doluluğu.
- **6 `manga.cover`**, **7 `manga.chapters`** — detay ve bölüm JSON'u; `postid-<id>`,
  slug tekilliği, sıra tutarlılığı, `locked_count`.
- **8 `reader.pages`** — `reader-bolum-2.html` + `pages-bolum-2.json`; sayfa sayısı,
  URL mutlaklığı/tekilliği.
- **9 `reader.images`** — `page1.webp`; `image/*`, magic byte, ≥1024 bayt, sha256.
- **2, 5, 10** (`home.latest`, `search.filters`, `mirror`) bu korpusta yok: güncel liste,
  filtre uçları ve alternatif host yakalanmadı. Bu senaryolar için fixture uydurulmaz;
  `--replay` altında `ERROR kind=ENV` beklenir.

## Ephemeral nonce / anahtar uyarısı

- `chapter-key` akışı geçicidir: `403 imc_challenge_required` → `data.token` → ~500 ms →
  `200 {"key":"<64 hex>"}`. Anahtar TTL'i yaklaşık **10 dakikadır**
  (`v3/docs/INITMANGA-DESIGN.md` §chapter-key). Yakalanan anahtar/token yalnız o oturum
  içindir; sonraki isteklerde geçersizdir ve canlıya karşı denenmemelidir.
- Bu korpustaki dosyalarda düz metin anahtar/nonce yoktur: `reader-bolum-2.html` içinde
  `nonce` eşleşmesi 0, `decrypted-bolum-2.html` yalnız canvas etiketlerini taşır.
  `decrypted-bolum-2.html` ve `pages-bolum-2.json` yerel türetmedir, ağ yanıtı değildir.
- Harness redaksiyon kuralı geçerlidir: `key`, `challenge_token`, `decryption_key`,
  `Cookie`, `Set-Cookie`, `Authorization` değerleri `"<redacted:len=N>"` olarak yazılır.
  Yeni fixture üretilirken bu alanlar korpusa ham hâlde eklenmez.
- `data-enc` alanı ters çevrilmiş base64 URL'dir; çözüm için `Referer` gerekir. Bu korpus
  canlı imaj indirme testi için değil, decode/magic/sha256 doğrulaması içindir.

## Boyut ve doğrulama

- Toplam: **3.014.248 bayt** (9 dosya + bu README + `manifest.json` hariç, yalnız veri
  dosyaları). Sınır 3 MB = 3×1024² = 3.145.728 bayt olarak uygulandı; görsel bu yüzden
  dahil edildi (tek dosya 1.184.168 bayt, HARNESS-JVM §4.3 ≤2 MB kuralına uygun).
- Doğrulama: `sha256sum` çıktısı `manifest.json` ile karşılaştırıldı; 9/9 eşleşti.
  Yeniden üretmek için:
  `cd v3/harness/fixtures/paradox && sha256sum *.html *.json *.webp`
- `captured_at` değerleri kaynak dosyaların mtime'ından alındı (yerel saat, +03:00).
  `source_url` değerleri canonical etiketi veya belgelenmiş endpoint'ten; türetilmiş
  dosyalarda kaynak okuyucu sayfasının URL'i yazılıdır.
- Bilinmeyen değer: `search-one.json` için arama terimi ve sayfa parametresi yakalanmadı
  (**BULUNAMADI**); manifestte endpoint yoluna yer verildi, parametre uydurulmadı.
