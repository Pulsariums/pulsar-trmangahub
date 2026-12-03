# V3 Paketleme (ROLES 10)

Flavor = (dil, nsfw) süzgeci + o süzgeçten geçen kaynakların gömülü veri seti.
Bu belge V3 hattının kendi sözleşmesidir; önceki yayın hattının sayılarına veya raporlarına dayanmaz.

## 1. Flavor → süzgeç tablosu

Süzgeç `v3/data/flavors.json` alanlarından üretilir, ayrı bir kural tablosu tutulmaz.

| flavor | dil süzgeci | nsfw süzgeci | pkg_suffix | content_warning |
|---|---|---|---|---|
| tr | `lang == "tr"` | `nsfw == false` | `.tr` | SAFE |
| tr18 | `lang == "tr"` | `nsfw == true` | `.tr18` | NSFW |
| global | `lang != "tr"` | `nsfw == false` | `.global` | SAFE |
| global18 | `lang != "tr"` | `nsfw == true` | `.global18` | NSFW |

- nsfw süzgeci **eşitlik**, kapsama değil: 18+ paket yalnız 18+ kaynak taşır, SFW kaynak taşımaz.
  SFW pakette 18+ kayıt sayısı 0 olmalı; `verify` bunu hata sayar.
- `lang: "all"` (flavor alanında) "TR dışı" demek. Kaynak `lang` değeri `"all"` ise "çok dilli"
  demektir ve global/global18'e girer; iki anlam karıştırılmaz.
- Veri seti gömme: kaynak yalnız süzgecini geçtiği paketlere gömülür. `sources.json` içindeki
  `flavors` alanı build'in ürettiği türetilmiş alandır, elle yazılmaz; `verify` aşaması
  süzgeç sonucuyla karşılaştırır ve farkta yayını durdurur.
- Süzgeç değişikliği (ör. global'e tr eklemek) yeni flavor turu sayılır; `dataset_sha` değişir,
  aynı versionCode ile yayınlanmaz.

## 2. Paket kimliği

Paket adı `eu.kanade.tachiyomi.extension.all.pulsar<suffix>`; APK dosya adı `<pkg>.apk`.

| flavor | paket |
|---|---|
| tr | `eu.kanade.tachiyomi.extension.all.pulsar.tr` |
| tr18 | `eu.kanade.tachiyomi.extension.all.pulsar.tr18` |
| global | `eu.kanade.tachiyomi.extension.all.pulsar.global` |
| global18 | `eu.kanade.tachiyomi.extension.all.pulsar.global18` |

- Ortadaki `all` segmenti TR paketinde de `all` kalır. Paket adları dondurulmuştur; "tr" diye
  düzeltmek kurulu paketi yetim bırakır ve otomatik güncellemeyi kırar.
- `applicationId` = paket adı; `namespace` ve Kotlin sınıf adı paket başına sabittir ve
  yayınlanmış APK'larla aynı kalır. Bu belge o değerleri taşımaz; build betiği paket adından
  türetir, serbest metin olarak yazmaz.

## 3. contentWarning eşlemesi

Eşleme **V3'ün kendi kararıdır**: iki durumlu flavor modeli (SAFE / NSFW) iki manifest
alanına çevrilir. `MIXED` kullanılmaz; bir paket ya SFW ya 18+ olarak işaretlenir.

| flavor durumu | `tachiyomi.extension.nsfw` | `tachiyomix.contentWarning` |
|---|---|---|
| SAFE | `0` | yazılmaz |
| NSFW | `1` | `2` |

- SAFE pakette `tachiyomix.contentWarning` **yazılmaz**. Mihon'da `1` değeri `MIXED` demektir,
  `SAFE` değil; SAFE paketi `contentWarning=1` ile işaretlemek yanlış etiket üretir.
- Alanlar `AndroidManifest.xml` içinde `<application>` altında `<meta-data>` olarak durur;
  build bu değerleri `flavors.json` `content_warning` alanından üretir, elle girilmez.
- Doğrulama kaynağı: Mihon `ExtensionLoader`, `app/src/main/java/eu/kanade/tachiyomi/extension/util/ExtensionLoader.kt`,
  commit `cdc7d69c92fb2655980fe67cb72f7a1ebbdc9f7d`. Okunan sabitler
  `METADATA_NSFW = "tachiyomi.extension.nsfw"`, `METADATA_CONTENT_WARNING = "tachiyomix.contentWarning"`.
  Davranış: `contentWarning` anahtarı varsa `1 → MIXED`, `2 → NSFW`, diğer → `SAFE`; anahtar
  yoksa `nsfw == 1` ise `NSFW`, değilse `SAFE`. Manifest yoksa varsayılan `SAFE`.
- Mihon index'inde kaynak başına nsfw alanı yoktur; etiket paket düzeyindedir. SFW/NSFW ayrımı
  paket ayrımıyla yapılır, kaynak işaretlemeyle değil.
- `index.min.json` içindeki `nsfw` alanı da flavor durumuna birebir uyar: SAFE `0`, NSFW `1`.

## 4. İmza anahtarı akışı

1. Anahtar repoda commitli tek dosyadır: `signing/pulsar.keystore`. Derleme başına yeni anahtar
   üretilmez.
2. Dört flavor da bu anahtarla imzalanır; flavor başına anahtar yoktur.
3. `repo.json > meta.signingKeyFingerprint` =
   `55468803fc00aa073be9f40599d28644207688a447672934df661c57207b50f6`.
4. Yayın kapısı: her APK için `apksigner verify --print-certs` SHA-256 değeri bu parmak izine
   eşit olmalı. Tek uyuşmazlıkta yayın durur; "Untrusted" paket çıkmaz.
5. Parmak izi APK'dan okunup `repo.json`'a yazılır, elle girilmez; ikisi arasında fark çıkarsa
   anahtar değişmiş demektir ve bu bir olaydır, otomatik düzeltilmez.
6. Anahtar kaybı/yenilenmesi tüm kurulu paketlerde güncellemeyi kırar (aynı paket adı, farklı
   imza). Keystore'un ve parolasının repo dışı yedeği zorunludur; parola CI secret'ı olarak
   tutulur, dosyaya yazılmaz.

## 5. index.min.json / repo.json / ikon üretimi

`index.min.json`: minify edilmiş JSON dizisi, flavor başına bir nesne, sabit alan sırası.
Aşağıdaki blok şablondur; `<...>` alanları build doldurur, dosyaya değişmez metin olarak girmez.

```json
{"name":"<flavor name>","pkg":"<paket>","apk":"<paket>.apk","lang":"<tr|all>",
 "code":<code>,"version":"1.6.<code>","nsfw":<0|1>,"extensionLib":"1.6",
 "sources":[{"name":"<kaynak>","id":"<kaynak id>","lang":"<kaynak dili>","baseUrl":"https://..."}]}
```

- `name` `flavors.json` `name` alanından; `lang` flavor dilinden (tr/tr18 → `tr`,
  global/global18 → `all`).
- `apk` göreli addır, URL değil; istemci depo köküne göre çözer.
- `sources` kaynak adına göre kod noktası sırasıyla artan sıralanır. Sıra deterministik olmalı;
  aynı veri seti bayt-eş index üretir.
- `id`, kaynak kimliğinden türetilir ve kararlıdır; sıra değişse bile id değişmez.
- Index'te zaman damgası, sayaç veya build bilgisi bulunmaz; `diff` gürültüsü çıkmasın.

`repo.json`: dört anahtar, yapı sabit.

```json
{"index_v2":null,"meta":{"name":"Pulsar Manga Hub","shortName":"Pulsar",
 "website":"https://github.com/Pulsariums/pulsar-trmangahub",
 "signingKeyFingerprint":"<64 hex>"}}
```

`icon/<pkg>.png`: her paket için zorunlu, adı tam paket adı + `.png`
(`icon/eu.kanade.tachiyomi.extension.all.pulsar.tr.png` vb.). V3 kararı: tek kaynak görselden
dört dosya üretilir; paket başına ayrı tasarım zorunlu değildir. Görselin piksel ölçüsü ve
istemci boyut kısıtı bu görevde doğrulanmadı (bkz. bölüm 9).

`source_map.json`: id → kaynak eşlemesi, index ile aynı koşuda üretilir ve yayına girer
(bakım işleri kaynak çözümü için okur).

## 6. versionCode / versionName kuralı

Sayaç **açıkça** verilir: `V3_VERSION_CODE` (yoksa CI `GITHUB_RUN_NUMBER` yedeği).

- **Ara sürümler `1.6.901`, `1.6.902`, `1.6.910` …** şeklinde numaralanır; her küçük
  tamir/yayın kodu 9xx bloğunda artar, böylece sürüm numarası hızla şişmez.
  Örnek: `V3_VERSION_CODE=901` → `versionCode=901`, `versionName=1.6.901`.
- **Büyük sürümler** açık ad taşır: `V3_VERSION_CODE=1000 V3_VERSION_NAME=1.7.0`
  (host ABI'si 1.6 kalıyorsa `versionName` yine `1.6.x` olmalı; `1.7` yalnız
  extensionLib değişince kullanılır).
- `GITHUB_RUN_NUMBER` yalnız `V3_VERSION_CODE` verilmediğinde yedektir; CI'da
  `VERSION_CODE_FLOOR` ile monotonluk korunur.
- **Tüm flavorlar aynı versionCode'u taşır.** Flavor bazlı ayrı sayaç yok.
- **İlk bileşen extensionLib'tir**; Kototoro/Tachiyomi sürüm adının ilk parçasını
  kütüphane sürümü sanır (desteklenen aralık 1.2–1.9). `1.6` sabittir; yalnız host
  ABI'si değişirse artırılır. Index'te `"extensionLib":"1.6"` alanı yazılır.
- Sadece veri seti değişen yayında da kod artar: istemci güncellemeyi koddan görür, `version`
  metninden değil.
- Yayın kapısı canlı `index.min.json`'u çeker ve yeni kodun **yayındaki en büyük koddan büyük**
  olduğunu doğrular. Kapı geçmezse yayın durur.
- Aynı run numarasıyla ikinci kez yayın yapılmaz. Re-run yalnız ilk deneme hiç yayınlamadıysa
  geçerlidir; yayın sonrası düzeltme yeni bir run gerektirir.
- Workflow silinip yeniden oluşturulursa run numarası geri başlayabilir. Bu durumda depo
  değişkeni `VERSION_CODE_FLOOR` son yayın kodunun üstüne ayarlanır ve kod
  `max(run_number, VERSION_CODE_FLOOR)` olarak hesaplanır. Workflow'u silmek olağan işlem değildir.
- Paket adı sabit olduğu için kod artışı dört paketi de kapsar; bir flavor derlenemezse
  yayın turu bütün olarak düşer (kısmi yayın yok).

## 7. v3/repo çıktı düzeni

`v3/repo/` git dışıdır, build tarafından silinip yeniden yazılır:

```
v3/repo/
├── index.min.json
├── repo.json
├── source_map.json
├── apk/
│   ├── eu.kanade.tachiyomi.extension.all.pulsar.tr.apk
│   ├── eu.kanade.tachiyomi.extension.all.pulsar.tr18.apk
│   ├── eu.kanade.tachiyomi.extension.all.pulsar.global.apk
│   └── eu.kanade.tachiyomi.extension.all.pulsar.global18.apk
└── icon/
    ├── eu.kanade.tachiyomi.extension.all.pulsar.tr.png
    ├── eu.kanade.tachiyomi.extension.all.pulsar.tr18.png
    ├── eu.kanade.tachiyomi.extension.all.pulsar.global.png
    └── eu.kanade.tachiyomi.extension.all.pulsar.global18.png
```

- Dizin kendi kendine yeterli: index'teki her `apk` ve `pkg` için dosya burada bulunur.
- `test`/`test18` bu dizine girmez. Kanıtsız kaynak yayına giremez; test paketi doğrulama
  kanalıdır, CI artifact'ı olarak kalır, index'e yazılmaz.
- Build sırası: süzgeç → veri seti → APK derle → imzala → parmak izi doğrula → index/repo/ikon
  üret → dizin bütünlüğü kontrolü (her pkg için apk+ikon var, index'te fazlalık yok) → yayın.
  Herhangi bir adım düşerse `v3/repo` yarım bırakılmaz; önceki tam çıktı korunur.

## 8. Cutover ve eski yayın yoluna aynalama

Dış URL'ler sabittir, cutover'da değişmez:

- `https://raw.githubusercontent.com/<repo>/main/index.min.json`
- `.../main/repo.json`
- `.../main/apk/<pkg>.apk`
- `.../main/icon/<pkg>.png`

Geçiş kuralı:

1. V3 hattı `v3/repo/` üretir.
2. Yayın adımı aynı baytları iki yere yazar: depo kökü (`index.min.json`, `repo.json`, `apk/`,
   `icon/`) ve eski yayın yolu. İki ayna bayt-eş olmalı; aynalama tek koşuda, tek kaynaktan yapılır.
3. `repo.json` `index_v2` alanı `null` kalır; V3 onu doldurmaz.
4. Yayın sonrası canlı kontrol: kök `index.min.json` çekilir, JSON olarak ayrıştırılır, dört
   flavorın `code` değeri beklenen sayaçla ve birbiriyle eşleşir; `signingKeyFingerprint` ve
   `pkg` listesi de karşılaştırılır.
5. Cutover tamamlanana kadar yayın yetkisi tek hatta verilir; iki hat aynı anda yayın yapmaz,
   aksi halde aynalar birbirini ezer.
6. Eski yayın yolu kaldırıldığında yalnız ikinci ayna durur; kök URL'ler ve istemci tarafındaki
   depo adresi aynı kalır.
7. Cutover geri alınabilir olmalıdır: kök dosyaların önceki tam çıktısı tek bir yayın turu
   boyunca saklanır; geri alma kararı operatöre aittir.

## 9. Doğrulanmayanlar

- Keystore alias'ı ve parolası: bu görevde okunmadı; değerler CI secret'ında tutulur, belgeye
  yazılmaz. **DOĞRULANMADI.**
- `namespace` ve Kotlin sınıf adlarının güncel değerleri: paket adları sabit kabul edildi, sınıf
  adları bu görevde okunmadı. **DOĞRULANMADI.**
- İkon dosyasının piksel ölçüsü, formatı ve istemci boyut kısıtı: **DOĞRULANMADI.**
- `versionName` minor kuralının geçmiş yayınlardaki seyri: V3 için kural bu belgede tanımlandı;
  geçmiş seri incelenmedi. **DOĞRULANMADI.**
- `contentWarning` eşlemesi bölüm 3'te kaynakla doğrulandı; bu listede değildir.

## 10. Bağımsızlık kontrolü

Aşağıdaki komut bu belgede yasaklı atıf bırakmadığını denetler; beklenen çıktı **boş**tur.
Desenler köşeli parantezle yazıldı ki komutun kendi metni taramaya takılmasın.

```bash
grep -nE 'pulsar[-]v2|DURUM[-]2026|[ ]41[ ]|[ ]240[ ]|[ ]289[ ]' v3/docs/PACKAGING.md
```
