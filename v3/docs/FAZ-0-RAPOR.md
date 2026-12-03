# FAZ 0 Raporu — bağımsız iskelet ve Paradox davranış kaydı

Tarih: 2026-12-03. Durum: iskelet + referans tamam; multidex/Kototoro spike ve
tasarım ajanları sürüyor.

## 1. Bağımsızlık

- V3 hiçbir v1/v2 kaynağını okumaz/import etmez. `v3/` kendi ağacıdır.
- Dış referans: Keiyoushi `extensions-source` (Apache-2.0) yalnız davranış belgesi.
- Yerel referans klonu: `.work/v3/keiyoushi-source` (git dışı).
  - commit: `5582de79d8aefcc287371fe28ab455d0dd93e54c`
  - boyut: 24 MB (sparse: `src/tr`, `lib`, `lib-multisrc`)
  - 98 TR site dizini, 86 multisrc motor.

## 2. pulsar3

- `cargo build --manifest-path v3/tools/Cargo.toml` → başarılı.
- `pulsar3 inspect` → 10 upstream + 4 flavor tablosu.
- `pulsar3 map-engines --source .work/v3/keiyoushi-source` → `v3/data/engines.json`.
  - 98 site, 36 direct, 86 motor.
  - dağılım: direct 36, madara 27, mangathemesia 15, initmanga 7, uzaymanga 7,
    duckscans 3, zeistmanga 3.

## 3. Paradox davranışı (ölçüldü)

Ayrıntı: `v3/docs/PARADOX-BEHAVIOR.md`. Özet:

| Adım | Sonuç |
|---|---|
| Liste `/manga-ranking/` | 200, 24 kart (`div.manga-item-grid`; 44 tüm panel, 34 seri linkli), sayfalama var |
| Sayfa 2 `/manga-ranking/page/2/` | 200, 24 kart, farklı slug'lar |
| Arama `/wp-json/initlise/v1/search?term=one&page=1` | 200, 10 kayıt (`title,url,thumb,post_type`) |
| Detay `/seri/infinite-evolution-starting-from-zero/` | `postid-2469`, `og:image` |
| Bölüm API `?manga_id=2469&per_page=50&paged=1` | 200, `items` 50, `total_pages` |
| Okuyucu `/seri/.../bolum-2/` | `InitMangaEncryptedChapter` (v2, gated, cid 453) |
| chapter-key | 403 challenge → token → 500 ms → 200 `{"key":"<64 hex>"}` |
| AES-256-CBC | ciphertext → 11 `canvas[data-enc]` |
| Canvas decode | base64 → ters çevir → CDN URL |
| Görsel | 200, `image/webp`, 1.184.168 bayt, 1920x1080 |

V2'nin kırılma kanıtı: kart seçicisi `div.manga-item-grid` bekliyordu (gerçek: `div.uk-panel`);
okuyucu CSS değil AES + challenge + canvas. CSS config bu akışı ifade edemez.

## 4. Ekip

- 20 slotluk ajan havuzu kuruldu: `v3/team/`.
- Dalga 1: 20 tasarım/araştırma ajanı arka planda çalışıyor.
- Kural: slot boşalınca `BACKLOG.md`'den sıradaki iş atanır, havuz 20'ye tamamlanır.
- Ajan beyanı kanıt değildir; çıktılar ana oturumda kanıtla denetlenir.

## 5. Ajan dalgası — kapanan işler

- **Sözleşme:** `ENGINE-CONTRACT.md` denetimden FAIL aldı; 8/8 madde kapatıldı
  (`X-Requested-With`/`X-WP-Nonce`, `PageKey.Start`, `CATALOG`, `hooks`, `PageRef`,
  `Locked`, `list_kinds`). Bağımsızlık grep'i 0.
- **Veri modeli:** `DATASET-MODEL.md` (784 satır) + `source.schema.json` güncellendi.
- **Packaging:** `PACKAGING.md` (211 satır); `contentWarning=1` MIXED düzeltmesi.
- **QA:** `QA-MATRIX.md` v2 atıflarından temizlendi; çelişki giderme sürüyor.
- **Lisans:** `LICENSES.md` doğrulandı: Keiyoushi kaynak Apache-2.0; `keiyoushi/extensions`
  LICENSE yok; Kotatsu/Kototoro GPL-3.0; Nyora lisanssız.
- **TR araştırması:** Madara 27 (22+5 NoAjax), MangaThemesia 15, Uzaymanga 7,
  DuckScans 3 + Zeist 3, direct 36 sınıflandırıldı.
- **CI:** `.github/workflows/v3-*.yml` 4 dosya; YAML 4/4, `bash -n` 42/42.

## 6. Kanıtlı dönüm noktası: probe

`pulsar3 probe --source paradox` üç kez koştu, bağımsız doğrulayıcı PASS verdi:

| Adım | Sonuç |
|---|---|
| list | 200, 24 kart |
| search | 200, 10 manga |
| details | 200, postid-2469 |
| chapters | 200, 50 kayıt, total_pages 3 |
| chapter-key | 403 challenge → 200, 64 hex |
| AES | 11 canvas, 2.384 → 2.369 bayt |
| image | 200, image/webp, 1.184.168 bayt |

Kanıt: `.work/v3/probe/paradox.json`.

## 7. Toolchain

- JDK: `.work/v3/toolchain/jdk-21.0.13.1+2` (Temurin, javac dahil).
- Gradle: `.work/v3/toolchain/gradle-8.10.2`.
- Smoke build: `BUILD SUCCESSFUL`; `gradle run` → `smoke ok`.
- `v3/toolchain.env` yazıldı (JAVA_HOME, GRADLE, GRADLE_USER_HOME; sistem PATH'e dokunulmadı).

## 8. Derleme durumu ve bekleyen

- İlk Kotlin derlemesi FAIL: `UzaymangaEngine` eski paket kökünü import ediyordu;
  `ImagePipeline.kt` çekirdek tipleri yeniden tanımlıyor.
- Build-fixer ajanı `engine-core` + `uzaymanga` üzerinde çalışıyor; diğer modüller
  hâlâ yazılıyor.
- Android SDK ve Mihon host kurulumu ayrı ajanlarda.
- Sonrası: tüm modüllerin derlenmesi, Paradox tr APK, tam matris doğrulama.
