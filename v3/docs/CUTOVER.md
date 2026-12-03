# V3 Cutover Runbook — `v3/repo` → eski yayın yolu

Bu belge cutover'ın **kapı listesidir**; uygulanmış bir geçişi anlatmaz.
Kaynaklar: `v3/docs/PACKAGING.md` (§2, §4, §5, §7, §8), `v3/docs/CI.md` (§2.4, §5),
`v3/data/flavors.json`, `v3/docs/V3-MIMARI.md` (§9.6).

> **Bugünkü gerçek (kanıt):** `v3/repo/` boştur (`find v3/repo -maxdepth 2` yalnız dizini döndürdü);
> `pulsar3 build/publish` henüz uygulanmadı, çağrıldığında exit 3 verir (`CI.md` §1, §7).
> `v3/schemas/` altında yalnız `source.schema.json` vardır; repo index'i için JSON Schema dosyası yoktur.
> Bu yüzden aşağıdaki adımlar **şimdi koşturulamaz**; P0 kapısı açılmadan başlanmaz.

## 0. Değişmezler

| Öğe | Değer |
|---|---|
| Paketler | `eu.kanade.tachiyomi.extension.all.pulsar.tr`, `.tr18`, `.global`, `.global18` |
| İmza parmak izi (SHA-256) | `55468803fc00aa073be9f40599d28644207688a447672934df661c57207b50f6` |
| Kök URL'ler | `.../main/index.min.json`, `.../main/repo.json`, `.../main/apk/<pkg>.apk`, `.../main/icon/<pkg>.png` |
| Ayna hedefleri | depo kökü (`index.min.json`, `repo.json`, `apk/`, `icon/`) + `pulsar-v2/repo/` |
| Dokunulmaz | `jar/`, `pulsar-video/`, tüm v2/v1 kodu ve verisi |

- Depo adresi `repo.json > meta.website` = `https://github.com/Pulsariums/pulsar-trmangahub`.
- `v3/repo/` git dışıdır (`v3/.gitignore`); yayına girmesi için kök/ayna yollarına kopyalanıp
  ayrı bir "mirror commit" ile commit edilir. Commit'i operatör atar; bu runbook'u yazan ajan atmaz.
- Cutover boyunca **tek yayıncı** vardır: v2 yayın hattı dondurulur, aynaları ezmesine izin verilmez
  (`PACKAGING.md` §8.5).

## 1. Ön koşullar (P0–P6)

Her kapı geçmeden sonrakine geçilmez; düşen kapı cutover'ı durdurur.

| # | Kapı | Komut / kanıt | Geçme ölçütü |
|---|---|---|---|
| P0 | V3 APK üretilmiş ve doğrulanmış | `find v3/repo -type f` | §2'deki 4 APK + `index.min.json` + `repo.json` + 4 ikon var |
| P1 | Paket adları sabit | `jq -r '.[].pkg' v3/repo/index.min.json \| sort` | Tam 4 satır, §0'daki adlarla birebir |
| P2 | İmza parmak izi aynı | `jq -r '.meta.signingKeyFingerprint' v3/repo/repo.json` | §0'daki 64 hex ile birebir |
| P3 | versionCode yayından büyük | §6 K5 komutu | Yeni kod > canlı en büyük kod; dört pakette tek kod |
| P4 | Anahtar hazır | `ls signing/pulsar.keystore` | Dosya var; CI secret'ları (`V3_KEYSTORE_BASE64`, `V3_KEYSTORE_PASS`) tanımlı |
| P5 | Tek yayıncı | v2 yayın workflow'u devre dışı / dondurulmuş | Cutover penceresinde v2 publish koşmuyor |
| P6 | Temiz çalışma ağacı | `git status --porcelain` | Boş; aynalama commit'i başka değişiklik taşımaz |

P3'te canlı kod okunamazsa (ağ/ayrıştırma hatası) cutover durur; sayı tahmin edilmez.
Bu belge yazılırken canlı index okunmadı (v2 verisi okuma yasağı), bu yüzden **beklenen kod sayısı yazılmadı**.

## 2. Build → doğrula

Build yalnız `v3-yayin` workflow'undan, `environment: v3-yayin` onayıyla ve aynı `sources.json`
sha256'sıyla yapılır (`CI.md` §2.4, G6). Elle `pulsar3 build` çağrısı cutover provası sayılmaz.

```bash
v3/tools/target/release/pulsar3 build \
  --flavor all --dataset v3/data/sources.json \
  --signing signing/ --out-dir v3/repo
```

`build` exit 5 → dur. Çıktı `v3/repo/` düzeni (`PACKAGING.md` §7):

```
index.min.json  repo.json  source_map.json
apk/eu.kanade.tachiyomi.extension.all.pulsar.{tr,tr18,global,global18}.apk
icon/eu.kanade.tachiyomi.extension.all.pulsar.{tr,tr18,global,global18}.png
```

### 2.1 Index yapısal doğrulaması

Repo index'i için JSON Schema dosyası yok; kontrol `PACKAGING.md` §5 şablonuna karşı `jq` ile yapılır.

```bash
cd v3/repo
jq -e 'type=="array" and length==4' index.min.json
jq -e 'all(.[]; (.apk == ("apk/" + .pkg + ".apk")) and (.apk|startswith("/")|not))' index.min.json
jq -e '([.[].pkg] | sort) == ([
  "eu.kanade.tachiyomi.extension.all.pulsar.global",
  "eu.kanade.tachiyomi.extension.all.pulsar.global18",
  "eu.kanade.tachiyomi.extension.all.pulsar.tr",
  "eu.kanade.tachiyomi.extension.all.pulsar.tr18"] | sort)' index.min.json
jq -e '[.[].code] | unique | length == 1' index.min.json
jq -e 'all(.[]; (.version|test("^3\\.[0-9]+\\.[0-9]+$")) and ((.version|split(".")[2]) == (.code|tostring)))' index.min.json
jq -e 'all(.[]; if (.pkg|test("18$")) then .nsfw==1 else .nsfw==0 end)' index.min.json
jq -e 'all(.[]; (.sources|type=="array") and (.sources|length>0))' index.min.json
```

- `apk` değeri URL değil, depo köküne göre göreli yoldur.
- Index'te zaman damgası/sayaç/build bilgisi bulunmaz; alan sırası §5'teki gibidir.
- `repo.json`: `jq -e 'keys==["index_v2","meta"] and .index_v2==null' repo.json`.
- Dosya bütünlüğü:

```bash
jq -r '.[] | .apk, ("icon/" + .pkg + ".png")' index.min.json |
while read -r f; do test -f "$f" || echo "EKSIK $f"; done
```

Çıktı boş olmalı. `index` dışında `apk`/ikon fazlalığı yayını durdurmaz ama raporlanır.

### 2.2 İmza doğrulaması

```bash
for f in apk/*.apk; do
  apksigner verify --print-certs "$f" |
    grep -qi 'SHA-256 digest: 55468803fc00aa073be9f40599d28644207688a447672934df661c57207b50f6' ||
    echo "IMZA FARKLI: $f"
done
```

Çıktı boş olmalı. Tek uyuşmazlıkta yayın durur; "Untrusted" paket çıkmaz (`PACKAGING.md` §4.4).
Parmak izi `repo.json`'a APK'dan yazılır, elle girilmez.

## 3. Aynalama (tek kaynak, iki hedef)

Kaynak daima `v3/repo/`'dur; iki hedef aynı koşuda, aynı baytlardan yazılır.

```bash
# 0) Önceki durumu kaydet (geri alma referansı)
mkdir -p /tmp/cutover
sha256sum index.min.json repo.json apk/*.apk icon/*.png 2>/dev/null > /tmp/cutover/pre-root.sha
find pulsar-v2/repo -type f -print0 2>/dev/null | xargs -0 sha256sum > /tmp/cutover/pre-ayna.sha

# 1) Kök (git'li yayın yolu): yalnız dört yayın öğesi
cp -f v3/repo/index.min.json ./
cp -f v3/repo/repo.json ./
cp -f v3/repo/apk/eu.kanade.tachiyomi.extension.all.pulsar.*.apk apk/
cp -f v3/repo/icon/eu.kanade.tachiyomi.extension.all.pulsar.*.png icon/

# 2) Eski yayın yolu: v3/repo'nun tamamı
rsync -an --delete v3/repo/ pulsar-v2/repo/     # önce kuru koşu; silinecekleri göster
rsync -a  --delete v3/repo/ pulsar-v2/repo/     # onay sonrası
```

Karar tablosu:

| Durum | Davranış |
|---|---|
| `rsync -n` silinecek dosya listeliyor | Dur, listeyi operatöre göster; onay yoksa `--delete` kullanma |
| Kök `apk/` veya `icon/` içinde dörtlü dışında dosya var | Silme; raporda "fazlalık" olarak yaz |
| `v3/repo/source_map.json` var | `pulsar-v2/repo/` ile birlikte köke de kopyala (`PACKAGING.md` §5 "yayına girer"); §8 listesinde adı geçmediği için bu bir açık noktadır, sahip onayı iste |
| `v3/repo`'da §2 dışı dosya var | Kopyalama, dur ve raporla |

Bayt eşliği kanıtı:

```bash
for f in index.min.json repo.json apk/*.apk icon/*.png; do
  cmp -s "v3/repo/$f" "$f" || echo "KOK FARK: $f"
  cmp -s "v3/repo/$f" "pulsar-v2/repo/$f" || echo "AYNA FARK: $f"
done
```

Commit (operatör, ayrı ve tek amaçlı):

```bash
git add index.min.json repo.json apk/ icon/ pulsar-v2/repo
git diff --cached --name-only | grep -vE '^(index\.min\.json|repo\.json|apk/|icon/|pulsar-v2/repo/)' && echo "KAPSAM DISI" && exit 1
git commit -m "cutover: v3 repo mirror (code $(jq -r '.[0].code' v3/repo/index.min.json))"
git push origin main
MIRROR_COMMIT=$(git rev-parse HEAD)
```

`jar/` ve `pulsar-video/` bu commit'e girmez.

## 4. Kullanıcı etkisi

- URL ve istemcideki depo adresi **değişmez**; kullanıcı yeni link eklemez.
- Mihon / Kototoro: Ayarlar → Depolar → "Depoları yenile" (yenileme yoksa uygulamayı yeniden aç).
  Güncelleme versionCode artışından görünür, `version` metninden değil.
- "Untrusted" görülürse: (a) depoyu sil + yeniden ekle, (b) ilgili paketi kaldır + yeniden kur.
  Bu, kurulu paketin imzası `repo.json` parmak izinden farklı demektir; doğru anahtar kullanıldıysa
  görülmemesi gerekir. Görülürse cutover değil imza olayı kabul edilir, yayın durdurulur.
- Depo yenilenmezse eski `index.min.json` istemci önbelleğinden okunur; GitHub raw önbelleği
  birkaç dakika gecikebilir. Bu bir hata değildir; K1 ile canlı URL doğrulanır.

## 5. Geri alma

Tetik: K1–K6'dan biri düşerse, kullanıcıda yaygın Untrusted/parse hatası çıkarsa veya sahip karar verirse.

```bash
git revert --no-commit "$MIRROR_COMMIT"
git commit -m "rollback: cutover geri alındı"
git push origin main
```

- `git revert` seçildi çünkü aynalama commit'i dosya **eklemiş** olabilir; `git checkout <önceki> --`
  eklenen dosyaları silmez, revert siler.
- Revert sonrası doğrulama: kökteki dört öğenin sha256'sı `/tmp/cutover/pre-root.sha` ile,
  `pulsar-v2/repo` içeriği `/tmp/cutover/pre-ayna.sha` ile eşleşmeli. Ek dosya kalmamalı.
- Revert commit'i de yayına girer (raw `main` HEAD'i okur); ardından K1–K6 yeniden koşulur.
- Önceki tam çıktı en az bir yayın turu saklanır (`PACKAGING.md` §8.7). Cutover commit'i bu yüzden
  tek başına ve geri alınabilir olmalıdır; squash/amend edilmez.

## 6. Kontrol listesi (cutover sonrası, kanıt zorunlu)

| # | Kontrol | Komut | Geçme |
|---|---|---|---|
| K1 | URL 200 | `curl -fsS -o /dev/null -w '%{http_code}\n' https://raw.githubusercontent.com/Pulsariums/pulsar-trmangahub/main/index.min.json` | `200` |
| K2 | Index parse | `curl -fsS <K1 URL> \| jq -e 'type=="array"'` | exit 0 |
| K3 | Paket sayısı | `curl -fsS <K1 URL> \| jq 'length'` | `4` |
| K4 | Parmak izi | `curl -fsS .../repo.json \| jq -r '.meta.signingKeyFingerprint'` | §0 değeri |
| K5 | versionCode monoton | `NEW=$(jq -r '.[0].code' v3/repo/index.min.json); LIVE=$(curl -fsS <K1 URL> \| jq '[.[].code]\|max'); test "$NEW" -gt "$LIVE"` | exit 0 |
| K6 | Kaynak sayısı raporu | `jq -r '.[] \| "\(.pkg) \(.sources\|length)"' v3/repo/index.min.json` | 4 satır; sayılar rapora yazılır, hedef sayı uydurulmaz |

Ek: `apk/<pkg>.apk` ve `icon/<pkg>.png` için dört URL de 200 dönmeli; `pulsar-v2/repo/` bayt-eşliği
§3'teki `cmp` döngüsüyle bir kez daha kanıtlanır.

## 7. Yasaklar ve açık noktalar

Yasak:

- v2/v1 kodu veya verisi okumak/değiştirmek; `pulsar-v2/` altında aynalama hedefi dışına yazmak.
- `jar/` ve `pulsar-video/` dizinlerine dokunmak.
- Yeni link zorunlu kılmak, eski URL'yi değiştirmek veya yönlendirmek.
- `v3/repo/`'yu commit etmek (git dışıdır); aynalama commit'ine başka değişiklik katmak.
- İki hattın aynı anda yayın yapması; cutover penceresinde v2 publish koşmak.

Açık / doğrulanmayan:

- `source_map.json`'un kök yayına girip girmediği: `PACKAGING.md` §5 "girer", §8 ayna listesi
  saymaz. **DOĞRULANMADI**, sahip kararı gerekir.
- canlı `index.min.json`'un bugünkü en büyük `code` değeri ve paket listesi: v2 verisi okuma
  yasağı nedeniyle bu görevde okunmadı. **DOĞRULANMADI.**
- `pulsar-v2/repo/` içeriği ve mevcut dosya listesi: bu görevde okunmadı. **DOĞRULANMADI.**
- Build/publish komutlarının bugün çalışmadığı `CI.md` §1/§7'de yazılı; cutover P0 açılmadan başlamaz.
