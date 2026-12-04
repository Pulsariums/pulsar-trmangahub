# manga/v3

V3 yayın hattı. Son yayın: **1.6.915** (versionCode 915).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 34 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 7 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 181 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 75 |

- 915 turu: 17 global SFW + 27 global18 kaynağı eklendi; global 181, global18 75.
- 914 TR turu: MonoManga eklendi. Site HTTP/2 isteklerini 503 ile
  engelliyordu; kaynak `network.http1=true` ile HTTP/1.1'e sabitlendi.
  Doğrulama: list=24, chapters=24, pages=3, ilk görsel 200 image/webp.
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
- Nemesis Scans yalnız donghua bölümü (1280x720 video kapağı) sunduğu için
  manga kaynağı sayılmadı. 10 aday alan adı park/ölü (NXDOMAIN, parked, TLS).
- MangaReader motoru (`engine:mangareader`) derlendi ve kayıtlı; 21 TR
  adayının tamamı canlı taramada geçmedi (boş liste/DNS/TLS/404), yayında yok.
- WebtoonOku özel motoru (`engine:webtoonoku`) 909'dan beri yayında.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages + ilk görsel.
- `index.min.json` ve `source_map.json` APK'lardaki 34/7/181/75 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
