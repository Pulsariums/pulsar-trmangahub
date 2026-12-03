# Pulsar V3 — Pulsar Engine

Nyora'dan **örnek alan**, ama ondan ileri giden mimari: kaynak = veri, motor = kod.
Tek çatı altında dört paket: `tr`, `tr18`, `global`, `global18`. Yayın hattı TR ile başlar.

## Temel ilkeler

1. **Motor + veri:** Bir siteyi okumak için CSS config yazmayız. Site, bir motorun
   parametre setidir (`engine + params`). Motorun yapamadığı yerlerde küçük `hook` sınıfı.
2. **Source → Endpoint:** Aynı kaynak birden çok repoda, linkte ve teknikte olabilir.
   Hepsi saklanır; yayında biri (`primary`) seçilir.
3. **Kanıtsız yayın yok:** Her endpoint liste, sayfalama (scroll-2), arama, filtre,
   kapak, bölüm, sayfa ve görsel adımlarından geçer; kanıt veri setine yazılır.
4. **Deterministik:** Aynı girdi → aynı `dataset_sha`. Ingest idempotent; her koşu
   snapshot + diff üretir.
5. **Araçlar Rust:** `v3/tools` (pulsar3). Python yok.

## Klasörler

```
v3/
├── data/          upstreams.json, flavors.json, engines.json, sources.json, snapshots/
├── schemas/       JSON şemaları
├── tools/         pulsar3 (Rust)
├── engine/        vendored motorlar (Phase 1: Keiyoushi initmanga)
├── extension/     Mihon eklenti modülü
├── hooks/         motorun kapsamadığı siteye özel sınıflar
├── docs/          mimari ve faz raporları
└── repo/          build çıktısı (git dışı)
```

## Hızlı başlangıç

```bash
cargo build --release --manifest-path v3/tools/Cargo.toml
v3/tools/target/release/pulsar3 inspect
v3/tools/target/release/pulsar3 map-engines --source .work/v3/keiyoushi-source
```

Ayrıntı: [docs/V3-MIMARI.md](docs/V3-MIMARI.md)
