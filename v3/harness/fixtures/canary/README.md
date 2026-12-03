# QA Canary Fixture (Q1)

Negatif kontrol fixture'ı. Amaç: QA kapısının **her zaman yeşil yanmadığını** kanıtlamak
(`v3/docs/QA-MATRIX.md` §1.5, §2 Q1 satırı, R-20).

## Kullanım

- **Normal matris koşusunda kullanılmaz.** Bu dizin ne canlı site kopyasıdır ne de gerçek
  senaryo girdisidir; `paradox/` fixture'ıyla karıştırılmamalıdır.
- Yalnız **kapı testinde** `expect_fail` ile koşulur: kapı bu fixture'da `FAIL` üretmek
  zorundadır. Kapı `PASS` dönerse kapı bozuktur ve (R-20 uyarınca) hiçbir PASS sayılmaz.

## Beklenen sonuç

| Alan | Değer |
|---|---|
| `canary` | `true` |
| `expected_verdict` | `FAIL` |
| `expected_reason` | `list.cards=0` |

`listing.html` içinde `.listing` kabı vardır fakat **kart sayısı 0**'dır; ayrıca gezinme
bağlantıları kart sayımına girmemelidir (R-08). Böylece "boş liste = FAIL" eşiği
(`QA-MATRIX` §3.1) gerçekten sınanır.

## Dosyalar

- `listing.html` — bilerek boş liste; canary olduğu başlıkta ve yorumda açıkça yazılı.
- `manifest.json` — `canary`, `expected_verdict`, `expected_reason` ve dosya `sha256`/`bytes`.

## Sahiplik

Fixture'ı üreten: rol 08. Doğrulayan: rol 13. Kapıyı çalıştıran: CI (rol 11).
`QA-MATRIX` §4: fixture'ı doğrulayan kendi ürettiği fixture'ı PASS ilan edemez.

## Bütünlük kontrolü

```bash
sha256sum v3/harness/fixtures/canary/listing.html
# manifest.json içindeki files[0].sha256 ile eşleşmeli
```
