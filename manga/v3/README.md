# manga/v3

V3 yayın hattı. Son yayın: **1.6.913** (versionCode 913).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 33 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 7 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 164 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 |

- 913 TR turu: Pati Manga eklendi. Yeni `readerSelector` desteğiyle
  `#ymkReaderPages img.ymk-chapter-img` üzerinden 15 sayfa ve ilk görsel 200.
- 912 TR turu: 7 kaynak eklendi — TRManga, Piescans, Toontaku, MangaMAC,
  Okutoon, Manga Denizi, AeroToon.
- `generic-html` motorunda `pageApiUrl` (JSON sayfa API'si) ve
  `readerJsonPattern` (gömülü JSON'dan sayfa URL'si) modları var. Okutoon
  202 sayfalık API yanıtıyla, Manga Portalı 8/8 sayfayla doğrulandı.
- Paywall/üyelik duvarı ölçülen kaynaklar yayına alınmadı: Lavinia, Nona,
  KuroiManga (.com/.site), Saç Güzellik, Ragnarscans2, Ruhmanga, Moon Daisy,
  SummerToon, Tonizu (kısmi), Oblivion (AJAX).
- MonoManga 912/913'e alınmadı: testte list/chapters/pages geçti, yayın
  öncesi tekrar taramada seri detayları 503 döndü; sonraki sürümde retry.
- Nemesis Scans yalnız donghua bölümü (1280x720 video kapağı) sunduğu için
  manga kaynağı sayılmadı. 10 aday alan adı park/ölü (NXDOMAIN, parked, TLS).
- MangaReader motoru (`engine:mangareader`) derlendi ve kayıtlı; 21 TR
  adayının tamamı canlı taramada geçmedi (boş liste/DNS/TLS/404), yayında yok.
- WebtoonOku özel motoru (`engine:webtoonoku`) 909'dan beri yayında.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages + ilk görsel.
- `index.min.json` ve `source_map.json` APK'lardaki 33/7/164/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
