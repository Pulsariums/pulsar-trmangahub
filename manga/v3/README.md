# manga/v3

V3 yayın hattı. Son yayın: **1.6.908** (versionCode 908).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 20 (16 gömülü + 4 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 4 (2 gömülü + 2 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 164 (107 Kotatsu + 15 G2 + 7 pilot + 35 toplu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 Kotatsu |

- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages ve ilk
  sayfa görseli HTTP 200 / image türü.
- 908 toplu tur: 114 global Madara/MangaThemesia/Zeist adayı tarandı;
  35'i görsel kapısını geçti ve pakete girdi.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- `index.min.json` ve `source_map.json` APK'lardaki 20/4/164/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
