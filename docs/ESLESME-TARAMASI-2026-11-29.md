# Kart ↔ içerik eşleşme taraması — 2026-11-29

Kullanıcı raporu: "apcomic gibi birçok site, karttaki isim/görselden farklı bir şey açıyor;
bazıları 2 görsel oluyor, tanıtım görseli gibi."

## Yöntem

- `HARNESS_ESLESME=1` (yeni): listedeki ilk 6 kart için detay sayfası çekilir, sayfa başlığı
  (`h1` → `og:title` → `<title>`) kart başlığıyla normalize edilip karşılaştırılır.
  `HARNESS_MEDYA=1` ile ilk sayfa görseli de indirilir.
- Hedef kitle: yayında olan ama listede/okuyucuda **ölçülmüş yolu olmayan** 99 kaynak
  (global 58, global18 39, tr 2). Çoğu generic fallback ile çalışıyordu.

## Kök nedenler (ölçüldü)

1. **Kart içinde bölüm bağlantısı önce geliyor.** Kart hem seri hem "son bölüm" bağlantısı
   taşıyınca ilk `<a>` alınıyor, seri yerine bölüm açılıyordu.
2. **Kart başlığı rozet metni.** Temalar karta "Manhwa Pinned", "Ongoing56 ch", "NEW",
   "[Cover]" gibi etiket koyuyor; ilk `h3`/`.title` bunlara denk gelince bütün kartlar aynı
   adı taşıyordu (hivetoon, philiascans, comikey, mangakatana).
3. **Sayfa listesine tanıtım görseli karışması.** Okuyucu seçicisi boş kaynaklarda generic
   yedek banner/promo görsellerini sayfa sanıyordu ("2 görsel, biri tanıtım").

## Düzeltmeler (1.6.287)

- `EngineRegistry.parseList`: görsel taşıyan ve **bölüm gibi görünmeyen** bağlantı tercih
  edilir (`/chapter|/read|/view|/episode` elenir).
- `EngineRegistry.titleOfCard`: başlık sırası seri bağının `title`'ı → başlık bağının metni →
  kapak `alt` → genel başlık; rozet regex'i (`new|hot|ongoing|completed|N ch|N chapters|
  [cover]`) elenir.
- `parsePages` + `genericPages`: `banner|promo|advert|sponsor|ads` yolları sayfa listesinden
  çıkarılır; hepsi çıkarılırsa özgün liste korunur (yanlış pozitife karşı).

## Sonuç (aynı 58 domain, önce → sonra)

| | İlk tarama | **Son tarama (1.6.296)** |
|---|---:|---:|
| Kart kontrolü | 343 | 343 |
| FARKLI | **79 (%23)** | **17 (%5)** |
| İyileşen domain | — | **14** |
| Kötüleşen domain | — | 2 (lhentai 0→1 rozet öneki, mangakoma01 1→2 Japonca) |

Tam kapsam (91 domain ulaşılabilir, 541 kart): 67 FARKLI / 15 domain — bunların bir kısmı
**ölçüm yanlış pozitifi** (aşağıda).

İyileşenler (ilk tur): arhentai.net 6→0, hentai-origines.com 6→0, manhwa18.cc 6→0,
revistasequadrinhos.com 6→0, sayhentai.cx 6→0, laviniafansub.my 5→0, ortegascans.fr 1→0,
comikey.com 3→2.

## Kalan domainler — ölçülmüş `titleSelector` ile kapatıldı (1.6.291)

Motor `titleSelector`/`titleAttr` destekledi; 6 site için kart konteyneri + başlık elemanı ölçülüp
kataloğa yazıldı. Harness (`HARNESS_ESLESME=1`) sonucu:

| Domain | Config | Sonuç |
|---|---|---|
| philiascans.org | `li.fc` + `a.fc-title` | **ok** (kart "Fly, Holy Sword!" = sayfa) |
| mangakatana.com | `#book_list div.item` + `h3.title a` | **ok** (20 kart, "[Cover]" gitti) |
| mangakoma01.com | `div.items div.item` + `h3 a` | **ok** (Japonca başlıklar; konsolda `?` görünüyor) |
| hentaifantasy.it | `article.element` + `div.title a` | **ok** |
| spanish.seraphic-deviltry.com | `.slider__item` + `.post-title a` | **ok** (8 kart) |
| hentailib.me | `ul.seo-snapshot__list > li` + `span` | şüpheli: Kiril başlıklar konsolda kayboldu, eşleşme `FARKLI` — UTF-8 çıktıyla tekrar bakılmalı |

Kalanlar:

| Domain | Sınıf | Not |
|---|---|---|
| hivetoon.com | gerçek | Next.js; başlıklar 1,3 MB JSON payload'da (`seriesTitle`), HTML kartta rozet var → native kaynak işi |
| elftoon.xyz | gerçek | detay sayfası "JavaScript Required" — JS-only site |
| pizzariacomics.com | gerçek | detay "Entrar na Conta" — giriş duvarı |
| athreascans.com | gerçek | detay "This tab is blocked" (bot/JS engeli) |
| rdscans.com | gerçek | kart başlığı "Cover" (kapak `alt`'ı) |
| 01.komiku.asia | gerçek | kart başlığı "BARU" rozeti (rozet sözlüğüne eklendi) |
| lhentai.com | gerçek | kart "[ NUEVO22p …" rozet öneki |
| comikey.com / ciao.shogakukan.co.jp | gerçek | lisanslı/DRM okuyucu |
| mangakoma01.com | belirsiz | Japonca başlıklar karşılaştırmada eşleşmiyor (kodlama) |
| utsukushii-bg.com | **yanlış pozitif** | sayfanın `h1`'i site adı ("Utsukushii Team"), kart doğru |
| asuracomic.net | **yanlış pozitif** | detay `<title>` generic ("Read Free Manga… | Asura Scans") |
| readberserk.com / rawkuma.net / mangalivre.blog | **yanlış pozitif** | detay sayfası generic başlık döndürüyor |

## Ayrı bulgu: 1-2 sayfalı kaynaklar

`pages ≤ 2` dönen 17 kaynak: manga168x, mangakoma01, philiascans, comikey, hentaixcomic,
seraphic-deviltry, incase.buttsmithy, gensura, hentaifantasy, hentailib, bryaoi, laviniafansub,
lgbtoon, octopusmanga, revistasequadrinhos, vietmanhwa, merlintoon.
Bazıları gerçekten tek sayfalık; bir kısmı ise okuyucu seçicisi olmadığı için ilk görselde kalıyor.

## "Cloudflare" sınıfı — kök neden hotlink Referer'ı (1.6.289)

32 kaynağın 32'si masaüstünde `IOException: Cloudflare bypass currently disabled` veriyordu.
Ölçüm (afroditscans): görsel CDN'i **bölüm adresini Referer kabul etmiyor**, site kökünü kabul ediyor:

```
bölüm Referer'ı   -> 403 text/html
site kökü Referer -> 200 image/avif (35 KB)
```

Eklenti `imageRequest` görselde bölüm adresini Referer veriyordu → CDN 403 → Kototoro bunu
CF challenge sanıp hata atıyordu. **Cloudflare yok, hotlink koruması var.**

Düzeltme: `PulsarSource.client` içine `ImageRefererRetryInterceptor` — görsel yanıtı 403/503 ise
Referer site köküne çevrilip bir kez tekrar denenir (API/HTML istekleri etkilenmez).

### Ölçüm (32 kaynak, seri koşu)

| Sonuç | Sayı | Not |
|---|---:|---|
| **Gerçek görsel alındı (istemci)** | **20** | afroditscans, eldermanga, limonmanga, eskimangalar, uzaymanga, mangakulesi, areakomik, kakamanga, katamanga, comizy, mangapill, toonily, vietmanhwa, manhwa210, tilkiscans, hentaihere, mangahentai.me, manhwa18dash, bacakomik.pics, tenshimanga |
| CDN 403 (site-side, referersiz de 403) | 12 | xchina ailesi (`img.xchina.io`), globalcomix, mangawt (imzalı), cin.blue, falcoscan, lectorhub, amangaplanet, xsnvshen, manhwacomics (R2) — cihazda WebView çözücüsü gerekli |

Not: ilk paralel koşudaki 14 `UnknownHostException` **yanlış negatifti** — paralel DoH sorguları
tıkanıyor; seri koşuda çözüldü. Harness'ta medya kontrolü artık kaynağın kendi
`imageRequest`'ini kullanıyor, CF hatasında aynı URL'yi doğru Referer'la curl ile yokluyor
(`HARNESS_MEDYA … CFYEDEK`).

### Tam medya taraması (1.6.291, aynı 616 kayıt)

| | Önce (1.6.276) | Sonra (1.6.291) |
|---|---:|---:|
| `pages>0` | 432 | 423 |
| Medya ölçülen | 431 | 422 |
| **Gerçek görsel** | **374 (%87)** | **385 (%91)** |
| İstemci 403 (site-side) | ~32 | 14 |

## "2 görsel, biri tanıtım" sınıfı — kısa okuyucu yedeği (1.6.293)

DOM'dan 1-2 sayfa çıkan 100 kaynak yeniden ölçüldü. Motor artık DOM sonucu ≤2 ise
JS / ham HTML / script / RSC yollarından **daha fazla sayfa vereni** seçiyor (hiçbiri daha
fazla vermezse DOM korunur — gerçekten kısa galeriler bozulmaz).

| Sonuç | Sayı |
|---|---:|
| Sayfa sayısı arttı | **26** |
| Aynı kaldı | 74 (azuki/comikey/ciao.shogakukan/comic-days gibi gerçekten kısa olanlar dahil) |
| Azaldı | **0** |

Öne çıkanlar: alterkaiscans 1→**1111**, ftvhunter 1→205, mundomanhwa 1→127, superhq 2→108,
asuracomic 1→62, rokuhentai 2→59, exhentai.net.br 2→43, revistasequadrinhos 2→43,
rocksmanga 2→37, lgbtoon 2→22, vietmanhwa 1→14.

Ayrı kusur: `mangakatana.com` sayfalaması — `?page=2` sayfa 1 ile birebir aynı içeriği döndürüyor
(site tarafı; config ile düzeltilecek alan yok).

## Filo taraması — 103 kaynak ölçüldü (2026-11-29/30)

18 ajan 103 domaini ölçtü; 68'i `engine: custom` config'e çevrilebilir bulundu.

| Aşama | Sonuç |
|---|---|
| Uygulanan config | 68 |
| Harness'ta tam geçen (sayfa>0 + görsel 200) | **58** |
| Geri alınan (sayfa/bölüm/görsel düştü) | 10 |

Yedek: `.work/tamir-fleet/backup.json`. Yeni kullanılan motor alanları: `chapterAjaxUrl` +
`chapterAjaxBody`, `chapterApi*`, `pageApi*`, `pageScript*` + `pageJsonArray` + `pageUrlBase`,
`pageRscKey` + `pageRscUrlField`, `pageUrlTemplate` (uid), `singleChapter`, `listJson*`.

Motor boşluğu kapatıldı: görsel adres zincirine **`data-original-src`** ve **`data-srcset`**
eklendi (merlintoon 47/48 sayfayı burada tutuyordu) → merlintoon artık 44/26/11 + görsel 200.

### Filo 2 (38 kaynak, 7 ajan)

| Sonuç | Kaynaklar |
|---|---|
| Doğrulandı | evascans, en-hijala, milftoon, incase.buttsmithy, novelstreams, bryaoi, damconuong.cool/.tech, **rdscans** (7/9/31), **lhentai** (133/1/10) |
| Liste OK, detay masaüstünde CF | mangahere.onl / mangaonline.fun / mangatoday.fun (kart seçicisi kendi hosta kısıtlandı), asuracomic.net (JSON API listesi çalışıyor) |
| Geri alındı | gensura.net, mrtenzus.com |
| Ölçülüp dönüştürülemez | üye girişi, imzalı/AES API, JS packer, roman siteleri (19 kaynak) |

Kök neden örneği: mangahere kümesinde ana sayfa kartları `mangahub.us`'a gidiyordu, o hostta
detay 404 → "bölüm listesi boş". `itemSelector` kendi alan adına kısıtlandı.

Asuracomic: `api.asurascans.com/api/series` + `/series/{slug}/chapters/{n}` sayfa listesi; detay
HTML masaüstünde CF challenge döndüğü için bölüm adımı harness'ta doğrulanamadı.

## Native kaynaklar (config ile ifade edilemeyenler)

| Kaynak | Sınıf | Doğrulama |
|---|---|---|
| 禁漫天堂 (jmcomic/18comic) | `JinmanSource` | API Token md5 + AES-256-ECB; 80/359/106, görsel 200 image/webp |
| 包子漫画+ (tw.webmota.com) | `WebmotaSource` | AMP JSON + `?section_slot=0`; 36/242/1, görsel 200 |
| 嬉皮漫畫 (m.hipmh.com) | `HipmhSource` | JSON API + kodlu `images` çözücü; 18/50/19, görsel 200 |
| Manga168 (manga168x.com) | `Manga168Source` | Base64+XOR (`mf7:{slug}:{ch-N}`); 30/192/23, görsel 200 image/jpeg |

hanman18 native denemesi kaldırıldı: parsers kütüphanesinde HANMAN18 parser'ı yayında ve `merge`
aynı domainde motor kaynağını tercih ediyor.
