# V3 Mihon Host Kurulumu

Bu belge V3 `v3/extension` modülünün Mihon host API'sine nasıl bağlanacağını tanımlar.
Sayılar ve yollar bu görevde okunan dosyalardan gelir; deney bölümünde ne yapıldığı ve
neyin doğrulanmadığı ayrı yazılmıştır.

## 1. Sürüm

| Öğe | Değer | Kaynak |
|---|---|---|
| Host | Mihon `v0.20.1` | `.work/v3/mihon` klonu, `git describe --tags` = `v0.20.1` |
| Commit | `a8d3e397794aa7ecf51e1a8a85f9c247c14b1430` | klon HEAD (`a8d3e39 Release v0.20.1`) |
| Desteklenen eklenti kütüphanesi | `1.4`, `1.6` | `app/.../extension/util/ExtensionLoader.kt:57` (`SUPPORTED_LIB_VERSIONS`) |
| Eklenti API artefaktı | `com.github.mihonapp:tachiyomix:1.6.0` (AAR) | JitPack POM 200; `mihonapp/extensions-lib` tag `1.6.0` |
| AAR `minCompileSdk` | `37` | AAR `META-INF/.../aar-metadata.properties` |
| AAR Kotlin metadata | `mv=[2,4,0]`, class major 61 (Java 17) | `javap -v` |

`v3/extension/src/main/AndroidManifest.xml` içindeki `tachiyomix.extensionLib = 1.6`
bu host tarafından kabul edilir. `1.6` yerine `1.6.0` yazmak gerekmez; host değeri float
olarak okur (`getFloat`), `1.6` doğru değerdir.

## 2. source-api konumu

- Modül: `.work/v3/mihon/source-api` (`settings.gradle.kts` içinde `include(":source-api")`)
- Tip: Kotlin Multiplatform + Android target (`source-api/build.gradle.kts`), 23 `.kt` dosyası
- Namespace: `eu.kanade.tachiyomi.source`
- Sınıflar:
  - `source-api/src/commonMain/kotlin/eu/kanade/tachiyomi/source/SourceFactory.kt:6` → `interface SourceFactory { fun createSources(): List<Source> }`
  - `source-api/src/commonMain/kotlin/eu/kanade/tachiyomi/source/Source.kt:14` → `interface Source`
  - `source-api/src/commonMain/kotlin/eu/kanade/tachiyomi/source/online/HttpSource.kt:28` → `abstract class HttpSource : CatalogueSource`
- `Source` yeni suspend sözleşmesini taşır (javap ile doğrulandı):
  `getPopularManga(int)`, `getLatestUpdates(int)`, `getSearchManga(int, String, FilterList)`,
  `getMangaUpdate(SManga, List<SChapter>, boolean, boolean) → SMangaUpdate`, `getPageList(SChapter)`.
  `HttpSource.getImageUrl(Page)` suspend ve varsayılan gövdeli; `imageUrlParse(Response)`
  `protected` kalmıştır. `v3/extension` kaynakları bu imzalarla uyumludur.
- `source-api/build.gradle.kts` içinde `maven-publish` **yoktur**; bu modül Maven koordinatı
  olarak yayınlanmaz.

## 3. Bağımlılık yöntemi (karar)

**Seçilen: Maven/JitPack, `compileOnly`.**

```kotlin
repositories { maven(url = "https://jitpack.io") } // + google()
dependencies { compileOnly("com.github.mihonapp:tachiyomix:1.6.0") }
```

Gerekçe:

- Host API'nin yayınlanmış karşılığı `mihonapp/extensions-lib` deposudur; `1.6.0` tag'i
  JitPack'te AAR olarak mevcuttur (POM ve AAR indirildi).
- `compileOnly` doğru kapsamdır: `tachiyomix` yalnız arayüz iskeleti taşır, gerçek
  implementasyon host APK'sındadır (kütüphane README'si de bunu söyler).
- `includeBuild`/kompozit yol seçilmedi: `mihon/source-api` tek başına derlenebilir bir
  yapı değildir; app build'ine, `gradle/build-logic` dahil build'ine ve AGP 9.2.1 +
  Gradle 9.6.1'e bağlıdır. Eklenti derlemesini tüm Mihon app iskeletine bağlamak kırılgan olur.
- Host checkout'una kopyalama seçilmedi: API'nin çatalını üretir, host güncellemesinde
  sessizce ıraksar. Kopya yalnız kaynak okumak için `.work/v3/mihon` altında durur.

Sonuç: `v3/extension` Mihon app'ini ne include eder ne de kaynağını kopyalar; yalnız
`tachiyomix:1.6.0` AAR'ına `compileOnly` ile bağlanır.

## 4. APK derleme adımları (önerilen — bu görevde denenmedi)

Gerekli araç zinciri (host ile aynı):

- Gradle `9.6.1` (`mihon/gradle/wrapper/gradle-wrapper.properties`), JDK 17+ (yerelde 21 var)
- AGP `9.2.1` (`mihon/gradle/libs.versions.toml`), Kotlin `2.4.0`
- Android SDK: `platform-37` + build-tools; `minSdk 26`, `compileSdk 37`

Adımlar:

1. `v3/settings.gradle.kts`: `include(":extension")`; `pluginManagement` ve
   `dependencyResolutionManagement` depolarına `google()` ve `maven("https://jitpack.io")`
   ekle. Bugün yalnız `mavenCentral()` var.
2. `v3/extension/build.gradle.kts` oluştur: `com.android.application`, `namespace`
   sabit, `compileSdk 37`, `minSdk 26`, `buildFeatures.buildConfig = true`,
   `compileOptions`/`kotlinOptions` Java 17.
3. Flavor'lar `PACKAGING.md` §1 ile birebir: `tr`, `tr18`, `global`, `global18`;
   `applicationId = eu.kanade.tachiyomi.extension.all.pulsar<suffix>`;
   `buildConfigField("String","PULSAR_LANG",...)`, `buildConfigField("boolean","PULSAR_NSFW",...)`,
   `manifestPlaceholders["pulsarNsfw"] = "1"/"0"`. `contentWarning` koşullu eleman sorunu
   (manifest TODO'su) flavor source set / overlay ile çözülmeli.
4. `versionCode = GITHUB_RUN_NUMBER` (yoksa yerel varsayılan), `versionName = "3.<minor>.<code>"`;
   imza `signing/pulsar.keystore` (PACKAGING.md §4).
5. Bağımlılıklar: `compileOnly("com.github.mihonapp:tachiyomix:1.6.0")`,
   `implementation(project(":engine-core"))`, okhttp `5.4.0`, kotlinx-coroutines,
   kotlinx-serialization-json. `engine-core` bugün okhttp `4.12.0` ve Java 17/21 JVM
   hedefli; host okhttp `5.4.0` ile hizalanmalı.
6. Veri seti: `dataset.json` `assets/` altına build sırasında üretilir (PACKAGING.md §1);
   `DatasetLoader` asset'i `JSONObject` ile okur.
7. Derle: `gradlew :extension:assembleTrRelease` (flavor başına tekrarla), sonra
   `apksigner verify --print-certs` ile parmak izi kapısı (PACKAGING.md §4).

## 5. Asgari derleme denemesi (yapıldı)

Komut (host klonunda, JDK 21, wrapper Gradle 9.6.1'i indirdi):

```
./gradlew :source-api:assemble --console=plain --no-daemon
```

Sonuç: **BAŞARISIZ**, `BUILD FAILED in 16m 38s`.

```
Could not determine the dependencies of task ':source-api:extractAndroidMainAnnotations'.
> SDK location not found. Define a valid SDK location with an ANDROID_HOME environment variable
  or by setting the sdk.dir path in your project's local properties file at
  '...\.work\v3\mihon\local.properties'.
```

Not: komut `| tail` ile çağrıldığı için kabuk çıkış kodu 0 göründü; gerçek sonuç yukarıdaki
`BUILD FAILED` satırıdır.

Yedek deneme:

```
./gradlew :source-api:compileKotlinAndroid
→ Task 'compileKotlinAndroid' not found in project ':source-api'
```

`source-api` KMP olduğu için görev adı bu değildir; SDK yokluğu her iki yolda da ilk engeldir.

AAR ayrıca doğrulandı (SDK gerektirmez): indirilen `tachiyomix-1.6.0.aar` (51.043 bayt)
içinde `eu/kanade/tachiyomi/source/Source.class`, `SourceFactory.class`,
`online/HttpSource.class` vardır; javap imzaları §2 ile eşleşir.

## 6. Bilinen engeller

1. **Android SDK yok.** `ANDROID_HOME`/`ANDROID_SDK_ROOT` boş; diskte `platform-tools`
   veya `sdkmanager` bulunamadı. SDK kurulmadan hiçbir APK (ve `source-api`) derlenmez.
2. **Yerel Gradle 8.10.2 yetersiz.** Host Gradle 9.6.1 + AGP 9.2.1 ister; v3 build'i
   şu an Gradle 8.10.2 ve Kotlin 2.1.0 kullanıyor.
3. **Kotlin sürümü.** `tachiyomix:1.6.0` Kotlin 2.4.0 metadata'sı taşır (`mv=[2,4,0]`);
   Kotlin 2.1.0 bu sınıfları okuyamaz. `v3/build.gradle.kts` 2.4.0'a yükseltilmeli.
4. **`:extension` bağlı değil.** `v3/settings.gradle.kts` modülü içermiyor,
   `v3/extension/build.gradle.kts` yok; manifest dışında Android yapılandırması yok.
5. **engine-core uyumsuzluğu.** `engine-core` JVM modülü okhttp `4.12.0` kullanıyor;
   host API okhttp `5.4.0`. `HttpSource` dönüş tipleri aynı pakette olsa da sürüm
   hizalanmadan derleme/çalışma riski var.
6. **Runtime boş.** `EngineSource` gövdeleri `TODO(...)`; derlenir ama çalışmaz
   (ENGINE-CONTRACT bağlanmadı).
7. **CI'da APK adımı yok.** `v3-yayin.yml`/`v3-dogrula.yml` Rust araçlarına dayanır;
   Android derleme adımı içermez.

## 7. Doğrulanmayanlar

- AGP 9.2.1'in istediği tam JDK sürümü ve Gradle 9.6.1 ile uyumu **DOĞRULANMADI**
  (yalnız `libs.versions.toml` ve wrapper dosyası okundu).
- `platform-37` paketinin SDK manager'da mevcut olduğu **DOĞRULANMADI**.
- §4 adımları hiç çalıştırılmadı; `v3/extension` APK'sı bu görevde üretilmedi.
- İmza akışı ve `apksigner` kapısı **DOĞRULANMADI**.
