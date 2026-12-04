# manga/v3

V3 yayın hattı. Son yayın: **1.6.909** (versionCode 909).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 21 (17 gömülü + 4 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 4 (2 gömülü + 2 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 164 (107 Kotatsu + 15 G2 + 7 pilot + 35 toplu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 Kotatsu |

- WebtoonOku 909'da özel motorla eklendi: `v3/engines/webtoonoku`.
  Canlı kanıt: list=24, chapters=56, pages=10, ilk görsel HTTP 200 image/webp.
- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages + ilk görsel.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- HolyScans imzalı `admin-ajax` okuyucusu ve XiaoAiToon üyelik duvarı nedeniyle yayında değil.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- `index.min.json` ve `source_map.json` APK'lardaki 21/4/164/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
