# manga/v3

V3 yayın hattı. Son yayın: **1.6.907** (versionCode 907).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 20 (16 gömülü + 4 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 4 (2 gömülü + 2 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 129 (107 Kotatsu + 15 G2 + 7 pilot) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 Kotatsu |

- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages ve ilk
  sayfa görseli HTTP 200 / image türü.
- 907 pilotu: 50 global Madara/MangaThemesia/Zeist kaynağı denendi; 9 görsel
  kapısını geçti, 2'si mevcut Kotatsu kaynağıyla aynı host olduğu için elendi,
  **7 yeni kaynak** eklendi (1668Manga, Akaza Scans, Aster Scans, Athrea Scans,
  Hot Cabaret Scan, Ngomik, Aarlas).
- G2 gigaviewer 15 kaynak 906'dan beri pakette.
- comiciviewer 29 sitesi CloudFront geo-403 nedeniyle pakette yok.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- `index.min.json` ve `source_map.json` APK'lardaki 20/4/129/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
