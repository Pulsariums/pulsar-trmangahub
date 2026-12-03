# V3 Roller (20 slot)

Her rol tek iş yapar, kendi `.work/v3/team/<slot>/` klasörüne yazar, kanıtla döner.
Ortak yasak: `pulsar-v2/**` okumak/import etmek, commit/push/deploy, uydurma değer.

## 01 — Engine Architect
Motor sözleşmesini yazar: `SourceEngine` metotları, yetenek bayrakları, sayfalama
modları (page/cursor/infinite), hata sınıfları, hook kuralı. Çıktı: `ENGINE-CONTRACT.md`.

## 02 — InitManga Engineer
Paradox davranışını Kotlin motor tasarımına çevirir: liste/arama/detay/bölüm/okuyucu,
chapter-key challenge durum makinesi, AES-256-CBC, canvas decode. Çıktı: `INITMANGA-DESIGN.md`.

## 03 — Runtime Engineer
`PulsarHttpSource` + lazy fabrika + `NetworkProfile` (TLS parçalama, DoH, proxy, UA/çerez,
Cloudflare, timeout/retry). Çıktı: `RUNTIME-DESIGN.md`.

## 04 — Image Pipeline
Görsel çözücüler: base64-ters, AES-CBC, canvas `data-enc`, referer/header, içerik doğrulama.
Çıktı: `IMAGE-PIPELINE.md`.

## 05 — Dataset Designer
Source→Endpoint modeli, kimlik/alias, dedupe, seçim, snapshot/diff, şema. Çıktı: `DATASET-MODEL.md`.

## 06 — Keiyoushi Adapter
`build.gradle.kts` alanlarını (theme/name/lang/contentWarning/baseUrl/libVersion) ve site
override'larını çıkaracak ingest tasarımı. Yerel klonu kullanır. Çıktı: `INGEST-KEIYOUSHI.md`.

## 07 — Rust Tool
`pulsar3` komut sözleşmesi: probe, ingest, merge, verify, build, diff; girdi/çıktı, exit kodu,
determinizm. Çıktı: `PULSAR3-CONTRACT.md`.

## 08 — JVM Harness
Kendi engine modüllerini JVM'de koşan test motoru tasarımı; senaryo matrisi ve kanıt JSON'u.
Çıktı: `HARNESS-JVM.md`.

## 09 — Device Probe
ADB ile extension APK'sını yükleyip aynı senaryoları koşan probe tasarımı; CF/WebView.
Çıktı: `HARNESS-DEVICE.md`.

## 10 — Packaging
4 flavor (`tr`,`tr18`,`global`,`global18`), paket kimliği, aynı imza, ikon/index/versionCode.
Çıktı: `PACKAGING.md`.

## 11 — CI
V3'e özel workflow'lar; trigger, secret, artifact, diff kapısı; v2 yolu yok. Çıktı: `CI.md`.

## 12 — License Auditor
Apache/GPL/none sınırı; hangi kod alınabilir, NOTICE, APK lisansı. Çıktı: `LICENSES.md`.

## 13 — QA Verifier
Bağımsız doğrulama matrisi: hangi adım, hangi kanıt, hangi eşik; sahte "geçti" engeli.
Çıktı: `QA-MATRIX.md`.

## 14 — Madara Researcher
27 TR Madara sitesinin uç/seçici/parametre farkları. Yerel klon. Çıktı: `report.md`.

## 15 — MangaThemesia Researcher
15 TR MangaThemesia sitesi. Yerel klon. Çıktı: `report.md`.

## 16 — Uzaymanga Researcher
7 TR Uzaymanga sitesi. Yerel klon. Çıktı: `report.md`.

## 17 — DuckScans/Zeist Researcher
3 DuckScans + 3 Zeistmanga sitesi. Yerel klon. Çıktı: `report.md`.

## 18 — Direct Sites Classifier
36 `direct` TR sitesini sınıflandır: HTML/JSON/JS/AES/üyelik; hangisi hook, hangisi motor.
Çıktı: `report.md`.

## 19 — Kototoro Format Verifier
Kaynak başına ikon/NSFW/alan desteğini koddan doğrula; paket bölme kararını kanıtla.
Çıktı: `report.md`.

## 20 — Multidex Spike Designer
2 dex'li sahte APK ile Mihon/Kototoro yükleme testi tasarımı; başarı/başarısızlık ölçütü.
Çıktı: `report.md`.
