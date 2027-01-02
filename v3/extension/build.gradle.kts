// ---------------------------------------------------------------------------
// V3 Mihon eklenti modülü — paketleme build betiği (PACKAGING.md §1-§7).
//
// PLUGIN SAPMASI (bilerek, raporlandı):
//   Görev metni `com.android.library` diyor. Ancak aynı görev ve PACKAGING §2/§4
//   `applicationIdSuffix`, `signingConfig` ve dört ayrı imzalı APK istiyor.
//   Android Gradle Plugin'de bu üçü YALNIZ `com.android.application` ile
//   mümkündür: library DSL'inde `applicationId`/`applicationIdSuffix` ve
//   `signingConfigs` yoktur, library APK üretmez. Bu yüzden modül application
//   olarak yazıldı. Ayrıntı: .work/v3/team/10d/report.md
// ---------------------------------------------------------------------------

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

plugins {
    // AGP 8.10.1: compileSdk/targetSdk 36 (Android 16) ve Gradle 8.11.1.
    // Sürüm kök build.gradle.kts'te `apply false` ile verilir; burada sürüm
    // yazmak ayrı bir classloader'a yol açıyordu (BaseVariant hatası).
    id("com.android.application")

    // Kök build.gradle.kts Kotlin 2.1.0'ı `apply false` ile classpath'e koyuyor;
    // aynı sürümü burada tekrar belirtmek "plugin already on the classpath"
    // hatası verir, bu yüzden sürüm YAZILMAZ.
    kotlin("android")
}

// --- CI sürüm sayacı (PACKAGING §6) ----------------------------------------
// versionCode = max(GITHUB_RUN_NUMBER, VERSION_CODE_FLOOR); ayrı sürüm dosyası yok.
// Dört flavor da aynı kodu taşır çünkü tek defaultConfig kullanılır.
val githubRunNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull()
val versionFloor = providers.environmentVariable("VERSION_CODE_FLOOR").orNull?.toIntOrNull() ?: 0
// Sürüm politikası (PACKAGING §6):
// - Ara sürümler: 1.6.901, 1.6.902, ... (V3_VERSION_CODE=901)
// - Büyük sürümler: 1.7.0, 2.0.0 gibi (V3_VERSION_CODE=1000 + V3_VERSION_NAME=1.7.0)
val explicitVersionCode = providers.environmentVariable("V3_VERSION_CODE").orNull?.toIntOrNull()
val pulsarVersionCode = explicitVersionCode ?: maxOf(githubRunNumber ?: 1, versionFloor, 1)
val explicitVersionName = providers.environmentVariable("V3_VERSION_NAME").orNull?.takeIf { it.isNotBlank() }

// --- İmza anahtarı (PACKAGING §4) ------------------------------------------
// Dört flavor tek anahtarla imzalanır. Env eksikse signingConfig OLUŞTURULMAZ;
// release çıktısı imzasız kalır ("yoksa unsigned"). Parola dosyaya yazılmaz.
val envKeystorePath = providers.environmentVariable("V3_KEYSTORE").orNull?.takeIf { it.isNotBlank() }
val envKeystorePass = providers.environmentVariable("V3_KEYSTORE_PASS").orNull?.takeIf { it.isNotBlank() }
val envKeyAlias = providers.environmentVariable("V3_KEY_ALIAS").orNull?.takeIf { it.isNotBlank() }
// CI.md §3: V3_KEY_PASS boşsa keystore parolası kullanılır.
val envKeyPass = providers.environmentVariable("V3_KEY_PASS").orNull?.takeIf { it.isNotBlank() }
    ?: envKeystorePass
val hasSigning = envKeystorePath != null && envKeystorePass != null && envKeyAlias != null && envKeyPass != null

android {
    // PACKAGING §2: namespace ve Kotlin sınıf paketi paket başına SABİT.
    namespace = "tr.pulsar.v3.extension"

    compileSdk = 36

    defaultConfig {
        minSdk = 21
        targetSdk = 36

        // Paket adı = sabit taban + flavor soneki (PACKAGING §2).
        // Örn. tr -> eu.kanade.tachiyomi.extension.all.pulsar.tr
        applicationId = "eu.kanade.tachiyomi.extension.all.pulsar"

        versionCode = pulsarVersionCode
        // Kototoro/Tachiyomi versionName'in ilk bileşenini extensionLib sanır.
        // Desteklenen aralık 1.2–1.9; ara sürümler 1.6.<code>, büyükler açık ad.
        versionName = explicitVersionName ?: "1.6.$pulsarVersionCode"

        // TEST KAPISI: yalnız canlı tarama APK'sında allowlist'i açar.
        // Yayın derlemesinde env yoktur -> false; allowlist zorunlu kalır.
        val kotatsuTestAll = providers.environmentVariable("V3_KOTATSU_TEST_ALL").orNull == "1"
        buildConfigField("boolean", "PULSAR_KOTATSU_TEST_ALL", kotatsuTestAll.toString())
    }

    // Tek boyut: (dil, nsfw) flavor'ları (PACKAGING §1).
    flavorDimensions += "pulsar"

    productFlavors {
        // PULSAR_LANG: Flavor.fromBuildConfig `tr` / `all` bekler.
        //   tr/tr18 -> "tr" (yalnız lang == "tr")
        //   global/global18 -> "all" (TR dışı; kaynak lang=="all" çok dilli)
        // PULSAR_NSFW: eşitlik süzgeci (18+ paket SFW kaynak taşımaz).
        // pulsarNsfw: AndroidManifest `tachiyomi.extension.nsfw` (PACKAGING §3).
        create("tr") {
            dimension = "pulsar"
            applicationIdSuffix = ".tr"
            buildConfigField("String", "PULSAR_LANG", "\"tr\"")
            buildConfigField("boolean", "PULSAR_NSFW", "false")
            buildConfigField("String", "PULSAR_PKG_SUFFIX", "\".tr\"")
            manifestPlaceholders["pulsarNsfw"] = "0"
        }
        create("tr18") {
            dimension = "pulsar"
            applicationIdSuffix = ".tr18"
            buildConfigField("String", "PULSAR_LANG", "\"tr\"")
            buildConfigField("boolean", "PULSAR_NSFW", "true")
            buildConfigField("String", "PULSAR_PKG_SUFFIX", "\".tr18\"")
            manifestPlaceholders["pulsarNsfw"] = "1"
        }
        create("global") {
            dimension = "pulsar"
            applicationIdSuffix = ".global"
            buildConfigField("String", "PULSAR_LANG", "\"all\"")
            buildConfigField("boolean", "PULSAR_NSFW", "false")
            buildConfigField("String", "PULSAR_PKG_SUFFIX", "\".global\"")
            manifestPlaceholders["pulsarNsfw"] = "0"
        }
        create("global18") {
            dimension = "pulsar"
            applicationIdSuffix = ".global18"
            buildConfigField("String", "PULSAR_LANG", "\"all\"")
            buildConfigField("boolean", "PULSAR_NSFW", "true")
            buildConfigField("String", "PULSAR_PKG_SUFFIX", "\".global18\"")
            manifestPlaceholders["pulsarNsfw"] = "1"
        }
    }

    signingConfigs {
        if (hasSigning) {
            create("pulsarRelease") {
                storeFile = file(envKeystorePath!!)
                storePassword = envKeystorePass
                keyAlias = envKeyAlias
                keyPassword = envKeyPass
            }
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            // Env varsa debug da release anahtarıyla imzalanır: cihazda imza
            // çakışması olmadan test APK'sı kurulabilsin.
            if (hasSigning) {
                signingConfig = signingConfigs.getByName("pulsarRelease")
            }
        }
        getByName("release") {
            isMinifyEnabled = false
            isShrinkResources = false
            // Env yoksa signingConfig atanmaz -> unsigned release.
            if (hasSigning) {
                signingConfig = signingConfigs.getByName("pulsarRelease")
            }
        }
    }

    buildFeatures {
        // PulsarSourceFactory/DatasetLoader BuildConfig.PULSAR_* okur.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Motorlar `java.time` kullanıyor; minSdk 21 için desugaring zorunlu.
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
        // kotatsu-parsers-redo Kotlin 2.2.10 ile derlenmiş (metadata mv=2.2).
        // Kök build Kotlin 2.1.0'ı sabitliyor ve bu dosya kök build'i değiştirme
        // yetkisi dışında; 2.1 derleyicisi 2.2 metadata'sını okumak için bu
        // bayrağı gerektiriyor. API yüzeyi 2.x içinde uyumlu.
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }

    // NOT: :engine-core `jvmToolchain(21)` ile derleniyor. Android tarafı JVM 17
    // hedefliyor; Java 21 bytecode'un D8 tarafından kabulü DOĞRULANMADI.
    // Gerekirse engine-core jvmTarget'ı 17'ye çekilmeli.

    packaging {
        resources {
            // OkHttp/Jsoup/kotlinx lisans ve meta dosyalarının çakışmasını önler.
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }
}

/**
 * NSFW flavor'lar için `tachiyomix.contentWarning=2` taşıyan manifest overlay'i.
 *
 * PACKAGING §3: NSFW -> contentWarning=2; SAFE -> alan HİÇ yazılmaz (1 = MIXED,
 * SAFE değil). Tek manifestte `${...}` placeholder ile bir eleman tamamen
 * yok edilemediği için overlay yalnız NSFW varyantlarına eklenir.
 */
abstract class GenerateContentWarningManifest : DefaultTask() {
    // AGP 8.10 `ManifestFiles.addGeneratedManifestFile` bir DOSYA ister;
    // `addGeneratedSourceDirectory` yalnız assets/res gibi SourceDirectories'te var.
    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val out = outputFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application>
                    <meta-data
                        android:name="tachiyomix.contentWarning"
                        android:value="2" />
                </application>
            </manifest>
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

androidComponents {
    onVariants { variant ->
        // Hangi flavor'ın NSFW olduğu flavors.json ile aynıdır (§1/§3).
        val nsfwFlavor = variant.productFlavors.any { (_, name) ->
            name == "tr18" || name == "global18"
        }
        if (nsfwFlavor) {
            val taskName = "generate" +
                variant.name.replaceFirstChar { it.uppercaseChar() } +
                "ContentWarningManifest"
            val overlayTask = tasks.register<GenerateContentWarningManifest>(taskName) {
                outputFile.set(
                    layout.buildDirectory.file(
                        "generated/pulsar-manifest/${variant.name}/AndroidManifest.xml",
                    ),
                )
            }
            variant.sources.manifests.addGeneratedManifestFile(overlayTask) { it.outputFile }
        }
    }
}

dependencies {
    implementation(project(":engine-core"))
    implementation(project(":engines:initmanga"))
    implementation(project(":engines:madara"))
    implementation(project(":engines:mangathemesia"))
    implementation(project(":engines:uzaymanga"))
    implementation(project(":engines:duckscans"))
    implementation(project(":engines:zeistmanga"))
    implementation(project(":engines:mangareader"))
    implementation(project(":engines:comiciviewer"))
    implementation(project(":engines:gigaviewer"))
    implementation(project(":engines:webtoonoku"))
    implementation(project(":engines:generic-html"))
    implementation(project(":engines:mangatr"))
    implementation(project(":engines:seitoon"))
    implementation(project(":engines:okutoon"))
    implementation(project(":engines:mangitto"))
    implementation(project(":engines:hattori"))
    implementation(project(":engines:hattorimanga"))
    implementation(project(":engines:hentaiturk"))

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // WebView proxy override (ProxyController/ProxyConfig, WebViewFeature).
    implementation("androidx.webkit:webkit:1.12.1")
    // Extension'ın kendi sürecinde açılan WebViewLoginActivity için coroutines
    // sınıfları APK'da bulunmalı; host sürecinde parent-first olarak hostunki kullanılır.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2")
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Kotatsu-Redo parser enum'u (GPL-3.0; bkz. v3/docs/LICENSES.md).
    // Enum 1300+ kaynağı taşır; KotatsuSource bunları Mihon HttpSource'a bağlar.
    //
    // Transitifler BİLİNÇLİ olarak dışlanır: parser Kotlin 2.2.10/OkHttp 5.1.0'a
    // karşı derlenmiş, modül ise Kotlin 2.1.0 + OkHttp 4.12.0 kullanıyor.
    // İkisini birlikte çözmek ya duplicate class (okhttp) ya da daha yeni Kotlin
    // metadata'sı yüzünden derleme hatası verir. Kullanılan parser API'si
    // (okhttp3 Request/Response/HttpUrl, stdlib koleksiyonları) 4.12/2.1 ile
    // ikili uyumludur. kotlinx-coroutines ve okio kendi sürümlerimizde kalır.
    implementation("com.github.clquwu:kotatsu-parsers-redo:59c033ecfd") {
        exclude(group = "org.jetbrains.kotlin")
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
        exclude(group = "com.squareup.okhttp3")
        exclude(group = "com.squareup.okio")
        exclude(group = "org.json", module = "json")
        // Parser jar'ı androidx.collection/annotation'a hiç atıf yapmıyor
        // (grep: 0 sınıf); POM yalnız metadata olarak taşıyor. Dışlanmazsa
        // android.useAndroidX zorunluluğu doğar ve v3/gradle.properties
        // bu görevin yazma yetkisi dışında kalır.
        exclude(group = "androidx.collection")
        exclude(group = "androidx.annotation")
    }

    // Host API'si: eklenti APK'sına GİRMEZ; sınıflar Mihon/Kototoro
    // classloader'ından gelir (extensions-lib ile aynı model).
    //
    // `.work/v3/mihon/source-api` KMP modülü ayrı Gradle build'ine katılamıyor,
    // yayınlanan AAR ise Kotlin metadata 2.4 + compileSdk 37 istiyor. Bu yüzden
    // aynı kaynak `v3/source-api` altında vendor edildi ve Kotlin 2.1 ile
    // derleniyor.
    compileOnly(project(":source-api"))
    compileOnly("io.reactivex:rxjava:1.3.8")
    // Injekt kaldırıldı: V3 veriyi dex'e gömüyor, host Application'a ihtiyaç yok.

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}

// ---------------------------------------------------------------------------
// VERİ SETİ / ASSET
// `v3/extension/src/main/assets/dataset.json` ELLE KOPYALANMAZ / YER TUTUCU
// KONMAZ. Bu dosya `v3/data/sources.json` (+ `flavors.json` süzgeci) üzerinden
// build sırasında üretilen türetilmiş çıktıdır (PACKAGING §1). Üretim adımı ayrı
// packaging görevidir; bu modül yalnız flavor süzgecini ve BuildConfig alanlarını
// sağlar. Flavor başına gömülü set, süzgeci geçen kaynaklarla sınırlıdır.
// ---------------------------------------------------------------------------
