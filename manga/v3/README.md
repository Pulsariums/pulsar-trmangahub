# manga/v3

V3 yayın hattı. Son yayın: **1.6.920** (versionCode **920**).

| paket | flavor | kaynak |
|---|---|---:|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 41 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 12 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 181 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 75 |

- Toplam **309** kaynak. APK'lar `manga/v3/apk/` altında; index ve source_map 309 kayıtla eşleşir.
- 920: Manga-TR novel filtresi + DDoS-Guard `__ddg2_` çerezi eklendi; gerçek manga serisinde `list=15, chapters=103, pages=22`, ilk görsel 200. Okutoon'da `tls_fragment` geri kondu; WebView transport/çerez altyapısı eklendi.
- 920 bilinen açıklar: Okutoon bölüm API'si `403 app_required`, sayfa 0; MonoManga bazı bölümlerde sayfa seçicisi 0; Pati roman sayfa 0; 37 çift kaynak runtime'da birleştirilmedi.
- Kotatsu katmanı açık: 160 kaynak; veri seti 149 yüklenen kayıtla birleşir.
- `manga-tr.com` Cloudflare değil DDoS-Guard kullanır; `(CF)` etiketi taşımaz.
- Paketlerdeki kaynakların büyük kısmı canlı kapıdan geçti: liste + bölüm + sayfa + ilk görsel. Ancak 920 yayını cihaz testi tamamlanmadan yapıldı; bilinen açıklar yukarıdadır.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
