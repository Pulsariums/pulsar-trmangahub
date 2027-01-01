# novel-lnreader

Kototoro'nun LNReader çalışma zamanına uyumlu, CommonJS biçiminde 4 Türkçe novel kaynağı (LNReader v3 eklenti sözleşmesi: `exports.default = new X()`).

## Eklentiler

| id | ad | site | dosya |
|---|---|---|---|
| `lnmakineceviri` | Türkçe Novel Makine Çeviri | https://lnmakineceviri.blogspot.com/ | `plugins/lnmakineceviri.js` |
| `rezeroturkce` | Re:Zero Türkçe | https://www.rezeroturkce.com/ | `plugins/rezeroturkce.js` |
| `webnoveloku` | Web Novel Oku | https://www.webnoveloku.com/ | `plugins/webnoveloku.js` |
| `sunlightnovels` | Sunlight Novels | https://sunlightnovels.com/ | `plugins/sunlightnovels.js` |

## Dizin

`plugins.min.json`, Kototoro `LNReaderRepositoryIndex` biçimindedir: JSON dizi; her kayıt `id,name,site,lang,version,url,iconUrl`. Dizin URL'si (repo remote'u `https://github.com/Pulsariums/pulsar-trmangahub.git`, dal `main`):

`https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel-lnreader/plugins.min.json`

Eklenti URL'leri aynı kök altında `novel-lnreader/plugins/<id>.js` biçimindedir.

## Eklenti biçimi

Her dosya CommonJS'tir: `"use strict"`, `exports.default = new X()`. Zorunlu metotlar `async popularNovels(page, options)`, `async searchNovels(searchTerm, page)`, `async parseNovel(path)`, `async parseChapter(chapterPath)`; ek olarak `async parsePage()` (boş sayfa döner, `totalPages: 1` olduğu için çağrılmaz). Modüller `require("cheerio")` ve `require("@libs/fetch")` üzerinden alınır. `parseChapter` çıktısı temiz HTML parçasıdır: script/style/iframe/reklam/on* ve class/style/id düşer, tüm `img src` mutlaktır (`https?://` veya `data:`; lazy `data-src` öncelikli).

## Doğrulama

- `node --check novel-lnreader/plugins/*.js`: 4/4 OK.
- Gerçek `cheerio@1.0.0-rc.12` + Node v22 + canlı HTTP (`.work/novel/lnreader/dogrulama.md`):
  - `lnmakineceviri`: popular 30, 119 bölüm, bölüm HTML 11805 kr, arama 1.
  - `rezeroturkce`: popular 10 (boş arklar elendi), `kisim-4` 147 bölüm, bölüm HTML 44246 kr, arama 7.
  - `webnoveloku`: popular 7, 11 bölüm, bölüm HTML 17180 kr, arama 1.
  - `sunlightnovels`: popular 15, 61 bölüm, bölüm HTML 5811 kr, arama 1.
- Tüm bölüm HTML'lerinde `img_non_abs=0`, `script/style/iframe/on*` yok.
- Kototoro cihaz/QuickJS testi yapılmadı; resmî LNReader indeksindeki 3 ID ile çakışmayı önlemek için sürümler resmîlerin üstüne çıkarıldı (`1.0.2`, `1.0.2`, `2.5.1`, `1.0.0`).

Ayrıntılı kanıt: `.work/novel/lnreader/dogrulama.md`, `.work/novel/lnreader/rapor.md`.
