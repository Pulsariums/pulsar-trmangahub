# Okuyucu Teknikleri (Kalıcı Not)

Bu dosya, JS/WASM tabanlı manga okuyucularını çözerken kullanılan yöntemleri ve doğrulanmış bulguları toplar. Amaç şifre kırmak değil; sitenin kendi kodunu kendi ortamında çalıştırıp ürettiği URL'leri gözlemlemek.

## 1. Canvas iki parçalı çizim deseni

Bazı okuyucular sayfa görselini tek parça göstermez; aynı görseli iki dikey kırpıma bölüp `drawImage` ile yan yana çizer. Tipik desen:

```js
function drawPart(img, sx, sy, sw, sh, dx, dy, dw, dh, flip) {
  const flipX = (flip & 1) !== 0;
  const flipY = (flip & 2) !== 0;
  ctx.save();
  ctx.translate(dx + (flipX ? dw : 0), dy + (flipY ? dh : 0));
  ctx.scale(flipX ? -1 : 1, flipY ? -1 : 1);
  ctx.drawImage(img, sx, sy, sw, sh, 0, 0, dw, dh);
  ctx.restore();
}
// arr = [w1, w2, flip1, flip2, ?, sx1, sx2]
drawPart(img, arr[5], 0, arr[0], h, 0,    0, arr[0], h, arr[2]);
drawPart(img, arr[6], 0, arr[1], h, arr[0], 0, arr[1], h, arr[3]);
```

Kurallar:
- Kaynak tek URL'dir; iki parça ayrı dosya değildir.
- `dx` ikinci çağrıda `w1`'dir; parçalar yan yana gelir.
- Etkin hedef dikdörtgen: `flipX` varsa `[dx, dx+dw]` aralığı aynalanır; yoksa düz çizilir. `translate` değeri `dx + (flipX ? dw : 0)` olduğu için ham `translate` değerini doğrudan `dx` sanmak hataya yol açar.
- `flip1 === flip2` ve ikisi de X ise sonuç, tam görselin yatay aynasıdır; bölme noktası görünürde önemsizleşir. Flip'ler farklıysa bölme noktası kritiktir.
- Bölme noktası ve flip'ler çoğu zaman sayfa başına sunucudan gelir; sabit 244/592 gibi bir varsayım yapılmaz.

## 2. WASM ticket + XOR akışı (gözlenen desen)

manga-tr.com'da doğrulanan akış:

1. HTML, `window.MTR_BATCH_TICKETS` (7 adet) ve `window.MTR_READER_SID` taşır.
2. Okuyucu JS'i her 3 sayfa için bir ticket seçer: `ticket = TICKETS[floor(index/3)]`.
3. Gömülü WASM'den anahtar alınır: `mtr_sign(ticket, timestamp)`.
4. İkili istek gövdesi: `0x14` + `uint32 LE ts` + `uint32 LE key` + `ticket_len` (1 bayt) + ticket + `sid_len` (1 bayt) + sid; ardından 1. bayttan sonuna kadar `XOR (0x5E + i) & 0xFF`. Uzunluklar `Uint8Array` elemanına yazıldığı için 0-255 aralığındadır; gözlenen ticket 50, sid 26 karakter.
5. `POST /reader/panel/` (`application/octet-stream`, `X-Requested-With: XMLHttpRequest`).
6. Yanıt her baytta `ticket[i % len]` ile XOR'lanır; `count u8`, sonra sayfa başına `index u16 LE`, `tk u32 LE`, `urlLen u16 LE`, `url UTF-8`. Endian `true` (little-endian) olarak doğrulandı; BE ayrıştırma çöp offset üretir.
7. Her `url` doğrudan görsel adresidir; `Image.src` olarak yüklenir.

Not: WASM'i kırmaya gerek yoktur; sitenin kendi JS'i gerçek `WebAssembly.instantiate` ile çalıştırılır ve ürettiği URL gözlenir.

## 2.1 mtr_sign algoritması (FNV-1a)

WASM `mtr_sign(ticketPtr, ticketLen, ts)` çözüldü; algoritma FNV-1a 32-bit'tir:

- Offset basis `0x811C9DC5`, prime `0x01000193`.
- Girdi baytları: `ticket + ":" + decimal(ts) + ":" + "MangaTR_Wasm_Shield_2026!"` (UTF-8).
- Her bayt: `h = ((h XOR b) * 0x01000193) mod 2^32`.
- Dönüş `u32`; Kotlin `UInt` çarpımı doğal olarak mod 2^32'dir.
- `ticket` ASCII hex string'i olarak hash'lenir; hex'e çevrilmez.
- `ts > 0` kullanılır; `ts = 0` WASM'de bellek kalıntısına bağlıdır.

Doğrulama: 37 vektörde WASM çıktısı `37/37`, pure JS `mtr_sign.js` `37/37`.

Kotlin sözde kodu:

```kotlin
private const val FNV_OFFSET = 0x811C9DC5u
private const val FNV_PRIME = 0x01000193u
private const val SHIELD = "MangaTR_Wasm_Shield_2026!"

fun mtrSign(ticket: String, ts: Long): UInt {
    val input = ticket + ":" + ts.toString() + ":" + SHIELD
    var h = FNV_OFFSET
    for (b in input.toByteArray(Charsets.UTF_8)) {
        h = h xor (b.toInt() and 0xFF).toUInt()
        h *= FNV_PRIME
    }
    return h
}
```

Gövde kurulumu:

```kotlin
val ticketBytes = ticket.toByteArray(Charsets.US_ASCII)
val sidBytes = sid.toByteArray(Charsets.US_ASCII)
val body = ByteArray(1 + 4 + 4 + 1 + ticketBytes.size + 1 + sidBytes.size)
body[0] = 0x14
writeUInt32LE(body, 1, ts.toUInt())
writeUInt32LE(body, 5, mtrSign(ticket, ts))
body[9] = ticketBytes.size.toByte()
ticketBytes.copyInto(body, 10)
val o = 10 + ticketBytes.size
body[o] = sidBytes.size.toByte()
sidBytes.copyInto(body, o + 1)
for (i in 1 until body.size) body[i] = (body[i].toInt() xor ((0x5E + i) and 0xFF)).toByte()
```

`writeUInt32LE(b, o, v)`: `b[o]=v.toByte(); b[o+1]=(v shr 8).toByte(); b[o+2]=(v shr 16).toByte(); b[o+3]=(v shr 24).toByte()`.

## 3. Node VM gözlem yöntemi (node-vm)

Amaç: tarayıcı açmadan sitenin reader JS'ini çalıştırmak, `Image.src` ve `drawImage` çağrılarını yakalamak.

Minimum ortam:
- `document.querySelector('.chapter-content[data-chapter]')` → `data-chapter`, `data-read-type`, `data-page` taşıyan sahte eleman.
- `document.querySelectorAll('.reader-page-wrap')` → 21 sahte wrap (`data-page-index`).
- `document.createElement('canvas'|'div')`, `classList`, `style` (`removeProperty` dahil), `appendChild`, `getBoundingClientRect`.
- `Image` sınıfı: `src` setter'ında URL'yi kaydet, `naturalWidth/naturalHeight` ver, `onload`'u `setTimeout(0)` ile çağır.
- Canvas 2D stub: `save/restore/translate/scale/drawImage`; `translate` ve `scale` değerlerini sakla, `drawImage`'da `src + sx/sy/sw/sh + dw/dh + destX/destY + flip` logla.
- `WebAssembly` gerçek Node modülü; `atob`, `TextEncoder`, `fetch`, `URL`, `localStorage`, `requestAnimationFrame`, `jQuery` no-op proxy.
- `fetch` sarmalayıcısı: `User-Agent: Googlebot` + `Referer` ekle; POST gövdesini olduğu gibi geçir.
- `vm.runInContext(js, context)`; 15-20 sn bekle; sonuçları JSON'a yaz.

Kritik tuzaklar:
- Hex sabit dizisini kısa dizeleri atlamadan çıkarmak gerekir; `"[0-9a-f]{8,}"` gibi bir filtre indeksleri kaydırır (ör. `2d`, `tk`, `div` atlanır). Diziyi `JSON.parse` ile alıp UTF-16BE çözmek doğrudur.
- Sahte `naturalWidth/naturalHeight` gerçek görsel boyutuyla aynı olmalıdır; WASM planı `w/h`'ye bağlıdır, yanlış boyut yanlış bölme noktası üretir.
- `Image` gerçekten indirilmemelidir; sadece URL yakalanır. İndirme ayrı `curl` ile yapılır.
- jQuery bekleyen reader JS'lerinde no-op `$`/`jQuery` proxy'si şarttır; aksi halde `jQuery is not defined` ile durur.

Örnek harness: `.work/v3/tamir/mangatr/harness/run_reader.mjs`

## 4. DDoS-Guard / Cloudflare manuel geçiş notları

DDoS-Guard (manga-tr.com'da doğrulandı):
- Normal tarayıcı UA'sı: `403`, `Server: ddos-guard`, `__ddg8_/__ddg9_/__ddg10_/__ddgid_/__ddgmark_` çerezleri ve JS challenge HTML'i.
- Çerez jar'ını tekrar kullanmak yetmez; challenge sayfası kalır.
- Arama motoru bot UA'ları (Googlebot, YandexBot, bingbot) aynı IP'den `200` aldı. Bu, DDoS-Guard'ın bot whitelist'ine dayanan en pratik geçiştir; her sitede garanti değildir.
- Jina reader (`r.jina.ai`) ve Google Translate proxy (`manga--tr-com.translate.goog`) da `403` aldı; sunucu tarafı proxy'ler challenge'ı geçemedi.
- Tarayıcıda challenge geçildikten sonra DevTools → Network → "Copy as cURL" ile çerezler alınabilir; bu, manuel geçişin en güvenilir yoludur.

Cloudflare (görsel sunucusu `image.mngtr.site`):
- Doğrudan görsel URL'leri Googlebot UA + Referer ile `200 image/webp` döndü; görsel host'u challenge uygulamadı.
- Genel yöntem: tarayıcıdan `cf_clearance` + aynı UA kopyalanır; WebView/FlareSolverr ile çerez üretilir. Bu oturumda Cloudflare challenge'ı ayrıca test edilmedi.

Kototoro / Mihon notları (bu oturumda test edilmedi):
- Bu tür uygulamalarda Cloudflare/DDoS-Guard için yaygın yöntem, geçerli tarayıcı çerezini (`cf_clearance`, `__ddg*`) uygulamaya aktarmak ve aynı UA'yı kullanmaktır.
- WebView ile bir kez challenge geçip çerezleri dışa aktarmak, saf HTTP istemcisinden daha güvenilirdir.
- Uygulama içi çözümlerde önce kaynağın kendi `pageListParse`/`imageRequest` akışına bakılmalı; canvas/WASM varsa bu belgedeki VM yöntemi uygulanır.

## 5. manga-tr.com'a özel bulgular

- Engine: özel PHP (`/app/manga/`), Madara/WordPress değil.
- Seri: `https://manga-tr.com/manga-{slug}.html`
- Bölüm: `https://manga-tr.com/id-{chapter_id}-read-{slug}-chapter-{n}.html`
- Sitemap: 10.537 seri, 160.542 bölüm (4 chapter sitemap).
- Okuyucu scriptleri: `/app/manga/api/reader14.php?p=1..5&v=14-bin-1` (p=1 ana reader, p=2/3/4/5 varyantlar; hepsi obfuscated JS).
- Sayfa API'si: `POST https://manga-tr.com/reader/panel/` (yukarıdaki WASM+XOR akışı).
- HTML'de sayfa görseli yok; yalnızca kapak (`image.mngtr.site/kapak/...`) ve 21 `.reader-page-wrap` slotu var.
- Görsel host: `https://image.mngtr.site/(s|m|o|onyukleme)/...`; örnek `/s/v13b~...` URL'leri.
- Doğrulanan: 21/21 sayfa URL'si, hepsi `200 image/webp`; boyutlar 1600x900, 1600x1234, 898x1400, 896x1400.
- Örnek plan (sayfa 2, 898x1400): parça A `sx=274,sw=624` → `dx=0` (flipX+flipY), parça B `sx=0,sw=274` → `dx=624` (flipX). Kullanıcının 836 px / 244-592 gözlemi aynı desenin farklı genişlikteki halidir.
- Tam URL tek dosyadır (ayrı parça URL'si yok) ama karışıktır: sayfa 2'nin ham hâlinde metinler ters/yansıdır; `sx=274,sw=624` + flipX/flipY ve `sx=0,sw=274` + flipX uygulanınca sayfa okunur hâle gelir. Kanıt: `raw2_small.png` (karışık) vs `recon2_small.png` (düzgün, ffmpeg hstack). Bu yüzden extension yalnız URL dönerse sayfa karışık görünür; canvas planı veya sunucu tarafı birleştirme şarttır. `mtr_plan` bu görevde pure Kotlin'e çevrilmedi; planlar şimdilik harness/WASM çıktısından alınmalıdır.
- Durum: sayfa URL'leri çıkarılabiliyor; DDoS-Guard HTML tarafında bot UA ile geçiliyor, okuyucu WASM'i kırılmadan sitenin kendi kodu çalıştırılıyor.

## 6. tiled-v1 kare birleştirme (MangaDenizi)

MangaDenizi Nuxt okuyucusu her sayfayı 10x10 kareye bölüp karıştırır. Karışık görsel tek dosyadır; okuyucu JS'i `drawImage` sırasını değiştirerek düzgün görüntüyü üretir. Sunucu tarafında aynı sonuç, kaynak kareyi hedefe kopyalayarak elde edilir.

Nuxt verisi (`<script id="__NUXT_DATA__">`) `devalue` biçimindedir; sayfa nesnesi gerçek değerleri değil dizi indekslerini taşır:

```json
{"page_number":13,"width":28,"height":28,"image_url":29,"variant_hash":30,"scramble":31},
46595,800,"https://img.mangadenizi.net/reader-images/...webp","84ae...",{"method":32,"grid":33,"seed":34},"tiled-v1",10,4006204392
```

Bu yüzden `"seed":34` doğrudan seed değil, kök dizinin 34. elemanıdır (gerçek değer `4006204392`). `readerSeedDevalue=true` bu indeks çözümünü yapar; indeks çözülemezse seed hiç uygulanmaz.

Algoritma (`/_nuxt/CrIS_oa-.js`):

```js
qt=2463534242; Jt=2654435769; Yt=2246822507;
Zt=(a,b)=>((a^b)>>>0)||qt;
Qt(seed)=>{let t=(seed>>>0)||qt; return ()=>{t=(t^(t<<13))>>>0; t=(t^(t>>>17))>>>0; t=(t^(t<<5))>>>0; return t;}}
shuffle(n,seed)=>{let a=[0..n-1], r=Qt(seed); for(i=n-1;i>0;i--){j=r()%(i+1); swap(a[i],a[j]);} return a;}
segments(total,parts)=>{for i: offset=floor(i*total/parts), length=max(1,floor((i+1)*total/parts)-offset)}
grid=min(grid,w,h); cols=segments(w,grid); rows=segments(h,grid);
d=shuffle(grid, Zt(seed,Yt)); f=shuffle(grid, Zt(seed,Jt));
colOff=prefix(cols,d); rowOff=prefix(rows,f);
for n in 0..grid-1: destY=rows[f[n]].offset; srcY=rowOff[n];
  for m in 0..grid-1: destX=cols[d[m]].offset; srcX=colOff[m];
    drawImage(img, srcX, srcY, cols[d[m]].length, rows[f[n]].length,
              destX, destY, cols[d[m]].length, rows[f[n]].length)
```

Notlar:
- `segments` kalanı tek yere yığmaz; `floor` sınırları kullanır. Örn. 1277/10 → `127,128,128,127,128,128,127,128,128,128`.
- Seed uint32'dir (0..4294967295); Kotlin'de `Long` ile taşınır. `Zt(seed, salt)` sıfırsa `2463534242`'ye düşer.
- Gerçek ızgara `min(readerTileGrid, width, height)`; küçük görsellerde 10'dan küçük olur.

Uygulama:
- `TileScramble` (`v3/engine-core/.../TileScramble.kt`): saf Kotlin permütasyon + `IntArray` piksel kopyalama. Android ve JVM aynı kodu kullanır.
- `GenericHtmlEngine`: `readerSeedPattern` (ilk grup seed), `readerSeedDevalue` (Nuxt indeks çözümü), `readerTileGrid` (varsayılan 10). URL deseni bölüm dışı öneri görsellerini de yakalayabilir; MangaDenizi'nde sonraki bölümün 3 önizlemesi URL listesinin sonuna düşer. Seed sayısı URL'den azsa ilk N URL sayfa kabul edilir (17/17 doğrulandı); seed URL'den fazlaysa eşleştirme yapılmaz.
- `PageRef.headers["X-Pulsar-Tile"] = "<grid>:<seed>"`; `OkHttpImagePipeline` başlığı sunucuya göndermez, indirilen bitmap'i `BitmapFactory` ile çözer (`inMutable` + ARGB_8888), `TileScramble.unscramble` uygular ve PNG döner.
- Canlı doğrulama: `https://mangadenizi.net/read/one-piece/0762` ilk 3 sayfa (800x800 seed=4006204392, 850x1277 seed=1026275713, 1700x1230 seed=595422032) Node referansıyla **bayt bayt aynı** çıktı verdi (RGBA SHA-256 eşleşti). Çıktılar: `.work/v3/tamir/mangadenizi-parts/decoded-*.png`.
- Test: `gradle :engine-core:tileVectorCheck` → 21/21 PASS (permütasyon, segment, piksel dönüşü). Motor uçtan uca: `gradle :engines:generic-html:tiledPagesCheck -PhtmlFile=<page.html>` → 17/17 sayfa doğru `X-Pulsar-Tile` taşıyor. Canlı birleştirme: `gradle :engine-core:tiledLiveRecon -PliveInput=<dir> -PliveOut=<dir>`.

Benzer kaynak taraması (yayındaki `readerJsonPattern`/`pageApiUrl` kullanan 3 kaynak):
- MangaDenizi: aynı desen (`tiled-v1` + `grid=10` + `seed`) — düzeltildi.
- MangaPortalı (`www.mangaportali.com`): `imageUrl` sayfa başına `/api/reader/pages/<id>`; `tiled-v1`, `scramble`, `seed`, `variant_hash` yok. Ek işlem gerekmez.
- Okutoon (`okutoon.net`): API `403 {"code":"app_required"}` döndürüyor; içerik incelenemedi, benzerlik doğrulanamadı.
- Diğer 10 `generic-html` kaynağının ana sayfalarında `tiled-v1` geçmedi (0/12).
