# "Untrusted" + güncelleme gelmiyor — teşhis (2026-11-30)

Cihaz: Kototoro → Paketler, altı paket de **1.6.311**, her satırda **Untrusted**.
Yayındaki sürüm: **1.6.315**. Güncelleme hiç görünmüyor.

## 1. Yayın tarafı tutarlı (ölçüldü)

| Öğe | Değer |
|---|---|
| `index.min.json` (kök + `pulsar-v2/repo`) | 1.6.315 — tr 48, tr18 6, global 263, global18 301, test 2, test18 0 |
| `repo.json` `signingKeyFingerprint` (iki yol) | `55468803…7b50f6` |
| Depodaki **1.6.311** APK imza sertifikası | `55468803…7b50f6` |
| Depodaki **1.6.315** APK imza sertifikası | `55468803…7b50f6` |
| CI logu (run 46326501759) | `repo.json fingerprint: 55468803…` / her APK → `55468803…` |

APK sertifikası, APK v2 imza bloğundan (0x7109871a → signer → signed data → sertifika)
okunup SHA-256 alındı; `signing/pulsar.keystore` ve `repo.json` ile aynı.

## 2. "Untrusted" neden güncellemeyi de kesiyor (kod)

`ExtensionsBrowserModels.kt:97-164` — sıra sabit:

1. kurulu paket var **ve** imzası depo parmak iziyle eşleşmiyor → **UNTRUSTED** bölümü
2. paket uyumsuz → INCOMPATIBLE
3. paket kurulu değil → AVAILABLE
4. `extension.isNewerThanInstalled(installedEntry.versionCode)` → **UPDATE**

Yani rozet varken 4. dal hiç çalışmaz: 1.6.315 ne "Güncellemeler"de ne de satırda görünür.
`UnifiedSourcesViewModel.kt:2205` aynı yüklemi kullanıyor (Paketler sekmesi).

Beklenen parmak izi depo kaydından geliyor: `ExtensionRepoService.kt:221-241` repo.json'u
okuyup yazıyor, `ExternalExtensionRepoRepository.refresh()` (satır 111-135) her yenilemede
DB kaydını yeni parmak iziyle güncelliyor. **DB'deki değer, depo eklendiği andaki
repo.json'dan gelir; kendiliğinden tazelenmez.**

## 3. Kök neden (çıkarım — cihazda tek bakışla doğrulanır)

Yayın tarafı 1.6.311'de de 1.6.315'te de 5546… olduğuna göre uyuşmazlık cihazın **depo
kaydındaki eski parmak izinden** geliyor: depo, anahtar 5546…'ya sabitlenmeden (11-13
öncesi her derleme yeni anahtar üretiyordu; git geçmişi: c887b2…, a0c47c…, 9929de…,
d15a60…, 9f95bb…, af74b7…, 982a5b…, 554688…) eklenmiş; kayıt o günden beri duruyor.

Doğrulama: Untrusted satırına dokun — uyarı "**Depo parmak izi:** …" yazıyor
(`values-tr/strings.xml:1975`). Çıkan değer `55468803…7b50f6` değilse depo kaydı eski.

## 4. Çözüm sırası (cihazda)

1. **Depoları yenile** (`refresh_repositories`): DB kaydı repo.json'dan yeniden yazılır →
   1.6.311 kurulu paketler "trusted" olur, 1.6.315 "Güncelleme" olarak düşer.
2. Görünmezse depoyu **sil + yeniden ekle**:
   `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/pulsar-v2/repo`
3. Hâlâ Untrusted ise (yani kurulu APK 5546… değilse): altı paketi kaldır, depoyu ekle,
   1.6.315'i depodan kur. Android imza farklı paketin üzerine yazmaz; bu yüzden kaldırma şart.

## 5. Tekrarlamaması için

- `signing/pulsar.keystore` depoda sabit; `build-extension.yml:71-78` her derlemede onu
  kopyalıyor, `:91-102` her APK'nın parmak izini repo.json'a karşı denetliyor.
- `sign-repo.yml` anahtar ↔ repo.json ↔ depodaki APK üçlüsünü ayrıca doğruluyor.
- Anahtar bir daha döndürülmezse, depo bir kez yenilendiğinde Untrusted tekrar oluşmaz.
