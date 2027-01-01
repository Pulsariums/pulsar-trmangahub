# novel-lnreader

Kototoro'nun LNReader çalışma zamanına uyumlu, CommonJS biçiminde 4 Türkçe novel kaynağı (LNReader v3 eklenti sözleşmesi: `exports.default = new X()`).

## Eklentiler

| id | ad | site | dosya | filtre / sayfalama |
|---|---|---|---|---|
| `lnmakineceviri` | Türkçe Novel Makine Çeviri | https://lnmakineceviri.blogspot.com/ | `plugins/lnmakineceviri.js` | `sort` (Varsayılan/A-Z/Z-A); tüm feed 10'arlı sayfa; arama sayfalı |
| `rezeroturkce` | Re:Zero Türkçe | https://www.rezeroturkce.com/ | `plugins/rezeroturkce.js` | `section` (Tümü/Ana Hikâye/IF/EX/Yan) + `sort`; tek sayfa; arama 10'arlı sayfalı |
| `webnoveloku` | Web Novel Oku | https://www.webnoveloku.com/ | `plugins/webnoveloku.js` | `genre` (19 tür, `/manga-genre/<slug>/`) + `sort`; tek sayfa |
| `sunlightnovels` | Sunlight Novels | https://sunlightnovels.com/ | `plugins/sunlightnovels.js` | `genre` (26 tür), `source`, `status`, `sort`; 10'arlı sayfa; arama sayfalı |

## Dizin

`plugins.min.json`, Kototoro `LNReaderRepositoryIndex` biçimindedir: JSON dizi; her kayıt `id,name,site,lang,version,url,iconUrl`. Dizin URL'si (repo remote'u `https://github.com/Pulsariums/pulsar-trmangahub.git`, dal `main`):

`https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel-lnreader/plugins.min.json`

Eklenti URL'leri aynı kök altında `novel-lnreader/plugins/<id>.js` biçimindedir.

## Eklenti biçimi

Her dosya CommonJS'tir: `"use strict"`, `exports.default = new X()`. Zorunlu metotlar `async popularNovels(page, options)`, `async searchNovels(searchTerm, page)`, `async parseNovel(path)`, `async parseChapter(chapterPath)`; ek olarak `async parsePage()` (boş sayfa döner, `totalPages: 1` olduğu için çağrılmaz). Modüller `require("cheerio")` ve `require("@libs/fetch")` üzerinden alınır. `parseChapter` çıktısı temiz HTML parçasıdır: script/style/iframe/reklam/on* ve class/style/id düşer, tüm `img src` mutlaktır (`https?://` veya `data:`; lazy `data-src` öncelikli).

## Doğrulama

- `node --check novel-lnreader/plugins/*.js`: 4/4 OK.
- Canlı test 2027-01-02 (gerçek `cheerio@1.0.0-rc.12`, Node v22.23.3, Chrome UA; 17 canlı HTTP isteği, tümü 200; ayrıntı `.work/novel/lnreader/filtre-sayfalama.md` / `.json`):
  - `lnmakineceviri`: popular 10/10/10/0, `sort az` ilk "A Slight Smile is Very Charming", arama 1, 119 bölüm, bölüm HTML 11805 kr.
  - `rezeroturkce`: popular 10/0, `ana-hikaye` + A-Z 7 (hepsi `ana-hikaye/`), `yan-hikayeler` 1, `kisim-3` 2 bölüm.
  - `webnoveloku`: popular 7, `aksiyon` 7, `sort az` ilk "Curse of Darkness", arama 1, 11 bölüm, bölüm HTML 17180 kr.
  - `sunlightnovels`: popular 10/5, `Fantastik` 7, `original` 4, `sort popular` ilk "Classroom Of The Elite", arama 1, 5 bölüm.
- Tüm bölüm HTML'lerinde `img_non_abs=0`, `script/style/iframe/on*` yok.
- `plugins.min.json` sürümleri eklentilerle eşit: `1.0.3`, `1.0.3`, `2.5.2`, `1.0.2`; 4 URL `novel-lnreader/plugins/<id>.js` biçiminde doğrulandı.
- Kototoro cihaz/QuickJS testi yapılmadı; resmî LNReader indeksindeki 3 ID ile çakışmayı önlemek için sürümler resmîlerin üstüne çıkarıldı.

Ayrıntılı kanıt: `.work/novel/lnreader/filtre-sayfalama.md`, `.work/novel/lnreader/dogrulama.md`, `.work/novel/lnreader/rapor.md`.
