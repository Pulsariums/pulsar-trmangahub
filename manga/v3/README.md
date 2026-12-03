# manga/v3

V3 yayın hattı hazır olduğunda `index.min.json` ve `repo.json` bu dizine yazılacak.

- Bugün `v3/repo/` boştur; build/publish uygulanmadı (bkz. `v3/docs/CUTOVER.md`, `v3/docs/PACKAGING.md`).
- Bu dizin şimdilik yalnız yer tutucudur; istemciye depo adresi olarak verilmemelidir.
- V3 yayını geldiğinde APK'lar `v3/repo/apk/` altında kalır; index `apk` alanları bu dosyalara mutlak raw URL ile bağlanır.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json` ve `repo.json`) bu geçişte değiştirilmez.
