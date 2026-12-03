# V3 Lisans Sınırı

Durum: 2026-12-03 · Rol 12 (License Auditor) · Kapsam: `v3/` ve V3'ün beslediği upstream'ler.
Bu belge **teknik lisans analizidir, hukuki tavsiye değildir**. Şüpheli durumda avukat görüşü alınır.

Kanıt kaynakları: `v3/data/upstreams.json` (2026-12-03), yerel klon `.work/v3/keiyoushi-source`
(commit `5582de79d8aefcc287371fe28ab455d0dd93e54c`), GitHub license/contents API
(`gh api repos/<repo>/license`, `gh api repos/<repo>/contents`), kök `README.md`, kök `repo.json`,
kök `index.min.json`.

---

## 1. Upstream lisansları

| Upstream | Repo | upstreams.json | Doğrulanan | Kanıt | V3 kararı |
|---|---|---|---|---|---|
| keiyoushi-source | keiyoushi/extensions-source | Apache-2.0 | **Apache-2.0** | Yerel `LICENSE`, 201 satır/11357 bayt, standart Apache 2.0 metni; `gh api .../license` SPDX = `Apache-2.0` | Kod alınabilir; NOTICE/atıf zorunlu |
| keiyoushi-apk | keiyoushi/extensions | Apache-2.0 | **BULUNAMADI** | `gh api .../license` → 404; `repo` dalı kökünde `LICENSE` yok (yalnız metadata: `README.md icon index.html index.json index.min.json index.pb release-assets.json repo.json`) | Metadata referans; imzalı APK dağıtılmaz, kendi anahtarımızla derlenir |
| nyora-data-driven | Nyora-Manga/nyora-data-driven | none | **Lisans dosyası yok** | `gh api .../license` → 404; kök listede `LICENSE`/`COPYING` yok | Yalnız fikir/şema; kod ve veri kopyası yok |
| nyora-mihon | Nyora-Manga/nyora-mihon | none | **Lisans dosyası yok** | `gh api .../license` → 404; kök: yalnız `README.md apk icon index.min.json repo.json` | Paketleme fikri dışında alım yok |
| nyora-porter | Nyora-Manga/nyora-mihon-extension-porter | none | **Lisans dosyası yok** | `gh api .../license` → 404; kökte `LICENSE`/`COPYING` yok | Yalnız build fikri; kod alınmaz |
| kotatsu-parsers | Kotatsu-Redo/kotatsu-parsers-redo | GPL-3.0 | **GPL-3.0** | `gh api .../license` → `GPL-3.0 \| LICENSE` | Kod alınırsa o APK'lar GPL-3.0 |
| kototoro-parsers | skepsun/kototoro-parsers | GPL-3.0 | **GPL-3.0** | `gh api .../license` → `GPL-3.0 \| LICENSE` | JAR/derleme dahil edilirse GPL-3.0 |
| yuzono-manga | yuzono/manga-repo | none | **BULUNAMADI** | `gh api .../license` → 404; `repo` dalı kökünde `LICENSE` yok | Dışlanmış; alım yok |
| yuzono-anime | mojuru/anime-repo | none | **BULUNAMADI** | `gh api .../license` → 404; `repo` dalı kökünde `LICENSE` yok | Video hattı referansı; kod alımı yok |
| copy20 | LittleSurvival/copymanga-copy20 | none | **BULUNAMADI** | `gh api .../license` → 404; kökte `LICENSE` yok | Marjinal; config türetimi bağımsız yapılır |

Sonuç: V3'ün birincil kaynağı **Apache-2.0**, opsiyonel ikinci kaynak **GPL-3.0**, Nyora tarafı **lisanssız**.
Bu üçlü aynı APK'da karıştırılmaz.

> Not: Keiyoushi'nin 1725 kaynağının her birinin kökeni (başka GPL projeden port var mı) tek tek
> denetlenmedi. Upstream'in Apache-2.0 beyanı esas alınır; bu, kalan bir risktir (bkz. R3).

---

## 2. Apache-2.0 — Keiyoushi kodu

### Alınabilir
- `lib-multisrc/*` motorları (madara, mangathemesia, uzaymanga, initmanga, duckscans, zeistmanga, direct).
- `src/tr/*` kaynak tanımları ve siteye özel sınıflar.
- `repo.json` / `index.pb` içindeki paket, sürüm, site listesi gibi olgusal metadata.
- Şema, build betiği ve Gradle yapılandırması.

### Yükümlülükler (Apache-2.0 §4)
1. **§4(a)** Alıcıya lisans kopyası verilir: `LICENSE` dosyası repoda ve APK içinde `assets/LICENSE` olarak durur.
2. **§4(b)** Değiştirilen her dosyaya "değiştirildi" notu düşülür. Ör. başlık:
   `// Modified from keiyoushi/extensions-source (Apache-2.0), <commit>`.
3. **§4(c)** Kaynak dosyalardaki telif/atıf/patent/trademark bildirimleri korunur, silinmez.
4. **§4(d)** Upstream'de **NOTICE dosyası yok** (klonda yalnız `LICENSE` var). Bu yüzden devredilecek
   bir NOTICE metni yok; yine de §4(c) atıf yükümlülüğünü karşılamak için kendi `NOTICE` dosyamız yazılır.
5. **§6** "Keiyoushi" adı ve markası onay ima edecek şekilde kullanılmaz. Paket kimlikleri bizim
   (`eu.kanade.tachiyomi.extension.all.pulsar.<flavor>`), sınıf yolları `keiyoushi.*` altında bırakılmaz
   (vendored kodda paket yeniden adlandırılır veya `thirdparty.keiyoushi.*` altına alınır).
6. Kaynak açma zorunluluğu **yok** (copyleft değil); kendi değişikliklerimizi yayınlamak zorunda değiliz.

### NOTICE taslağı (`v3/NOTICE`)
```
Pulsar V3
Copyright 2026 Pulsar Manga Hub contributors

This product includes software developed by the Keiyoushi project
(https://github.com/keiyoushi/extensions-source), licensed under the
Apache License, Version 2.0.

Upstream commit: 5582de79d8aefcc287371fe28ab455d0dd93e54c
Derived files and their modification notes are listed in NOTICE-FILES.md.
```
`NOTICE-FILES.md` bu belgede üretilmez; vendoring başladığında dosya bazında doldurulur.

---

## 3. GPL-3.0 — Kotatsu / Kototoro

> **Durum (2026-12-03): `kotatsu-parsers-redo` (com.github.clquwu, 59c033ecfd) `v3/extension`
> modülüne bağlandı. Bu APK GPL-3.0'dır** (tr, tr18 ve aynı modülden derlenen tüm flavor'lar).
> Tam metin: `v3/LICENSE-GPL-3.0`. Kaynak: bu depo (aynı sürüm etiketi/commit).

Kural: **GPL kodu aynı APK'ya girerse o APK'nın tamamı GPL-3.0 olur.** Kotlin/JVM'de aynı modüle
statik bağlama, aynı süreçte JAR yükleme ve aynı APK içinde sınıf bulundurma "birleşik eser" sayılır.

### Girdiği anda doğan yükümlülükler
1. İlgili APK `GPL-3.0-or-later` olarak yayınlanır; `LICENSE` GPL metni olur.
2. **Tam karşılık gelen kaynak** verilir: bizim hook'lar, veri seti, build betikleri, değiştirilmiş
   parser dosyaları. İmza anahtarı ve kişisel veri kaynak dışıdır.
3. Ek kısıt konulamaz (§10): "izinsiz kopyalanamaz", "aynaya alınamaz", ticari kullanım yasağı gibi
   şartlar GPL APK'ya eklenemez.
4. Kaynak, APK ile aynı yerden (repo/release) erişilebilir olur.
5. Site listesi/JSON config de o repodan alındıysa GPL kapsamındadır; yalnız alan adı, URL kalıbı gibi
   olgular telif dışıdır.

### Uyumluluk yönü
- Apache-2.0 → GPL-3.0 **yönü uyumludur** (Apache'nin patent maddesi GPLv3 ile uyumlu kabul edilir).
  Yani Keiyoushi kodu GPL bir APK'ya girebilir.
- Ters yön yoktur: GPL parser kodu Apache-2.0 ilan edilmiş bir APK'ya giremez.

### V3 flavor etkisi
`flavors.json`: `tr`, `tr18`, `global`, `global18` — dört ayrı APK, tek `extension` modülü; dosyada
şu an `license` alanı yok. GPL parser modülü ortak `extension` içine konursa **dört flavor da GPL** olur.
Ayrım isteniyorsa GPL parser ayrı modül + ayrı paket (`...pulsar.<flavor>.gpl`) olur; ayrı APK ayrı
eserdir, diğer flavor'ları kirletmez (mere aggregation).

---

## 4. Lisanssız depolar — Nyora, yuzono, copy20

Lisans dosyası olmayan kod **tüm hakları saklı** demektir (Bern). Kopyalama, türetme, yeniden yayın
izni yoktur.

### Alınabilir
- Fikir, mimari yaklaşım, kavram: "site = veri, motor = kod", `engine + params` modeli.
- Genel şema fikri (alan adları, `SourceDef` mantığı) — bağımsız yazılmak şartıyla.
- Kamuya açık olgular: site adresi, dil, NSFW durumu. Bunlar kendi crawler'ımızla doğrulanır.

### Alınamaz
- `catalogue.json`, `tree_full.json`, `blocked-sources.json` ve 1108 `SourceDef` kaydının kopyası.
- 52 motor `.kt` dosyasının kopyası veya satır satır portu.
- `schema/` dosyasının birebir kopyası.
- `nyora-mihon` APK'larının veya dex içeriğinin çıkarılması.

### Temiz oda kuralı
Nyora dosyalarına bakarak yazmak yerine: (1) hedef sitenin kendi HTML/JSON davranışı incelenir,
(2) motor API'si bizim `engines.json` sözleşmemizden yazılır, (3) iki çıktı karşılaştırılır.
Amaç fikir benzerliği değil, ifade kopyasının olmaması.

### Veritabanı hakkı riski
Tek tek olgular telifsiz olsa da 1108 kayıtlık derleme, AB'de sui generis veritabanı hakkına,
Türkiye'de 5846 Ek Madde 8 kapsamındaki veritabanı hakkına konu olabilir. Toplu kopya yüksek risklidir;
tek tek doğrulanmış alan adları düşük risklidir.

---

## 5. V3 yayın lisansı önerisi

### Plan A (önerilen) — Apache-2.0
Koşul: GPL parser yok; yalnız Keiyoushi türevi + kendi kodu.
- `v3/LICENSE` = Apache-2.0, `v3/NOTICE` = §2 taslağı.
- Dört APK da Apache-2.0. Patent grant verir, Mihon/Keiyoushi ekosistemiyle uyumludur ve ileride
  GPL'e geçiş gerektiğinde tek yönlü uyumludur.
- Kendi kodumuz MIT yerine Apache-2.0: patent maddesi ve ekosistem uyumu nedeniyle.

### Plan B — karma
Koşul: Kotatsu/Kototoro parser'ları kullanılacak.
- GPL parser içeren flavor(lar): `GPL-3.0-or-later`, tam kaynakla.
- GPL içermeyen flavor'lar: Apache-2.0. Ortak modülde GPL kod bulunmaz.
- Lisans `flavors.json`'a alan olarak yazılır: `"license": "Apache-2.0" | "GPL-3.0-or-later"`.

### APK'da lisans nasıl taşınır
Android manifestinde lisans alanı yoktur. Taşıyıcılar:
1. Depo kökünde `LICENSE` (+ GPL ise tam metin).
2. APK içinde `assets/LICENSE` ve `assets/NOTICE`.
3. Uygulama "Hakkında" ekranında lisans adı ve kaynak bağlantısı.
4. `repo.json` `meta` altında bilgilendirici `license` alanı (istemci okumaz, insan okur).
5. `flavors.json` ve `v3/docs/LICENSES.md`.

Kök `index.min.json` kayıtlarında lisans alanı **yok** (doğrulanan anahtarlar:
`name,pkg,apk,lang,code,version,nsfw,sources`). Kök `repo.json` `meta` alanında da `license` yoktur
(mevcut alanlar: `name`, `shortName`, `website`, `signingKeyFingerprint`). Bu yüzden lisans yalnız
yukarıdaki taşıyıcılarla iletilir; istemciye görünmez.

---

## 6. Riskler

| # | Risk | Etki | Önlem |
|---|---|---|---|
| R2 | Kökte `LICENSE` dosyası yok (doğrulandı) | Varsayılan "tüm hakları saklı"; katkı ve yeniden kullanım belirsiz | `v3/LICENSE` + kök lisans kararı |
| R3 | 1725 Keiyoushi kaynağının kökeni denetlenmedi | İçlerinden biri GPL portu olabilir | Toplu alımda upstream commit pinlenir; şüpheli kaynak `license: unknown` işaretlenir |
| R4 | Nyora 1108 kayıt | Veritabanı hakkı ihlali | Toplu kopya yok; yalnız bağımsız doğrulanmış olgu |
| R5 | GPL parser ortak modüle sızar | Dört flavor da GPL olur, Plan A bozulur | Modül sınırı + CI'da lisans taraması |
| R6 | "Keiyoushi"/"Nyora" adının marka gibi kullanımı | §6 ihlali, yanlış onay algısı | Ad yalnız atıf metninde; paket/uygulama adı Pulsar |
| R7 | Lisans bilgisi istemciye taşınmıyor | Kullanıcı lisansı göremez | `assets/LICENSE`, hakkında ekranı, repo meta |
| R8 | Upstream lisansı ileride değişebilir | Geriye dönük uyumsuzluk | `upstreams.json` içinde commit + lisans alanı pinlenir |
| R9 | Site içerik/API kullanım şartları | Kod lisansından bağımsız hukuki risk | Bu belgenin kapsamı dışı; ayrı denetim |
| R10 | Kök `README.md` "MIT / Apache 2.0" diyor ama kökte `LICENSE` yok | Beyan ile dosya durumu çelişir; yeniden kullanım belirsiz | README beyanı netleştirilir; `v3/LICENSE` eklenir |
| R11 | `keiyoushi/extensions` dağıtım deposunda `LICENSE` yok | APK kökeni/lisansı belgesiz | Yalnız metadata referans; APK aynalanmaz, kendi derlememiz kullanılır |

---

## 7. Karar tablosu

| Durum | Karar |
|---|---|
| Keiyoushi parser/motor kodu alındı | Apache-2.0 korunur; `LICENSE` + `NOTICE` + dosya değişiklik notu |
| Keiyoushi dosyası değiştirildi | Dosya başına "Modified from ... (commit)" notu (§4b) |
| Keiyoushi APK'sı aynalandı | Kendi anahtarımızla yeniden derlenir; onların imzalı APK'sı dağıtılmaz |
| Kotatsu parser kodu APK'ya girdi | O APK `GPL-3.0-or-later` + tam kaynak; ek kısıt yok |
| Kototoro JAR'ı aynı süreçte yüklendi | Birleşik eser → GPL-3.0 |
| GPL parser ayrı APK'da | Yalnız o APK GPL; diğer flavor'lar Apache kalır |
| GPL + Apache aynı modülde | GPL-3.0 geçerlidir (uyumlu yön); Apache tarafı GPL'e taşınır |
| Nyora JSON/`.kt` kopyalanacak | Yasak; temiz oda ile yeniden yazılır |
| Nyora'dan yalnız fikir/alan adı alındı | Serbest; olgu kendi crawler'ımızla doğrulanır |
| Lisansı doğrulanamayan repo | `license: unknown`; yayına girmez, en fazla `test` paketinde |
| Varsayılan (tabloda olmayan durum) | En az değişiklik: kod alma, yalnız referans; durumu raporla |

---

## 8. Kanıt kayıtları

- `.work/v3/keiyoushi-source/LICENSE` — 201 satır, 11357 bayt, Apache License 2.0; `NOTICE` dosyası yok (doğrulandı).
- `.work/v3/keiyoushi-commit.txt` — `5582de79d8aefcc287371fe28ab455d0dd93e54c`.
- `gh api repos/keiyoushi/extensions-source/license` → `Apache-2.0 | LICENSE`.
- `gh api repos/keiyoushi/extensions/license` → 404; `repo` dalı kökünde `LICENSE` yok.
- `gh api repos/Kotatsu-Redo/kotatsu-parsers-redo/license` → `GPL-3.0 | LICENSE`.
- `gh api repos/skepsun/kototoro-parsers/license` → `GPL-3.0 | LICENSE`.
- `gh api repos/Nyora-Manga/nyora-data-driven/license` → 404; kök listede `LICENSE`/`COPYING` yok.
- `gh api repos/Nyora-Manga/nyora-mihon/license` → 404; kök: `README.md apk icon index.min.json repo.json`.
- `gh api repos/Nyora-Manga/nyora-mihon-extension-porter/license` → 404; kökte `LICENSE`/`COPYING` yok.
- `gh api repos/yuzono/manga-repo/license` → 404; `repo` dalı kökünde `LICENSE` yok.
- `gh api repos/mojuru/anime-repo/license` → 404; `repo` dalı kökünde `LICENSE` yok.
- `gh api repos/LittleSurvival/copymanga-copy20/license` → 404; kökte `LICENSE` yok.
- `README.md:141` — "Lisans: MIT / Apache 2.0".
- `index.min.json` ilk kayıt anahtarları — `name,pkg,apk,lang,code,version,nsfw,sources`; lisans alanı yok.
- `repo.json` `meta` — `name,shortName,website,signingKeyFingerprint`; `license` alanı yok.
- `v3/LICENSE`, `v3/NOTICE` ve kök `LICENSE`/`NOTICE` **yok** (doğrulandı).
- `v3/engine/keiyoushi` ve `v3/extension` bu denetimde **boş** (dosya sayısı 0); henüz vendor edilmiş kod yok.

Doğrulanmayanlar: GPL parser'ların herhangi bir APK'ya dahil edilip edilmediği (derleme çıktısı bu
denetimde açılmadı). Keiyoushi'nin 1725 kaynağının tek tek kökeni denetlenmedi.
