# manga/v3

V3 yayın hattı. Son yayın: **1.6.922** (versionCode **922**).

| paket | flavor | kaynak |
|---|---|---:|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 40 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 12 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 181 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 75 |

- Toplam **308** kaynak. APK'lar `manga/v3/apk/` altında; index ve source_map 308 kayıtla eşleşir.
- 922: Seitoon API motoru (21/21 sayfa), MonoManga roman filtresi (16/16 manga sayfası), Paradox retry/pace (17/17), tile/decode JVM güvenliği, CF görünür WebView login akışı.
- 922 bilinen açıklar: Okutoon/Hattori/Slept yayın dışı; Manga Ruhu giriş/paywall; Ragnar/Gaiatoon/Webtoon Hattı CF challenge; Manga Denizi tile cihaz doğrulaması; MonoManga romanları artık listede yok.
- Kotatsu katmanı açık: 160 kaynak; veri seti 154 kayıtla birleşir.
- `manga-tr.com` Cloudflare değil DDoS-Guard kullanır; `(CF)` etiketi taşımaz.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
