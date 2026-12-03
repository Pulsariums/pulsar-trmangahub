# manga/v3

V3 yayın hattı. Son yayın: **1.6.905** (versionCode 905).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 20 (16 gömülü + 4 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 4 (2 gömülü + 2 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 107 Kotatsu |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 48 Kotatsu |

- Paketlerdeki her Kotatsu kaynağı canlı kapıdan geçti: list + chapters + pages
  ve ilk sayfa görseli HTTP 200 / image türü. Kanıt: `.work/v3/wave21/out/media-*.txt`.
- Global tarama: 950 SFW + 275 18+ kaynağın tamamı denendi; kapıyı geçenler
  yukarıdaki sayılardır (107 + 48).
- Anikiga 1.6.905'te gömülü veri setine eklendi (canlı 8/8 kanıtı: TR2).
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- `index.min.json` ve `source_map.json` APK'lardaki 20/4/107/48 kaynakla eşleşir.
- G2 (comiciviewer/gigaviewer) motorları kayıtlıdır; veri satırları henüz pakette yok.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
