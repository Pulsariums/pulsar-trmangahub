# Doğrulama kapısı — okuyucu sayfa metadata'sı

Tarih: 2026-12-05
Kapsam: `engine:generic-html` okuyucu hattı ve `HARNESS_META=1` kapısı.

## 1. Sistemik neden

MangaDenizi bölüm sayfasındaki `__NUXT_DATA__` içinde her sayfa şu nesneyle gelir
(`.work/v3/tamir/mangadenizi-parts/nuxt.json`):

```json
{
  "id": 27,
  "page_number": 13,
  "width": 46595,
  "height": 800,
  "image_url": "https://img.mangadenizi.net/reader-images/one-piece/0762/001-....webp",
  "variant_hash": "84ae7db43c38810e784bd945b9aa92ef7eeb8a71",
  "scramble": { "method": "tiled-v1", "grid": 10, "seed": 4006204392 }
}
```

`GenericHtmlEngine.pagesFromHtmlJson` yalnız `readerJsonPattern`in 1. grubunu, yani
`image_url` değerini alır. Seed ayrı bir regex ile (`readerSeedPattern`) toplanır;
ızgara `readerTileGrid` sabit parametresinden gelir (10). `variant_hash`,
`scramble.method` ve sayfa başına `grid` hiç okunmaz. Sonuç: görsel karışık gelir,
sayfa listesi ve HTTP 200 yine "başarılı" görünür.

Aynı hata sınıfı her JSON okuyucusu için geçerlidir: sayfa nesnesinin yalnız URL
alanı taşınırsa decode tarifi kaybolur.

## 2. Süreç kuralı (zorunlu)

1. Reader HTML/JSON'unda yalnız URL aranmaz; sayfa nesnesinin **tüm alanları**
   okunur: `image_url`, `width`, `height`, `variant_hash`, `scramble`
   (`method`, `grid`, `seed`), varsa `plan`, `canvas`, `parts`, `drawImage`.
2. `scramble`, `tiled-v1`, `grid`, `seed`, `variant_hash`, `plan`, `canvas`,
   `parts` veya `drawImage` alanlarından biri varsa sayfa başına decode tarifi
   çıkarılır. Tarif yoksa kaynak yayına alınmaz.
3. Kaynak params'ında `readerTileGrid`, `readerSeedPattern` veya `canvasPlan`
   anahtarlarından biri yoksa kaynak **META_EKSIK** sayılır.
4. Izgara ve seed sayfa nesnesinden okunur; global sabit yalnız alan hiç yoksa
   varsayılan olarak kullanılır. `variant_hash` doğrulanmadan görsel yayınlanmaz.
5. Doğrulama ölçütü HTTP 200 değildir. Decode edilmiş görselin düzgünlüğü
   ölçütür: beklenen `width x height`, kare dikişi yok, tek renk/boş bant yok.

## 3. HARNESS_META=1

Kullanım:

```bash
HARNESS_META=1 bash tools/harness/run.sh <domain>
```

Davranış:

- Bölüm sayfası Chrome UA + DoH ile çekilir.
- Gövdede `tiled-v1`, `scramble`, `drawImage`, `variant_hash` aranır.
- Eşleşme varsa kaynak params'ı okunur. Parametre kaynağı sırası:
  `HARNESS_PARAMS` → `v3/data/sources.json` → `dataset-918-cf.json`.
- Karar satırları (yalnız stderr; TAM JSON çıktısı değişmez):

```text
HARNESS_META META_EKSIK FAIL <domain> alan=<...>
HARNESS_META OK <domain> alan=<...>
HARNESS_META PARAMS_YOK <domain> alan=<...>
HARNESS_META META_HATA <domain> <url>
```

`PARAMS_YOK`, kaynağın params kaydı hiç bulunmadığında yazılır; yanlış FAIL
üretmemek için ayrı sınıftır ve yayın kapısını kapatmaz, inceleme gerektirir.

Not: `drawImage` ve `scramble` sayfa içi koruma/watermark script'lerinde de
geçebilir. FAIL satırı tek başına kaynağı silmez; sayfa nesnesindeki gerçek
`scramble`/`plan` alanları ve decode edilmiş görsel ayrıca doğrulanır.

## 4. Tarama sonucu

`readerJsonPattern`, `pageApiUrl` veya `readerSelector` kullanan 12 kaynak tarandı.
Ayrıntı: `.work/v3/tamir/sistemik/etkilenen.json`.

| Kaynak | Okuyucu | Metadata | Sonuç |
|---|---|---|---|
| Manga Denizi | `readerJsonPattern` | `scramble/tiled-v1/grid/seed/variant_hash` | **Etkilenen** — params'ta seed+grid var, `variant_hash` ve sayfa başına grid yok |
| Manga Portalı | `readerJsonPattern` | `id/index/imageUrl/width/height` | Temiz — scramble yok; `/api/reader/pages/<id>` doğrudan JPEG döndürüyor |
| Okutoon (CF) | `pageApiUrl` | Yok (`app_required`) | Auth/engel — metadata yok |
| MangaMAC, MonoManga, NyxManga, Piescans, TRManga, Toontaku, AdonisFansub, AeroToon, Kairatoon | `readerSelector` | Yok | Düşük risk — HTML `img`, decode tarifi yok |

MangaTR ayrı motordur (`engine:mangatr`); `mtr_plan` ve canvas tarifi
`PLAN_HEADER` ile uygulanır, bu yüzden etkilenen listeye girmez
(`.work/v3/tamir/mangatr/canvas.json`, `v3/engines/mangatr/...`).

## 5. Auth envanteri

| Kaynak | Sınıf | Auth tipi | Test için |
|---|---|---|---|
| HolyScans | AUTH | Okuyucu POST `admin-ajax` nonce + `page_token` | Kayıtlı hesap + token |
| SunsetScans | AUTH | `data-token` + `toon-reader.js` şifreli okuyucu | Kayıtlı hesap + token |
| Mangatepesi | AUTH | Detay API 401 login duvarı | Kayıtlı hesap |
| Seitoon | CF_JS | Bölümde 403 `Cf-Mitigated` challenge | Hesap gerekmez; CF clearance çerezi/tarayıcı |
| Slept | CF_TURNSTILE | Bölümde `cf-turnstile` kapısı | Hesap gerekmez; Turnstile çözümü/tarayıcı |
| Araznovel | WAF_HARD | `manga.araznovel.com` insan doğrulaması | Hesap gerekmez; CF challenge |
| xiaoaitoon | WAF_HARD | `xt-adblock-overlay` kapısı | Hesap gerekmez; reklam engelleyici kapalı tarayıcı |

Kanıt: `.work/v3/tamir/cf-backlog/results.json` ve `rapor.md`.

## 6. Kalan iş

`HARNESS_META` yalnız params varlığına bakar. MangaDenizi'nde `readerSeedPattern`
ve `readerTileGrid` bulunduğu için bu kapı tek başına yetmez; asıl tamir
`pagesFromHtmlJson` içinde sayfa nesnesinin alanlarını okumak ve decode edilmiş
görseli doğrulamaktır. Bu yapılana kadar MangaDenizi "params var" diye geçmemelidir.

## 7. Bölüm adı UTF-8 doğrulaması

Bölüm adı ve `chapter_prefix` gibi metin params'ları UTF-8 olarak doğrulanır.
`Ã¶`, `Ã¼`, `Ã§`, `Ä` gibi diziler mojibake işaretidir; kaynakta görülürse
yayın kapısı FAIL sayılır. Denetim sırası:

1. HTTP `Content-Type` charset'i ve HTML `<meta charset>` okunur.
2. Sunucu gövdesindeki baytlar UTF-8 çözülür; `Bölüm` kelimesinin baytları
   `42 c3 b6 6c c3 bc` olmalıdır. Latin-1 çözümü `BÃ¶lÃ¼m` veriyorsa hata
   çözüm katmanındadır.
3. `v3/data/sources.json` içindeki `chapter_prefix` değeri kaynak HTML/API ile
   karşılaştırılır; params'taki mojibake veri hatasıdır (motor varsayılanı değil).

Kanıt: `.work/v3/tamir/kodlama/raganar.md` — Ragnar Scans API yanıtı
`application/json; charset=UTF-8`, bölüm `title` alanları boş, görünen ad
`chapter_prefix` + numara birleşiminden geliyor.

### 7.1 Bölüm adı kodlama kapısı (`HARNESS_KODLAMA=1`)

Kullanım:

```bash
HARNESS_KODLAMA=1 bash tools/harness/run.sh <domain>
```

Davranış:

- Kaynağın `fetchChapterList` sonucundaki her bölüm adı mojibake imzasına
  karşı taranır: `Ã`, `Â`, `Å`, `Ä`, `U+FFFD` (`�`) ve bunların
  `Ã.`/`Â.`/`Å.`/`Ä.` dizileri.
- Eşleşme varsa yalnız stderr'e karar satırı yazılır; TAM JSON çıktısına
  alan eklenmez, mevcut satır biçimi değişmez:

```text
HARNESS_KODLAMA KODLAMA=FAIL <domain> n=<bozuk>/<toplam> ornek=<ad1> | <ad2>
HARNESS_KODLAMA KODLAMA=OK <domain> n=0/<toplam>
HARNESS_KODLAMA HATA <domain> <kısa hata>
```

- `KODLAMA=FAIL` satırı kaynağı tek başına silmez; örnek adlar ve kaynak
  HTML/API charset'i ayrıca doğrulanır. `TAM JSON` alanları (`domain`,
  `list`, `chapters`, `pages`, `hata`, `ornek`) aynen korunur.
- 307 kaynağın HTTP taraması ve sonuçları:
  `.work/v3/tamir/kodlama/tarama.json` (`source`, `flavor`, `url`,
  `sample_bad_names`, `verdict`). Özet: 208 temiz, 2 mojibake
  (Siyah Melek, Manga Ruhu — `chapter_prefix`), 96 doğrulanamadı,
  1 A1 (Ragnar Scans). KazeScans `chapter_category` ve Merlin
  `updating_regex` mojibake ama bölüm adı üretmiyor; ayrı alanda
  (`params_findings`) duruyor.

### 7.2 Gömülü veri güncelleme (`pulsar3 embed`)

`sources.json` düzeltmeleri `DatasetData.kt` içindeki `B64` sabitine ancak
`pulsar3 embed` çalıştırılınca yansır. Komut dosyayı gzip + base64 olarak
üretir; `--check` mevcut dosyayla karşılaştırır, farklıysa 1 döner ve
değişiklik yazmaz:

```bash
cargo build --release --manifest-path v3/tools/Cargo.toml
v3/tools/target/release/pulsar3.exe embed
v3/tools/target/release/pulsar3.exe embed --check
```

## 8. Bölüm sırası kapısı (`HARNESS_SIRA=1`)

Kullanım:

```bash
HARNESS_SIRA=1 bash tools/harness/run.sh <domain>
```

Davranış:

- `fetchChapterList` sonucundaki her bölümün `url`, `name` ve
  `chapter_number` alanı okunur. Karar satırı yalnız stderr'e yazılır;
  TAM JSON çıktısı (`domain`, `list`, `chapters`, `pages`, `hata`, `ornek`)
  değişmez.
- Negatif ve sıfır numaralar hesaba katılmaz (bu API'de null numara `-1f`
  olarak taşınır). Ondalık numaralar korunur; tam sayıya yuvarlanmaz.
- **FAIL** (yayın kapısını kapatır):
  - aynı bölüm URL'si birden çok kez geçiyor,
  - boş bölüm adı var (ad okunamıyorsa da boş sayılır),
  - geçerli (pozitif) numara hiç yok; tüm numaralar null/-1 ya da 0.
- **UYARI** (tek başına silmez, inceleme ister):
  - aynı numarayı taşıyan farklı URL'ler (side story/H/fake olabilir),
  - sıra karışık: `inversion > 0`, yani liste ne artan ne azalan tek yönlü,
  - numara atlaması: sıralı benzersiz numaralarda 1'den büyük boşluk.
- **OK**: URL'ler tekil, adlar dolu, numaralar tek yönlü ve atlamasız.

Satır biçimi:

```text
HARNESS_SIRA SIRA=FAIL <domain> detay=url_tekrar=<n>,ad_bos=<n>,gecerli_no=<n>/<toplam>,...
HARNESS_SIRA SIRA=UYARI <domain> detay=ayni_no=<n>,atlama=<n>,inversion=<n>,...
HARNESS_SIRA SIRA=OK <domain> detay=url_tekrar=0,ad_bos=0,gecerli_no=<n>/<n>,...
HARNESS_SIRA HATA <domain> <kısa hata>
```

`detay` alanında ayrıca `url_yok` (boş URL sayısı) ve en fazla üçer örnek
(`url_ornek`, `ad_ornek`, `no_ornek`, `atlama_ornek`) bulunur. Boş URL tek
başına FAIL değildir; kimliksiz kayıt sayılıp yalnız raporlanır. Aynı numaralı
farklı URL'ler FAIL değil UYARI'dır; çünkü bunlar gerçek side story/H/fake
bölümler olabilir ve örnek URL'lerle ayrıca doğrulanır.
