# manga/v3

V3 yayın hattı. Son yayın: **1.6.921** (versionCode **921**).

| paket | flavor | kaynak |
|---|---|---:|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 39 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 12 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 181 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 75 |

- Toplam **307** kaynak. APK'lar `manga/v3/apk/` altında; index ve source_map 307 kayıtla eşleşir.
- 921: TR kaynakları tam bölüm okumasıyla denetlendi. MangaMAC, AeroToon, trmangaoku, Toontaku, MonoManga ve Pati düzeltmeleri; Manga-TR iki bölümde 40/40 sayfa HTTP 200. CF kaynaklarında WebView bayrakları açıldı. Çalışmayan 5 TR kaydı (Okutoon, Seitoon, Slept, Hattori, MangaGezgini) paket dışına alındı.
- 921 bilinen açıklar: MonoManga roman serileri 0 sayfa; Manga Ruhu giriş/paywall; Ragnar/Gaiatoon/Webtoon Hattı CF challenge; Manga Denizi tile cihaz doğrulaması; AeroToon `i.ibb.co` yavaşlığı; Manga-TR hızlı ardışık isteklerde 503.
- Kotatsu katmanı açık: 160 kaynak; veri seti 154 kayıtla birleşir.
- `manga-tr.com` Cloudflare değil DDoS-Guard kullanır; `(CF)` etiketi taşımaz.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
