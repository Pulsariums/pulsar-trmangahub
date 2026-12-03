# manga/v3

V3 yayın hattı. Son yayın: **1.6.906** (versionCode 906).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 20 (16 gömülü + 4 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 4 (2 gömülü + 2 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 122 (107 Kotatsu + 15 G2) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 Kotatsu |

- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages ve ilk
  sayfa görseli HTTP 200 / image türü.
- G2 (gigaviewer) kaynakları 906'da eklendi: 15 Japon sitesi; params
  `seriesListIds` / `listStrategy` upstream'den çıkarıldı.
- comiciviewer motoru kayıtlıdır; 29 sitesi canlı kapıyı geçmediği için pakette yok.
- Anikiga gömülü veri setinde (tr 20).
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- `index.min.json` ve `source_map.json` APK'lardaki 20/4/122/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
