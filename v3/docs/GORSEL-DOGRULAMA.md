# Gorsel Icerik Dogrulama Plani (GORSEL-DOGRULAMA)

Tarih: 2027-01-01 | Durum: **kuyrukta — kullanici tum ana isler bitince baslanmasini istedi** | Bu turda uygulama YAPILMADI (sadece plan).

## 1. Sorun

Bazi kaynaklar ve resim CDN'leri, gercek manga sayfasi yerine **"image is blocked" / yer tutucu gorsel** dondurebilir. Bu durumda harness gorsel testi yaniltir: sayfa boyutu, `magic` basligi ve HTTP 200 kontrolu gecebilir; oysa indirilen dosya gercek bir manga sayfasi degildir. Kaynak "reader.images PASS" görunse bile icerik sahte olabilir.

## 2. Asamalar (kuyrukta)

### (a) Supheli kaynak listesi
- `reader.images` icin FAIL / IMAGE_CONTENT / CONTENT_TYPE / SITE_DUPLICATE sinifi alan kaynaklar.
- API / CF (Cloudflare) kaynakli gorseller (WAF/challenge sonrasi yer tutucu donduren CDN'ler).
- Son harness siniflandirmasindan cikarilacak: `.work/v3/tamir/son-harness-siniflandirma.md` (ilgili satirlar).

### (b) Gorsel indirme (canli istek siniri ile)
- Her kaynaktan 1-2 sayfa gorseli indir (DoH + `curl`, `--max-time 20`).
- Olcum: dosya boyutu, piksel olcusu (`dim`), ayni-dosya tekrar hash'i, farkli sayfalar arasi benzerlik (perceptual hash).

### (c) Icerik dogrulama (vision / DeepSeek)
- Indirilen gorseller vision / DeepSeek modeline toplu verilir: "gercek manga sayfasi mi, 'blocked' / placeholder mi?" sorusu.
- Toplu cagri butcesi ve ornek sayisi: **her kaynaktan en fazla 2 gorsel**; toplam ornek sayisi (kaynak x 2) ve, toplam cagri tavanini gecmemek icin gorseller cipler halinde toplu gonderilir (harness'a benzer sekilde).
- Cevap "placeholder/blocked" ise kaynak `IMAGE_CONTENT_PLACEHOLDER` sinifina alinir; gercek sayfa ise `IMAGE_CONTENT_OK` olarak kayda gecer.

### (d) Harness'a opsiyonel kontrol ekleme onerisi
- Harness'a opsiyonel `reader.image_content` kontrolu eklenir (varsayilan kapali; acilinca gorsel icerik/hash/benzerlik ve toplu vision dogrulamasi calisir).
- Kontrol yalnizca PASS olan reader.images senaryolarinda icerik sahteligini yakalar; mevcut senaryolar (boyut/magic/HTTP 200) korunur.

### (e) Sonuclari yazma
- Sonuclar: `v3/docs/HATA-KALIPLARI.md` (kalip olarak) ve `.work/v3/gorsel/` altina (ham gorsel + olcum + vision cevabi) yazilir.

## 3. Mevcut bilinen ornekler (varsa)

Kaynak: `.work/v3/tamir/son-harness-siniflandirma.md`

| Sinif | Kaynak(lar) |
|---|---|
| `SITE_DUPLICATE` (mangahot) | `mangahot.org\|en\|manga` — reader.images: FAIL (mangahot) |
| `CONTENT_TYPE` (komiktap) | `komiktap.info\|id\|manga` — reader.images: FAIL (komiktap) |
| `IMAGE_RESET` | `amangaplanet.com.tr\|tr\|manga`, `m1.manhwalist.my.id\|id\|manga`, `komikindo.click\|id\|manga`, `leer.lectovela.com\|all\|manga` |
| `KILITLI_BOLUM` (limit) | `ragnarscans2.com\|tr\|manga` — reader.pages/reader.images: BLOCKED [BLOCKED_AUTH] bolum kilitli |

Not: Bu ornekler siniflandirmanin kesin kaniti henuz yok; (b)-(c) asamalarinda resim indirilip dogrulanacak.

## 4. Durum

- **Durum: kuyrukta** — kullanici tum ana isler bitince baslanmasini istedi.
- Bu dosya yalnizca plandir; bu turda canli `curl`/vision cagrisi YAPILMADI.
- Kuyruk yeri: `docs/HEDEF-2027-01-01.md` §3 "Kapanis durumu" -> Gorresel yaniltma maddesi.
