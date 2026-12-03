# V3 CI — Pulsar Engine

Bu belge V3'ün CI tasarımıdır. Yalnız `v3/` ağacına yazar; `pulsar-v2/**`,
kök `apk/`, `icon/`, `index.min.json`, `repo.json` ve mevcut `.github/workflows/*.yml`
dosyalarına dokunmaz. Mevcut workflow'lardan yalnız **mekanizma** (runner, cache,
artifact, commit kalıbı) örnek alınmıştır; yol ve isim kopyalanmamıştır.

Kaynaklar: `v3/docs/PULSAR3-CONTRACT.md` (komut sözleşmesi), `v3/docs/V3-MIMARI.md`
(boru hattı ve kanıt kuralı), `v3/data/upstreams.json`, `v3/data/flavors.json`,
`v3/tools/src/main.rs`, `v3/.gitignore`.

> **Bugünkü gerçek:** `pulsar3` yalnız `inspect` ve `map-engines` komutlarını
> uygular; `probe, ingest, merge, verify, build, diff, publish` çağrıldığında
> "henüz Phase 1'de uygulanacak" yazıp **exit 3** verir (`v3/tools/src/main.rs:26-29`).
> `v3/data/sources.json` henüz yok; `v3/data/` altında yalnız `upstreams.json`,
> `flavors.json`, `engines.json` var. Bu yüzden aşağıdaki workflow'lar Phase 1
> tamamlanana kadar **bilinçli olarak kırmızıdır**; yeşile dönmeleri komutların
> uygulanmasına bağlıdır. Bu belge uygulanmış bir CI'yi anlatmaz, tasarımı anlatır.

## 1. Workflow listesi ve trigger

Dört yeni dosya; hiçbiri mevcut workflow'ları çağırmaz, hiçbiri onlar tarafından
çağrılmaz.

| Dosya | Ad | Trigger | Amaç |
|---|---|---|---|
| `.github/workflows/v3-dogrula.yml` | V3: doğrula | `pull_request` ve `push` — `paths: v3/**` | Çevrimdışı kapı: derle, şema/verify, imzasız build |
| `.github/workflows/v3-veri.yml` | V3: veri | `schedule` (günlük 03:41 UTC), `workflow_dispatch` | ingest → merge → verify → diff → probe → verify; snapshot commit |
| `.github/workflows/v3-probe.yml` | V3: tam probe | `schedule` (haftalık Pazar 04:41 UTC), `workflow_dispatch` | Tüm adım matrisiyle canlı probe; raporu artifact + `v3/data/probe/` |
| `.github/workflows/v3-yayin.yml` | V3: yayın | yalnız `workflow_dispatch` (girdi: `flavor`, `veri_run_id`) | Doğrulanmış artifact'ı indir, imzalı build, `v3/repo` + Release artifact |

Kurallar:

- `paths: v3/**` sayesinde v1/v2 değişiklikleri bu workflow'ları tetiklemez.
- `v3-yayin.yml` etiketle (`tag`) veya `push` ile **tetiklenmez**; yayın daima elle
  ve korumalı `environment: v3-yayin` onayıyla başlar.
- Tüm workflow'larda `concurrency` grubu `v3-*`; `cancel-in-progress: false`
  (veri commit'i ve yayın yarıda kesilmez).
- Runner: `ubuntu-latest`. Cihaz/ADB probe'u bu belgenin kapsamı dışındadır
  (`HARNESS-DEVICE.md` yok); cihaz sonucu ayrı ve manuel işlenir, **yayın kapısı değildir**.

## 2. Adım sırası ve komutlar

### 2.1 İstenen sıra ile çalışabilir sıra

Görev sırası `probe → ingest → verify → build → publish` olarak istendi. Sözleşme
`probe`'un girdisini `--dataset` yani `sources.json` yapıyor
(`PULSAR3-CONTRACT.md` §5) ve §13 sırası
`ingest → merge → verify → diff → probe → verify → build → publish`.
Bu yüzden probe, taze `sources.json` üretilmeden **anlamlı biçimde** koşamaz.
Bu belge sözleşmedeki sırayı uygular; probe'u ingest'ten öne almak için yeni bir
"upstream erişim kontrolü" adımı **icat edilmemiştir**. İstenen adların eşlemesi:

| İstenen | Bu belgede |
|---|---|
| probe | `pulsar3 probe` (ingest+merge+verify sonrası, iki kez: günlük/haftalık) |
| ingest | `pulsar3 ingest` + `pulsar3 merge` |
| verify | `pulsar3 verify` (probe öncesi ve sonrası) |
| build | `pulsar3 build` (`v3-yayin`, imzalı; PR'da `--no-sign`) |
| publish | `pulsar3 publish --confirm` (`v3-yayin`, environment onayı sonrası) |

### 2.2 Hazırlık (her workflow)

```bash
cargo build --release --manifest-path v3/tools/Cargo.toml

PIN=$(jq -r '.upstreams[] | select(.id=="keiyoushi-source") | .commit' v3/data/upstreams.json)
git clone --filter=blob:none https://github.com/keiyoushi/extensions-source .work/v3/keiyoushi-source
git -C .work/v3/keiyoushi-source checkout "$PIN"

v3/tools/target/release/pulsar3 inspect
v3/tools/target/release/pulsar3 map-engines \
  --source .work/v3/keiyoushi-source --commit "$PIN" --out v3/data/engines.json
```

`PIN`, `upstreams.json` içindeki `keiyoushi-source.commit` değeridir; workflow
`main` HEAD'ini değil bu pini kullanır. `map-engines` çıktısındaki
`generated_at_unix` her koşuda değişir; determinizm için `--now` pini sözleşmede
henüz yok (§4, §14).

### 2.3 Veri aşaması (`v3-veri`)

```bash
NOW=$(date -u +%s)
UTC=$(date -u +%Y-%m-%dT%H-%M-%SZ)

v3/tools/target/release/pulsar3 ingest \
  --adapter keiyoushi-source \
  --source .work/v3/keiyoushi-source --commit "$PIN" \
  --lang tr --now "$NOW" \
  --out v3/data/pool/keiyoushi-source.json \
  --snapshot-dir v3/data/snapshots

v3/tools/target/release/pulsar3 merge \
  --inputs 'v3/data/pool/*.json' \
  --out v3/data/sources.json --snapshot-dir v3/data/snapshots --now "$NOW"

v3/tools/target/release/pulsar3 verify \
  --dataset v3/data/sources.json --schema v3/schemas/source.schema.json \
  --max-age-hours 168 --json > v3/data/verify-before-probe.json

# ilk koşuda önceki snapshot yoksa diff atlanır
v3/tools/target/release/pulsar3 diff \
  --from <önceki-snapshot> --to <yeni-snapshot> \
  --fail-on-regression --out "v3/data/diffs/${UTC}.json"

v3/tools/target/release/pulsar3 probe \
  --dataset v3/data/sources.json --flavor tr \
  --steps list,scroll2,search,filters,cover,chapters,pages,images \
  --timeout-ms 15000 \
  --out "v3/data/probe/${UTC}.json" --update-dataset

v3/tools/target/release/pulsar3 verify \
  --dataset v3/data/sources.json --schema v3/schemas/source.schema.json \
  --max-age-hours 168 --json > v3/data/verify-after-probe.json
```

- `verify` exit 4 → sonraki adımlar çalışmaz.
- `diff` exit 4 → probe/build/publish çalışmaz; gerileme insan onayı ister.
- `probe` exit 4 → veri sonucudur (çalışma hatası değil), rapor artifact'a girer;
  sonraki `verify` düşen `primary` yüzünden 4 dönerse yayın durur.
- `probe`/`ingest`/`merge` bugün exit 3 verir; workflow bunu
  `::error::pulsar3 komutu henüz uygulanmadı (PULSAR3-CONTRACT §5)` olarak raporlar.

Başarılı koşuda yalnız şu yollar commit edilir:

```
v3/data/sources.json
v3/data/pool/
v3/data/snapshots/
v3/data/diffs/
v3/data/probe/
v3/data/engines.json
```

Commit kimliği mevcut bot kalıbıyla aynıdır (`pulsar-trmangahub-bot` yerine V3 için
`pulsar-v3-bot`); `git add` listesi açıkça bu yollarla sınırlanır, `git add -A` yok.

### 2.4 Yayın aşaması (`v3-yayin`)

1. `actions/download-artifact@v4` ile `v3-veri-<veri_run_id>` artifact'ı indirilir
   (`run-id`, `github-token` ile; üçüncü taraf action yok).
2. İndirilen `sources.json` üzerinde `verify` ve son `diff` yeniden koşulur.
3. `sha256sum v3/data/sources.json` alınır; build ve publish aynı dosyayı kullanır.
4. Build:

```bash
v3/tools/target/release/pulsar3 build \
  --flavor "$FLAVOR" --dataset v3/data/sources.json \
  --signing signing/ --out-dir v3/repo

v3/tools/target/release/pulsar3 publish \
  --flavor "$FLAVOR" --dataset v3/data/sources.json \
  --snapshot <en-yeni-snapshot> --to-dir v3/repo --confirm
```

- `build` exit 5 → publish çalışmaz.
- `publish` varsayılanı `--dry-run`'dır; `--confirm` yalnız environment onayından
  sonra verilir. Sözleşme gereği commit/push yapmaz.
- `v3/repo/` `.gitignore` içindedir (`v3/.gitignore`); bu yüzden çıktı depoya
  commit edilmez, artifact (ve ileride Release asset) olarak taşınır. Genel yayın
  URL'si/cutover W39'un işidir; bu belge kök `index.min.json`/`repo.json`'a yazmaz.

## 3. Secret'lar

| Ad | Zorunlu | Kullanan | Not |
|---|---|---|---|
| `V3_KEYSTORE_BASE64` | yayın build'inde evet | `v3-yayin` | Aynı sertifika parmak izini korumak için mevcut `signing/pulsar.keystore` dosyasının base64'ü. Runner'da `$RUNNER_TEMP/v3-signing/` altına çözülür. |
| `V3_KEYSTORE_PASS` | evet | `v3-yayin` | Keystore parolası. Mevcut parola `sign-repo.yml` içinde düz metindir; V3 bu değeri kopyalamaz, secret'tan okur. Değer bu belgeye yazılmamıştır. |
| `V3_KEY_PASS` | anahtar parolası farklıysa | `v3-yayin` | Boşsa `V3_KEYSTORE_PASS` kullanılır. |
| `GITHUB_TOKEN` | otomatik | tümü | PR: `contents: read`. `v3-veri`: `contents: write` (yalnız `v3/data` commit). `v3-yayin`: `contents: write` (artifact/Release). |
| `V3_UPSTREAM_TOKEN` | hayır | `v3-veri` | Yalnız GitHub API limiti sorun olursa; public klon için gerekmez. |

Kurallar:

- Secret değeri log'a basılmaz; `set -x` yok. Keystore çözümü `::add-mask::` ile
  maskelenir.
- Secret yoksa `v3-yayin` **imzasız yayın yapmaz**: build `--no-sign` yalnız
  `v3-dogrula` (PR) içinde kullanılır; yayın job'u secret yoksa exit 1 verir.
- İmza anahtarı değişirse Kototoro/Mihon "Untrusted" olur; bu yüzden V3 de
  `signing/pulsar.keystore` ile **aynı sertifikayı** kullanmak zorundadır
  (kanıt: `docs/IMZA-GUVEN-2026-11-30.md`, `sign-repo.yml` parmak izi denetimi).
- **Açık nokta:** sözleşmedeki `build` yalnız `--signing <dir>` bayrağını tanımlar;
  parolanın hangi env/bayrakla okunacağı yazılı değil. Yukarıdaki env adları
  öneridir; `pulsar3 build` uygulanırken sözleşmeye eklenmelidir.

## 4. Artifact ve cache

| Artifact | İçerik | Saklama | Üreten |
|---|---|---|---|
| `v3-veri-<run_id>` | `sources.json`, `engines.json`, yeni snapshot, diff, `verify-before/after-probe.json`, probe raporu | 14 gün | `v3-veri`, `v3-probe` |
| `v3-dogrulama-<sha>` | verify raporu, imzasız build çıktısı (varsa) | 7 gün | `v3-dogrula` |
| `v3-yayin-<flavor>-<run_id>` | APK, `index.min.json`, `repo.json`, ikonlar | 90 gün | `v3-yayin` |

Cache:

| Cache | Yol | Anahtar |
|---|---|---|
| Cargo | `~/.cargo/registry`, `~/.cargo/git`, `v3/tools/target` | `cargo-v3-${{ hashFiles('v3/tools/Cargo.lock') }}` |
| Gradle (build Gradle kullanırsa) | `~/.gradle/caches` | `gradle-v3-${{ hashFiles('v3/extension/**/*.gradle*', 'v3/**/gradle-wrapper.properties') }}` |

- `v3/data/**` ve `v3/repo/**` cache'lenmez; veri her koşuda yeniden üretilir.
- Gradle cache anahtarı bugün boş dönebilir: `v3/extension/` henüz yok
  (`v3/README.md` hedef ağacı gösterir, dizin mevcut değil). Build mekanizması
  `PACKAGING.md`'de tanımlanmadığı için cache yalnız hazırlık olarak yazıldı.
- Android SDK: `build-extension.yml`'deki gibi runner'ın ön kurulu SDK'sı kullanılır;
  V3 kendi SDK kurulum adımını eklemez.

## 5. Diff kapısı — doğrulanmamış kaynak yayına giremez

Kapılar sırayla; biri düşerse sonrakiler çalışmaz.

| # | Kapı | Komut/kanıt | Düşerse |
|---|---|---|---|
| G1 | Şema + değişmez | `pulsar3 verify` exit 0 | dur, artifact yükle, issue aç |
| G2 | Kanıtsız primary yok | `verify` (`--allow-unverified` **asla** verilmez) | dur |
| G3 | Gerileme yok | `pulsar3 diff --fail-on-regression` exit 0 | dur, insan onayı |
| G4 | Probe sonrası tazelik | ikinci `verify --max-age-hours 168` exit 0 | dur |
| G5 | Build sağlam | `pulsar3 build` exit 0 (exit 5 = derleme/imza) | publish yok |
| G6 | Aynı girdi | build ve publish aynı `sources.json` sha256'sını kullanır | dur |
| G7 | Yol sınırı | PR'da `git diff --name-only origin/main...HEAD \| grep -v '^v3/'` boş | dur |

- G6'da `dataset_sha` henüz `source.schema.json` içinde yok
  (`PULSAR3-CONTRACT.md` §14); şema alanı eklenene kadar dosya sha256'sı kullanılır,
  eklendikten sonra `dataset_sha` karşılaştırılır.
- G7 istisnasız: bir PR hem `v3/` hem `pulsar-v2/` değiştiriyorsa ayrılır. Yeni
  workflow dosyaları (`v3-*.yml`) bu PR'ın parçasıdır; mevcut workflow dosyaları
  değiştirilemez.
- `probe` exit 4 tek başına "çalışma hatası" değildir; ama `--update-dataset`
  sonrası `verify` G2'den düşerse yayın yine durur. Kanıtsız kaynak `test`
  paketinde kalır (`V3-MIMARI.md` §4), yayın paketine girmez.
- Yayın yalnız `main` üzerinden çalışan `v3-veri` artifact'ıyla yapılır; PR
  artifact'ı publish girdisi olamaz (`veri_run_id` işi `head_branch == main`
  kontrolünden geçer).

## 6. Manuel / zamanlanmış

| İş | Tip | Zaman | Onay |
|---|---|---|---|
| `v3-dogrula` | otomatik | her `v3/**` PR/push | yok |
| `v3-veri` | zamanlanmış | günlük 03:41 UTC | yok |
| `v3-probe` (tam matris) | zamanlanmış | Pazar 04:41 UTC | yok |
| `v3-veri` / `v3-probe` | manuel | istenen an (`workflow_dispatch`) | yok |
| `v3-yayin` | **manuel** | yalnız dispatch | `environment: v3-yayin` zorunlu reviewer |
| Cihaz/ADB probe | manuel | ayrı, `HARNESS-DEVICE.md` yok | yayın kapısı değil |

Saatler UTC'dir; mevcut workflow'lardaki gibi sabit dakika seçildi (dakika 41,
çakışmayı azaltmak için). Zamanlanmış koşu GitHub runner'ından çıkar; DPI/Cloudflare
nedeniyle `blocked` dönebilir. `probe`'un kendi `NetworkProfile`'unu kullanması
gerekir (`V3-MIMARI.md` §3). GitHub IP'leri engellenirse probe raporu yerelden
(`workflow_dispatch` ile artifact yükleme) beslenir; self-hosted runner **kurulmuş
değildir**, bu belge var olmayan bir runner'a dayanmaz.

## 7. Açık noktalar

1. `pulsar3` altı komutu uygulamadı (exit 3); workflow'lar Phase 1'e kadar kırmızı.
2. `v3/data/sources.json` yok; ilk `ingest`+`merge` üretmeden G1 çalışamaz.
3. `dataset_sha` şemada yok; G6 geçici olarak dosya hash'i kullanıyor.
4. `build` imza parolası sözleşmede tanımsız; env önerisi §3'te.
5. `PACKAGING.md` yok; flavor paket kimliği/versionCode/ikon kuralları CI'ye
   bağlanmadı. `build` yalnız sözleşmedeki bayraklarla çağrılıyor.
6. `v3/repo/` git dışı olduğu için yayın çıktısının genel URL'si yok; cutover W39.
7. `probe` sözleşmede `main.rs` stub listesinde değil; Phase 1'de `match` koluna
   eklenmeli (`PULSAR3-CONTRACT.md` §14).
