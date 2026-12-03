# Pulsar Manga deposu

Bu dizin mantıksal depo yollarını taşır. APK'lar buraya kopyalanmaz; `apk` alanları eski yayın dizinindeki dosyalara mutlak raw URL ile bağlanır.

| Yol | Anlamı |
|---|---|
| `manga/index.min.json` + `manga/repo.json` | **Varsayılan manga deposu.** Bugün v2 içeriğinin aynısıdır (6 paket, aynı imza parmak izi). |
| `manga/v2/index.min.json` + `manga/v2/repo.json` | **v2 sabit yolu.** İçerik dondurulmuştur; yeni sürümler varsayılan yoldan gelir. |
| `manga/v3/` | V3 yayını gelince `index.min.json` + `repo.json` buraya yazılacak; bugün yalnız `README.md` var. |

- İstemci: **Mihon / Kototoro**. Depo adresi olarak `manga/index.min.json` (sabit sürüm için `manga/v2/index.min.json`) verilir.
- `apk` alanları mutlak raw URL'dir: `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/pulsar-v2/repo/apk/<dosya>`.
- Eski yollar korunur ve değiştirilmedi: kök `index.min.json`, kök `repo.json`, `apk/` ve `pulsar-v2/repo/`.
