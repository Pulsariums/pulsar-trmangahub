# Pulsar Motor Mimarisi — tek çekirdek, çok strateji

Bu belge, kaynak başına ayrı motor yazmayı bırakıp tüm kaynakları tek bir çalışma hattına bağlamak için hedef mimariyi tanımlar. Amaç tek bir dev sınıf değil; **tek çekirdek + değiştirilebilir stratejiler**dir. Böylece bir düzeltme (DPI, CF, arama süzgeci, kilit tespiti) tüm kaynaklara yayılır, ama bir kaynağın parser hatası diğerlerini düşürmez.

## 1. İlkeler

1. **Ağ, ayrıştırmadan ayrıdır.** DPI/CF/çerez/UA işleri parser koduna girmez.
2. **Her davranış bir yetenektir.** Liste, arama, bölüm, sayfa, görsel, filtre ayrı arayüzlerdir; strateji yalnız desteklediğini bildirir.
3. **Veri kaydı politikayı taşır.** Hangi hostta hangi DPI zinciri, hangi UA, hangi hız sınırı — `sources.json` içinde.
4. **Geri dönüş zinciri zorunludur.** `direct → tls_frag → http1 → doh → webview → proxy` sırayla denenir; hangisi çalıştıysa host için önbelleğe alınır.
5. **Hata izolasyonu.** Strateji hatası yalnız o kaynağı düşürür; çekirdek sağlığı bozulmaz.
6. **Kanıtsız durum yok.** Her transport/parser denemesi ölçüm ve hata sınıfı üretir.
7. **Sistem ayarlarına dokunulmaz.** Uygulama içi DPI katmanı, Windows TTL/GoodbyeDPI ayarlarını değiştirmez.

## 2. Katmanlar

```text
EngineRegistry
  └─ SourceRuntime                 (tek çalışma hattı)
       ├─ NetworkFabric            (DPI, TLS, DNS, proxy, WebView)
       ├─ SessionFabric            (çerez, UA, CF, login, rate limit)
       ├─ ParserFabric             (liste/arama/detay/bölüm/sayfa)
       ├─ PolicyFabric             (alaka, kilit, tekrar, sayfalama)
       ├─ ImageFabric              (header, hostMap, proxy, DRM/maske)
       └─ EvidenceSink             (health, süre, hata, kanıt)
```

### 2.1 NetworkFabric — DPI dahil

Tek sorumluluk: isteği hangi taşımayla atacağını seçmek.

- **Taşıyıcılar:** `Direct`, `TlsFragment`, `Http1`, `Doh`, `WebView`, `Proxy`.
- **DNS:** sistem DNS → DoH yedeği (`cloudflare`, `google`), host başına DNS pin/önbellek.
- **TLS:** ClientHello parçalama (SNI dilimi), ALPN (`http/1.1` zorlama), TLS sürüm aralığı, sertifika doğrulama.
- **Proxy:** yalnız hedef host listesi için `127.0.0.1` CONNECT proxy; açık proxy yok, bind localhost.
- **WebView:** JS challenge, cookie gerektiren akışlar ve DPI’ın çözemediği RST’ler için son taşıyıcı.
- **Zincir:** her host için sıralı deneme; RST/timeout/403 sonrası bir sonraki taşıyıcı.
- **Önbellek:** başarılı taşıyıcı host bazında TTL ile saklanır; periyodik sağlık yoklaması yeniler.
- **Hız sınırı:** host başına RPM/burst; 429/503’te üstel geri çekilme.
- **Gözlem:** taşıyıcı, gecikme, HTTP kodu, RST sayısı, CF başlığı kaydedilir.

DPI profili örneği:

```json
{
  "network": {
    "dpi": {
      "chain": ["direct", "tls_frag", "http1", "doh", "webview"],
      "fragment": { "sniSplit": true, "splitAt": "sni" },
      "alpn": ["http/1.1"],
      "doh": ["https://cloudflare-dns.com/dns-query"],
      "proxyHosts": ["okutoon.net"],
      "timeoutMs": 45000,
      "retry": { "rst": 1, "timeout": 1, "http403": 1 }
    }
  }
}
```

### 2.2 SessionFabric

- Çerez sepeti: OkHttp `CookieJar` + WebView `CookieManager` köprüsü.
- `cf_clearance` UA’ya bağlıdır: çözücü WebView’a uyguladığı UA’yı döndürür; istek aynı UA ile tekrarlanır.
- `webviewLogin` yalnız gerçek hesap girişi için; CF çözümü ile karıştırılmaz.
- Rate limit ve cooldown host bazında; 403/429/503 ayrı sayılır.
- CF hard-block ile managed challenge ayrımı korunur.

### 2.3 ParserFabric

Stratejiler yalnız ayrıştırma yapar:

- `list(kind, page)`
- `search(query, page)`
- `details(ref)`
- `chapters(ref, page)`
- `pages(chapter)`

Her strateji `capabilities` bildirir; çekirdek desteklenmeyeni çağırmaz. Site ailesi başına tek strateji: `madara`, `mangathemesia`, `generic-html`, `mangatr`, `okutoon`, `zeistmanga`, `initmanga`, `uzaymanga`, `duckscans`, `webtoonoku`, `mangitto`, `hattorimanga`.

### 2.4 PolicyFabric — ortak düzeltmeler burada

- **Arama alaka süzgeci:** sorgu tokenları (>=3 harf, Türkçe katlama) başlıkta yoksa kartı at; hiçbiri yoksa boş liste. Tüm stratejilere otomatik uygulanır.
- **Kilit/üyelik duvarı:** bölüm listesinde işaret yoksa okuyucu kapsayıcısında `Premium Chapter`, `message-login`, `members-access-error`, `login-required`, `Kilitli Bölüm` ara; sayfa görseli yoksa `Locked` üret.
- **Kilitli bölüm atlama:** en yeni bölüm kilitliyse bir önceki ücretsiz bölüme düş; hepsi kilitliyse `Locked`.
- **Tekrar/tekilleştirme:** URL ve başlık normalize; aynı seriyi iki kez göstermeme.
- **Sayfalama:** strateji `next` üretmiyorsa çekirdek `page` parametresini yönetir.
- **Numarasız tek bölüm:** “One-shot”/“DUYURU” gibi kayıtlar geçerli; sayı zorunlu değil.

### 2.5 ImageFabric

- Referer/hostMap/UA başlıkları tek yerden.
- Görsel proxy yalnız gerekli hostlarda.
- Çözücüler: Duck ECDH→HKDF→AES-GCM, Manga-TR `k/m/c` maske hattı, TileScramble.
- Görsel indirme paralel, geri baskılı; başarısız sayfa sayısı raporlanır.

## 3. Veri kaydı

Kaynak kaydı ağ politikasını taşır; strateji yalnız parse alanlarını okur.

```json
{
  "source_key": "example.com|tr|manga",
  "technique": "strategy:madara",
  "network": {
    "ua": "mobile-chrome",
    "dpi": { "chain": ["direct", "tls_frag", "http1"], "proxyHosts": [] },
    "cf": "solver",
    "rate": { "rpm": 60, "burst": 4 }
  },
  "params": { "listPath": "/manga", "searchPath": "/?s={query}" }
}
```

`technique` adları geriye dönük uyum için `engine:madara` alias’ıyla da kabul edilir.

## 4. Çalışma akışı

```text
search(query):
  NetworkFabric.request(url)
    → SessionFabric (cookie/UA/CF/rate)
    → ParserFabric.search(doc/json)
    → PolicyFabric.relevance(items, query)
    → EvidenceSink
```

`NetworkFabric` 403/503/RST aldığında zincirdeki sonraki taşıyıcıya geçer; CF challenge ise `SessionFabric` çözücüyü çalıştırır; login duvarı ise `webviewLogin` yalnız kaynak izinliyse açılır.

## 5. Geçiş planı

1. **Politika çıkarımı:** `SearchRelevance`, `ReaderLockDetector`, `CfRetry` `engine-core`’a taşınır; mevcut motorlar bunları çağırır. Veri değişmez.
2. **NetworkFabric:** DPI zinciri, DNS/DoH, proxy ve WebView taşımaları tek arayüzde toplanır; `NetworkTransport`/`WebViewTransport`/`DpiProxyServer` bu arayüzün altına girer.
3. **UnifiedEngine facade:** `technique` ne olursa olsun `SourceRuntime`’a girer; strateji seçimi registry’den yapılır. Eski motor adları alias kalır.
4. **Strateji taşıma:** aile parser’ları tek tek `ParserFabric` stratejisine alınır; her adımda TR harness matrisi koşulur.
5. **Global:** aynı çekirdek, global stratejilerle genişletilir.

Her adımda geri dönüş: eski motor modülü ve eski `technique` yolu bir sürüm boyunca korunur.

## 6. Test matrisi

- **Transport:** direct/tls_frag/http1/doh/webview/proxy; RST, timeout, 403, 503 enjeksiyonu.
- **Parser:** liste, arama (pozitif + negatif), detay, bölüm, sayfa, görsel.
- **Politika:** alaka süzgeci, kilit tespiti, kilitli bölüm atlama, tekrar.
- **Regresyon:** TR 60+ kaynak smoke; global örneklem.
- **Kanıt:** her senaryo `evidence.json`; “geçti” lafı kanıt sayılmaz.

## 7. Riskler ve sınırlar

- Tek çekirdek tüm kaynakları etkiler; bu yüzden strateji izolasyonu ve kademeli geçiş zorunlu.
- DPI her engeli çözmez; SNI/IP tabanlı engellerde WebView/proxy son çare.
- CF/üyelik duvarları sıfır temassız çözülmez; manuel geçiş belgelenir.
- Site başına şifreleme (Manga-TR, Duck) strateji/çözücü olarak kalır; çekirdeğe gömülmez.
- Sistem TTL/GoodbyeDPI ayarları uygulama tarafından değiştirilmez.
