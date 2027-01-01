# V3 Yöntemler — İş → Araç → Kanıt Kapısı

Bu belge, gelecek güncellemelerde hangi işin hangi araç ve komutla yapılacağını, hangi kanıtın
bitiş sayılacağını anlatır. Kuram ve eşik ayrıntısı için mevcut belgelere bakılır:

- Katman sırası ve saha dersleri: `v3/docs/TAMIR-AKISI.md`
- Bağımsız doğrulama, eşikler ve reddetme kodları: `v3/docs/QA-MATRIX.md`
- Anahtarlar, alias grafiği ve override kuralları: `v3/docs/DATASET-MODEL.md` §2, §6
- CLI yüzeyi ve exit kodları: `v3/docs/PULSAR3-CONTRACT.md`
- Harness komutları, kanıt şeması ve seviyeler: `v3/docs/HARNESS-JVM.md`
- Hata imzaları ve katman ayrımı: `v3/docs/HATA-KALIPLARI.md`

Ortak kurallar: yazan ajan ile doğrulayan ajan farklı olur (`QA-MATRIX.md` R-18). Kanıt,
ham stdout/stderr dosyası, HTTP başlığı/gövdesi veya dosya içeriğidir; "çalıştı" cümlesi
kanıt sayılmaz. Görülmeyen değer için `BILINMIYOR` veya `BULUNAMADI` yazılır. Python betik
dosyası oluşturulmaz; inline `python -I -c` kullanılır. Commit, push ve deploy yapılmaz.

---

## 1. Arama ile eksik kaynak bulma

**Amaç.** Yeni veya eksik TR manga kaynak adaylarını Jina + Yahoo aramasıyla bulmak, mevcut
yayın hostlarından ayırmak ve adayı DoH + `curl --resolve` + dil kontrolüyle doğrulamak.

**Girdi.** Aranacak ifade listesi (ör. `"manga oku"`, `"webtoon oku"`, `site:.com.tr manga`),
mevcut yayın indeksleri (`index.min.json`, varsa `pulsar-v2/repo/index.min.json`,
`manga/v3/index.min.json`) ve sabit Chrome UA. İndekste hem `baseUrl` hem `base_url` alanı
okunur (`TOPLU-2027-01-01.md` §3: `seitoon.com.tr` kaydı `base_url` kullanıyor).

**Komut (birebir).**

```bash
mkdir -p .work/v3/eksik/a2

# 1) Jina + Yahoo ham sonucu; her sorgudan sonra 8 sn bekle.
Q='site:.com.tr "manga oku"'
curl -sS -G 'https://r.jina.ai/http://search.yahoo.com/search' \
  --data-urlencode "p=$Q" \
  -o .work/v3/eksik/a2/tr-manga-1.txt
sleep 8

# 2) HTTP 429 olursa 40 sn bekle, aynı sorguyu yalnız 1 kez tekrarla.
CODE=$(curl -sS -G -w '%{http_code}' -o .work/v3/eksik/a2/tr-manga-2.txt \
  'https://r.jina.ai/http://search.yahoo.com/search' \
  --data-urlencode "p=$Q")
if [ "$CODE" = "429" ]; then
  sleep 40
  curl -sS -G 'https://r.jina.ai/http://search.yahoo.com/search' \
    --data-urlencode "p=$Q" \
    -o .work/v3/eksik/a2/tr-manga-2.txt
fi
sleep 8
```

```bash
# 3) Mevcut host listesini iki alan adıyla birlikte çıkar.
python -I -c "
import json, pathlib
files = ['index.min.json', 'pulsar-v2/repo/index.min.json', 'manga/v3/index.min.json']
out = set()
for f in files:
    p = pathlib.Path(f)
    if not p.exists():
        continue
    d = json.loads(p.read_text(encoding='utf-8'))
    rows = d if isinstance(d, list) else next((v for v in d.values() if isinstance(v, list)), [])
    for r in rows:
        if not isinstance(r, dict):
            continue
        u = r.get('baseUrl') or r.get('base_url') or ''
        h = u.split('://')[-1].split('/')[0].lower()
        if h.startswith('www.'):
            h = h[4:]
        if h:
            out.add(h)
pathlib.Path('.work/v3/eksik/a2/mevcut-host.txt').write_text(
    '\n'.join(sorted(out)) + '\n', encoding='utf-8')
"

# 4) Ham sonuçlardan host çıkar, mevcutlardan düşenleri bas.
python -I -c "
import pathlib, re
hosts = set()
for p in pathlib.Path('.work/v3/eksik/a2').glob('*.txt'):
    text = p.read_text(encoding='utf-8', errors='ignore')
    hosts |= {re.sub(r'^www\.', '', h.lower())
              for h in re.findall(r'https?://([A-Za-z0-9.-]+)', text)}
existing = set(pathlib.Path('.work/v3/eksik/a2/mevcut-host.txt')
               .read_text(encoding='utf-8').split())
print('\n'.join(sorted(hosts - existing)))
"
```

```bash
# 5) Aday için DoH A kaydı (1.1.1.1'e --resolve ile bağlan).
HOST='aday-site.com'
IP=$(curl -sS --resolve cloudflare-dns.com:443:1.1.1.1 \
  -H 'accept: application/dns-json' \
  "https://cloudflare-dns.com/dns-query?name=$HOST&type=A" \
  | python -I -c "import sys,json; d=json.load(sys.stdin); print(next((a['data'] for a in d.get('Answer',[]) if a.get('type')==1), ''))")

# 6) HTTP doğrulama; yönlendirmelerde hedefi de DoH ile çözer.
UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query \
  --resolve "$HOST:443:$IP" \
  -D ".work/v3/eksik/a2/$HOST.hdr" \
  -o ".work/v3/eksik/a2/$HOST.html" \
  -w '%{http_code} %{content_type} %{url_effective}\n' \
  "https://$HOST/"

# 7) Dil ve başlık kanıtı.
grep -oiE "<html[^>]*lang=[\"']tr[\"']" ".work/v3/eksik/a2/$HOST.html" | head -1
grep -oiE '<title>[^<]*' ".work/v3/eksik/a2/$HOST.html" | head -1
```

**Çıktı yolu.** Ham sonuçlar `.work/v3/eksik/a2/<sorgu>-<n>.txt`; aday cevapları
`.work/v3/eksik/a2/<host>.hdr` ve `.work/v3/eksik/a2/<host>.html`; mevcut host listesi
`.work/v3/eksik/a2/mevcut-host.txt`; aday özet tablosu `.work/v3/eksik/a2/ozet.md` (bu
prosedürde oluşturulur).

**Kanıt/bitiş kapısı.** Aday, mevcut host listesinde bulunmuyor; DoH `Status: 0` ve A kaydı
var; `curl` HTTP 200/301/302 döndürüyor; `grep` çıktısı `<html ... lang="tr">` satırını
gösteriyor. Bu dört koşul yoksa aday "doğrulanmış" sayılmaz. 403 + CF challenge, 403 + DDG
veya dead sonuçlar aday olarak kaydedilir, doğrulanmış sayılmaz.

**Tuzaklar.** Aynı hosta paralel istek atılmaz (`TAMIR-AKISI.md` §9). 429'da yalnız 1 kez
40 sn beklenir. İndekste `baseUrl` yanında `base_url` alanı da görülür; yalnız camelCase
okumak mevcut kaynağı aday sanmaya yol açar. Ham sonuçtaki arama motoru, CDN ve toplayıcı
hostlar aday sanılmamalıdır. `lang="en"` veya `lang` özniteliği olmayan sayfa TR kabul
edilmez (`TOPLU-2027-01-01.md` §4: `xinkuro.com`, `yurivan.com`, `adult-manga.eu` bu
nedenle elendi).

---

## 2. Ölü/erişilemeyen kaynak alan adı arama

**Amaç.** Eski host'u DNS'te olmayan, park edilmiş veya zaman aşımına düşen kaynağın yeni
alan adını bulmak; "bulundu" kararını yalnız marka/başlık veya yönlendirme kanıtıyla vermek.

**Girdi.** Kaynak adı, eski host, bilinen marka adı; `.work/v3/domain/rapor.md` satırı;
`.work/v3/arama/sonuc2.md` içindeki karar sınıfları (`SUPHELI`, `BULUNAMADI`).

**Komut (birebir).**

```bash
mkdir -p .work/v3/arama

# 1) Eski hostun DNS durumu (NXDOMAIN = Status 3; park = A kaydı var, HTTP timeout/000).
OLD='thaimanga.net'
curl -sS --resolve cloudflare-dns.com:443:1.1.1.1 \
  -H 'accept: application/dns-json' \
  "https://cloudflare-dns.com/dns-query?name=$OLD&type=A"

# 2) Marka araması; iki sorgu, her sorgudan sonra 8 sn, 429'da 40 sn + 1 tekrar.
Q='"ThaiManga" manga'
curl -sS -G 'https://r.jina.ai/http://search.yahoo.com/search' \
  --data-urlencode "p=$Q" \
  -o .work/v3/arama/jy2-thaimanga-1.txt
sleep 8

Q='"ThaiManga" oku webtoon'
curl -sS -G 'https://r.jina.ai/http://search.yahoo.com/search' \
  --data-urlencode "p=$Q" \
  -o .work/v3/arama/jy2-thaimanga-2.txt
sleep 8
```

```bash
# 3) Aday çıkan hostu DoH + curl ile doğrula (aynı §1 adımları).
HOST='thmanga.com'
IP=$(curl -sS --resolve cloudflare-dns.com:443:1.1.1.1 \
  -H 'accept: application/dns-json' \
  "https://cloudflare-dns.com/dns-query?name=$HOST&type=A" \
  | python -I -c "import sys,json; d=json.load(sys.stdin); print(next((a['data'] for a in d.get('Answer',[]) if a.get('type')==1), ''))")
UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query \
  --resolve "$HOST:443:$IP" \
  -D ".work/v3/arama/hdr2-$HOST.hdr" \
  -o ".work/v3/arama/body2-$HOST.html" \
  -w '%{http_code} %{url_effective}\n' \
  "https://$HOST/"
grep -oiE '<title>[^<]*' ".work/v3/arama/body2-$HOST.html" | head -1

# 4) Eski host -> yeni host yönlendirme kanıtı (eski host çözülüyorsa).
curl -sS -L --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query \
  -o /dev/null -w '%{http_code} %{url_effective}\n' "https://$OLD/"

# 5) Upstream kontrolü: keiyoushi build.gradle.kts ve Kotatsu-Redo parser.
rg -n 'thaimanga\.net|ThaiManga' .work/v3/keiyoushi-source/src/*/*/build.gradle.kts
KOTATSU_REDO='<kotatsu-redo-dizini>'   # bu kaynaklarda tam yol yok; bilinmiyor
rg -n 'thaimanga\.net|ThaiManga' "$KOTATSU_REDO" --glob '*Parser.kt'
```

**Çıktı yolu.** Ham arama `.work/v3/arama/jy2-<slug>-1.txt`, `jy2-<slug>-2.txt`; aday
cevabı `hdr2-<host>.hdr`, `body2-<host>.html`; karar tablosu
`.work/v3/arama/sonuc2.md` ve `.work/v3/arama/sonuc2.json`.

**Kanıt/bitiş kapısı.** Sınıf kararı şu kuralla verilir:

| Durum | Karar | Veri değişikliği |
|---|---|---|
| Yeni host canlı; `<title>`/marka eski adla eşleşiyor veya eski host 301/302 veriyor | `BULUNDU` | §3 ve §4 uygulanır |
| Yeni host canlı; marka/başlık/yönlendirme eşleşmesi yok | `SUPHELI` | Yapılmaz; kimlik kanıtı istenir |
| Aday yok; sonuçlar yalnız eski host, MangaDex grubu, Patreon veya toplayıcı | `BULUNAMADI` | Yapılmaz; upstream eski host kaydı raporlanır |

Eski host NXDOMAIN olsa bile `BULUNDU` denmez; marka/başlık veya yönlendirme kanıtı aranır.
`SUPHELI` adayda alan adı değiştirilmez. `sonuc2.md`, hangi kaynakta hangi ham dosyanın
bulunduğunu satır olarak gösterir.

**Tuzaklar.** Park sayfası veya JS challenge ("Loading...") "ölü" değildir; eski host
çözülüyor olabilir (`BananaScan`, `TOPLU-2027-01-01.md` §2). Upstream'in eski hostu hâlâ
taşıması, yeni alan adının bulunduğunu kanıtlamaz; ayrı kontrol edilir. Kotatsu-Redo tam
dizin yolu okunan belgelerde geçmiyor; uydurma yol yazılmaz.

---

## 3. Aday ölçümü (kaynak-tamirci)

**Amaç.** Doğrulanmış adayın motor tipini ve home/list/search/detay/bölüm/reader yollarını
ölçmek; sayfa sayısını ve engel sınıfını kanıtla yazmak.

**Girdi.** Aday host, DoH A kaydı IP'si, Chrome UA, ana sayfadaki liste/arama bağlantıları,
ilk seri ve ilk bölüm URL'si. Sınıf kümesi: `PAGE_API`, `PAGE_SCRIPT`, `PAGE_HTML`,
`READER_LAZY`, `LOGIN_GEREKLI`, `CF`, `BULUNAMADI`.

**Komut (birebir).** Önce değişkenleri doldur; `$LIST_PATH`, `$SEARCH_PATH`, `$DETAIL_URL`
ve `$CHAPTER_URL` değerleri ana sayfa/detay HTML'sindeki gerçek bağlantılardan alınır.

```bash
HOST='golgebahcesi.com'
UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
DIR=".work/v3/eksik/olcum/$HOST"
mkdir -p "$DIR"

# DoH A
IP=$(curl -sS --resolve cloudflare-dns.com:443:1.1.1.1 \
  -H 'accept: application/dns-json' \
  "https://cloudflare-dns.com/dns-query?name=$HOST&type=A" \
  | python -I -c "import sys,json; d=json.load(sys.stdin); print(next((a['data'] for a in d.get('Answer',[]) if a.get('type')==1), ''))")

# Home
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query --resolve "$HOST:443:$IP" \
  -D "$DIR/home.hdr" -o "$DIR/home.html" \
  -w 'home %{http_code} %{content_type} %{size_download}\n' "https://$HOST/"

# Liste (yolu home.html'den al)
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query --resolve "$HOST:443:$IP" \
  -D "$DIR/list.hdr" -o "$DIR/list.html" \
  -w 'list %{http_code} %{content_type} %{size_download}\n' "https://$HOST$LIST_PATH"

# Arama (parametre adı siteye göre; WordPress örneği ?s=a)
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query --resolve "$HOST:443:$IP" \
  -D "$DIR/search.hdr" -o "$DIR/search.html" \
  -w 'search %{http_code} %{content_type} %{size_download}\n' "https://$HOST$SEARCH_PATH"

# Detay, bölüm ve okuyucu
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query --resolve "$HOST:443:$IP" \
  -D "$DIR/detail.hdr" -o "$DIR/detail.html" \
  -w 'detail %{http_code} %{content_type} %{size_download}\n' "$DETAIL_URL"
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query --resolve "$HOST:443:$IP" \
  -D "$DIR/chapter.hdr" -o "$DIR/chapter.html" \
  -w 'chapter %{http_code} %{content_type} %{size_download}\n' "$CHAPTER_URL"
curl -sS -L --compressed --max-time 20 -A "$UA" \
  --doh-url https://1.1.1.1/dns-query --resolve "$HOST:443:$IP" \
  -D "$DIR/reader.hdr" -o "$DIR/reader.html" \
  -w 'reader %{http_code} %{content_type} %{size_download}\n' "$CHAPTER_URL"

# Yapı izleri
rg -n -i 'manifest|__NEXT_DATA__|data-src|chapter|lock|login|password|api/' "$DIR"/*.html | head -40
```

**Çıktı yolu.** Tekil rapor `.work/v3/eksik/olcum/<domain>.md`; ham yanıtlar
`.work/v3/eksik/olcum/<domain>/`; tur özeti `.work/v3/eksik/olcum/ozetN.md` ve
`.work/v3/eksik/olcum/ozetN.json` (`N` sıradaki özet numarası).

**Kanıt/bitiş kapısı.** `<domain>.md` tablosunda home/list/search/detay/bölüm/reader
adımlarının HTTP kodu, boyutu, gözlenen kart/sayfa sayısı ve sınıfı yazılıdır. Sınıf
tanımı: `PAGE_API` = sayfa listesi JSON/API/manifest'ten gelir; `PAGE_SCRIPT` = sayfa
listesi script/state (`__NEXT_DATA__` vb.) içindedir; `PAGE_HTML` = sayfalar HTML `<img>`
etiketindedir; `READER_LAZY` = `data-src`/lazy yükleme veya ayrı CDN URL listesi; 
`LOGIN_GEREKLI` = üyelik/oturum kapısı (guest 401, lock, login formu); `CF` = Cloudflare
challenge; `BULUNAMADI` = ölçülen adımlarda okuyucu yolu bulunamadı. Kaynak raporlarda
geçen ek etiketler (`READER_BINARY`, `READER_DUZELT`, `READER_LOGIN_GEREKLI`) ana sınıfın
yanına not yazılır. Kanıtı olmayan sınıf yazılmaz.

**Tuzaklar.** Site başına tek akış ve sıralı istek kullanılır (`TAMIR-AKISI.md` §9).
Bütçe: beklenen çağrı + %30; 1,5 kat sınırında durulur (`AGENTS.md` §6). `TOPLU` turunda
C2 50/45 çağrıyla %11 aşmıştır; bu raporlanmıştır. `CF` 403 gövdesi HTML liste sanılmaz;
`LOGIN_GEREKLI` ile `CF` ayrı sınıflandırılır. Arama parametresi ve detay URL'si siteye
göre değişir; ana sayfadaki form ve bağlantıdan alınmadan uydurulmaz.

---

## 4. Veri uygulama (dataset katmanı)

**Amaç.** Kanıtlı domain/NSFW düzeltmesini `v3/data/sources.json` içine işlemek ve türetilmiş
dosyaları tutarlı biçimde güncellemek.

**Girdi.** `.work/v3/eksik/olcum/<domain>.md` (veya `.work/v3/domain/rapor.md`) kararı;
`.work/v3/nsfw/denetim.md` NSFW kararı; `v3/data/sources.json`; türetilmiş indeksler.

**Kurallar ve komut (birebir).**

1. Kayıt değişmez anahtarlarla bulunur: mevcut kayıtlarda `source_key`,
   `endpoints[].endpoint_key` ve `endpoints[].id` **değiştirilmez** (`DATASET-MODEL.md` §2).
   Domain düzeltmesinde yalnız `endpoints[].base_url`, `identity.host_cluster` ve
   `identity.aliases` güncellenir; `identity.canonical_host` ve `source_key` korunur. Yeni host
   `host_cluster` ve `aliases` listesine host adı olarak eklenir (ör.
   `"aliases": ["siyahmelek.help"]`). `source_key` uygulama kaynak kimliğini
   (`FNV(source_key)`) ürettiği için değiştirmek cihazdaki kütüphane bağını koparır.
   **Yeni kaynak kuralı (2027-01-01):** Hiç yayınlanmamış yeni kayıtlarda `source_key` alan adı
   değil marka slug'ı olur (`<slug>|<lang>|manga`, ör. `mangaokutr|tr|manga`,
   `toonadult|tr|manga`; noktasız). Alan adı yalnız `endpoints[].base_url` ve
   `identity.canonical_host` alanında durur; domain değişince slug anahtarı değişmez. Yeni
   kayıt index'e eklenirken `id = FNV-1a 64(source_key) & Long.MAX_VALUE` kullanılır;
   `source_map.json` aynı FNV anahtarıyla güncellenir. Mevcut yayın kayıtlarının anahtarı
   eski hâliyle kalır.

2. NSFW düzeltmesi yalnız kanıtlı SFW kararında yapılır: `nsfw` `false` yapılır, `flavors`
   `["tr18"]` ise `["tr"]` (global ise `global18` → `global`) olur ve `content_warning`
   alanı silinir. NSFW doğrulanmışsa `nsfw=true` ve `tr18` korunur; `KARMA` veya
   `ULAŞILAMADI` kaydında değişiklik yapılmaz (`nsfw/denetim.md` §Özet).
3. Biçim: `v3/data/sources.json` UTF-8, LF, BOM'suz, `indent=1`. Kök `index.min.json` ve
   `pulsar-v2/repo/index.min.json` minified (boşluksuz ayraç) yazılır;
   `manga/v3/index.min.json` `indent=1`; `manga/v3/source_map.json` eşlemesi güncel tutulur.
   `pulsar3 embed` `DatasetData.kt` dosyasını üretir; türetilmiş dosyalar kaynakla çelişmez.

```bash
# Türetilmişleri üret
v3/tools/target/release/pulsar3 embed

# Türetilmişler kaynakla uyumlu mu?
v3/tools/target/release/pulsar3 embed --check

# Sadece beklenen dosyalar değişti mi?
git diff --stat

# Değişmez anahtarlar korunmuş mu? (beklenen çıktı: boş)
git diff -U0 -- v3/data/sources.json | rg '^[+-][[:space:]]*"(source_key|endpoint_key|id)"' || true

# JSON geçerliliği
python -I -c "import json,pathlib; [json.loads(pathlib.Path(p).read_text(encoding='utf-8')) for p in ['v3/data/sources.json','index.min.json','pulsar-v2/repo/index.min.json','manga/v3/index.min.json','manga/v3/source_map.json']]; print('JSON OK')"
```

**Çıktı yolu.** `v3/data/sources.json` (indent=1); `DatasetData.kt` (`pulsar3 embed`
çıktısı); `index.min.json`, `pulsar-v2/repo/index.min.json` (minified);
`manga/v3/index.min.json` (indent=1); `manga/v3/source_map.json`.

**Kanıt/bitiş kapısı.** `pulsar3 embed --check` exit 0; `git diff --stat` yalnız beklenen
dosyaları gösterir; değişmez anahtar taraması boş döner; JSON geçerlilik kontrolü `JSON OK`
yazar. `content_warning` SFW kaydında kalmamıştır. Bu kapı geçmeden harness koşulmaz.

**Tuzaklar.** `source_key`/`endpoint_key`/`id` değiştirmek yeni kayıt doğurur ve geçmişi
kırar. `index.min.json` içinde `base_url` snake_case alanı olabilir; her iki alan okunur.
Kök ve `pulsar-v2/repo` minified, `manga/v3` indent=1 biçimini karıştırmayın. `pulsar3
embed` Windows'ta `os error 1224` verirse 3 sn beklenip tek kez tekrar edilir:

```bash
sleep 3 && v3/tools/target/release/pulsar3 embed
```

Python betik dosyası oluşturulmaz; yalnız inline `python -I -c` kullanılır.

---

## 5. Kotatsu katmanı domain override

**Amaç.** Kotatsu kaynağında alan adını `KotatsuDomainOverrides` tablosu ve
`KotatsuLoaderContext.getConfig` içindeki `ConfigKey.Domain` override'ı ile düzeltmek.

**Girdi.** Yeni host ve kaynağın Kotatsu enum adı. Dosyalar:
`v3/extension/src/main/kotlin/tr/pulsar/v3/extension/KotatsuDomainOverrides.kt` (tablo,
`internal object`), `v3/extension/src/main/kotlin/tr/pulsar/v3/extension/KotatsuSource.kt`
(`KotatsuLoaderContext.getConfig`, satır ~443-450). Enum dökümü:
`.work/v3/apply/kotatsu-enum.tsv` (`enumAdı<TAB>başlık<TAB>dil<TAB>tür`, 1346 satır).
Dökümü yeniden üretmek gerekirse `.work/v3/apply/EnumDump.java` toolchain JDK ile
derlenir; kotatsu-parsers-redo jar'ı gradle önbelleğinden bulunur
(`~/.gradle/caches/modules-2/files-2.1/com.github.clquwu/kotatsu-parsers-redo/.../kotatsu-parsers-redo-59c033ecfd.jar`);
`java -Dstdout.encoding=UTF-8 ... EnumDump` ile UTF-8 çıktı alınır.

**Enum adını doğrulama.** Index'teki sayısal id, Kotatsu kaynağında
`FNV-1a 64("kotatsu/" + enumAdı) & Long.MAX_VALUE` (bkz. `KotatsuSource.kt`
`kotatsuStableId`); dataset kaynağında `FNV-1a 64(source_key) & Long.MAX_VALUE` değeridir.
Enum adı başlıktan tahmin edilmez; id ile `.work/v3/apply/kotatsu-enum.tsv` satırı
eşleştirilir.

**Komut (birebir).**

```bash
# 1) KotatsuDomainOverrides.kt MAP içine satır eklenir:
#    "<ENUM_ADI>" to "<yeni-host>"
# 2) KotatsuSource.kt KotatsuLoaderContext.getConfig içindeki when(key) bloğu:
#    is ConfigKey.Domain ->
#        (KotatsuDomainOverrides.domainFor(source.name) ?: key.defaultValue) as T
# 3) Derleme
cd "c:/Users/pulsa/Desktop/Github/puslar manga gub/pulsar-trmangahub"
source v3/toolchain.env && "$GRADLE_811" -p v3 :extension:compileTrReleaseKotlin
```

`ConfigKey.Domain` eklenince parser'ın `getDomain()` değeri tablodaki host'a döner;
`KotatsuSource.baseUrl` ve parser içindeki tüm URL kurulumları `getDomain()` kullandığı
için istekler yeni alana gider, source kimliği (enum) değişmez. Örnek tablo (2027-01-01):
`"ANZMANGASHD" to "www.anzmanga25.com"`, `"BACAKOMIK" to "bacakomik.cx"`,
`"HENTAI3ZCC" to "18porncomic.com"`.

**Çıktı yolu.** İki Kotlin dosyası (yeni `KotatsuDomainOverrides.kt` + `KotatsuSource.kt`
+2 satır); derleme çıktısı terminal stdout/stderr'idir. Derleme durumu
`v3/extension/build/` altındadır (var olduğu doğrulandı).

**Kanıt/bitiş kapısı.** Derleme komutu exit 0 verir (2027-01-01: `BUILD SUCCESSFUL`,
`:extension:compileTrReleaseKotlin`). `git diff` yalnız `KotatsuSource.kt` içinde 2 satır
gösterir; yeni dosya untracked olduğu için `git diff --stat`'ta görünmez, `git status
--short` ile doğrulanır. Enum adı TSV satırıyla doğrulanmıştır.

**Tuzaklar.** Enum adı host adından tahmin edilmez; FNV id ile `.work/v3/apply/kotatsu-enum.tsv`
eşleştirilir. Enum adı bu pakette yoksa (ör. parser sonradan eklenmiş olabilir) override
eklenmez; ya paket sürümü güncellenir ya da kaynak dataset kaydına taşınır. `source
v3/toolchain.env` atlanırsa `$GRADLE_811` boş kalır. EnumDump çıktısı varsayılan Windows
kodlamasıyla cp1254 yazılır; `-Dstdout.encoding=UTF-8` olmadan çıktı bozuk okunur.

---

## 6. Test ve kanıt kapısı

**Amaç.** Değişikliği canlı harness koşusuyla ölçmek ve bağımsız doğrulayıcıya ham kanıt
vermek.

**Girdi.** Güncellenmiş veri/extension (`v3/data/sources.json`), çalışan DNS veya DoH.
Not: `HARNESS-JVM.md` §1.2 yalnız `harness run` komutunu anlatır; çalışan alt komut
`harness live`'dir (2026-12-31 TR koşusu ve 2027-01-01 uygulama koşusu bu komutla yapıldı;
`live --help` yerine `--source <source_key> gerekli` hatası döner). `--dataset` verilmezse
harness varsayılanı kullanır; açıkça `v3/data/sources.json` verilir.

**Komut (birebir).**

```bash
cd "c:/Users/pulsa/Desktop/Github/puslar manga gub/pulsar-trmangahub"
source v3/toolchain.env
mkdir -p .work/v3/livetest-<tarih>
# Tek koşu tek source_key; toplu koşu shell döngüsüyle (her kayıt ayrı --out):
./v3/harness/build/install/harness/bin/harness live \
  --source "<source_key>" --dataset v3/data/sources.json \
  --out ".work/v3/livetest-<tarih>/<tag>"
# Örnek toplu döngü:
while IFS= read -r k; do
  tag=$(echo "$k" | tr '|' '_')
  echo "=== $k" >> .work/v3/livetest-<tarih>.log
  ./v3/harness/build/install/harness/bin/harness live \
    --source "$k" --dataset v3/data/sources.json \
    --out ".work/v3/livetest-<tarih>/$tag" >> .work/v3/livetest-<tarih>.log 2>&1
  echo "exit=$?" >> .work/v3/livetest-<tarih>.log
done < keys.txt
```

Stdout satırları: `=== <source_key>`, `gate=PASS|FAIL pass=N fail=N skip=N blocked=N error=N`,
`<senaryo>: PASS|FAIL|ERROR|BLOCKED <ms>` ve `kant: <evidence.json yolu>`. Ölçülen
scenario'lar: `home.popular, home.latest, home.scroll, search.query, manga.cover,
manga.chapters, reader.pages, reader.images` (8 senaryo, normal seviye). Kapı kararı
stdout'taki `gate=` satırı ve `evidence.json` içeriğinden okunur.

```bash
# DNS ön kontrolü: sistem DNS'i yerine DoH A kaydı
HOST='paradoxscans.com'
curl -sS --resolve cloudflare-dns.com:443:1.1.1.1 \
  -H 'accept: application/dns-json' \
  "https://cloudflare-dns.com/dns-query?name=$HOST&type=A"
```

**Çıktı yolu.** Harness kanıtı `--out` ile verilen dizinde `evidence.json` (ve senaryo
girdileri); toplu koşuda özet log `.work/v3/livetest-<tarih>.log`; bağımsız QA kanıtı
`.work/v3/qa/<UTC>/manifest.json` ve `report.ndjson` (`QA-MATRIX.md` §7).

**Kanıt/bitiş kapısı.** `harness` exit kodları: `0` PASS, `1` hard FAIL, `2` kullanım
hatası, `3` ortam/sözleşme hatası, `4` tüm senaryolar SKIP (`HARNESS-JVM.md` §1.2). Sert
assertion'lar ve eşikler `HARNESS-JVM.md` §5 ile `QA-MATRIX.md` §3'ten okunur; burada
tekrar edilmez. DNS kesintisi varken koşu geçersizdir: `HATA-KALIPLARI.md` §0'da 31.12
canlı TR koşusundaki 220 `NETWORK_DNS` değerinin makine DNS kesintisi olduğu, site hatası
olmadığı yazılıdır. DoH A kaydı varken `NETWORK_DNS` görülürse sonuç `BILINMIYOR`/geçersiz
sayılır, kaynak `FAIL` ilan edilmez; DNS düzeltilip koşu yeniden yapılır.

Doğrulayıcı ajan yalnız okur ve komut çalıştırır; üreticiyle aynı ajan/oturum PASS veremez
(`QA-MATRIX.md` §4, R-18). Doğrulayıcı yazma hakkını yalnız `.work/v3/qa/<UTC>/` altında
kullanır. Görmediği değeri yazmaz; ham kanıt yoksa `BILINMIYOR` yazar, eksik alanı
varsayılanla doldurmaz (R-01, R-03, R-04).

**Tuzaklar.** İndekste `base_url` snake_case alanı olabilir; `index.min.json` okunurken
`baseUrl` yanında `base_url` da okunur. `pulsar3 embed` `os error 1224` verirse 3 sn
beklenir ve tek kez tekrar edilir. Python betik dosyası oluşturulmaz; inline
`python -I -c` kullanılır. DNS için sistem çözümleyicisine güvenilmez; DoH + `curl
--resolve` kullanılır. `HARNESS-JVM.md` §1.2'de `run` yazılıdır ama çalışan komut
`live`'dır; belge güncellenmelidir. Harness derlemesi `"$GRADLE_811" -p v3
:harness:installDist` ile yapılır (`$GRADLE` AGP 8.11.1 şartıyla düşer). Harness, seçilen
serinin detayı 404 dönerse sıradaki karta, bölümü/okuyucusu kilitliyse sıradaki seriye düşer
(`SERIES_FALLBACK_TRIES=5`; evidence `metrics.series_fallback`); tüm seriler kilitliyse
`BLOCKED_AUTH` raporlar. Anahtar listesi dosyası Python ile yazıldıysa `tr -d '\r'` ile CRLF
temizlenir, yoksa harness `kaynak bulunamadı` (exit=3) verir.

---

## 7. CF kaynak ekleme / düzeltme (`network.user_agent`)

**Amaç.** Cloudflare (`cf`/`cfWebview`/`webviewTransport`) kaynağında `network.user_agent`
eksikliğinden doğan 403 `Cf-Mitigated: challenge` sorununu (`cf-ua-mismatch`) düzeltmek.

**Kural.** CF kayıtlarında UA sabittir: `network.user_agent` = Android Chrome 158
(SM-A356E) değeri `hattoriscans` kaydından birebir kopyalanır:
`Mozilla/5.0 (Linux; Android 16; SM-A356E Build/BP4A.251205.006) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.8127.92 Mobile Safari/537.36`.
`cf`/`cfWebview`/`webviewTransport` kaydında UA yoksa varsayılan Windows Chrome 124
kullanılır ve Kototoro CF penceresinin (Android WebView UA'sına bağlı) `cf_clearance`
çerezi reddedilir. UA değiştirmeden CF testi yapılmaz.

**Adım.**
1. `v3/data/sources.json` kaydının `endpoints[].network` içine `user_agent` ekle (mevcut
   `network` sözlüğü korunur; boş `network: {}` için sözlük oluşturulur).
2. `webviewLogin` yalnız görünür login gereken kaynağa eklenir (CF değil hesap girişi
   içindir; ör. `okutoon`, `ragnarscans2`, `ruhmanga`, `tuhafscans`).
3. Test cihazda CF penceresi sonrası yapılır; harness (Android WebView/CF çözücüsü
   çalıştırmaz) cihaz senaryosunu ayırt etmez.
4. `pulsar3 embed` ve `pulsar3 embed --check` (sonuç `güncel`) ile doğrula.

**Kanıt.** `.work/v3/tamir/hattorimanga-cf-inceleme.md` (vaka: `hattorimanga.net`),
`.work/v3/tamir/cf-ua-denetim.md` (6 kaynakta eksik bulundu: `siyahmelek.my`,
`mangagezgini.online`, `mangtto.com`, `ruhmanga.net`, `seitoon.com.tr`, `sleptmanga.com.tr`;
14 CF kaydının tamamı Android Chrome 158).

---

## 8. Param parity denetimi (harness ↔ extension)

**Amaç.** Harness'ta PASS veren ama uygulamada etkisiz kalan params anahtarlarını
(`harness-extension-param-parity`) yakalamak.

**Komut/kontrol.** `LiveRunner.normalizedParams` alias listesi (231-269, 21 alias) ile
`EngineRegistry.madaraParams`/`adaptParams` karşılaştırılır; `sources.json` params
anahtarı → motor anahtarı eşlemesi kontrol edilir. Eşlemeler `EngineRegistry`'de olmalı:
`login_path→http.loginPaths`, `thumbnail_selector→selectors.thumbnail`,
`time_zone→dates.zone` gibi. Genel snake→camel alias'ı `adaptParams` başında
`withCamelAliases` ile tüm motorlara uygulanır (`putIfAbsent`, mevcut değer ezilmez).

**Kanıt.** `.work/v3/tamir/param-esleme-denetim.md`: 11 motor, 167 params anahtarı;
extension'da etkisiz 31; bu turda düzeltilen parity farkı 4 anahtar (`chapter_category`,
`supports_latest`, `script_selector`, `site_zone`); derleme rc=0.

---

## 9. Dataset ↔ index kapsama kontrolü

**Amaç.** `v3/data/sources.json` (dataset), `index.min.json` ve `source_map.json`
arasındaki kapsamayı ölçmek; farkı hataya dönüştürmeden açıklamak.

**Sayılar (2027-01-01).** Index 305 (tr 57 / tr18 12 / global 174 / global18 62);
`source_map` 305 anahtar (index ile birebir); dataset 172 kayıt. `flavors` boş = yayın
dışı. `cf`/`blocked` tr18 kaynakları (`hattorimanga.net`, `outcatscans.net`,
`tonizu.top`) dataset'te flavor dolu olsa da index'te olmayabilir; Kotatsu kaynakları
(`KotatsuVerifiedData`, 146 kayıt) index'te olup dataset'te yoktur. Bu fark tek başına
hata değildir. Index'e eklemeden önce `publish.state`/`flavors` politikasına bak
(`HATA-KALIPLARI.md` `dataset-index-coverage`).

**Kanıt.** `.work/v3/tamir/kapsama-denetim.md`.

---

## 10. Tek sayfa / sayfalamasız siteler

`home.scroll` FAIL'i site davranışıdır (sayfa 2 yok); params ile düzeltilemez, motor/kaynak
hatası sayılmaz (`single-page-no-pagination`; kanıt: `strayfansub`, `kazescans`,
`mangamac`, `adonisfansub`, `seitoon`, `duckscans`, `amangaplanet`, `outcatscans`).

---

## 11. Görsel doğrulama notu (CF yer tutucusu)

CF sağlayıcı challenge/JS engelleri upload edilen görsellerin "image is blocked" yer
tutucusu döndürmesi harness görsel testini yanıltabilir (`cf-image-blocked-placeholder`).
Görsel içerik doğrulaması ileride ayrı tur olarak ele alınır.

---

## 12. Novel araştırması özeti ve yol haritası

Kototoro novel için **Mihon APK değil parser JAR eklentisi** yolu kullanılır: `plugin.jar`
(`apk: "plugin.jar"`), cihazda `Settings → Remote Sources` ile içe aktarılır;
`@ContentSourceParser(..., type = ContentType.NOVEL)`, metin
`NovelChapterContent(html, images)` ile `getChapterContent` üzerinden döner; model dosyası
`org/skepsun/kototoro/parsers/model/NovelChapterContent.kt`. Kototoro parser reposu
GPL-3.0'dır; kendi eklentimiz için GPL-3.0 lisans kararı gerekir. LNReader deposu MIT
(4 TR plugin: EpikNovel, MangaTR, lnmakineceviri, rezeroturkce). TR sitelerden pilot
adaylar: webnoveloku.com, sunlightnovels.com, novzon.net, foolsnovel.com, novelci.com.
Detay ve aşamalı plan `v3/docs/NOVEL-KOLU.md`'de.
---

## 13. Filtre / sıralama / random params sözleşmesi

**Anahtarlar.** `filters.mode`: `links|form|query|api|none`. `filters.genreOptions` (`"value|Label,..."`),
`filters.genreListPath` + `filters.genreLinkSelector`, `filters.genreUrlPattern`, `filters.genreParam`,
`filters.genreMulti`; `filters.sortOptions` + `filters.sortParam`; `filters.statusOptions` / `filters.typeOptions`.
Random: `randomPath` + `random.mode` (`redirect|list-pick|api`).

**Motor desteği.** GenericHtml, MangaThemesia, InitManga, Madara (InitManga/Madara parametre şeması okur;
random override yok, varsayılan `Unsupported`). uzaymanga/zeistmanga gibi desteklemeyen motorlara params
**YAZILMAZ** (`afroditscans.com|tr|manga` params anahtarları bu nedenle kaldırıldı; kanıt
`.work/v3/filtre/faz2-uygulama.md` §2/§5). Ayrıntı: `.work/v3/filtre/faz2-uygulama.md`.

---

## 14. Harness filtre testi (`--scenarios search.filters`)

Opsiyonel filtre senaryosu: boş metin + filtre kombinasyonuyla arama koşar (`search.filters`). Varsayılan 8
senaryo (`LiveRunner.LIVE_SCENARIOS`, `ScenarioIds.ALL`) değişmez. Canlıda (`!port.offline`) boş-metin +
filtre kontrolleri (`filter.blank_http_200`, `filter.blank_non_empty`, `filter.blank_non_manga`)
`ScenarioRunner.searchFilters()` içinde çalışır; replay davranışı aynıdır.
Kanıt: `.work/v3/filtre/faz2-harness/` (kaynak başına `filters/<source_key>` çıktıları).

---

## 15. Extension filtre (`EngineSource.getFilterList()`)

`getFilterList()` Mihon yüzeyidir ve senkrondur: `STATIC` şemayı `runBlocking { engine.filters(context) }`
ile alır; `REMOTE` şema senkron yolda ağa çıkılamadığı için ilk aramada bir kez önbelleğe alınır, sonraki
çağrılar önbelleği kullanır. Önbellek/şema boşsa `params` tabanlı statik filtreler (`filtersFromParams()`),
o da boşsa boş `FilterList()`. `toFilterState` host `Filter` tiplerini motor `FilterState`'ine çevirir:
id + `Sort` / `Select` / `Text` / `TriState` (ayrıca CheckBox/Group). **Cihaz UI testi yok**; doğrulama
harness ve derleme düzeyindedir (`EngineSource.kt:130-185`, `:491-583`).

---

## 16. Video parser sınıflandırma (`tamir-4`)

Canlı ölçümle upstream parser sınıfları: **API_DEGISMIS** (DM456: domain 301→`dm456.cc`; PORN3DX:
`page=0` API 400 → `page>=1`), **SELECTOR_KIRIK** (CG51: `div.dplayer` 0; AGEDM: `#iframeForVideo`),
**BROWSER_GEREKLI** (HANIME: oynatma akışı JS/iframe; ANIMESHENTAI: `requestBrowserAction`),
**TIMEOUT_SITE** (YHDM: `www.dongman.hk` 301 + curl(28) 20s). HentaiPlay kapak wrapper'ı
(`meta[name=twitter:image]`, `div.item-post`) 16.17'de yayında. Ayrıntı: `.work/video/tamir-4.md`.

---

## 17. Novel pilot plugin (`pulsar-novel/`)

Kototoro Remote Sources için parser JAR pilotu `pulsar-novel/` modülündedir.
Derleme: `source v3/toolchain.env && cd pulsar-novel && "$GRADLE_811" --no-daemon jar runPilot`.
D8: `java -cp "$ANDROID_HOME/build-tools/36.0.0/lib/d8.jar" com.android.tools.r8.D8 --release --lib "$ANDROID_HOME/platforms/android-36/android.jar" --output pulsar-novel/build/dex pulsar-novel/build/libs/pulsar-novel-raw.jar`.
JAR paketi: `(cd pulsar-novel/build/dex && "$JAVA_HOME/bin/jar" cvf ../../plugin.jar classes.dex)`.
Yayın dizini `novel/` (`plugin.jar` + `index.min.json` sha256 + `README.md`); Kototoro `Settings → Remote Sources`
ile ham URL'lerden eklenir. Cihaz testi yok. Sınırlar: LN 150 bölüm sınırı, RZ `dizin.json` kırılganlığı.
Detay: `v3/docs/NOVEL-KOLU.md` "Pilot Yayını (2027-01-01)".

---

## 18. Kopya kararları

- manhwa18.cc/.com aynaları silindi; primary **manhwa18.net**.
- InuManga (`inu-manga.com`) parked, silindi.
- KomikIndo.ch baseUrl → `https://komikindo.to`; `komikindo.blog` ayrı kaynak.
- manhuaplus.com ve manhuaplus.org ayrı site.
- `leitor`/`reader` yolları kopya değil, yanlış pozitif.
