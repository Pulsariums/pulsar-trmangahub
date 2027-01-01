# Novel Kolu — Mevcut Durum, Araştırma ve Yol Haritası

Bu belge novel/metin okuma kolunun bugünkü durumunu, yapılan araştırmanın bulgularını ve
uygulanmamış aşamalı planı özetler. Ham kanıtlar `.work/novel/` altındadır; uygulama
yapılmamıştır. Kaynak: `.work/novel/mimari.md`, `.work/novel/repo-arastirma.md`,
`.work/novel/tr-siteler.md`, `.work/novel/lnreader-tr.md`, `.work/novel/kototoro-api.md`.

## 1. Amaç ve mevcut durum

v3 kod tabanı **uçtan uca manga/görsel sayfa** varsayımıyla kurulmuştur; metin okuma
henüz yoktur.

| Alan | Durum | Kanıt |
|---|---|---|
| Veri şeması | `content_type` `novel` değerini kabul eder | `v3/schemas/source.schema.json:10,16`; `DATASET-MODEL.md:65-66` |
| Veri | 172 kaydın **172'si manga**; `novel`/`manhwa`/`video` yok | `v3/data/sources.json` (`content_type` dağılımı) |
| Motor sözleşmesi | `PageRef` yalnız görsel URL + görsel çözme tarifi; **metin alanı yok** | `EngineContract.kt:310-344`, `:200-212` |
| Eklenti API | vendored Mihon `source-api` (v0.20.1) yalnız görsel `Page` | `source-api/.../Page.kt:11-14`, `Source.kt:96` |
| Akış/paket | `index.rs` ve `DatasetLoader` yalnız lang/nsfw flavor süzgeci; `content_type` yok | `v3/tools/src/index.rs:25-27,253-260` |
| Harness | `reader.pages` / `reader.images` var; **metin senaryosu yok** | `ScenarioRunner.kt:39-40,57` |
| Motorlar | 17 motor novel'i reddediyor/dışlıyor; novel üreten motor yok | `MangaTrEngine.kt:224,445`; `SeitoonEngine.kt:116`; `GenericHtmlEngine.kt:94` |

## 2. Repo araştırması

| Repo | Format | Lisans | Novel desteği | TR kaynak | Uygunluk |
|---|---|---|---|---|---|
| skepsun/kototoro-parsers | Kotlin (Kototoro parser-api) | GPL-3.0 | **Var**: `ContentType.NOVEL`/`HENTAI_NOVEL`, `NovelChapterContent`, `EbookFormat`, README'de 12 Çince novel parser | BULUNAMADI | yüksek |
| LNReader/lnreader-plugins | TypeScript plugin (v3.0.0) | MIT | **Var** (LNReader) | **4**: EpikNovel (`epiknovel.com`), MangaTR (`manga-tr.com`), `lnmakineceviri.blogspot.com`, `rezeroturkce.com` | yüksek (MIT) |
| keiyoushi/extensions-source | Kotlin (Mihon source-api) | Apache-2.0 | Yok (görsel `Page` API) | 98 manga kaynağı (novel değil) | düşük |
| Kotatsu-Redo/kotatsu-parsers-redo | Kotlin (`MangaParserSource`) | GPL-3.0 | BULUNAMADI / belirsiz | BULUNAMADI | düşük |
| Nyora-Manga (data-driven) | JSON + engine `.kt` | belirsiz/yok | BULUNAMADI | BULUNAMADI | düşük (şema referansı) |

**Metin yolu:** Kototoro novel kaynağı `ContentParser` tabanlı parser paketidir;
`@ContentSourceParser(name, title, locale, type = ContentType.NOVEL)` ile kaydedilir
(`org/skepsun/kototoro/parsers/ContentSourceParser.kt`, annotation) ve metin
`getChapterContent(chapter): NovelChapterContent?` → `NovelChapterContent(html, images)`
ile döner (`model/NovelChapterContent.kt:3-16`; alanlar yalnız `html: String`,
`images: List<NovelImage>`, metin/format alanı yok). Alternatif desen: `getPages` tek
`ContentPage`'in `url` alanına `data:` HTML koyar (Shencou). `EbookFormat` (EPUB, PDF, ...)
`ContentPage.preview` ile taşınan ayrı bir e-kitap işaretidir.

## 3. Kototoro host yolu ve senaryo kararı

- **Mihon APK manga-only:** Standart Mihon APK yükleyicisi `Source`/`SourceFactory` yükler,
  ama `MihonMangaSource` içerik türünü `ContentType.MANGA`/`HENTAI_MANGA` sabitler ve
  `MihonMangaRepository` `getChapterContent` sunmaz. v3'ün ürettiği standart Mihon APK
  novel için **kullanılamaz**.
- **Senaryo B — parser JAR/plugin:** Kototoro parser paketi `.jar` olarak yazılır; derleme
  `jar → d8 → classes.dex → plugin.jar` (`build_plugin.sh` deseni), dağıtım indeksinde
  `apk: "plugin.jar"` ve `sources[].contentType: "NOVEL"`. Cihazda `Settings → Remote
  Sources` ile içe aktarılır. Host metni `ParserContentRepository.getChapterContent` →
  `NovelContentLoader` zinciriyle alır (`JarExtensionLoader.kt:124-134`,
  `ParserContentRepository.kt:112-127`).
- **GPL-3.0 etkisi:** `kototoro-parsers` GPL-3.0'dır; kod kopyalama/değiştirme/türev
  dağıtım GPL-3.0 yükümlülüklerini gündeme getirir. Kendi eklentimiz için **GPL-3.0 lisans
  kararı gerekir** (kod kopyalamadan API'ye karşı sıfırdan yazma da aynı riski taşımaz).
- **Doğrulanamayanlar:** host'un Tsundoku/NovelSourcery novel-APK ABI'si (`isNovelSource`,
  `fetchPageText`) vardır ama uçtan uca doğrulanmadı; Kotatsu `ContentType` içeriği
  okunmadı (`.work/novel/mimari.md` §8).

## 4. Türkçe site taraması

10 canlı site (TR, bölüm metni HTML'de ayrıştırılabilir):

| Domain | Site türü | Metin seçici | Not |
|---|---|---|---|
| webnoveloku.com | WordPress + Madara | `div.entry-content` (141 p) | **İlk aday**; standart Madara |
| sunlightnovels.com | Next.js SPA | `div.reader-prose` (69 p) | Temiz yapı, NSFW belirtisi yok |
| novzon.net | Next.js SPA | `div.content-body` (59 p) | Zengin LN kataloğu |
| foolsnovel.com | Next.js SPA | tek büyük `<p>` bloğu | Üyelik yok, sade |
| novelci.com | Next.js SPA | `div.font-serif > p` (71 p) | Anti-scrape gizli linkler |
| turkcelightnovels.com | WordPress + Madara | `div.entry-content` (127 p) | Yedek; "adult" kelimesi |
| novebo.com | Drupal | `#block-novebo-content` (36 p) | Giriş/kayıt var |
| novelokur.com.tr | WordPress custom | kismi (önizleme, 19 p) | **Paywall** (`paywall-content-preview`) |
| novelturk.com | WordPress custom | hayir (JS/şifreli) | Turnstile'lı admin-ajax; **atla** |
| novelgecesi.com | CF 403 | — | 1 istek sonra dur |

LNReader'ın 4 TR plugininden gelen yeni adaylar (önceki taramada yok): `epiknovel.com`,
`manga-tr.com`, `lnmakineceviri.blogspot.com`, `rezeroturkce.com` (4/4 HTML selector;
canlı test yapılmadı).

Eleme: `noveltr.com` novel değil (Almanca seyahat); `noveloku.com` 404; `noveloku.net`,
`lightnoveltr.com`, `webnoveltr.com`, `ranobetr.com`, `novelarsivi.com`,
`wuxiaworld.com.tr` NXDOMAIN.

## 5. Aşamalı plan (uygulanmadı)

| Aşama | İçerik | Risk |
|---|---|---|
| (a) Lisans kararı | GPL-3.0 uyumu/bağımsız yazım kararı; kopyalanan kod/veri yok | düşük |
| (b) Parser modülü | Mihon APK modülünden ayrı Kototoro parser plugin modülü **veya** kendi Kotlin parser'larımız: `ContentSourceParser`, `ContentType.NOVEL`, `getChapterContent` → `NovelChapterContent(html, images)`; `jar → d8 → classes.dex → plugin.jar` | orta-yüksek |
| (c) Veri modeli/şema | `sources.json`'a `content_type: "novel"` kayıtları; `source_key` deseni `|novel`; ayrı paket/flavor kararı (`flavors.json`, `build.gradle.kts`, `index.rs` birlikte) | orta |
| (d) Metin harness | `ScenarioRunner`'a `reader.text` senaryosu; metin fixture'ı; `Evidence` metin alanı | düşük |
| (e) İlk pilot | **MangaTR novel dalı** (`MangaTrEngine`'de `isNovelDocument` sayfaları için `#well` metin çıkarımı; `Unsupported` yerine) ve **lnmakineceviri** (Blogger JSON feed + `#ceviri`/`.post-body`, login/CF yok) | orta |

**Not:** MangaTR `#well` seçicisinin v3'ün `novel-reader` tespitiyle birebir aynı sayfa
olduğu doğrulanmadı; canlı test ister. `epiknovel` premium '/'login''e yönlendiği ve
`rezeroturkce` tek seri/CF olduğu için ilk pilota alınmadı.

## 6. Kanıt dosyaları

- `.work/novel/mimari.md` — v3 kod taraması, boşluk analizi (satır kanıtlı).
- `.work/novel/repo-arastirma.md` — kototoro-parsers, LNReader, keiyoushi, Kotatsu lisans/format tablosu.
- `.work/novel/tr-siteler.md` — 10 canlı TR site + eleme (DOM, seçici, paywall/CF).
- `.work/novel/lnreader-tr.md` — 4 TR plugin arayüzü ve v3 motor uyumu; pilot önerisi.
- `.work/novel/kototoro-api.md` — `NovelChapterContent`, `ContentType`, host yükleme yolu, Senaryo A/B.
