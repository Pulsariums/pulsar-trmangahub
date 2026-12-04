# manga/v3

V3 yayın hattı. Son yayın: **1.6.910** (versionCode 910).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 23 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 7 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 164 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 |

- 910 TR kalan turu: 93 aday canlı tarandı; 5 yeni kaynak eklendi
  (Hayalistic, KazeScans, Amanga Planet, JiangzaiToon, Merlin Manga).
- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages + ilk görsel.
- MangaReader motoru (`engine:mangareader`) derlendi ve kayıtlı; 21 TR kaynağı için
  veri satırları ve canlı tarama sıradaki adım.
- WebtoonOku özel motoru (`engine:webtoonoku`) 909'dan beri yayında.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- `index.min.json` ve `source_map.json` APK'lardaki 23/7/164/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
