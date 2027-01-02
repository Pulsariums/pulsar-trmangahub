# manga/v3

V3 yayın hattı. Son yayın: **1.6.951** (versionCode **951**).

| paket | flavor | kaynak |
|---|---|---:|
| `eu.kanade.tachiyomi.extension.all.pulsar.tr` | TR | 57 |
| `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | TR 18+ | 13 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global` | Global | 146 |
| `eu.kanade.tachiyomi.extension.all.pulsar.global18` | Global 18+ | 58 |

- Toplam **274** kaynak. APK'lar `manga/v3/apk/` altında; index ve source_map 274 kayıtla eşleşir.
- 951: 95 filtre veri patch'i; GenericHtml kök dizi/path sayfalama/özel gruplar, GigaViewer `/oneshot`/`/finished`, Hattori/Okutoon/Seitoon/Mangitto/WebtoonOku filtreleri, Madara dinamik tür/tag/form altyapısı; HentaiTurk (TR18, harness 8/8 PASS).
- 923: Okutoon (CF) HTML görselleriyle (3 seri × 4 bölüm, 24/24 görsel), Hattori Scans (CF) `_scPayload` çözümüyle (23/23 + 18/18 görsel), harness cookie/UA desteği.
- 924: Okutoon CDN görselleri için `image_proxy`; sayfa/kapak görselleri motorun TLS parçalı istemcisinden geçiyor.
- 925: Manga-TR araması (`/arama.html?view=sayfalama`) ve `page` sayfalaması; harness `search.query` PASS.
- 926: Kairatoon/Manga Denizi/Piescans arama yolları, GenericHtml `nativeId`, uyarlanabilir arama probe'u; 5 yeni TR + 2 yeni TR18 kaynak.
- 927: Mangitto `TR18` paketine eklendi; Nuxt API motoru (populer/latest/search/detail/chapters/pages), bölüm sırası `order=desc`. Harness liste 50, arama 1, bölüm 50, sayfa 30, görsel 4/4 HTTP 200; `TEST=PASS`. Toplam 317 kaynak: TR 47, TR18 14, Global 181, Global18 75.
- 928: Okutoon okuyucusu için WebView TLS parçalama proxy'si (`DpiProxyServer` + `ProxyController`) ve görünür CF login; mobil UA. Cihazda Turnstile geçildi, bölüm görseli açıldı. Harness liste/arama/kapak/bölüm 5/5 PASS.
- 929: Sideload'da görünür login Activity'si açılamadığı için CF çözücü süresi 45 sn'ye çıkarıldı; cihazda off-screen çözücü `solver=true` ile clearance aldı.
- 930: AeroToon, Koreli Scans, Webtoonia, TRManga ve NyxManga parser düzeltmeleri 6/6 PASS. Seitoon araması/nativeId düzeltildi (görsel 403 kaldı), Manga-TR `MTR15_*` tokenlarına uyarlandı (bölüm AJAX'ı boş), Manga Ruhu `blocked_auth`, MonoManga `tls_fragment`, Duck Scans `Sec-Fetch-Site`.
- 931: 101 global motor kaynağı tarandı; MangaThemesia nativeId/kapak/sıralama, Madara sıralama, Zeistmanga Blogger sayfalama ve Gigaviewer bölüm numarası düzeltmeleri. 10 kaynak harness'ta doğrulandı; kalanlar CDN/timeout/SPA/WAF sınıflarında.
- 932: Türkçe arama uçları: AeroToon, Manga Denizi, MangaMac, MonoManga, NyxScans, PatiManga, TRManga. Ana sayfa → rastgele seri → bölüm → okuyucu → arama akışı; 7/7 search PASS. Harness'a relevance kontrolü ve rastgele seri seçimi eklendi.
- 933: Canlı AJAX/API araması olan 6 kaynak: Manga Portalı, Toontaku, Koreli, Serein, Shijie, gafeland. POST `ts_ac_do_search`, `rest_route=/wp/v2/search`, `yomiko_live_search`, `/api/search` uçları; 6/6 search PASS.
- 934: 60 TR kaynağı çift sorguyla tarandı; alakasız katalog döndüren kaynak kalmadı. MangaThemesia boş aramada `no cards` yerine boş liste döndürüyor.
- 935: HattoriManga motoru, Manga-TR bölüm AJAX'ı, Seitoon çerez sepeti, Duck DRM çözücüsü, Yonaber hostMap, Manhwalist DNS; CF mobil UA ve Tuhaf login bayrağı.
- 936: CF `cf_clearance` UA/WebView düzeltmesi; MangaThemesia/GenericHtml/Mangtto/Manga-TR arama alaka süzgeci; Toontaku bölüm kilidi; AeroToon bölüm seçicisi; Manga-TR `ui-sync` sayfa listesi ve harness boş-arama düzeltmesi.
- 937: TR triyajı ve ortak `SourcePolicies` çekirdeği; Madara/MangaThemesia/Manga-TR/GenericHtml/Okutoon tek arama-kilit politikasına bağlandı. Merlin imip okuyucusu, Aesir duyuru süzgeci, Mangaportali `?q=`. Duck Scans yayına alındı (TR 48); Outcats/Tonizu blocked, MangaGezgini retired, Tortugaceviri unpublishable, Stray blocked.
- 938: Eksik TR taraması ve GenericHtml JSON API hattı (`listApiUrl/chaptersApiUrl/pagesApiUrl`). Manga Diyarı 3/3, Uzay Manga 4/4 PASS; TR 50, toplam 320. Auth/premium 13 kaynak blocked; SPA/özel motor bekleyenler eklenmedi.
- 939: 7 yeni TR kaynağı (6 normal + ToonAdult TR18) ve Webtoon Hattı generic-html; 5 ölü kaynak ve Kotatsu kopyaları çıkarıldı, global18 kopya temizliği (11 satır). Domain yönlendirmeleri, SFW geçişleri, GigaViewer/MangaThemesia/Madara düzeltmeleri, harness seri fallback, MangaHot/Fleur Blanche generic-html. Toplam 307: TR 58, TR18 13, Global 174, Global18 62.
- 940: 69 TR/TR18 kaynağı canlı harness taraması; sayfalama/seçici düzeltmeleri (kairatoon, Manga Portalı, Toontaku, TRManga, Manga Denizi, AeroToon, PatiManga, Piescans, NyxScans, Tuhaf Scans, Manga-TR frames), GenericHtml string dizi + chapters.sortMixed, MangaThemesia Yomiko host. Ölü merlinmanga.com (NXDOMAIN) ve mangadiyari.com (park) çıkarıldı. Toplam 305: TR 57, TR18 12, Global 174, Global18 62.
- 941: Hattori Manga + 6 CF kaynağına Android WebView UA; EngineRegistry param parity; 19 aynı-paket Kotatsu kopyası ve KotatsuVerifiedData temizliği (Global 155); Seitoon baseUrl anahtarı; hafıza dokümanları. Toplam 286: TR 57, TR18 12, Global 155, Global18 62.
- 950: Hattori liste/yaş kapısı sağlamlaştırması + 12 türlük `genre` filtresi; MangaTr 7 filtre grubu; 9 ölü/CF kaynak çıkarıldı, 3 kaynağa CF bayrağı; harness `audit`.
- 949: Hattori yaş kapısı liste/arama/güncel yanıtlarında da işleniyor; `PUT /api/content-preferences {"confirmAdult":true}` + tekrar deneme.
- 948: MangaThemesia/GenericHtml/Zeistmanga/InitManga filtre düzeltmeleri; 31 Madara tür listesi, 15 Gigaviewer koleksiyon filtresi, Gaiatoon `genre[]`; 1668Manga (Google'a yönlenen ölü site) yayından çıkarıldı.
- 947: Hattori CF çerezi (host-only Domain kaldırıldı, OkHttp tam Set-Cookie, Kototoro uyumlu sanitize UA, çok değerli cf_clearance); Hattori reklam kapısı WebView akışı + `chapterImages`; Arena Scans arşiv filtreleri (168 tür, durum, tür, sıralama, `q`, sayfalama).
- 946: Hattori yaş kapısı çerez kaydı + 384w kapak; Siyah Melek tür/sıralama filtreleri, InitManga filtre sayfalama.
- 945: CF çözücü eski çerez sahte başarısı düzeltildi; CF kaynakları gerçek WebView default UA kullanıyor.
- 944: Madara pages.skipUrlPatterns; Toonily 999.png promo filtresi.
- 943: HattoriManga Next.js motoru (yaş kapısı PUT, bölüm API, login duvarı); PulsarHttpSource.put.
- 942: Filtre Faz 1/2: EngineSource getFilterList/toFilterState, GenericHtml/Madara/MangaThemesia/InitManga filtre/sıralama/random params, search.filters harness; Manhwa18.cc/.com ve InuManga çıkarıldı, KomikIndo.ch → komikindo.to. Toplam 283: TR 57, TR18 12, Global 154, Global18 60.
- 923 bilinen açıklar: Ragnar okuyucuda giriş istiyor; Slept sayfa API'si istek başına Turnstile token'ı istiyor; Manga Ruhu giriş/paywall; Manga Denizi tile cihaz doğrulaması; MonoManga romanları listede yok.
- Kotatsu katmanı açık: 160 kaynak; veri seti 154 kayıtla birleşir.
- `manga-tr.com` Cloudflare değil DDoS-Guard kullanır; `(CF)` etiketi taşımaz.
- İmza anahtarı değişmedi; `repo.json > meta.signingKeyFingerprint` geçerlidir.
- Eski yollar (`pulsar-v2/repo/`, kök `index.min.json`, `repo.json`) bu dizinden etkilenmez.
