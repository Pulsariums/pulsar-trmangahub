# manga/v3

V3 yayın hattı. Son yayın: **1.6.919** (versionCode **919**).

| paket | flavor | kaynak |
|---|---|---:|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 41 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 12 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 181 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 75 |

- Toplam **309** kaynak. APK'lar `manga/v3/apk/` altında; index ve source_map 309 kayıtla eşleşir.
- 919: Manga-TR `engine:mangatr` olarak bağlandı; imzalı bölüm listesi ve panel/plan doğrulandı. GhosToon TR18'e eklendi. MangaDenizi tile/plan yolu ve WebView CF/çerez altyapısı eklendi.
- 919 bilinen açıklar: MonoManga bölüm listesi 24/24 olsa da bazı bölümlerde sayfa seçicisi 0 dönebiliyor; Pati roman bölümlerinde sayfa listesi 0; 37 çift kaynak (dataset/Kotatsu aynı site) runtime'da birleştirilmedi. CF kaynakları cihazda doğrulanmadı.
- Kotatsu katmanı açık: 160 kaynak; veri seti 149 yüklenen kayıtla birleşir.
- `manga-tr.com` Cloudflare değil DDoS-Guard kullanır; `(CF)` etiketi taşımaz.
- Paketlerdeki kaynakların büyük kısmı canlı kapıdan geçti: liste + bölüm + sayfa + ilk görsel. Ancak 919 yayını cihaz testi tamamlanmadan yapıldı; bilinen açıklar yukarıdadır.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
