# pulsar3 — komut sözleşmesi

Bu belge `v3/tools` içindeki `pulsar3` ikilüsünün komut yüzeyini tanımlar.
İki bölüm vardır:

- **UYGULANDI**: davranışı `v3/tools/src/main.rs` kaynağından okunmuştur.
- **ÖNERİLDİ**: Phase 1 için imza taslağıdır; bugün `main.rs` bu komutlarda
  yalnızca "henüz uygulanmadı" mesajı verip çıkar.

`v3/docs/DATASET-MODEL.md` bu depoda **vardır** (791 satır, `wc -l`). Veri modelinin kanonik
kaynağı bu dosyadır; `v3/docs/V3-MIMARI.md` §4-5 ve `v3/schemas/source.schema.json` onu
tamamlar. Aşağıdaki veri alanları bu belgelerden alınmıştır; uydurulmuş alan yoktur.

## 1. Genel CLI kuralları

```
pulsar3 <komut> [--bayrak <değer> ...]
```

- Komut adı ilk argümandır; positional argüman yoktur. Tüm girdiler `--ad` + değer.
- Argüman yoksa `help` basılır, **exit 2**.
- `-h`, `--help`, `help` → yardım, **exit 0**.
- Bilinmeyen komut → stderr'e `bilinmeyen komut`, yardım, **exit 2**.
- Repo kökü: cwd'den yukarı doğru `v3/data` dizini aranır. Bulunamazsa
  `repo kökü bulunamadı (v3/data yok)` hatası, **exit 1**. (main.rs:60-70)
- Varsayılan yollar repo köküne görelidir (`<kök>/v3/data/...`).
- Çıktı dosyası yazılırken üst dizin yoksa oluşturulur (main.rs:272-274).

Mevcut sözleşme açığı (bilinçli olarak kaydedildi):

| Durum | Bugünkü kod | Hedef |
|---|---|---|
| `map-engines` bilinmeyen bayrak | 1 (`Err`) | 2 |
| `map-engines --source` eksik | 1 (`Err`) | 2 |
| `inspect` fazladan argüman | yok sayılır (`_args`) | 2 (öneri) |

## 2. Komut özeti

| Komut | Durum | Tek satır |
|---|---|---|
| `inspect` | UYGULANDI | upsteam/flavor envanterini stdout'a bas |
| `map-engines` | UYGULANDI | Keiyoushi TR sitelerini motorlara göre haritala, JSON yaz |
| `probe` | ÖNERİLDİ | endpoint sağlığını canlı ağdan ölç, kanıt yaz |
| `ingest` | ÖNERİLDİ | upstream adaptörünü ham endpoint havuzuna çevir |
| `merge` | ÖNERİLDİ | havuz + override → `sources.json`, primary seç |
| `verify` | ÖNERİLDİ | şema + değişmez + sağlık kapısı |
| `build` | ÖNERİLDİ | flavor paketi üret (APK + index) |
| `diff` | ÖNERİLDİ | iki snapshot'ı karşılaştır |
| `publish` | ÖNERİLDİ | doğrulanmış veri setini yayın dizinine taşı |

Not: `probe` `v3/team/ROLES.md` 07'de ve `V3-MIMARI.md` §7 test matrisinde geçer;
`V3-MIMARI.md` §2 boru hattı listesinde ve `main.rs` stub listesinde **yoktur**.
Bu sözleşme `probe`'u birinci sınıf komut sayar.

---

## 3. `inspect` (UYGULANDI)

**Amaç:** `v3/data/upstreams.json` ve `v3/data/flavors.json` içeriğini tablo olarak basar.

**Girdi:** yok. Argümanlar yok sayılır.

**Okunan dosyalar:** `<kök>/v3/data/upstreams.json`, `<kök>/v3/data/flavors.json`.
`upstreams[]` dizisi yoksa `upstreams dizisi yok`, `flavors[]` yoksa `flavors dizisi yok` hatası.

**Çıktı (stdout):**
```
V3 upstream envanteri
id                       repo                     type               license      role
...
Flavor'lar
  tr       lang=tr   nsfw=0 status=active
```
Kolonlar: upstream için `id, repo, type, license, role`; flavor için `id, lang, nsfw, status`.

**Dosya yazmaz.** **Exit:** 0 başarı, 1 okuma/parse hatası.

**Determinizm:** Girdi dosyaları sabitse çıktı bayt-bayt aynıdır (zaman damgası yok).

```bash
v3/tools/target/release/pulsar3 inspect
```

---

## 4. `map-engines` (UYGULANDI)

**Amaç:** `<source>/src/tr/<slug>/build.gradle.kts` dosyalarını tarayıp site→motor
haritasını JSON olarak yazar.

**Girdi:**

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--source <dir>` | evet | — | Keiyoushi kaynak ağacı; `<dir>/src/tr` aranır |
| `--out <json>` | hayır | `v3/data/engines.json` | çıktı yolu |
| `--commit <sha>` | hayır | `git -C <source> rev-parse HEAD` | upstream commit pin'i |

`<source>/src/tr` yoksa hata. `lib-multisrc` yoksa motor dizisi 0 sayılır.

**Çıktı (JSON, `schema_version: 1`):**

```jsonc
{
  "schema_version": 1,
  "generated_at_unix": 1796279582,   // koşu anı
  "upstream": "keiyoushi/extensions-source",
  "commit": "<sha>",
  "sites": [ { "slug","name","engine","lang","content_warning",
               "nsfw","base_url","lib_version","source_file" } ],
  "engines": [ { "id": "<motor>", "tr_sites": 27 } ],
  "totals": { "sites": 98, "direct": 36, "engines": 86 }
}
```

Çıkarım kuralları (main.rs:203-236):

- Dizin adı = `slug`; `src/tr/<slug>` altında `build.gradle.kts` okunur.
- `theme` bulunamazsa `engine = "direct"`; `name` yoksa `slug`.
- `ContentWarning.<X>` → `content_warning`; yoksa `UNSPECIFIED`; `NSFW` ise `nsfw=true`.
- `baseUrl` sonrası ilk `http...` değeri; `libVersion` tırnak içi değer.
- `totals.engines = max(lib-multisrc alt dizin sayısı, tekil motor sayısı)`.

Sıralama: siteler dizin yolu sırasıyla; motorlar `tr_sites` azalan, eşitlikte `id` artan.

**Determinizm:** `generated_at_unix` her koşuda değişir; `--commit` verilmezse commit de
git HEAD'e bağlıdır. Bu iki alan sabitlenmeden bayt-özdeş çıktı garanti edilmez.
Öneri: `--now <unix>` bayrağı ve/veya `dataset_sha` hesabında bu alanın dışlanması (§10).

**Exit:** 0 başarı, 1 I/O/parse/argüman hatası (mevcut), hedefte argüman hatası 2.

```bash
v3/tools/target/release/pulsar3 map-engines \
  --source .work/v3/keiyoushi-source \
  --commit "$(git -C .work/v3/keiyoushi-source rev-parse HEAD)" \
  --out v3/data/engines.json
```

---

## 5. `probe` (ÖNERİLDİ)

**Amaç:** Bir veya daha çok endpoint'i canlı ağdan `V3-MIMARI.md` §7 matrisine göre
ölçer ve kanıtı `health` alanına yazar. Ağa çıkan tek komuttur.

**Girdi:**

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--dataset <json>` | hayır | `v3/data/sources.json` | Source şeması belgesi |
| `--source-key <k>` | hayır | tümü | tek kaynak (`a\|tr\|manga`) |
| `--endpoint-id <id>` | hayır | tümü | tek endpoint |
| `--flavor <ad>` | hayır | `tr` | flavor süzgeci |
| `--steps <liste>` | hayır | `list,scroll2,search,filters,cover,chapters,pages,images` | koşulacak adımlar |
| `--timeout-ms <n>` | hayır | 15000 | istek zaman aşımı |
| `--jobs <n>` | hayır | 1 | eşzamanlı endpoint |
| `--out <json>` | hayır | `v3/data/probe/<UTC>.json` | rapor |
| `--update-dataset` | hayır | kapalı | `health` alanlarını dataset'e yaz |

Adım adları `V3-MIMARI.md` §7 ve §4 `evidence` anahtarlarıyla birebir aynıdır:
`list, scroll2, search, filters, cover, chapters, pages, images`.
`mirror.fallback` ve `cloudflare` ayrı adım olarak `--steps`'e eklenebilir.

**Çıktı:** rapor JSON'u; her endpoint için `health.state`
(`verified|blocked|unsupported|unknown`), `checked_at`, `evidence` (adım → gözlem).
`--update-dataset` verilirse ilgili endpoint `health` bloğu güncellenir, başka alan değişmez.

**Exit:** 0 = gerekli tüm adımlar geçti; 4 = en az bir endpoint/adım başarısız
(veri sonucudur, çalışma hatası değil); 1 = dosya/argüman hatası.
Bugün bu komut **exit 3** verir (stub).

**Determinizm:** Ağa bağlı olduğu için deterministik değildir. Rapor `checked_at`
taşır; `dataset_sha` hesabına girmez (§10).

```bash
pulsar3 probe --source-key 'paradoxscans|tr|manga' --steps list,chapters,pages,images \
  --out v3/data/probe/2026-12-03T10-00-00Z.json
```

---

## 6. `ingest` (ÖNERİLDİ)

**Amaç:** Bir adaptörü çalıştırıp upstream'den **ham endpoint satırları** üretir.
Kaynak seçimi/primary burada yapılmaz (o `merge` işidir).

**Adaptörler** (`V3-MIMARI.md` §5): `keiyoushi-source`, `keiyoushi-apk`, `nyora-dd`,
`kotatsu-redo`, `kototoro-jar`, `v2-catalogue`, `manual-overrides`.
`nyora-dd` yalnız şema referansıdır; veri/kod kopyası üretmez.

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--adapter <ad>` | evet (tekrarlanabilir) | — | çalışacak adaptör |
| `--source <dir>` | adaptöre göre | — | yerel upstream ağacı |
| `--commit <sha>` | hayır | git HEAD | pin |
| `--lang <kod>` / `--flavor <ad>` | hayır | `tr` | süzgeç |
| `--now <unix>` | hayır | sistem saati | zaman damgası pin'i |
| `--out <json>` | hayır | `v3/data/pool/<adapter>.json` | ham havuz |
| `--snapshot-dir <dir>` | hayır | `v3/data/snapshots` | snapshot hedefi |

**Çıktı:** adaptör başına ham endpoint dizisi + her koşuda
`<snapshot-dir>/<UTC>.json`. Belge `generated_at_unix` ve `dataset_sha` taşır.

**Exit:** 0 başarı; 1 I/O/parse; 2 argüman; 3 uygulanmadı (bugün).
**Determinizm:** Girdi ağacı + `--commit` + `--now` sabitse çıktı ve `dataset_sha` aynıdır.
Adaptör sırası `--adapter` veriliş sırasına göre değil, sabit ada göre işlenir.

---

## 7. `merge` (ÖNERİLDİ)

**Amaç:** Ham havuzları ve `manual-overrides` katmanını birleştirip
`v3/schemas/source.schema.json` uyumlu `sources.json` üretir; her kaynak için
`primary` seçer.

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--inputs <glob/dir>` | hayır | `v3/data/pool/*.json` | havuzlar |
| `--overrides <json>` | hayır | `v3/data/overrides.json` | elle düzeltmeler |
| `--out <json>` | hayır | `v3/data/sources.json` | çıktı |
| `--snapshot-dir <dir>` | hayır | `v3/data/snapshots` | snapshot |
| `--now <unix>` | hayır | sistem saati | pin |

**Kurallar (V3-MIMARI.md §4):**

- Endpoint anahtarı `(repo, technique, parser_id|domain, lang)`; aynı anahtar tekilleşir.
- Kaynak kimliği `source_key = <normalize domain>|<lang>|<content_type>`.
- `primary` seçimi: lisans tercihi → `health.state=verified` → yetenek skoru →
  tazelik → teknik güvenilirliği.
- Kanıtsız endpoint yayına girmez; `flavors` içinde en fazla `test` alır.
- Repo güncellenince doğrulanmamış `primary` değişmez; endpoint geçmişi silinmez,
  `retired=true` işaretlenir.

**Çıktı sıralaması:** `sources[]` `source_key` artan; `endpoints[]` `id` artan.
Bu sıralama determinizmin parçasıdır.

**Exit:** 0; 1 I/O/şema; 2 argüman; 4 çelişkili override (aynı endpoint iki farklı
`primary` adayı); 3 uygulanmadı (bugün).

---

## 8. `verify` (ÖNERİLDİ)

**Amaç:** Veri setini yayına almadan önce şema ve değişmezlerle denetler.
Ağa çıkmaz.

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--dataset <json>` | hayır | `v3/data/sources.json` | denetlenecek belge |
| `--schema <json>` | hayır | `v3/schemas/source.schema.json` | şema |
| `--max-age-hours <n>` | hayır | 168 | `health.checked_at` tazeliği |
| `--allow-unverified` | hayır | kapalı | kanıtsız `primary` kabul |
| `--json` | hayır | kapalı | makine okunur rapor |

**Denetimler:**

1. Şema geçerliliği (`source.schema.json`).
2. `source_key` benzersizliği ve desen uyumu.
3. `primary` alanı `endpoints[].id` içinde var, `retired` değil.
4. `--allow-unverified` yoksa `primary` endpoint `health.state=verified`.
5. `dataset_sha` yeniden hesaplanır ve belgedekiyle eşleşir (§10).
6. `checked_at` yaşı `--max-age-hours` sınırında.

**Exit:** 0 geçti; 4 kural ihlali (her ihlal raporda kod + yol olarak listelenir);
1 dosya/parse; 2 argüman; 3 uygulanmadı (bugün).

---

## 9. `build` (ÖNERİLDİ)

**Amaç:** Flavor başına dağıtılabilir paket üretir (`V3-MIMARI.md` §6):
`tr`, `tr18`, `global`, `global18`. Paket = APK + repo index (Kototoro/Mihon formatı).

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--flavor <ad>` | evet | — | dört flavor'dan biri |
| `--dataset <json>` | hayır | `v3/data/sources.json` | gömülecek veri |
| `--out-dir <dir>` | hayır | `v3/repo` | çıktı (git dışı) |
| `--signing <dir>` | hayır | `signing/` | imza anahtarları |
| `--no-sign` | hayır | kapalı | yalnız test; yayın paketinde yasak |

**Ön koşul:** `verify` aynı dataset üzerinde geçmiş olmalı; geçmemişse build
başlamaz (exit 4).

**Çıktı:** `<out-dir>/<flavor>/` altında APK ve index; flavor süzgeci
`lang`+`nsfw` ile uygulanır (`flavors.json`).

**Exit:** 0; 1 I/O; 2 argüman; 4 ön koşul/şema; 5 derleme veya imzalama hatası;
3 uygulanmadı (bugün).

---

## 10. `diff` (ÖNERİLDİ) ve determinizm

**Amaç:** İki snapshot arasındaki farkı üretir. Snapshot'lar `ingest`/`merge`
tarafından `v3/data/snapshots/<UTC>.json` olarak yazılır (`V3-MIMARI.md` §5).

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--from <json>` | evet | — | eski snapshot |
| `--to <json>` | evet | — | yeni snapshot |
| `--format <json\|md>` | hayır | `json` | rapor biçimi |
| `--out <path>` | hayır | stdout | rapor |
| `--fail-on-regression` | hayır | kapalı | gerilemede exit 4 |

**Fark sınıfları:** `added`, `removed`, `changed`, `retired`, `primary_changed`,
`health_changed`. Gerileme = `removed`, `primary_changed` (verified→verified dışı)
veya `health_changed` (verified→blocked).

**Exit:** 0 fark yok veya gerileme yok; 4 gerileme + `--fail-on-regression`;
1 dosya; 2 argüman; 3 uygulanmadı (bugün).

**`dataset_sha` tanımı (öneri):** Kanonik JSON üzerinden SHA-256 —
anahtarlar sözlük sırasında, boşluksuz ayraç, UTF-8. Hesaba **girmeyen** alanlar:
`generated_at_unix`, `dataset_sha`'nın kendisi ve her endpoint'in `health.checked_at`
değeri. Böylece aynı veri farklı saatlerde aynı sha'yı verir.

Aynı ilke `map-engines` için de geçerlidir: `generated_at_unix` dışlanırsa
`--commit` sabitken çıktı deterministik sayılır (§4).

```bash
pulsar3 diff --from v3/data/snapshots/2026-12-02T00-00-00Z.json \
             --to   v3/data/snapshots/2026-12-03T00-00-00Z.json \
             --fail-on-regression --out v3/data/diffs/latest.json
```

---

## 11. `publish` (ÖNERİLDİ)

**Amaç:** Doğrulanmış dataset/snapshot'ı yayın dizinine taşır. Varsayılan kuru koşudur.

| Bayrak | Zorunlu | Varsayılan | Anlam |
|---|---|---|---|
| `--flavor <ad>` | evet | — | yayınlanacak paket |
| `--dataset <json>` | hayır | `v3/data/sources.json` | kaynak |
| `--snapshot <json>` | hayır | en yeni | kanıt snapshot'ı |
| `--to-dir <dir>` | hayır | `v3/repo` | hedef |
| `--dry-run` | hayır | açık | yalnız plan bas |
| `--confirm` | hayır | kapalı | gerçekten yaz |

**Ön koşullar:** `verify` geçmiş; `diff` gerilemesiz (`--fail-on-regression` ile
doğrulanmış); `--confirm` verilmiş. Aksi halde yazmaz.

**Exit:** 0; 1 I/O; 2 argüman (`--dry-run` ve `--confirm` birlikte); 4 ön koşul;
3 uygulanmadı (bugün). **Commit/push yapmaz**; yalnız yerel dizine yazar.

---

## 12. Hata / exit kodları

| Kod | Anlam | Durum | Kaynak |
|---|---|---|---|
| 0 | başarı | UYGULANDI | main.rs:42 |
| 1 | çalışma hatası: I/O, JSON parse, repo kökü yok, eksik/bozuk argüman | UYGULANDI | main.rs:41-47 |
| 2 | kullanım hatası: argümansız çağrı, bilinmeyen komut | UYGULANDI | main.rs:19-21, 34-38 |
| 3 | komut henüz uygulanmadı (stub) | UYGULANDI | main.rs:26-29 |
| 4 | sözleşme/doğrulama ihlali (verify, probe, diff, publish, merge) | ÖNERİLDİ | — |
| 5 | build/derleme/imzalama hatası | ÖNERİLDİ | — |
| 101 | Rust panic (kontrolsüz; sözleşme dışı) | — | — |

Kural: **stderr** insan içindir, **stdout/`--out`** makine içindir. Önerilen
komutlar `--json` veya `--out` verildiğinde stdout'a yalnız JSON yazar.

## 13. CI çağrım sırası

`v3/team/BACKLOG.md` W38 (CI otomasyonu) için önerilen sıra:

```
1. inspect
2. map-engines --source <keiyoushi> --commit <pin> --out v3/data/engines.json
3. ingest --adapter keiyoushi-source --source <keiyoushi> --commit <pin> --now <UTC>
4. merge --out v3/data/sources.json --now <UTC>
5. verify --dataset v3/data/sources.json            # exit 4 ise dur
6. diff --from <önceki snapshot> --to <yeni> --fail-on-regression   # regresyonda dur
7. probe --dataset v3/data/sources.json --steps ...  # ağa çıkan tek adım
8. verify --dataset v3/data/sources.json             # probe sonrası tekrar
9. build --flavor tr --dataset v3/data/sources.json  # exit 5 ise dur
10. publish --flavor tr --confirm                    # yalnız main/tag'de
```

Kapılar:

- Adım 5 veya 8 `4` dönerse 6-10 çalışmaz.
- Adım 6 `4` dönerse 7-10 çalışmaz (gerileme insan onayı ister).
- Adım 9 `5` dönerse 10 çalışmaz.
- `publish` yalnız `main` dalında veya sürüm etiketinde çağrılır; PR'da `--dry-run`.

## 14. Açık noktalar

- `probe` `main.rs` stub listesinde yok; Phase 1'de `match` kolu eklenmeli.
- `map-engines` argüman hataları bugün exit 1; hedef exit 2 (§1 tablosu).
- `map-engines` ve yeni komutlar için `--now` pini standart hale gelmeli.
- `dataset_sha` alan adı ve dışlama listesi bu belgede tanımlandı; `source.schema.json`
  içinde henüz `dataset_sha` alanı **yok**, şema güncellemesi gerekir.

## 15. Hizalama

- 2026-12-03 — Doc Aligner: bu CLI yüzeyinde paket adı, `PageRef` veya `ChapterReadResult`
  geçmiyor; `tr.pulsar.v3.core` ve üst düzey `hooks` endpoint alanıyla çelişki yok, içerik
  değişmedi.
- 2026-12-03 — Son hizalama: girişteki "DATASET-MODEL.md yok" ifadesi düzeltildi; dosya mevcut
  ve kanonik veri modeli kaynağıdır.
