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

## 2. Tur Araştırma (2027-01-01)

Kaynak: `.work/novel/repo-arastirma-2.md`, `.work/novel/tr-siteler-2.md`,
`.work/novel/tr-siteler-2.json`. Bütçe: canlı HTTP 16/16; 1. tur bulguları bu bölümde
yalnız çelişen/kazanınca değişen noktalarda tekrarlanır.

### 7.1 Kototoro uygulama reposu

- Uygulama reposu **`Kototoro-app/Kototoro`**, dal `devel`, HEAD `ff08e2683aa3e82c4f9a3615520ab1f175536466`; `skepsun/Kototoro` 301 ile buraya yönlenir (aynı HEAD). Lisans **Apache-2.0** (`Kototoro-app/Kototoro/devel/LICENSE`, ham HTTP 200, 10173 bayt).
- `skepsun/kototoro-app` ve `skepsun/Tsundoku` **yok** (`Repository not found`). Dikkat: bu, uygulamanın kendi lisansını Apache-2.0 yapar; parser deposu `skepsun/kototoro-parsers` GPL-3.0 kalır (bkz. §2).
- Yükleme biçimi değişmedi: parser `plugin.jar` / `Settings -> Remote Sources`; standart Mihon APK yolu manga-only (bkz. §3).

### 7.2 Yeni repo adayları

| Repo | Lisans | Not / Doğrulama |
|---|---|---|
| `Phoenix0190/novelcool-mihon` | **BULUNAMADI** | Özel Mihon uzantısı (`es`, "Extension personalizada para Mihon"); `index.json` ham HTTP 200: `[{"name":"NovelCool","id":"novelcool","lang":"es","version":1,"filename":"source.json"}]`. Standart Mihon APK indeksi değil (`pkg`/`apk`/`code` yok); `source.json` içeriği ve commit tarihleri **BULUNAMADI** |
| `adxptived/yomu` | Apache-2.0 | Android okuyucu (kitap/manga/light novel/sesli kitap); Mihon/Tachiyomi extension repoları + LNReader JS pluginleri + OPDS/JSON Catalog destekler; commit tarihi doğrulanmadı |
| `Seguaz/Nekoyomi` | Apache-2.0 | Aniyomi fork'u; anime/manga/light novel iddiası; novel eklenti formatı **BULUNAMADI**; commit tarihi doğrulanmadı |

Takip listesi (sayfaları açılmadı, yalnız arama sonucu): `Globeeeee/dokusho`,
`RDK456/TachiRedo`, `ZeroWarnings/Moekoma`, `EchoOfNothing/lnreader-plugins`,
`KazzNoche/kazz-lnrd-plugins`, `ArthurRoux99/fr-extensions`,
`ProjectNox-org/nox-extension-developer`, `dom-53/lnreader-kavita-testing`.

### 7.3 Kotatsu `ContentType`

- Yerel klon `.work/parsers` (origin `Kotatsu-Redo/kotatsu-parsers-redo`, HEAD `59c033ec`, 2026-04-22), `ContentType.kt:24` içinde **`NOVEL`** değeri **var**; `LIGHT_NOVEL` yok.
- **Güncel upstream doğrulanmadı:** `raw.githubusercontent.com/.../ContentType.kt` master isteği HTTP 404 döndü; `main` dalı denenmedi.

### 7.4 LNReader 4 TR sitesi — canlı durum

| Domain | HTTP | Site türü | Metin | Kapsayıcı | Not |
|---|---|---|---|---|---|
| `epiknovel.com` | **403** | Özel PHP/HTML | BULUNAMADI | `div#icerik` (plugin kodu) | Düz 403, CF yok; premium `/login` |
| `manga-tr.com` | **403** | Özel PHP + AJAX | BULUNAMADI | `#well` (plugin kodu) | DDoS-Guard JS challenge |
| `lnmakineceviri.blogspot.com` | **200** | Blogger | **evet** | `div#ceviri` (bölümde; ana sayfada `.post-body`) | CF/login yok; Blogger JSON feed |
| `rezeroturkce.com` | **200** | WordPress (blok tema) | **evet** | `article.entry-content` (bölümde) | CF challenge yok; giriş/kayıt linki var |

### 7.5 2. tur yeni TR adayları (9 test)

| Domain | HTTP | Site türü | Text izi | Not |
|---|---|---|---|---|
| monomanga.com.tr | 200 | Next.js (`/novel`) | `reader` | bölüm kapsayıcısı doğrulanmadı |
| fenrirscans.com | 200 | WordPress 7.2 | `chapter-content` (4) | `/novel/<slug>/`; en umut verici yeni aday |
| makineceviri.xyz | 200 | WordPress | `entry-content` (1), `ceviri` (212) | `/novel/<slug>/`; umut verici |
| tr-novel.vercel.app | 200 | Next.js | belirgin iz yok | `/novel/rezero`; `/login` |
| ceviriarsiv.com | 200 | Next.js | `ceviri` (6) | `/seriler/<slug>/bolum-N` |
| toontaku.com | 200 | Next.js | belirgin iz yok | `/noveller`, `/novel/<slug>` |
| novelplatform.com.tr | 000 | — | — | **NXDOMAIN** (DNS yok) — eleme |
| webnovel.com | 403 | Cloudflare | — | CF challenge (`Just a moment...`) — eleme |
| m.webnovel.com | 403 | Cloudflare | — | CF challenge — eleme |

Eleme: 7 canlıdan 6'sı aday olarak kalır; `novelplatform.com.tr` DNS yok,
`webnovel.com`/`m.webnovel.com` CF 403.

### 7.6 Birleşik ilk 10 öncelik (1. + 2. tur)

| # | Domain | Kaynak | Neden |
|---|---|---|---|
| 1 | lnmakineceviri.blogspot.com | LNReader (canlı 200) | `div#ceviri` HTML'de doğrulandı; CF/login yok; Blogger feed API |
| 2 | rezeroturkce.com | LNReader (canlı 200) | `article.entry-content` HTML'de doğrulandı; tek seri (Re:Zero) |
| 3 | webnoveloku.com | 1. tur | Madara, `div.entry-content` 141 p HTML'de |
| 4 | sunlightnovels.com | 1. tur | Next.js, `div.reader-prose` 69 p HTML'de |
| 5 | fenrirscans.com | yeni aday | WordPress 7.2, `chapter-content` izi; bölüm kapsayıcısı henüz canlı doğrulanmadı |
| 6 | makineceviri.xyz | yeni aday | WordPress, `entry-content` + `ceviri` izi; bölüm kapsayıcı henüz canlı doğrulanmadı |
| 7 | novzon.net | 1. tur | Next.js, `div.content-body` 59 p HTML'de |
| 8 | foolsnovel.com | 1. tur | Next.js, metin tek p bloğunda HTML'de, üyelik yok |
| 9 | novelci.com | 1. tur | Next.js, 71 uzun p HTML'de; gizli /api linkleri |
| 10 | ceviriarsiv.com | yeni aday | Next.js; `/seriler/<slug>/bolum-N`; kapsayıcı henüz canlı doğrulanmadı |

### 7.7 Sınır notları (2. tur)

- GitHub arama yalnız Jina sayfasıyla yapıldı ve kısmi idi (arama başına ilk sonuçlar; 5. aday sayfası açılmadı); GitHub REST API kullanılmadı, rate limit görülmedi.
- Yeni adaylarda (`fenrirscans.com`, `makineceviri.xyz`, `monomanga.com.tr`, `tr-novel.vercel.app`, `toontaku.com`, `ceviriarsiv.com`) bölüm sayfası kapsayıcısı **henüz ölçülmedi** (1 istek/ana sayfa).
- Kotatsu upstream `ContentType` güncel hâli doğrulanmadı (raw master 404).
- `epiknovel.com` ve `manga-tr.com` 403 nedeniyle bölüm/detay URL'si ve canlı kapsayıcı BULUNAMADI.

---

## Pilot Yayını (2027-01-01)

**Modül:** `pulsar-novel/` — `settings.gradle.kts`, `build.gradle.kts`, `index.min.json`, `plugin.jar`,
`src/main/kotlin/org/skepsun/kototoro/parsers/ContentParserFactory.kt`,
`src/main/kotlin/org/skepsun/kototoro/parsers/model/ContentParserSource.kt`,
`src/main/kotlin/tr/pulsar/novel/{LNMakineCeviri,ReZeroTurkce,NovelSupport,SunlightNovels,WebnovelOku}.kt`,
`src/test/kotlin/tr/pulsar/novel/PilotRunner.kt`.

**Yayın dizini `novel/`:** `plugin.jar`, `index.min.json`, `README.md`.
- İlk pilot (commit `8d13b336`): `novel/plugin.jar` 24204 B, sha256
  `212dc5229837f27583735c7394e24b8ace66443120181d0add97da7458259800`; index pkg `tr.pulsar.novel`
  version `1.0.1` code `1`, 2 kaynak (LNMAKINECEVIRI, REZEROTURKCE).
- Güncel HEAD (commit `bb8a3007`): `novel/plugin.jar` 32619 B, sha256
  `6b2bfc4c630315e5e0a247a8fd455a42c06908246557a1367c4b7dd6933a0b9e` (index içindeki sha256 ile eşleşir);
  aynı pkg/version/code, 4 kaynak (+WEBNOVELOKU, +SUNLIGHTNOVELS).
- Raw URL'ler: `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel/plugin.jar`,
  `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel/index.min.json`.

**JVM canlı test sonuçları** (`novel/README.md`): LN list 30 / detay 119 / HTML 12186; RZ list 19 / detay 2 /
HTML 31707; WNO list 7 / detay 11 / HTML 20341; SUN list 15 / detay 61 / HTML 5850.
**Cihaz testi yok** (Kototoro içinde uçtan uca kurulum/okuma denenmedi).

**Notlar:** KSP yerine manuel ABI (`org.skepsun.kototoro.parsers.*` tipleri elle yazıldı); `kototoro-parsers`
(GPL-3.0) bağımlılığına dayanır, lisans kararı ayrıca değerlendirilmelidir (README). Sınırlar: LN 150 bölüm
sınırı, RZ `dizin.json` kırılganlığı, WNO/SUN liste sınırlı (README).

**2. tur kaynak adayları:** genişletme ajanı çalışıyor; 2. tur adayları `webnoveloku.com` dahil `§7.6`/`§7.7`
(WebnovelOku, SunlightNovels bu turda eklendi; fenrirscans.com, makineceviri.xyz, novzon.net, foolsnovel.com,
novelci.com, ceviriarsiv.com vb. açık adaylar).


---

## LNReader Biçimine Geçiş (2027-01-01)

**Karar:** Kototoro deposunda hem `source-lnreader` (LNReader JS eklentileri, `plugins.min.json` repo indeksi, QuickJS) hem `source-legado` (Legado kural motoru) bulunduğu doğrulandı (`gh search code`: `core/lnreader/*`, `core/parser/legado/*`). Novel kaynakları için **LNReader CommonJS eklenti biçimi** seçildi; JAR pilotu (`novel/plugin.jar`) yayında kalır, ana yol LNReader.

**Yayın dizini `novel-lnreader/`:**
- `plugins.min.json` (JSON dizi: `id,name,site,lang,version,url,iconUrl`); repo URL'si `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel-lnreader/plugins.min.json`
- Eklentiler: `plugins/lnmakineceviri.js` (1.0.2), `plugins/rezeroturkce.js` (1.0.2), `plugins/webnoveloku.js` (2.5.1), `plugins/sunlightnovels.js` (1.0.0).
- Resmî LNReader indeksinde ilk üç id zaten var (`1.0.1`, `1.0.1`, `2.5.0`); aynı `site+id` Kototoro'da aynı sourceId'ye gider; bu yüzden sürümler resmîlerin üstüne çıkarıldı. `sunlightnovels` resmîde yok.
- Sözleşme: CommonJS `exports.default = new X()`; `popularNovels(page, options)`, `searchNovels(term, page)`, `parseNovel(path)` (`{path,name,cover,author,summary,genres,status,totalPages,chapters:[{name,path}]}`), `parsePage`, `parseChapter(path)` → HTML string. Modüller `require("cheerio")`, `require("@libs/fetch")`.

**Kototoro render standardı (kanıt `.work/novel/gorsel-standart.md`):**
- `NovelHtmlNormalizer.sanitize(raw.html)` `NovelContentLoader.kt:172,347,368,211` içinde **baseUrl'siz** çağrılır; izinli etiketler `p br b strong i em u s sub sup h1-h6 ul ol li blockquote pre code hr span a img`, `a[href]` http/https, `img[src]` http/https/data. `class/style/script/iframe/on*` düşer.
- Sonuç: `parseChapter` HTML'inde tüm `img src` absolute `https?://` veya `data:` olmalı; relative görsel sanitize'da düşer. Reklam/script/style/iframe temizlenmeli; paragraflar `p`/`br` kalmalı.

**Canlı doğrulama (gerçek cheerio 1.0.0-rc.12 + Node v22 + canlı HTTP; `.work/novel/lnreader/dogrulama.md`):**
- LN popular 30 / detay 119 bölüm / HTML 11805 kr / arama 1 — PASS
- RZ popular 10 (boş arklar elendi) / `kisim-4` 147 bölüm / HTML 44246 kr / arama 7 — PASS
- WNO popular 7 / detay 11 bölüm / HTML 17180 kr / arama 1 — PASS
- SUN popular 15 / detay 61 bölüm / HTML 5811 kr / arama 1 — PASS
- Dördünde `img_non_abs=0`, `script/style/iframe/on*` yok. Cihaz/QuickJS testi YOK.

**RZ düzeltmesi:** `popularNovels` bir kez `dizin.json` çeker; `ana-hikaye/` ve `if-hikayeleri/` altında dizinde bölümü olmayan (kendisi hariç) yolları eler; kardeş `path-` önekli EX bölüm kopyalarını eler. `parseNovel` boş bölüm listesinde `.entry-content` varsa kendini tek bölüm döndürür. Popular 19 → 10.

## Cihaz Doğrulaması (2027-01-02, kısmi)

- Kototoro'da LNReader deposu (`novel-lnreader/plugins.min.json`) eklendi; 4 eklenti kuruldu ve 1/1 aktif göründü.
- Re:Zero Türkçe popüler listesi cihazda 10 kayıt (kısım III/IV/V/VI/VII/VIII/X, Rem IF, EX 1, Yan Hikâyeler) gösterdi; "Yan Hikâyeler" bölümü NovelReader'da metin + görsellerle açıldı (`.work/cihaz/cihaz-test.md`, `.work/cihaz/novel-reader-rezero.png`).
- Hattori Manga ve HentaiPlay cihaz testleri ADB bağlantısı kesildiği için yapılamadı.
