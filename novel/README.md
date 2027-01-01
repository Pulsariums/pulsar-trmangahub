# Pulsar Novel Pilot

Bu dizin, Pulsar Novel pilot plugin'inin yayın dizinidir. Pilot olduğu için **cihaz testi yapılmamıştır**; yalnızca JVM üzerinde canlı test edilmiş ve paket doğrulanmıştır. Kototoro içinde uçtan uca bir kurulum ve okuma testi bu sürümde denenmemiştir.

## Kurulum

Kototoro → Ayarlar → Remote Sources ekranında şu adreslerden birini ekleyin:

- Plugin (jar):
  `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel/plugin.jar`
- Kaynak indeksi (index.min.json):
  `https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/novel/index.min.json`

`plugin.jar` veya `index.min.json` ham URL'si doğrudan kullanılır.

## Kaynaklar

| runtimeKey | Ad | Site | contentType |
|---|---|---|---|
| LNMAKINECEVIRI | Türkçe Novel Makine Çeviri | https://lnmakineceviri.blogspot.com/ | NOVEL |
| REZEROTURKCE | Re:Zero Türkçe | https://www.rezeroturkce.com/ | NOVEL |
| WEBNOVELOKU | Web Novel Oku | https://www.webnoveloku.com/ | NOVEL |
| SUNLIGHTNOVELS | Sunlight Novels | https://sunlightnovels.com/ | NOVEL |

Dört kaynak da `contentType: NOVEL` olarak tanımlıdır.

## Teknik Notlar

- `plugin.jar` içinde `classes.dex` bulunur (D8 ile derlenmiştir).
- Modül kaynağı `pulsar-novel/` dizinindedir.
- JVM canlı test sonuçları: LN list 30 / detay 119 / HTML 12186; RZ list 19 / detay 2 / HTML 31707; WNO list 7 / detay 11 / HTML 20341; SUN list 15 / detay 61 / HTML 5850.
- Bilinen sınırlar:
  - KSP yok.
  - LN tarafında 150 bölüm sınırı vardır.
  - RZ kaynağında `dizin.json` yapısı kırılgandır.
  - WNO listesi `/manga/` (7 öğe, sayfalama yok); SUN listesi ana sayfadaki 15 seri ve arama istemci tarafı başlık filtresiyle sınırlıdır.
  - Host classpath bağımlılığı vardır.

## Lisans

Bu pilot, `kototoro-parsers` (GPL-3.0) bağımlılığına dayanır. LNReader kaynağı MIT lisanslıdır ve yalnızca URL/selector referansı olarak kullanılmıştır. Hukuki inceleme yapılmamıştır; yayın öncesi ayrıca değerlendirilmelidir.

Not: `plugin.jar` sha256 değeri `index.min.json` içindeki `sha256` alanıyla eşleşmelidir; değişiklikte iki dosya birlikte güncellenir.
