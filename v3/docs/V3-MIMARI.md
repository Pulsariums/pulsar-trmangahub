# V3 Mimari — Pulsar Engine

Bu belge V3'ün kalıcı mimari sözleşmesidir. Faz raporları `docs/FAZ-*.md` dosyalarına yazılır.

## 1. Neden V2 bitti

V2 bir siteyi "CSS seçici seti" olarak modelliyordu. Paradox Scans'ta bu model çöktü:
Keiyoushi'de site 16 satır (`ParadoxScans : InitManga()`), asıl iş 413 satırlık motorda
(AES-CBC, POST/JSON, özel slug'lar). CSS config bu kontrol akışını ve şifre çözmeyi
ifade edemez. V3'ün kuralı: **motor kod, site veri**.

## 2. Katmanlar

| Katman | Sorumluluk |
|---|---|
| Runtime (Kotlin) | `PulsarEngineFactory`, `PulsarHttpSource`, `NetworkProfile`, `ImagePipeline` |
| Motor kayıt defteri | `SourceEngine` + `EngineCapabilities`; motorlar `engine/<ad>/` |
| Hook katmanı | Motorun kapsamadığı siteye özel küçük sınıflar (`hooks/`) |
| Veri | `Source` (kavram) + `Endpoint` (repo/teknik); `data/sources.json` |
| Paketleme | 4 flavor; flavor = (dil, nsfw) süzgeci + gömülü veri seti |
| Boru hattı | Rust `pulsar3`: inspect, map-engines, ingest, merge, verify, build, diff, publish |
| Test | JVM matrisi + ADB cihaz probe'u |

## 3. NetworkProfile / DPI bypass

V3 ağ katmanı sıfırdan yazılır. Önceki deneyimden yalnızca **ilke** öğrenilir, kod alınmaz:

- TLS ClientHello parçalama: ilk yazımı 1-2 baytlık parçalara böl, aralara 5-25 ms jitter.
  GoodbyeDPI `-1` / `-e 2` deseni. VPN değildir; yalnız el sıkışma yazımını böler.
- DNS: sistem çözümü başarısızsa DoH yedeği (Cloudflare → Google → Quad9).
- Proxy (`http`/`socks5`), kaynak başına UA, ham çerez, referer.
- Cloudflare: Mihon WebView çözücüsü.

Bunlar kaynak başına `network` alanıyla açılır. Yeni taktik eklemek çekirdek kod
değişikliği gerektirmez; `network` şemasına yeni anahtar + runtime'da tek okuma noktası eklenir.

## 4. Veri modeli

```json
{
  "source_key": "paradoxscans|tr|manga",
  "name": "Paradox Scans",
  "lang": "tr",
  "nsfw": false,
  "endpoints": [
    {
      "id": "keiyoushi-source:tr/paradoxscans",
      "repo": "keiyoushi/extensions-source",
      "technique": "engine:initmanga",
      "base_url": "https://paradoxscans.com",
      "params": {
        "popularUrlSlug": "manga-ranking",
        "latestUrlSlug": "recently-updated"
      },
      "upstream": {
        "repo": "keiyoushi/extensions-source",
        "commit": "<pin>",
        "path": "src/tr/paradoxscans"
      },
      "capabilities": ["list", "search", "filters", "chapters", "pages", "images"],
      "health": {
        "state": "verified",
        "checked_at": "<UTC>",
        "evidence": {
          "list": 24,
          "scroll2": 24,
          "chapters": 137,
          "pages": 19,
          "image": "200 image/jpeg 312KB"
        }
      }
    }
  ],
  "primary": "keiyoushi-source:tr/paradoxscans",
  "flavors": ["tr"]
}
```

Kurallar:

- **Kimlik:** host kümesi (301/mirror/alias) + dil + içerik türü.
- **Endpoint anahtarı:** `(repo, technique, parser_id|domain, lang)`.
- **Tekilleştirme:** yayında tek `primary`; endpoint geçmişi silinmez, `retired` işaretlenir.
- **Seçim:** lisans tercihi → `verified` → yetenek skoru → tazelik → teknik güvenilirliği.
- **Kanıtsız kaynak yayına girmez;** en fazla `test` paketinde görünür.

## 5. Veri seti evrimi

Adaptörler: `keiyoushi-source`, `keiyoushi-apk`, `nyora-dd` (yalnız şema), `kotatsu-redo`,
`kototoro-jar`, `v2-catalogue`, `manual-overrides`.

- Her koşu `data/snapshots/<UTC>.json` + `diff` üretir.
- Ingest idempotent ve deterministik; aynı girdi aynı `dataset_sha`.
- Repo güncellenince primary, yeniden doğrulanmadan değişmez.
- Repo eklenince yeni endpoint `unknown` başlar; doğrulanınca primary olabilir.
- Mihon bozuk / JAR sağlam örneğinde teknik karşılaştırması yapılır; kazanan port edilir.

## 6. Paketler

| Paket | Dil | NSFW | Durum |
|---|---|---|---|
| tr | tr | 0 | aktif |
| tr18 | tr | 1 | planlı |
| global | all | 0 | planlı |
| global18 | all | 1 | planlı |

Kototoro index'i kaynak başına ikon/NSFW taşımaz (paket düzeyinde `resources.iconUrl`
ve `contentWarning`). Bu yüzden SFW/NSFW paketleri ayrıdır ve her paketin kendi ikonu vardır.

## 7. Test matrisi

`home.popular`, `home.latest`, `home.scroll` (2. sayfa/infinite), `search.query`,
`search.filters`, `manga.cover`, `manga.chapters` (ilk/son/sayı), `reader.pages`
(ilk/son/sayı), `reader.images` (ilk 3 + son 1), `mirror.fallback`, `cloudflare`.

Koşucular: JVM (hızlı kapı) + ADB cihaz probe'u (CF/WebView, gerçek indirme).

## 8. Lisans sınırı

- Keiyoushi: Apache-2.0 → temiz.
- Kotatsu/Kototoro: GPL-3.0 → kod alınırsa tüm APK GPL-3.0.
- Nyora: lisans yok → veri/kod kopyası yok, yalnız şema referansı.

Her endpoint `license` taşır; yayın politikası bunu okur.

## 9. Fazlar

0. İskelet + indirme + multidex/index spike.
1. Ana motor haritası + çekirdek + InitManga + Paradox (tr APK).
2. Birleşik havuz veri seti (adaptörler, kimlik, dedupe, snapshot).
3. Tüm TR (98 + mevcut) → tr/tr18.
4. Global.
5. Otomasyon + test sertleştirme.
6. Cutover: `v3/repo` doğrulandıktan sonra eski yayın URL'sine aynalama.
   v1/v2 dosyalarına dokunulmaz; V3 kendi ağacında bağımsız kalır.
