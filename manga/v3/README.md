# manga/v3

V3 yayın hattı. Son yayın: **1.6.926** (versionCode **926**).

| paket | flavor | kaynak |
|---|---|---:|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 47 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 13 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 181 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 75 |

- Toplam **316** kaynak. APK'lar `manga/v3/apk/` altında; index ve source_map 316 kayıtla eşleşir.
- 923: Okutoon (CF) HTML görselleriyle (3 seri × 4 bölüm, 24/24 görsel), Hattori Scans (CF) `_scPayload` çözümüyle (23/23 + 18/18 görsel), harness cookie/UA desteği.
- 924: Okutoon CDN görselleri için `image_proxy`; sayfa/kapak görselleri motorun TLS parçalı istemcisinden geçiyor.
- 925: Manga-TR araması (`/arama.html?view=sayfalama`) ve `page` sayfalaması; harness `search.query` PASS.
- 926: Kairatoon/Manga Denizi/Piescans arama yolları, GenericHtml `nativeId`, uyarlanabilir arama probe'u; 5 yeni TR + 2 yeni TR18 kaynak.
- 923 bilinen açıklar: Ragnar okuyucuda giriş istiyor; Slept sayfa API'si istek başına Turnstile token'ı istiyor; Manga Ruhu giriş/paywall; Manga Denizi tile cihaz doğrulaması; MonoManga romanları listede yok.
- Kotatsu katmanı açık: 160 kaynak; veri seti 154 kayıtla birleşir.
- `manga-tr.com` Cloudflare değil DDoS-Guard kullanır; `(CF)` etiketi taşımaz.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
