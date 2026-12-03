# Pulsar Video deposu (Aniyomi)

| Yol | Anlamı |
|---|---|
| `video/index.min.json` + `video/repo.json` | **Varsayılan Aniyomi video deposu.** Bugün v1 içeriği (2 paket: Pulsar Video ve Pulsar Video 18+). |
| `video/v1/index.min.json` + `video/v1/repo.json` | **Sabit v1.** İleride varsayılan değişirse bu sürüm korunur. |

- İstemci: **Aniyomi**. Depo adresi olarak `video/index.min.json` verilir.
- APK'lar buraya kopyalanmadı; `apk` alanları mutlak raw URL'dir: `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/pulsar-video/repo/apk/<dosya>`.
- Eski yol `pulsar-video/repo/` korunur ve değiştirilmedi.
- Bu depo Aniyomi içindir; manga istemcisine (Mihon/Kototoro) eklenmez.
