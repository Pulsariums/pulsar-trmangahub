# novel-lnreader

Kototoro'nun LNReader çalışma zamanına uyumlu, CommonJS biçiminde 5 Türkçe novel kaynağı (4 özel + 1 resmî LNReader eklentisi; LNReader v3 eklenti sözleşmesi: `exports.default = new X()`).

## Eklentiler

| id | ad | site | dosya | filtre / sayfalama |
|---|---|---|---|---|
| `lnmakineceviri` | Türkçe Novel Makine Çeviri | https://lnmakineceviri.blogspot.com/ | `plugins/lnmakineceviri.js` | `sort` (Varsayılan/A-Z/Z-A); tüm feed 10'arlı sayfa; arama sayfalı |
| `rezeroturkce` | Re:Zero Türkçe | https://www.rezeroturkce.com/ | `plugins/rezeroturkce.js` | `section` (Tümü/Ana Hikâye/IF/EX/Yan) + `sort`; tek sayfa; arama 10'arlı sayfalı |
| `webnoveloku` | Web Novel Oku | https://www.webnoveloku.com/ | `plugins/webnoveloku.js` | `genre` (19 tür, `/manga-genre/<slug>/`) + `sort`; tek sayfa |
| `sunlightnovels` | Sunlight Novels | https://sunlightnovels.com/ | `plugins/sunlightnovels.js` | `genre` (26 tür), `source`, `status`, `sort`; 10'arlı sayfa; arama sayfalı |
| `turkcelightnovels` | TurkceLightNovels | https://turkcelightnovels.com/ | `plugins/turkcelightnovels.js` | Madara çoklu kaynak: `genre[]` (24 tür), `op`, `author`, `artist`, `release`, `adult`, `status[]`, `m_orderby`; sayfalı liste; arama sayfalı (resmî LNReader eklentisi) |

## Dizin

`plugins.min.json`, Kototoro `LNReaderRepositoryIndex` biçimindedir: JSON dizi; her kayıt `id,name,site,lang,version,url,iconUrl`. Dizin URL'si (repo remote'u `https://github.com/Pulsariums/pulsar-trmangahub.git`, dal `main`):

`https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel-lnreader/plugins.min.json`

Eklenti URL'leri aynı kök altında `novel-lnreader/plugins/<id>.js` biçimindedir.

## Eklenti biçimi

Her dosya CommonJS'tir: `exports.default = new X()` (özel 4 dosyada ayrıca `"use strict"`). Zorunlu metotlar `async popularNovels(page, options)`, `async searchNovels(searchTerm, page)`, `async parseNovel(path)`, `async parseChapter(chapterPath)`. Özel 4 eklentide ek olarak `async parsePage()` vardır (boş sayfa döner, `totalPages: 1` olduğu için çağrılmaz); resmî `turkcelightnovels` eklentisi Madara çoklu kaynağıdır ve `parsePage` tanımlamaz. Modüller `require("cheerio")` ve `require("@libs/fetch")` üzerinden alınır; resmî eklenti ayrıca `dayjs`, `htmlparser2`, `@libs/storage`, `@libs/novelStatus` kullanır. Özel eklentilerde `parseChapter` çıktısı temiz HTML parçasıdır: script/style/iframe/reklam/on* ve class/style/id düşer, tüm `img src` mutlaktır (`https?://` veya `data:`; lazy `data-src` öncelikli).

## Doğrulama

- `node --check novel-lnreader/plugins/*.js`: 5/5 OK.
- Canlı test 2027-01-02 (gerçek `cheerio@1.0.0-rc.12`, Node v22.23.3, Chrome UA; özel 4 eklenti için 17 canlı HTTP isteği, tümü 200; ayrıntı `.work/novel/lnreader/filtre-sayfalama.md` / `.json`):
  - `lnmakineceviri`: popular 10/10/10/0, `sort az` ilk "A Slight Smile is Very Charming", arama 1, 119 bölüm, bölüm HTML 11805 kr.
  - `rezeroturkce`: popular 10/0, `ana-hikaye` + A-Z 7 (hepsi `ana-hikaye/`), `yan-hikayeler` 1, `kisim-3` 2 bölüm.
  - `webnoveloku`: popular 7, `aksiyon` 7, `sort az` ilk "Curse of Darkness", arama 1, 11 bölüm, bölüm HTML 17180 kr.
  - `sunlightnovels`: popular 10/5, `Fantastik` 7, `original` 4, `sort popular` ilk "Classroom Of The Elite", arama 1, 5 bölüm.
  - `turkcelightnovels` (resmî eklenti, 2027-01-02 canlı): popular 10 (ilk "Fate/Zero"), `parseNovel("light-novel/fate-zero/")` 2 bölüm, `parseChapter("light-novel/fate-zero/bolum-0-5-prolog/")` 11344 kr, arama "fate" 1; liste/arama/bölüm HTTP 200.
- Tüm bölüm HTML'lerinde `img_non_abs=0`, `script/style/iframe/on*` yok.
- `plugins.min.json` sürümleri eklentilerle eşit: `1.0.3`, `1.0.3`, `2.5.2`, `1.0.2`, `2.5.0`; 5 URL `novel-lnreader/plugins/<id>.js` biçiminde doğrulandı.
- Kototoro cihaz/QuickJS testi yapılmadı; resmî LNReader indeksindeki 3 ID ile çakışmayı önlemek için özel eklenti sürümleri resmîlerin üstüne çıkarıldı.

Ayrıntılı kanıt: `.work/novel/lnreader/filtre-sayfalama.md`, `.work/novel/lnreader/dogrulama.md`, `.work/novel/lnreader/rapor.md`.

## Kaynak ve lisans

- `plugins/turkcelightnovels.js`, resmî `lnreader/lnreader-plugins` deposundan (v3.0.0, `src/plugins/turkish/TurkceLightNovels[madara].js`) değiştirilmeden kopyalandı: `https://raw.githubusercontent.com/lnreader/lnreader-plugins/plugins/v3.0.0/.js/src/plugins/turkish/TurkceLightNovels[madara].js`.
- Resmî LNReader eklentileri MIT lisanslıdır (`Copyright (c) 2021 Rajarshee Chatterjee`); lisans metni `LICENSE-LNReader-plugins.txt` dosyasındadır.
- Resmî eklenti `cheerio`, `dayjs`, `htmlparser2`, `@libs/fetch`, `@libs/storage`, `@libs/novelStatus` modüllerini kullanır; Kototoro çalışma zamanı bu modülleri sağlar (`.work/novel/lnreader/kanit/LNReaderScripts.kt`).

## Eklenmeyen resmî TR eklentileri (2027-01-02 taraması)

`.work/lnreader-official-index.json` içindeki 16 Türkçe kayıttan 3'ü zaten özel eklenti olarak burada; kalan 13'ü canlı test edildi. Yalnız `turkcelightnovels` listede/aramada/okumada çalıştı; diğerleri eklenmedi:

| id | site | durum / gerekçe |
|---|---|---|
| `azraznovel` | araznovel.com | Site 200 ama Madara değil; `/page/1/?s=&post_type=wp-manga` 404. |
| `ekitaplar` | e-kitaplar.com | Site 200, tema değişmiş (Tailwind özel tema, `/novels/`); Madara `popularNovels` 0 sonuç. |
| `epiknovel` | www.epiknovel.com | `cgi-sys/suspendedpage.cgi` (hosting askıda). |
| `Kakikata` | kakikata.com.tr | DNS NXDOMAIN (ölü). |
| `kodekslibrary` | www.kodekslibrary.com | Site 200 ama GWS JS challenge ("Checking your browser"); fetch challenge sayfası alıyor, `popularNovels` 0. |
| `mangatr` | manga-tr.com | DDoS-Guard 403 challenge; fetch içeriği alamıyor (`popularNovels` 0). |
| `nabiscans` | nabiscans.com | DNS NXDOMAIN (ölü). |
| `namevt` | namevt.com | Liste 20 dönüyor ama site Drupal 11/özel tema; `parseNovel` boş isim + 0 bölüm (lightnovelwp seçicileri uymuyor). |
| `noveloku` | noveloku.com.tr | DNS NXDOMAIN (ölü). |
| `noveltr` | noveltr.com | Alan adı başka siteye (seyahat blogu) yönlenmiş; `/series/?page=1` 404. |
| `ragnarscans` | ragnarscans.com | `ragnarscans2.com`'a yönleniyor, tema Madara değil (init-manga); eklenti "Captcha error" veriyor. |
| `thnovels` | thnovels.com | DNS NXDOMAIN (ölü); ayrıca filtre/`lang` Tayca (indekste TR görünüyor). |
