# Tamir Akışı — katman önce, kod sonra

Bu belge saha derslerinden çıktı. Amaç: aynı belirtiye iki kez yanlış katmanda
saldırmamak. Her tamirde `.work/v3/tamir/<id>/kart.md` bu şablonla açılır.

## 1. Belirti kartı (5 dk)

- Kaynak ve `source_key`.
- Hangi işlem: liste / arama / kapak / detay / bölüm / sayfa / görsel.
- Cihaz + ağ: normal kullanıcı mı, Secure Folder mı, Wi-Fi mı, mobil mi.
- Ham hata metni ve ekran görüntüsü.
- Kototoro otomatik testi ise: hangi adım, kaç saniyede düştü.

“Çalışmıyor” belirti değildir. Hata metni de katman değildir; çoğu zaman yanlış
katmanı gösterir.

## 2. Katman ölçümü (10 dk, en fazla 3 test)

Sıra sabit:

1. **PC curl** — site canlı mı, HTTP kaç, gövde challenge mı?
2. **Telefon Chrome** — aynı URL açılıyor mu? `ERR_CONNECTION_RESET` var mı?
3. **Uygulama/harness** — aynı işlem hangi katmanda düşüyor?

Sonuç tek etiket alır: `DNS / TCP / TLS-DPI / CF / DDoS-Guard / WAF / auth /
parser / CDN / runtime / test-limit`.

## 3. Katman karar tablosu

| Belirti | İlk bakılacak katman |
|---|---|
| PC 200, telefonda `ERR_CONNECTION_RESET` | TLS/SNI DPI; TLS parçalama veya WebView proxy |
| PC 403 `Server: ddos-guard` + `Checking your browser` | DDoS-Guard JS challenge; `__ddg*` çerez/WebView |
| PC 403 `Cf-Mitigated: challenge` + `Just a moment` | Cloudflare challenge; WebView çözücü |
| PC 403 `Sorry, you have been blocked` | WAF hard block; başlık/Referer yoksa ENGEL |
| Liste 200, okuyucu 403 | Uç noktaya özel CF/DDG/auth |
| HTML 200, görsel reset/403 | Görsel CDN: Host/Referer/proxy |
| 200 ama seçici boş | Gerçekten parser; önce gövdenin reader HTML olduğunu doğrula |
| 20 sn timeout | Test limiti veya yavaş site; gerçek süreyi ölç |
| `START_CANCELED -92` | Sideload: Activity ayrı pakette, host açamıyor |

## 4. Tek hipotez, tek düzeltme

- Her turda yalnız bir katman değişir. UA + proxy + seçici aynı anda değişmez.
- Hipotez yazılmadan kod yazılmaz.
- İki hipotez üst üste başarısız olursa durulur; paket/log/ekran kanıtı toplanır.

## 5. Kanıt kapısı

Fix ancak üçü birlikte geçerse yayınlanır:

1. Ham istek/yanıt beklenen kodu veriyor (curl/logcat).
2. Cihazda gerçek uygulama/WebView senaryosu görsel veya byte kanıtı veriyor.
3. Release APK’da imza, sürüm ve ilgili sınıf/veri doğru.

Harness PASS tek başına yayın gerekçesi değildir.

## 6. Sideload gerçeği (Kototoro)

Kototoro sideload’da APK’yı paket olarak kurmaz; sınıfları kendi sürecine yükler.
Bu yüzden:

- Extension içindeki `Activity` **zorunlu yol olamaz**. Ayrı paketteki Activity
  `startActivity` ile açılmaya çalışılırsa `START_CANCELED (-92)` alınır.
- CF/DDoS-Guard/WebView çözümü **host sürecinde** çalışmalı.
- Cloudflare çözücü süresi 45 sn; Okutoon Turnstile’ı 20–30 sn sürebiliyor.
- Mobil UA, WebView ile OkHttp’nin aynı `cf_clearance` çerezini paylaşması için
  zorunlu.
- Görünür login Activity yalnız kurulu paket varsa yedek yoldur.

## 7. Saha dersleri

- **Okutoon:** “403” görünce CF/görsel katmanına dalmak hataydı. Telefonda Chrome
  bile `ERR_CONNECTION_RESET` veriyordu; kök neden SNI/DPI. OkHttp TLS parçalıyordu,
  WebView parçalamıyordu. Çözüm: 127.0.0.1 CONNECT proxy + `ProxyController`.
  Sonra sideload’da Activity açılamadı; çözüm host içi 45 sn solver oldu.
- **Manga-TR:** `MTR_BATCH_TICKETS yok` parser hatası değildi. Bölüm URL’si PC’de
  `Server: ddos-guard` + `Checking your browser` dönüyordu. Regex’e dokunmak yanlış
  katman olurdu.
- **Kototoro testi:** 20 sn timeout, CF kaynakları için kısa. “Test fail” ile
  “uygulamada okunmuyor” aynı şey değil.
- **Sadscans:** anti-debug/decoy sayfa; görsel URL’si hiç görülmedi. Kanıtsız
  “çözüldü” demek yok.
- **Gölge:** Android capture 190 sayfayı gördü, 175/190’a kadar aldı; tamamlanma
  kanıtlanmadan yayın yok.

## 8. Onarım kartı şablonu

```text
# <kaynak> — <tarih>
Belirti:
URL / işlem:
Cihaz / ağ:
PC curl:
Telefon Chrome:
Uygulama / harness:
Katman:
Hipotez:
Değişiklik (tek):
Kanıt (ham satır):
Kalan risk:
Karar: yayın / debug / ENGEL
```

## 9. Hız ve rate-limit

Yavaşlatma kasten yapılır; yavaş yanıt tek başına kaynak hatası değildir.

- Her kaynağın güvenli istek aralığı ölçülür ve kayda `request_delay_ms` olarak yazılır.
- Test sıralı ve gecikmeli koşar; 429/503'te `Retry-After` beklenir, kör retry yapılmaz.
- `timeout`, `429`, `503` ve yavaş CDN ayrı etiketlenir: `SLOW / RATE_LIMITED`.
- Aynı ana makineye paralel istek atılmaz; 10 batch taramasında bile host başına tek akış.
- Ölçüm çıktısında p50/p95 süre ve HTTP kodu tutulur; "FAIL" yalnız tekrarlı denemelerden sonra verilir.
