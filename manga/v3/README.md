# manga/v3

V3 yayın hattı. Son yayın: **1.6.902** (versionCode 902).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 118 (15 gömülü veri + 103 Kotatsu TR SFW) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 21 (3 gömülü veri + 18 Kotatsu TR HENTAI) |

- APK'lar `apk/`, ikonlar `icon/` altındadır; `index.min.json` dört alanlı repo sözleşmesine uyar.
- `index.min.json` içindeki `sources` listesi yalnız gömülü veri setini (TR 15 / TR18 3) listeler.
  Kotatsu katmanı APK içinden yüklenir; sayılar gömülü veri seti + Kotatsu enum süzgecinden hesaplanır.
- `global` / `global18` paketleri derlenebilir durumdadır; bu yayın turunda yayınlanmadı.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
