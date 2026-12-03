# V3 Ajan Ekibi

Amaç: V3'ü 20 kişilik uzman ajan havuzuyla hızlandırmak; her çıktı bağımsız bir
doğrulayıcıyla denetlenir. Ana oturum karar verir, görev metnini yazar, kanıtı denetler.

## Havuz kuralı

- Toplam slot: **20** (`state.json`).
- Bir ajan bitince slot **19'a düşer**; ana oturum sıradaki backlog işini atayıp
  havuzu yeniden **20'ye tamamlar**.
- Aynı anda 20'den fazla ajan çalıştırılmaz.
- Her ajan yalnız kendi `.work/v3/team/<slot>/` klasörüne yazar. Paylaşılan dosya yok.
- Commit, push, deploy, silme yok. Yalnız okuma + kendi çıktısı.

## Kanıt kuralı

- Ajanın "tamamlandı/çalışıyor" beyanı kanıt değildir.
- Kanıt: komut çıktısı, dosya içeriği, HTTP durum/kod, ölçülen sayı.
- İşi yapan ajan ile doğrulayan ajan farklıdır. Doğrulayıcı yalnız okur ve komut çalıştırır.
- Görülmeyen değer yazılmaz; `BULUNAMADI` yazılır.

## Görev yazım kalıbı

Her görev şu alanları taşır:

```
ROL: <ROLES.md başlığı>
GÖREV: tek iş
GİRDİ: okunacak dosyalar/URL'ler
ADIMLAR: 1..N (komutlar birebir)
KARAR TABLOSU: X olursa -> Y
BÜTÇE: azami araç çağrısı
ÇIKTI: dosya yolu + en fazla 12 satır özet
SINIR: yazma alanı, yasaklar
```

## Akış

1. Ana oturum `BACKLOG.md`'den iş seçer, role göre prompt yazar.
2. 20 ajan arka planda başlar.
3. Bitince: ana oturum kanıtı okur; gerekirse doğrulayıcı ajana verir.
4. Slot boşalınca sıradaki iş atanır; havuz 20'de tutulur.
