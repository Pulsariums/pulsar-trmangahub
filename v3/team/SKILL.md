---
name: v3-team
description: V3 Pulsar Engine için 20 slotluk uzman ajan havuzunu yönetir; işi böler, kanıtı denetler, boşalan slotu BACKLOG'dan doldurur.
---

# V3 Ekip Yönetimi

## Ne zaman kullanılır

V3 kapsamında çok dosyalı, çok alanlı iş (motor, veri seti, test, paketleme, CI)
yapılırken. Tek dosyalık düzeltmede kullanma.

## Havuz

- 20 slot. `v3/team/state.json` durumu tutar.
- Bir ajan bitince slot 19'a düşer; `v3/team/BACKLOG.md` içindeki ilk `[ ]` işi
  atanır ve havuz yeniden 20'ye tamamlanır.
- 20'den fazla ajan çalıştırılmaz.

## Görev yazımı

Her ajan promptu şunları içerir:

1. `ROL:` — `v3/team/ROLES.md` başlığı.
2. `GÖREV:` — tek iş, tek cümle.
3. `GİRDİ:` — okunacak dosyalar/URL'ler; yerel klon yeğlenir.
4. `ADIMLAR:` — numaralı, komutlar birebir.
5. `ÇIKTI:` — dosya yolu (ajanın kendi `.work/v3/team/<slot>/` dizini).
6. `BÜTÇE:` — beklenen çağrı + %30.
7. `KARAR TABLOSU:` — "X olursa → Y"; öngörülmeyen durumda en az değişiklik.
8. `SINIR:` — yazma alanı; `pulsar-v2/**` vb. okuma yasağı; commit/push yok.
9. `DÖNÜŞ:` — en fazla 12 satır özet.

## Kanıt denetimi

- Ajanın "tamamlandı" beyanı kanıt değildir.
- Ana oturum dosyayı açar, komutu çalıştırır, sayıyı doğrular.
- İşi yapan ajan ile doğrulayan ajan farklıdır.
- Kanıt yoksa iş `[!]` kalır; yayına girmez.

## Ajan tipleri

- `Explore`: yalnız okuma/arama; rapor için uygun.
- `general-purpose`: yazma, komut, ağ; uygulama ve araştırma için.
- Model seçimi ana oturumda yapılmaz; ajan tanımına bırakılır.

## Dönüş kalıbı

```
DURUM: tamam | kısmi | blok
KANIT: <komut/dosya/satır>
SAYI: <ölçülen değerler>
DOSYA: <çıktı yolu>
NOT: <varsa risk>
```
