# manga/v3

V3 yayın hattı. Son yayın: **1.6.911** (versionCode 911).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 25 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 7 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 164 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 |

- 911 TR turu: 5 generic-html adayından 2'si geçti
  (Kairatoon, Manga Portalı); Mono Manga, Tr Manga ve AeroToon elendi.
- Kotatsu boş liste listesindeki 32 aday yeniden tarandı; yalnız Anikiga
  geçti, o da 910'dan beri pakette. Yeni Kotatsu kaynağı eklenmedi.
- MangaReader motoru (`engine:mangareader`) derlendi ve kayıtlı; 21 TR
  adayının tamamı canlı taramada geçmedi (boş liste/DNS/TLS/404), yayında yok.
- WebtoonOku özel motoru (`engine:webtoonoku`) 909'dan beri yayında.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages + ilk görsel.
- `index.min.json` ve `source_map.json` APK'lardaki 25/7/164/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
