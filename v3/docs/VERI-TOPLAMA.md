# V3 Kaynak Veri Toplama

Amaç: yayınlanacak kaynakları tek bir doğrulanabilir havuzda toplamak; hangi
depodan ne alınacağını ve nasıl birleştirileceğini sabitlemek.

## 1. Kullanılacak depolar

| Depo | Tür | Lisans | Rol | Ölçek |
|---|---|---|---|---|
| `keiyoushi/extensions-source` | Parser kaynak kodu (Kotlin) | Apache-2.0 | **Birincil** | 1.725 site, 22 dil, 98 TR, 86 motor |
| `keiyoushi/extensions` | Mihon APK deposu | LICENSE yok | Dağıtım referansı | 1.725 paket (index.pb) |
| `Nyora-Manga/nyora-data-driven` | JSON SourceDef | Lisans yok | Yalnız şema referansı | 1.108 kayıt, 52 engine dosyası |
| `Nyora-Manga/nyora-mihon` | Tek APK mega depo | Lisans yok | Paketleme referansı | 2 paket |
| `Kotatsu-Redo/kotatsu-parsers-redo` | Parser kaynak kodu | GPL-3.0 | Opsiyonel / GPL | 58 grup |
| `skepsun/kototoro-parsers` | Parser kaynak kodu | GPL-3.0 | Opsiyonel / GPL | Kototoro JAR hattı |
| `yuzono/manga-repo` | Mihon APK deposu | — | **Dışlandı** | 2 stub |
| `mojuru/anime-repo` | Aniyomi APK deposu | — | Video `v1` | 248 paket |
| `LittleSurvival/copymanga-copy20` | Mihon APK deposu | — | Marjinal | 5 paket |
| Kullanıcı linki | Site | — | `pulsar3 add` + ajan | Tek tek |

Kural:
- Apache-2.0 Keiyoushi birincil; kod kopyalanmaz, davranış referansı alınır.
- GPL-3.0 Kotatsu/Kototoro kodu ancak ilgili paket GPL-3.0 olacaksa girer.
- Lisanssız Nyora: veri/kod kopyası yok; yalnız şema/fikir.
- Yuzono manga boş kabuk; video tarafı `video/v1` için referans.

## 2. TR havuzu (bugün)

Komutlarla üretildi:

```
pulsar3 ingest --repo keiyoushi-source --scope tr --out .work/v3/ingest-tr.json
pulsar3 merge  --in .work/v3/ingest-tr.json --base v3/data/sources.json --out .work/v3/pool.json
```

Sonuç: **98 kaynak / 104 endpoint**.

| Motor | Site |
|---|---:|
| direct | 36 |
| madara | 22 |
| mangathemesia | 15 |
| initmanga | 7 |
| uzaymanga | 7 |
| madara_noajax | 5 |
| duckscans | 3 |
| zeistmanga | 3 |

Dosya: `v3/data/pool.sources.json` (havuz; yayın değil).

## 3. Yayın verisi ile havuz ayrımı

- `v3/data/pool.sources.json`: aday havuzu; `health=unknown`, `publish=test-only`.
- `v3/data/sources.json`: doğrulanmış/curated set; APK bunu kullanır.
- Bir kaynak yayına girmek için: motor kaydı + probe/verify kanıtı + primary seçimi.

## 4. Sıradaki adımlar

1. Havuzdaki 98 kaynağı motor kayıt defterine göre sınıflandır.
2. Çalışan motorları (`initmanga`, `madara`, `mangathemesia`, `uzaymanga`,
   `duckscans`, `zeistmanga`) extension'a bağla.
3. `direct` 36 siteyi hook/engine olarak ele al (site başına).
4. Kullanıcı yeni site linki verdiğinde `pulsar3 add` + kaynak-üretici ajanı ile
   aday kaydı üret, doğrula, `sources.json`'a ekle.
