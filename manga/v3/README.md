# manga/v3

V3 yayın hattı. Son yayın: **1.6.912** (versionCode 912).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 32 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 7 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 164 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 |

- 912 TR turu: 7 yeni kaynak eklendi — TRManga, Piescans, Toontaku,
  MangaMAC, Okutoon, Manga Denizi, AeroToon.
- `generic-html` motoru iki yeni mod kazandı: `pageApiUrl` (JSON sayfa API'si)
  ve `readerJsonPattern` (HTML içine gömülü JSON'dan sayfa URL'si). Okutoon
  202 sayfalık API yanıtıyla, Manga Portalı 8/8 sayfayla doğrulandı.
- MonoManga 912'ye alınmadı: canlı testte list/chapters/pages geçti, yayın
  öncesi tekrar taramada seri detayları 503 döndü; 913'te yeniden denenecek.
- Nemesis Scans yalnız donghua bölümü (1280x720 video kapağı) sunduğu için
  manga kaynağı sayılmadı. 10 aday alan adı park/ölü (NXDOMAIN, parked, TLS
  hatası) çıktı.
- MangaReader motoru (`engine:mangareader`) derlendi ve kayıtlı; 21 TR
  adayının tamamı canlı taramada geçmedi (boş liste/DNS/TLS/404), yayında yok.
- WebtoonOku özel motoru (`engine:webtoonoku`) 909'dan beri yayında.
- G2 gigaviewer 15 kaynak pakette; comiciviewer 29 sitesi CloudFront geo-403.
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- Paketlerdeki her kaynak canlı kapıdan geçti: list + chapters + pages + ilk görsel.
- `index.min.json` ve `source_map.json` APK'lardaki 32/7/164/48 kaynakla eşleşir.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
