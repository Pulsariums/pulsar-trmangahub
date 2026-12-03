# V3 Backlog

Durum: `[ ]` bekliyor, `[~]` çalışıyor, `[x]` kanıtlandı, `[!]` doğrulama bekliyor.

## Dalga 1 — tasarım ve araştırma (slot 1-20)

- [~] W01 Engine sözleşmesi — slot 01
- [~] W02 InitManga motor tasarımı — slot 02
- [~] W03 Runtime/NetworkProfile tasarımı — slot 03
- [x] W04 Image pipeline tasarımı — slot 04 (kanıt: v3/docs/IMAGE-PIPELINE.md, 261 satır, v2 atfı yok)
- [~] W05 Veri modeli/şema — slot 05
- [~] W06 Keiyoushi ingest tasarımı — slot 06
- [x] W07 pulsar3 komut sözleşmesi — slot 07 (kanıt: v3/docs/PULSAR3-CONTRACT.md, 395 satır)
- [~] W08 JVM harness tasarımı — slot 08
- [~] W09 Cihaz probe tasarımı — slot 09
- [~] W10 Paketleme/4 flavor — slot 10
- [~] W11 CI tasarımı — slot 11
- [~] W12 Lisans denetimi — slot 12
- [!] W13 QA matrisi — slot 13 (v2 harness atıfları nedeniyle düzeltme çalışıyor)
- [~] W04b InitManga 7 site parametreleri — slot 04
- [~] W14 Madara 27 site araştırması — slot 14
- [~] W15 MangaThemesia 15 site — slot 15
- [~] W16 Uzaymanga 7 site — slot 16
- [~] W17 DuckScans/Zeist 6 site — slot 17
- [~] W18 Direct 36 site sınıflandırma — slot 18
- [~] W19 Kototoro format doğrulama — slot 19
- [~] W20 Multidex spike tasarımı — slot 20

## Dalga 2 — uygulama (slot boşaldıkça)

- [~] W21 pulsar3 probe uygulaması (slot 07 yeniden atandı)
- [ ] W22 engine-core Kotlin iskeleti
- [ ] W22 initmanga motoru Kotlin
- [ ] W23 extension SourceFactory + dataset
- [ ] W24 pulsar3 ingest/merge/diff
- [ ] W25 JVM harness MVP
- [ ] W26 4 flavor Gradle + imza
- [ ] W27 cihaz probe APK
- [ ] W28 7 InitManga TR veri satırı
- [ ] W29 Paradox tam matris doğrulama
- [ ] W30 tr APK build + Kototoro/Mihon kurulum
- [ ] W31 madara motoru
- [ ] W32 mangathemesia motoru
- [ ] W33 uzaymanga motoru
- [ ] W34 duckscans/zeist motorları
- [ ] W35 direct 36 hook
- [ ] W36 tr18 paketi
- [ ] W37 global/global18
- [ ] W38 CI otomasyonu
- [ ] W39 cutover
- [ ] W40 runbook + bakım

Kural: bir slot boşalınca sıradaki `[ ]` işi alınır; havuz 20'ye tamamlanır.
