# manga/v3

V3 yayın hattı. Son yayın: **1.6.903** (versionCode 903).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 15 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 2 |

- 1.6.903 yalnız canlı testten geçen gömülü veri kaynaklarını taşır. 15 TR kaynağı
  `@name` canlı koşusunda list/chapters/pages adımlarını hatasız geçti; tr18'de
  Webtoonia okuyucu oturumu istediği için çıkarıldı, kalan 2 kaynak geçti.
- Kotatsu katmanı 1.6.902'de test edilmeden paketlenmişti ve tr18'de 18/18 kaynak
  düştü. Katman şimdi kapalıdır; DPI (TLS parçalama + DoH) taşıması eklendi,
  canlı PASS listesi çıkınca ayrı sürümde açılacak.
- `index.min.json` içindeki `sources` listesi APK'daki kaynaklarla aynıdır.
- `global` / `global18` paketleri bu yayın turunda yoktur.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
