# Hata Kalıpları — V3 teşhis kütüphanesi

Kaynak: `.work/v3/**/evidence.json` (1059 dosya), `.work/v3/qa/matris.csv`,
`.work/v3/livetest-tr-2026-12-31.log`, `v3/docs/TAMIR-AKISI.md`, `v3/docs/QA-MATRIX.md`,
`v3/extension/.../NetworkTransport.kt`, `CfWebViewSolver.kt`, `WebViewTransport.kt`.

## 0. Ham frekans (evidence taraması)

- Senaryo sonuçları: **PASS 3083 · FAIL 431 · ERROR 985 · BLOCKED 443**.
- Hata türü: **BLOCKED_AUTH 443**, **PARSE 402**, **NETWORK_DNS 255**, **CONTRACT 164**,
  **TIMEOUT 69**, **AUTH 44**, **NETWORK 31**, **NETWORK_TLS 20**.
- En sık mesaj imzaları: `engellendi: 403/WAF` (338), `ağ hatası: DNS` (255),
  `parse hatası [list:popular]: popüler seçici boş` (103), `okuyucu fixture yok` (61),
  `liste fixture boş` (57), `oturum gerekli` (42), `başlık seçicisi boş` (40),
  `ağ hatası: TIMEOUT` (37).
- Not: 31.12 canlı TR koşusundaki `NETWORK_DNS` 220 değeri makinenin DNS kesintisidir;
  site hatası değildir (aynı kaynaklar başka gün PASS vermiştir).

## 1. Kalıp tablosu

| ID | İmza (ham) | Aşama | Katman | Anlam | İlk kontrol | Çözüm | Ayırt edici |
|---|---|---|---|---|---|---|---|
| `dns-system-hijack` | `NETWORK_DNS`, `IOException: Unable to resolve host`, DNS yanıtı `195.175.254.2` gibi engel IP'si | tümü (ilk istek) | DNS | Sistem DNS'i engel sayfası IP'sine yönlendiriyor; DoH gerçek IP'yi veriyor | `nslookup <host>` vs `curl -H "accept: application/dns-json" "https://cloudflare-dns.com/dns-query?name=<host>&type=A"` | `Dns.lookup`'ta DoH-öncelik (yalnız `UnknownHostException` yetersiz) | NXDOMAIN değil; engel IP'si 200/HTML döner |
| `dns-nxdomain` | `DNS_YOK`, `NXDOMAIN`, DoH `Status:3` | tümü | DNS | Alan adı yok / ölmüş / taşınmış | Aynı DoH sorgusu + `siyahmelek.my` gibi yönlendirme zinciri | `domainOverrides`/base_url güncelle veya `dead` | 301/302 var mı? Varsa `domain-redirect` |
| `domain-redirect` | 301/302 → farklı host, `url_effective` değişir | tümü | DNS/Domain | Site alan adı değiştirmiş | `curl -sS -L -o /dev/null -w "%{http_code} %{url_effective}" --resolve <host>:443:<ip> https://<host>/` | `base_url`/`domain` yeni host; eskiyi mirror | Siyah Melek: siyahmelek.my → siyahmelek.help (200) |
| `tls-sni-reset` | `ERR_CONNECTION_RESET`, `SSLHandshakeException`, `handshake_failure`, `SEC_E_UNTRUSTED_ROOT` | tümü | TLS-DPI | SNI tabanlı DPI; PC 200, cihaz reset | Aynı URL'yi Chrome'da dene; TLS parçalı istemci | TLS parçalama (`tls_fragment`) / WebView proxy (DpiProxyServer) | HTTP değil TLS seviyesinde düşüyor |
| `cf-managed-challenge` | 403 + `Cf-Mitigated: challenge` + `<title>Just a moment...` | tümü | CF | Cloudflare Managed Challenge | `curl -D -` başlık kontrolü (DoH IP ile) | `webviewTransport`/`CfWebViewSolver`; tarayıcı çerezi uygulamaya taşınmaz (ayrı depo) | Challenge vs hard block: `cf-mitigated` var, çözücü çağrılır |
| `cf-hard-block` | 403 + `Sorry, you have been blocked` / `cf-error-details` / `blocked_why_headline` (cf-mitigated yok) | tümü | WAF | Kalıcı engel; çözücü yardım etmez | Başlık + gövde işaretleri | `engelli`/`blocked`, yayınlama | Challenge işareti yok; çözücü çağrılmaz |
| `cf-test-timeout` | Kototoro testi 20 sn'de fail, uygulamada açılır | list/details | test-limit | CF solver 45 sn, WebView transport 25+9 sn; test 20 sn | logcat `PulsarCfWebView`/`PulsarWebViewTransport` | Test limitini ayrı değerlendir; gerçek kanıt için cihaz | Test fail ≠ uygulamada okunmuyor |
| `ddg-challenge` | `Server: ddos-guard` + `Checking your browser` | tümü | DDoS-Guard | DDoS-Guard JS challenge | Başlık + gövde | `__ddg*` çerez/WebView | CF `<title>Just a moment...`'dan farklı |
| `waf-403` | 403 (CF/DDG işaretsiz), `403/WAF` | tümü | WAF | WAF/başlık eksikliği | Aynı URL tarayıcı UA + Referer ile | Referer/UA; olmazsa engelli | CF header'ı yok |
| `http-404-route` | 404 | list/detail/reader | parser/route | Yanlış URL kalıbı veya seri silinmiş | Doğru listPath/detay yolunu denetle | `listPath`/selector | Site 200 ama yol 404 |
| `http-5xx-origin` | 502/503/522/523/526 | tümü | origin | Origin yok/yanıt yok | 1 kez tekrar + gövde | `dead`/`blocked` veya beklet | 503 + `Retry-After` → rate-limit'e bak |
| `rate-429` | 429, `Retry-After` | list/search | rate-limit | Hız sınırı | Başlık | `request_delay_ms`, seri istek | Tekrar edince geçer |
| `empty-list-selector` | `parse hatası [list:popular]: popüler seçici boş`, `liste fixture boş`, items=0 | list/scroll | parser | Liste seçici/param yanlış veya sayfa JS/CF | HTML gerçekten liste mi? `grep -o ... | wc -l` | Engine param/selector düzelt | HTML 200 + kart 0 ↔ CF sayfası |
| `empty-chapters` | `Bölüm listesi boş`, chapters=0 | chapters | parser | Bölüm listesi statik değil (ajax/JSON) veya seçici yanlış | Detay HTML + `POST {url}ajax/chapters/?t=1` | `chapterSelector`/`chapterAjaxUrl` (`POST` şart olabilir; webtoonscan) | Menü linki seçilirse "şüpheli" (rakamsız URL) |
| `empty-pages-reader` | `Sayfa listesi boş`, `okuyucu fixture yok`, pages=0 | pages | parser | Okuyucu selector/JSON yolu yanlış; kilitli/üyelik | Bölüm HTML `<img>`/JSON/API | `readerSelector`/`pageApi*`/`pageScript*` | `div.lock-card` → `auth` |
| `title-selector-missing` | `başlık seçicisi boş: [div.post-title` | details | parser | Detay başlığı çekilemiyor | Detay HTML `h1/title` | `titleSelector` | Kart başlığı dolu, detay boş |
| `auth-required` | `BLOCKED_AUTH`, `oturum gerekli`, `AuthRequiredException`, login duvarı | details/reader | auth | Üyelik/oturum/kilit | Sayfa metni ("üye olmalısınız", "Chapter Locked Password") | WebView login veya engelli | 403 değil, HTML'de login formu |
| `json-contract` | `CONTRACT`, `parse hatası [json...]` | list/search/details | parser | API şeması beklenenden farklı | JSON yanıt örneği | Parser contract/param güncelle | HTML değil JSON; HTTP 200 |
| `cdn-image-403` | görsel 403/404, `Resim hata: Content-Type: text/html` | images | CDN | Hotlink/Referer veya imza | Görsel URL'yi `-H "Referer: https://<site>/"` ile dene | Referer/`imageRequest`/proxy | HTML gövdesi resim yerine |
| `image-decode` | `image.decode`, bitmap null, `tiled-v1` | images | runtime | Görsel çözülemiyor (bozuk/şifreli) | Görseli indir, ffmpeg/BitmapFactory | Descramble/eğitim | 200 + yanlış içerik |
| `host-context-missing` | `PulsarCfWebView ... host Application alınamadı`, solver `Skipped` | CF akışı | runtime | `ActivityThread` reflection ROM'da engelli / ön plan değil | logcat etiketi | Host içi solver/proxy | 403 + solver logu yok |
| `webview-transport-miss` | `PulsarWebViewTransport` logu, 403 devam | CF akışı | runtime | WebView transport farklı gövde/2xx dönmedi | logcat + başlık | UA/proxy/çerez kontrolü | `webviewTransport` kabul koşulu: 2xx + farklı gövde |
| `cf-ua-mismatch` | 403 + `Cf-Mitigated: challenge`; `network.user_agent` yok, istek Windows Chrome 124 UA ile gidiyor | tümü | CF + UA | `cf`/`cfWebview`/`webviewTransport` kaynaklarında `network.user_agent` yoksa `NetworkProfile.DEFAULT_USER_AGENT` (Windows Chrome 124 desktop) kullanılır; Kototoro CF penceresinin Android WebView UA'sına bağlı `cf_clearance` bu UA ile reddedilir → 403 `Cf-Mitigated: challenge` | Kayıt `network.user_agent` alanı yok mu? `hattoriscans.com`/`okutoon.net` Android Chrome 158 tutar | `network.user_agent` = Android Chrome 158 (SM-A356E) ekle; `webviewLogin` yalnız görünür login gereken kaynağa | CF kaydında UA yok; UA değiştirmeden CF testi yapılmaz |
| `harness-extension-param-parity` | Harness PASS, uygulamada param etkisiz | uygulama | extension | `LiveRunner.normalizedParams` snakeToCamel + alias uygular; extension `EngineRegistry.adaptParams` uygulamıyorsa değer motora ulaşmaz | `LiveRunner.normalizedParams` alias listesini `EngineRegistry.madaraParams`/`adaptParams` ile karşılaştır | `EngineRegistry`'de eşleme (`login_path→http.loginPaths`, `thumbnail_selector→selectors.thumbnail`, `time_zone→dates.zone`); genel snake→camel alias'ı eklendi (2027-01-01) | Harness'ta çalışıyor, uygulamada sessizce etkisiz |
| `dataset-index-coverage` | index'te kayıt yok / index'te fazla kayıt | veri | index | `cf`/`blocked` tr18 kaynakları (`hattorimanga.net`, `outcatscans.net`, `tonizu.top`) dataset'te flavor dolu olsa da index'te yoktur; Kotatsu kaynakları ise index'te olup dataset'te yoktur. Tek başına hata değildir: `source_map` index ile 305 anahtar eşleşir | `publish.state`/`flavors` politikasına bak; `index.rs` ve `DatasetLoader` `publish.state`'i süzmez | Index'e eklemeden önce publish.state/flavor kararı ver; Kotatsu fazlası (`KotatsuVerifiedData`) normaldir | Index 305 (tr 57/tr18 12/global 174/global18 62), dataset 172, source_map 305 |
| `single-page-no-pagination` | `home.scroll` FAIL, site davranışıdır (sayfa 2 yok) | home | site | Tek sayfa / sayfalamasız sitede 2. sayfa yoktur; params ile düzeltilemez, motor/kaynak hatası sayılmaz | Site bölüm/arşiv sayfalaması gerçekten var mı? | Yoksa FAIL'i hata sayma; params denemesi yapılmaz | `home.scroll` FAIL + diğerleri PASS (kanıt: strayfansub, kazescans, mangamac, adonisfansub, seitoon, duckscans, amangaplanet, outcatscans) |
| `cf-image-blocked-placeholder` | Görsel testinde "image is blocked" yer tutucusu | images | CF | CF sağlayıcı challenge/JS engelleri upload edilen görsellerin "image is blocked" yer tutucusu döndürmesi harness görsel testini yanıltabilir | Yanıt gövdesi/Content-Type ve yer tutucu metni | Not: görsel içerik doğrulaması ileride ayrı tur | Harness görsel testi PASS/FAIL kararını bu durumda tek başına verme |

| `filter-ui-bos` | Filtre UI boş: `getFilterList()` boş `FilterList` dönüyor | extension | filtre | Motor/params şeması yok ya da `EngineSource.getFilterList()` boş dönüyor; uygulamada filtre görünmez | `getFilterList()` çıktısı + `EngineSource` şema önbelleği (`filtersFromParams`) | `EngineSource` düzeltmesi (STATIC `runBlocking`, REMOTE ilk aramada önbellek) | Harness PASS olsa bile UI boş |
| `motor-params-okumuyor` | Params `sources.json`'da var, davranış değişmiyor | veri/engine | params | Motor bu anahtarı okumuyor (ör. uzaymanga `filters.*` okumaz) | Motorun okuduğu anahtar listesi + `.work/v3/filtre/faz2-uygulama.md` §2/§5 | Params yazmadan önce motorun okuduğu anahtarları doğrula; desteklemeyen motora YAZMA (afroditscans params'ları bu nedenle silindi) | Motor kaynağında anahtar referansı yok |
| `ayni-site-coklu-tld` | Aynı sitenin çoklu TLD aynaları (manhwa18) index'te kopya satır üretir | dataset | kopya | Aynı içerik, farklı host | Canlı içerik/CDN/redirect karşılaştırması | Primary seç (ör. manhwa18.net), aynaları sil | Aynı içerik + farklı host |
| `video-parser-drift` | Video `pages`/`list` hata: `API_DEGISMIS` / `SELECTOR_KIRIK` / `BROWSER_GEREKLI` / `TIMEOUT_SITE` | video | parser | Upstream parser sabit domain/selector'ı güncel siteyle uyuşmuyor | Canlı ölçüm (curl + audit list/details/pages), `.work/video/tamir-4.md` | Canlı ölçümle sınıflandır: domain güncelle / selector yenile / browser action / timeout | API yanıt kodu (400), selector 0, redirect zinciri |
| `novel-host-manga-only` | Novel kaynağı okunmuyor; Mihon APK manga-only (`MihonMangaSource` `ContentType.MANGA` sabit) | host | novel | Kototoro novel'i parser JAR (`ContentType.NOVEL`, `getChapterContent`) veya LNReader JS eklentisiyle açar | `MihonMangaSource` + Kototoro `core/lnreader` + `core/parser/legado` | Kototoro Remote Sources: LNReader `plugins.min.json` (tercih) veya parser JAR `index.min.json` | Kaynak NOVEL tipi ister, Mihon APK MANGA sabit; Kototoro `source-lnreader` + `source-legado` destekler |
| `gorsel-promo-sayfa` | `reader.images` PASS ama bölümde gerçek manga sayfası yerine promo/credit görseli var | veri/kaynak | görsel | Site bölüm HTML'ine Discord/logo/QR/credit sayfası ekliyor; harness boyut+magic kontrolü geçer | `.work/v3/gorsel/rapor.md` — toonily `/assets/999.png` (43.8 KB, Discord promo), flash-manga QR, mangakimi logo, hotcabaret filigran | Madara `pages.skipUrlPatterns` (toonily `/assets/999.png`, 1.6.944; canlı harness 4/4 gerçek sayfa); diğer kaynaklarda kaynak başına selector/param + vision örnekleme | Görsel gerçek manga sayfası değil, promo/credit sayfası |
| `cf-sahte-cozuldu` | CF çözücü ~0.5 sn'de başarı dönüyor, 403 sürüyor | runtime/CF | `CfWebViewSolver.removeClearance` eski `cf_clearance`'ı silemiyor; ilk 500 ms poll'da `hasClearance` eski çerezi görüp `Solved` diyor; challenge hiç yüklenmiyor | `.work/v3/tamir/cf-cozucu-analiz.md` — WebView 00:40:55.846→00:40:56.393 (0.55 sn), timeout logu yok | Eski çerez değerini sakla, "cookie değişti mi" bekle; silmeyi domain/Secure ile düzelt; sahte başarıyı engelle | WebView 0.5 sn'de kapanıyor + 403 tekrar |
| `cf-ua-kaymasi` | CF manuel tarayıcıda geçiyor ama uygulama isteği 403 | runtime/CF | 13 CF kaydı sabit UA `Chrome/158.0.8127.92`; cihaz WebView 159.0.8154.107 / Chrome 158.0.8127.42; `cf_clearance` UA'ya bağlı; tarayıcı çerezi uzantı UA'sında geçersiz | cihaz `dumpsys package com.google.android.webview` + kayıt `network.user_agent`; `.work/v3/tamir/cf-cozucu-analiz.md` §3 | UA'yı cihaz gerçek WebView default UA'sından al; OkHttp+WebView aynı UA; 13 kaydı tek noktadan güncelle | Tarayıcıda CF geçtikten sonra bile 403 |

## 2. Karar ağacı (ham hata → sınıf)

1. `NETWORK_DNS` / resolve hatası → `dns-system-hijack` (system DNS engel IP) veya `dns-nxdomain` (DoH Status 3) → ayrımı DoH sorgusu yapar.
2. `SSLHandshakeException`/`handshake_failure`/reset → `tls-sni-reset` (PC 200, cihaz reset ise DPI).
3. 301/302 + farklı host → `domain-redirect`.
4. 403/503 + `Cf-Mitigated: challenge` veya `<title>Just a moment...` → `cf-managed-challenge`.
   403 + `cf-error-details`/`Sorry, you have been blocked` + `cf-mitigated` yok → `cf-hard-block`.
5. `Server: ddos-guard` + `Checking your browser` → `ddg-challenge`.
6. 403 başka başlık yok → `waf-403`.
7. 404 → `http-404-route`; 5xx → `http-5xx-origin`; 429 → `rate-429`.
8. HTML 200 + `items=0` → `empty-list-selector` (önce HTML'nin gerçekten liste olduğunu doğrula; CF/JS sayfası olabilir).
9. Detay 200 + `chapters=0` → `empty-chapters` (ajax/JSON/seçici); `pages=0` → `empty-pages-reader` (selector/JSON/kilit).
10. Görsel 200 ama `Content-Type: text/html` veya 403 → `cdn-image-403`; 200 + bozuk → `image-decode`.
11. `oturum gerekli`/login formu → `auth-required`.
12. 20 sn'de fail + CF kaynağı → `cf-test-timeout` (gerçek arıza sayma; cihaz kanıtı al).
13. JSON beklenirken HTML/parse → `json-contract`.
14. Solver logu yok / "host Application alınamadı" → `host-context-missing`.
15. 403 `Cf-Mitigated: challenge` + kayıtta `network.user_agent` yok → `cf-ua-mismatch` (çözüm: Android Chrome 158 UA; UA değiştirmeden CF testi yapılmaz).
16. Harness PASS ama uygulamada param etkisiz → `harness-extension-param-parity` (parity kontrolü).
17. Index'te yok / fazla → `dataset-index-coverage` (tek başına hata değil; publish/flavor politikası).
18. Bölüm sayfası 200 + görsel 200 ama içerik promo/logo/QR/credit → `gorsel-promo-sayfa` (vision/Read ile bak; `toonily /assets/999.png`).
19. CF manuel tarayıcıda geçiyor ama uygulama 403 → `cf-ua-kaymasi`; çözücü 0.5 sn'de dönüyorsa `cf-sahte-cozuldu` (eski cf_clearance silinmiyor).

## 3. Notlar

- Kanıt dosyası olmadan "geçti" yok; `BILINMIYOR` = kanıt yok, FAIL değildir.
- Aynı kaynakta iki katman olabilir (ör. CF → çerez → 404 route); sıra `TAMIR-AKISI §2`:
  PC curl → telefon Chrome → uygulama/harness.
- Test limiti (20 sn) ile gerçek yavaşlık ayrı: `TIMEOUT` mesajı tek başına arıza değildir.
