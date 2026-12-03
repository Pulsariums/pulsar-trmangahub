# manga/v3

V3 yayın hattı. Son yayın: **1.6.904** (versionCode 904).

| paket | flavor | kaynak |
|---|---|---|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 19 (15 gömülü + 4 Kotatsu) |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 4 (2 gömülü + 2 Kotatsu) |

- Kotatsu kaynakları yalnız canlı kapıdan geçenlerdir: list + chapters + pages
  ve ilk sayfa görseli HTTP 200 / image türü. Kanıt: `.work/v3/wave20/out/media-check.*`.
- Pakete giren Kotatsu kaynakları: Mangaoku, MangaWow, TilkiScans, ShadowCeviri
  (TR); Mikrokosmosfb, SnscoeurTurkey (TR 18+).
- Kotatsu istemcisi DPI taşıması kullanır: TLS ClientHello parçalama + DoH.
- Webtoonia 1.6.903'te okuyucu oturumu istediği için çıkarıldı; 1.6.902'nin
  test edilmemiş 103'lük Kotatsu katmanı yayında değildir.
- `index.min.json` ve `source_map.json` APK'daki 19/4 kaynakla eşleşir.
- `global` / `global18` paketleri bu yayın turunda yoktur.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
