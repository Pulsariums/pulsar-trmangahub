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

## Sonuç (aynı 59 domain, önce → sonra)

| | 1.6.285 | 1.6.287 |
|---|---:|---:|
| Kart kontrolü | 349 | 349 |
| FARKLI | **79 (%22,6)** | 63 |
| İyileşen domain | — | **9** |
| Kötüleşen domain | — | **0** |

İyileşenler: arhentai.net 6→0, hentai-origines.com 6→0, manhwa18.cc 6→0,
revistasequadrinhos.com 6→0, sayhentai.cx 6→0, laviniafansub.my 5→0, ortegascans.fr 1→0,
comikey.com 3→2.

## Kalan 8 domain (siteya özel iş gerekiyor)

| Domain | Gözlem |
|---|---|
| hivetoon.com | Next.js; başlıklar 1,3 MB'lık JSON payload'da (`seriesTitle`), HTML kartta rozet var |
| philiascans.org | Kartta "Ongoing56 ch" etiketi; gerçek başlık ayrı elemanda |
| utsukushii-bg.com | **Yanlış pozitif**: sayfanın `h1`'i site adı ("Utsukushii Team"), kart başlığı doğru |
| mangakatana.com | Kapak `alt`'ı "[Cover]" |
| hentaifantasy.it / hentailib.me | Başlık elemanda değil, kart içi düzende |
| spanish.seraphic-deviltry.com | 2/6 kart |
| mangakoma01.com | 1/6 kart (konsol kodlaması karışık) |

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
