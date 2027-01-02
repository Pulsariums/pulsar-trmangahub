# Pulsar Manga Hub

Pulsar Manga Hub, Mihon / Kototoro için çok kaynaklı bir manga eklentisi ve eklenti deposudur. Kaynaklar tek tek elle yazılan sınıflar değil, JSON kayıtlarıdır; motor bu kaydı yorumlayarak siteyi okur.

## 1. Nedir, güncel sayılar

v3 yayın hattı dört paket üretir. Güncel sürüm **1.6.951** (versionCode **951**), toplam **274** kaynak:

| Paket | Paket kimliği | Kaynak | NSFW |
|---|---|---:|---|
| Pulsar TR | `eu.kanade.tachiyomi.extension.all.pulsar.tr` | 57 | Hayır |
| Pulsar TR 18+ | `eu.kanade.tachiyomi.extension.all.pulsar.tr18` | 13 | Evet |
| Pulsar Global | `eu.kanade.tachiyomi.extension.all.pulsar.global` | 146 | Hayır |
| Pulsar Global 18+ | `eu.kanade.tachiyomi.extension.all.pulsar.global18` | 58 | Evet |

Bu sayılar `manga/v3/index.min.json` içindeki paket kayıtlarından alınmıştır; doğrusu bu dosyadır.

## 2. Kurulum

Mihon veya Kototoro'da **Ayarlar → Eklentiler → Depolar → Depo ekle** yolunu izleyip aşağıdaki adresi yapıştırın:

```text
https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/manga/v3/index.min.json
```

Depo imza parmak izi:

```text
55468803fc00aa073be9f40599d28644207688a447672934df661c57207b50f6
```

- **916:** AdonisFansub ve NyxManga eklendi; Kairatoon/Manga Denizi/Piescans araması, MangaMAC bölüm seçicisi, Pati roman filtresi ve trmangaoku bölüm listesi düzeltildi. Mangaoku (park) çıkarıldı.
- **917:** Okutoon `(CF)` etiketiyle geri eklendi; manuel CF geçişi sonrası kullanılacak. CF kaynakları düşük öncelikle en sonda listelenir.
- **918:** CF backlog taraması: 149 adaydan 10'u geçerli motor kaydıyla `(CF)` olarak eklendi (Gaiatoon, Hattori Scans, Ragnar Scans, Manga Ruhu, Seitoon, Slept Manga, Webtoon Hattı, Hattori Manga, Mangitto, Luna Scans). 6 CF adayın motor config'i yoktu, eklenmedi.
- **920:** Manga-TR novel filtresi ve DDoS-Guard `__ddg2_` çerez akışı eklendi; gerçek manga serisinde `list=15, chapters=103, pages=22`, ilk görsel 200 doğrulandı. Okutoon'da 919'da silinen `tls_fragment` geri kondu; WebView transport/çerez altyapısı eklendi. APK/index 920, toplam 309 kaynak: TR 41, TR18 12, Global 181, Global18 75.
- **921:** TR kaynakları tek tek tam bölüm okumasıyla denetlendi. MangaMAC bölüm seçicisi, AeroToon flight-JSON sayfaları, trmangaoku mangaajax bölüm listesi, Toontaku `li a` seçicisi, MonoManga CDN öneki ve Pati novel filtresi düzeltildi. Manga-TR iki bölümde 40/40 sayfa HTTP 200 ile doğrulandı; `expectedMime` sabiti kaldırıldı. CF kaynaklarında `cfWebview`/`webviewTransport`, Manga Ruhu'nda `webviewLogin` açıldı. Çalışmayan 5 TR kaydı paket dışına alındı: Okutoon (`app_required`), Seitoon/Slept/Hattori (APK'da motor sınıfı yok), MangaGezgini (Webtoon Hattı'na yönlenen çift kayıt). APK/index 921, toplam 307 kaynak: TR 39, TR18 12, Global 181, Global18 75.
- **921 bilinen açıklar:** MonoManga roman serileri listede görünür ve 0 sayfa verir; Manga Ruhu bölümleri giriş/paywall ister; Ragnar, Gaiatoon ve Webtoon Hattı CF managed challenge arkasında (WebView/çerez gerekir); Manga Denizi tile birleştirme cihazda doğrulanmalı; AeroToon `i.ibb.co` sayfaları ara sıra yavaş/429 dönebilir. Manga-TR CDN'i hızlı ardışık isteklerde 503 verebilir; 2 sn aralıkla 22/22 sayfa 200 alındı.
- **922:** Seitoon API tabanlı yeni motorla geri eklendi (`catalog` + `manifest` + sayfa başına `x-reader-asset-token`); 21/21 sayfa okundu. MonoManga roman kartları `span:containsOwn(novel)` ile listeden çıkarıldı; manga serisinde 16/16 sayfa. Paradox'a 2 sn istek aralığı ve 403/429/503 tekrar politikası eklendi; bölüm 100'de 17/17 sayfa. Tile/decode işçilerinde `Process.setThreadPriority` JVM'de güvenli hale getirildi. CF kaynaklarında görünür WebView login akışı managed challenge'a da bağlandı. Okutoon, Hattori ve Slept hâlâ yayın dışı: uygulama API'si / Turnstile / CF kanıtı tamamlanmadı. APK/index 922, toplam 308 kaynak: TR 40, TR18 12, Global 181, Global18 75.
- **923:** Okutoon `(CF)` yayına alındı; bölüm HTML'indeki `src` + `data-src` + `data-original-src` görselleri okunuyor, `details()` slug'ı `nativeId` olarak taşıyor. Ölçüm: 3 seri × 4 bölüm, 12/12 HTML 200, 24/24 görsel 200. Hattori Scans `(CF)` yayına alındı; sayfa listesi `_scPayload` şifreli bloğundan çözülüyor (SHA-256 + XOR, okio base64, kuyruk baytı kırpma). Ölçüm: bölüm 255'te 23/23, bölüm 254'te 18/18 görsel 200. JVM harness'a `HARNESS_COOKIE`/`HARNESS_UA` eklendi; Gaiatoon ve Webtoon Hattı uçtan uca geçti, Ragnar okuyucuda giriş istiyor, Slept sayfa API'si istek başına Turnstile token'ı istiyor. APK/index 923, toplam 310 kaynak: TR 42, TR18 12, Global 181, Global18 75.
- **924:** Okutoon CDN görselleri Android'de bağlantı sıfırlıyordu; `image_proxy` ile sayfa ve kapak görselleri motorun TLS parçalı istemcisine köprülendi. CDN isteği `Host: cdn.okutoon.net` + `Referer` ile `okutoon.net` SNI üzerinden gidiyor; bu yol curl ile 200/image-webp doğrulandı. APK/index 924, toplam 310 kaynak: TR 42, TR18 12, Global 181, Global18 75.
- **925:** Manga-TR araması açıldı: `/arama.html?view=sayfalama&icerik=<q>&page=<n>`, `div.arama-card`, novel kartı süzgeci ve `page` sayfalaması. Harness `search.query` PASS (24 öğe); sayfa 2 ve 19 ayrıca 200/24 ve 200/7 kart verdi.
- **926:** Arama turu: Kairatoon `/katalog?q=`, Manga Denizi `/manga?q=`, Piescans `/?s=` arama yolları ve seçicileri eklendi; hepsi harness `search.query` PASS. GenericHtml `details()` artık `nativeId` taşıyor (chapters PASS). Harness arama sorgusunu kataloğun ilk başlığından seçiyor; "ab" eşleşmesi olmayan kaynaklar yanlış FAIL vermiyor. Yeni doğrulanmış kaynaklar: Elder Manga, Limon Manga, Tenshi Manga, Eski Mangalar, Webtoonia (TR); Amanga Planet ve Lavinia Fansub (TR18). Toplam 316 kaynak: TR 47, TR18 13, Global 181, Global18 75.
- **927:** Mangitto `TR18` paketine eklendi; Keiyoushi davranışıyla aynı Nuxt API motoru. Uçlar: `/api/manga/populer`, `/api/manga/latest`, `/api/manga/search`, `/api/manga/{slug}`, `/api/manga/{slug}/chapters?order=desc`, `/api/manga/{slug}/{chapter}`; görsel `${cdn}/manga/{slug}/{chapter}/{n}-{fansubId}.webp`. Harness: liste 50, arama 1, bölüm 50, sayfa 30, görsel 4/4 HTTP 200; `TEST=PASS`. Toplam 317 kaynak: TR 47, TR18 14, Global 181, Global18 75.
- **928:** Okutoon okuyucusu Android WebView'da `ERR_CONNECTION_RESET` veriyordu; sebep SNI tabanlı DPI idi (telefonda Chrome bile okutoon.net'i açamıyor). WebView trafiği 127.0.0.1'deki TLS parçalayan CONNECT proxy'sine alındı (`ProxyController` + `DpiProxyServer`), Okutoon'a mobil UA ve görünür CF login eklendi. Cihazda CF Turnstile geçildi ve bölüm sayfası görseliyle açıldı. Liste/arama/kapak/bölüm harness'ı mobil UA ile 5/5 PASS. APK/index 928, toplam 317 kaynak.
- **929:** Kototoro sideload akışında görünür login Activity'si başka kullanıcıdaki pakete bağlı olduğu için açılamıyordu. CF çözücü süresi 22→45 sn'ye çıkarıldı; cihazda off-screen çözücü `solver=true` ile `cf_clearance` aldı. Sideload'da otomatik çözüm öncelikli, Activity yalnız kurulu paket varsa yedek.
- **930:** Kototoro otomatik testindeki 15 hatanın parser/yanlış-pozitif kısmı düzeltildi. AeroToon (reader JSON + harici bölüm satırları), Koreli Scans (yanlış `Locked` seçicisi), Webtoonia (yanlış `AuthRequired`), TRManga (liste/auth duvarı + bölüm seçicisi) ve NyxManga (kart/kapak seçicileri) harness'ta 6/6 PASS. Seitoon araması `q` parametresi ve `nativeId` düzeltildi; görsel 403'ü kaldı. Manga-TR `MTR15_*` token adlarına uyarlandı; bölüm AJAX'ı hâlâ boş. Manga Ruhu gerçek auth olduğu için `blocked_auth`. MonoManga'ya `tls_fragment`, Duck Scans'a `Sec-Fetch-Site: same-origin` eklendi. CF üçlüsünde sorun kaynak değil, Kototoro testinin 20 sn limiti. Ayrıntı: `v3/docs/TAMIR-AKISI.md`.
- **931:** Global kaynak taraması (101 motor kaynağı, 10 paralel batch) sonrası sistemik düzeltmeler. MangaThemesia: `data-postid`/`data-post-id`/`data-series-id` ve slug fallback ile `nativeId`; `data-wpfc-original-src` kapak özniteliği; `.bigbanner[data-bg]` kapak fallback'i; `chapters.sortMixed` desteği. Madara: `chapters.sortMixed` etkinleştirmeleri. Zeistmanga: Blogger `total` küçükse `next` üretilmiyor. Gigaviewer motora bölüm numarası çözümü eklendi ve harness'a kaydedildi. Doğrulanan kaynaklar: fin-manga, flash-manga, go-manga, komiktap, leer.lectovela, manga-neko, s2read, sing-manga, squadxfbs, xn--l3c0azab5a2gta. Kalan global sınıflar: gigaviewer sayfa2/numara katılığı, yavaş CDN timeout'ları, SPA okuyucular, WAF/hotlink.
- **932:** Türkçe arama uçları düzeltildi. Ana sayfa → rastgele seri → bölüm → okuyucu → `deli mühendis` araması akışıyla 60 kaynak tarandı; 26 sıfır-sonuç kaynağı kendi başlığıyla PASS verdi (başlık yokluğu), 7 kaynakta arama gerçekten bozuktu ve düzeltildi: AeroToon (`/api/series?search=`), Manga Denizi (`/api/search?q=`), MangaMac (`/api/search-manga.php?q=`), MonoManga (`/manga?search=`), NyxScans (`api.nyxscans.com/api/posts?searchTerm=`), PatiManga (`/?s=` + `article.ymk-card-view`), TRManga (`/webtoon-listesi?q=`). Harness'a `search.relevance` ve deterministik rastgele seri seçimi eklendi; 7/7 PASS.
- **933:** İkinci arama turu: canlı AJAX/API kullanan 6 kaynak düzeltildi. Manga Portalı (`/api/series?search=`), Toontaku (`/api/search?q=`), Koreli ve Serein (`POST admin-ajax ts_ac_do_search`; GET önbelleği sorguyu yok sayıyordu), Shijie (`index.php?rest_route=/wp/v2/search`, CF `/wp-json` yolunu kesiyor), gafeland (`admin-ajax yomiko_live_search`). "jungle juice" bu altı katalogda yok; uçlar artık alakasız katalog yerine boş dizi döndürüyor. Kendi başlıklarıyla 6/6 search PASS.
- **934:** Tam çift-sorgu araması (60 TR kaynağı, "jungle juice" + kaynağın kendi başlığı) sonrası: alakasız katalog döndüren kaynak kalmadı. MangaThemesia'da arama sonucu boşsa `no cards` hatası yerine boş liste dönüyor; olmayan başlık artık hata değil. Sonuç: 6 gerçek "jungle juice" sonucu, 43 kaynakta arama çalışıyor (başlık yok), 5 CF engelli, 3 boş-sonuç artık hatasız.
- **935:** HattoriManga için yeni `engine:hattorimanga` motoru (liste + 8 bölüm PASS; okuyucu `/giris` istiyor). Manga-TR bölüm AJAX'ı PASS (`Sec-Fetch-Dest: empty` + `__ddg2_`). Görsel hattı: Seitoon `seitoon_reader_id` çerez sepeti, Duck ECDH→HKDF→AES-GCM `DuckReaderCodec`, Yonaber `medium1→medium1xt` hostMap, Manhwalist geçici DNS. CF kaynaklarına mobil UA; Tuhaf `webviewLogin`, Gaiatoon/Webtoon Hattı `webviewLogin` kaldırıldı. TilkiScans test kaydı paket dışı (`flavors=[]`). Sadscans/Gölge yayınlanmadı.
- **936:** Cloudflare `cf_clearance` UA bağlama düzeltildi: çözücü WebView UA'sını döndürüyor, WebView aynı belgede çözülen challenge'ı 200 sayıyor (Webtoon Hattı/Arcura). Arama alaka süzgeci MangaThemesia, GenericHtml, Mangtto ve Manga-TR'ye eklendi; site katalog yedeği döndürünce alakasız kartlar kesiliyor. Toontaku bölüm kilidi (`chapterLockPattern`) ve AeroToon `a.sd-chapter-row` seçicisi. Manga-TR token akışı yerine yeni `ui-sync` PoW/HMAC/AES-GCM sayfa listesi bağlandı; görsel maskesi (`k/m/c`) henüz çözülmüyor. Harness boş arama ve `min_items=0` davranışı düzeltildi.
- **937:** TR triyajı (63 kayıt: 36 CERTIFIED, 9 CF, 8 AUTH, 2 PARSE, 1 RELEVANCE, 6 PARTIAL, 1 DEAD). Ortak `SourcePolicies` çekirdeği: arama alaka süzgeci ve okuyucu kilit tespiti tek yerde; Madara, MangaThemesia, Manga-TR, GenericHtml, Okutoon buna bağlandı. Merlin `imipVault` okuyucusu (15 sayfa), Aesir bölümsüz duyuru süzgeci, Mangaportali `?q=` araması. Duck Scans yayına alındı (TR 48); Outcats/Tonizu `blocked`, MangaGezgini `retired`, Tortugaceviri `unpublishable`, Stray `blocked`. Harness kilitli bölümde `BLOCKED` döndürüyor.
- **938:** Eksik TR taraması (98 upstream): 56 yayında, 2 alias, 32 canlı eksik, 3 CF, 5 ölü. GenericHtml'e veri odaklı `listApiUrl`/`chaptersApiUrl`/`pagesApiUrl` JSON hattı eklendi; Manga Diyarı 3/3, Uzay Manga 4/4 PASS ile yayına alındı (TR 50, toplam 320). Uzay Manga yeni CDN `efsanelerden.men` + Referer. Auth/premium 13 kaynak `blocked`, SPA/özel motor bekleyenler eklenmedi.
- **939:** 7 yeni TR kaynağı (Manga Oku TR, MangaVakti, Toonovel, Mangorion, NabiManga, Okaeri Fansub; ToonAdult TR18) ve Webtoon Hattı generic-html geçişi. 5 ölü kaynak (S2Manga, ReaperTrans, ThaiManga, Inu Manga, Tanuki Manga) ve Kotatsu kopyaları yayından çıkarıldı; global18 kopya temizliği (11 satır). Domain yönlendirmeleri (siyahmelek.help, go-mangax, starzmanga.org, rosyscans.online, slowmanga.net, kumapoi.cc, komikindo.blog, manhwadesu.email, mangafast.to), Amanga Planet/Mangitto/Bymichiby SFW geçişi. GigaViewer sayfalama ve bölüm numarası, MangaThemesia sayfalama/seçici, Madara liste fallback, harness kilitli bölümde seri fallback, MangaHot ve Fleur Blanche generic-html düzeltmeleri. Toplam 307 kaynak: TR 58, TR18 13, Global 174, Global18 62.
- **940:** 69 TR/TR18 kaynağı canlı harness ile tarandı; sayfalama ve seçici düzeltmeleri (kairatoon, Manga Portalı, Toontaku, TRManga, Manga Denizi, AeroToon, PatiManga, Piescans, NyxScans, Tuhaf Scans, Manga-TR frames). GenericHtml string dizi sayfa listesi (KumaPoi, Sekte Doujin) ve chapters.sortMixed desteği; MangaThemesia Yomiko host listesi. Ölü merlinmanga.com (NXDOMAIN) ve mangadiyari.com (park) yayından çıkarıldı. Toplam 305 kaynak: TR 57, TR18 12, Global 174, Global18 62.
- **941:** Hattori Manga ve 6 CF kaynağına Android WebView UA eklendi (cf_clearance UA uyumu); EngineRegistry param eşleme parity düzeltmeleri (Madara `login_path`/`thumbnail_selector`/`time_zone`, genel snake→camel); index'te 19 aynı-paket Kotatsu kopyası ve KotatsuVerifiedData başlıkları temizlendi (Global 174→155); Seitoon index `baseUrl` anahtarı düzeltildi; hafıza dokümanları (HATA-KALIPLARI, YONTEMLER, NOVEL-KOLU) eklendi. Toplam 286 kaynak: TR 57, TR18 12, Global 155, Global18 62.
- **951:** İkinci filtre dalgası: 95 veri patch'i, GenericHtml kök JSON dizi/path sayfalama/özel gruplar, GigaViewer `/oneshot`/`/finished`, Hattori/Okutoon/Seitoon/Mangitto/WebtoonOku filtre şemaları, Madara dinamik tür/tag/`mmt_*` form altyapısı. Yeni kaynak **HentaiTurk** (TR18, `tls_fragment`, harness 8/8 PASS); TR18 13, toplam 274.
- **950:** Hattori liste/yaş kapısı sağlamlaştırması (200 gelen CF/challenge yakalama, login/gate ayrımı, `/manga/?page=` alternatifi, ipucu) ve 12 türlük `genre` filtresi; MangaTr 7 filtre grubu. Ölü/CF 9 kaynak yayından çıkarıldı (BananaScan, LamiManga, Slow Manga, XsanoManga, Manhwa18.net, MangaSwat, EnThunderScans, ThunderScans, Kuro Neko), 3 kaynağa CF bayrağı eklendi, KotatsuVerifiedData temizlendi; Global 146, Global18 58, toplam 273. Harness `audit` komutu eklendi.
- **949:** Hattori Manga yaş kapısı listeye de uygulandı: `/manga`, `/latest-chapters` ve arama yanıtı yaş kapısı dönerse `PUT /api/content-preferences {"confirmAdult":true}` yapılıp istek bir kez yenilenir; kart yok parse hatası giderildi.
- **948:** Filtre/tag/sıralama düzeltmeleri: MangaThemesia filtreli aramada `searchApiUrl`/`searchPath` önceliği ve select keşfi, GenericHtml `filters.*` + `{genre}/{status}/{type}/{sort}` şablonları ve `paginationParam`, Zeistmanga özel seçenekleri; 29 kaynak verisi + 31 Madara tür listesi + 15 Gigaviewer koleksiyon filtresi; Gaiatoon `genre[]` düzeltmesi. 1668Manga (Google aramasına yönlenen ölü site) yayından çıkarıldı; Global 153, toplam 282 kaynak.
- **947:** Hattori CF çerezi düzeltildi: `PulsarCookieJar` tekrar OkHttp'nin tam Set-Cookie yazımını kullanıyor (host-only çerezlere Domain eklenmiyor); CF kaynaklarının UA'sı Kototoro tarayıcısıyla aynı sadeleştirilmiş WebView UA'sına eşitlendi ve çözücü çok değerli eski `cf_clearance` kopyalarını ayırt ediyor. Hattori reklam kapısı için görünür WebView akışı (`webview_gate`) ve `chapterImages` sayfa çözümü eklendi. Arena Scans arşiv filtreleri bağlandı: 168 tür, durum, tür, sıralama, `q` araması ve sayfalama.
- **946:** Hattori yaş kapısı çerez kaydı (Path/Domain/Secure/HttpOnly korunuyor), kapak URL'leri 384w Next görsele indirildi; Siyah Melek tür/sıralama filtreleri (15 tür + 7 sıralama) ve InitManga filtre sayfalama.
- **945:** CF çözücü düzeltmesi: eski `cf_clearance` sahte başarısı engellendi; CF kaynaklarında UA cihazın gerçek WebView default UA'sından alınıyor.
- **944:** Toonily bölüm sayfalarındaki `/assets/999.png` Discord promo görseli `pages.skipUrlPatterns` ile atlanıyor; Madara motoruna sayfa URL atlama parametresi eklendi.
- **943:** HattoriManga motoru Next.js sitesine uyarlandı: /manga kartları, /latest-chapters, /manga?q arama, yaş kapısı PUT /api/content-preferences, /api/manga/{slug}/chapters API, login duvarı; PulsarHttpSource.put eklendi.
- **942:** Filtre altyapısı: EngineSource.getFilterList 62 kaynak için motor şeması üretiyor, toFilterState id/Filter.Sort düzeltildi; GenericHtml/Madara/MangaThemesia/InitManga veri odaklı filtre/sıralama/random params'ları (5 örnek kaynak) ve opsiyonel `search.filters` harness testi. Kopya temizliği: Manhwa18.cc/.com aynaları ve InuManga (parked) index'ten çıkarıldı, KomikIndo.ch → komikindo.to. Toplam 283 kaynak: TR 57, TR18 12, Global 154, Global18 60.
- **CF politikası:** Cloudflare/DDoS-Guard kapılı kaynaklar `Ad (CF)` etiketiyle ve düşük öncelikle listelenir; Kototoro'da WebView/manüel geçiş sonrası kullanılır. `manga-tr.com` Cloudflare değil DDoS-Guard kullanır.

## 3. Nyora stili, veri odaklı model

v3'te kaynak, çalıştırılabilir bir site sınıfı değil bir veri satırıdır. `v3/data/sources.json` içindeki her kayıt şu alanlarla tanımlanır:

- `source_key`: kaynağın kalıcı anahtarı.
- `identity`: kanonik alan adı, alan adı kümesi ve takma adlar.
- `lang`: kaynak dili (`tr`, `all` vb.).
- `flavors`: kaynağın girdiği paketler (`tr`, `tr18`, `global`, `global18`).
- `endpoints`: kaynağın okunacağı uçlar; her uçta `technique`, `base_url`, `params`, `network` ve yetenekler bulunur.
- `technique`: hangi motorun çalışacağı (ör. `engine:initmanga`, `engine:madara`, `engine:generic-html`).
- `params`: motorun siteye özgü ayarları (liste yolu, bölüm seçicisi, sayfa API'si vb.).

Motor kaydı yorumlar; site başına elle sınıf yazılmaz. Yeni bir kaynak eklemek çoğu zaman `sources.json` içine bir veri satırı eklemekten ibarettir. Site mevcut motorların kapsamadığı bir davranış gösteriyorsa `v3/engines/` altına yeni motor eklenir, kayıt yine veri olarak kalır.

## 4. Depo yapısı

```text
v3/
├── engine-core/     # Ortak motor çekirdeği ve ağ katmanı
├── engines/         # Site davranışına göre motorlar
├── extension/       # Mihon eklenti paketi ve flavor'lar
├── data/            # sources.json, engines.json, flavors.json, snapshot'lar
└── schemas/         # Kaynak şeması ve doğrulama sözleşmesi
manga/v3/            # Yayın çıktısı: index.min.json, repo.json, source_map.json, APK'lar
tools/harness/       # Yerel JAR harness (yalnız geliştirme/doğrulama)
signing/             # Yerel imza anahtarı
scripts/             # Pages üreticileri
```

## 5. Eski v2 / JAR yok

- v2 dağıtım hattı kaldırıldı; kökte ve `pulsar-v2/` altında yalnız eski URL'leri v3'e yönlendiren iki JSON dosyası kalır.
- JAR dağıtımı kaldırıldı. Yayın doğrudan APK üzerinden yapılır; JAR yalnız `tools/harness` ile yerel doğrulama için kullanılır.
- Kaynak kayıtları `v3/data/sources.json` şemasına göre tutulur; yayın çıktısı `manga/v3/` altında üretilir.

## 6. Derleme ve doğrulama

```bash
# v3 araçlarını derle
cargo build --release --manifest-path v3/tools/Cargo.toml

# veri setini incele
v3/tools/target/release/pulsar3 inspect

# APK paketleri (Gradle wrapper repoda yok)
gradle --no-daemon -p v3 :extension:assembleTrRelease
gradle --no-daemon -p v3 :extension:assembleTr18Release
gradle --no-daemon -p v3 :extension:assembleGlobalRelease
gradle --no-daemon -p v3 :extension:assembleGlobal18Release

# Pages çıktısı
node scripts/build_pages.mjs
node scripts/build_kaynaklar_page.mjs
```

## 7. Eski URL yönlendirmeleri

Aşağıdaki yollar v3 verisinin kopyasını sunar; eski depo adresleri çalışmaya devam eder:

| Eski yol | İçerik | APK yolu |
|---|---|---|
| `index.min.json` | v3 indeks kopyası | `manga/v3/apk/<dosya>.apk` |
| `repo.json` | v3 repo kopyası | — |
| `pulsar-v2/repo/index.min.json` | v3 indeks kopyası | `../../manga/v3/apk/<dosya>.apk` |
| `pulsar-v2/repo/repo.json` | v3 repo kopyası | — |

## 8. Pages

- Pano: <https://pulsariums.github.io/pulsar-trmangahub/>
- Kaynak tablosu: <https://pulsariums.github.io/pulsar-trmangahub/kaynaklar.html>
- Ham indeks: `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/manga/v3/index.min.json`
- Ham repo: `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/manga/v3/repo.json`
