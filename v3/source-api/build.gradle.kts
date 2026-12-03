// ---------------------------------------------------------------------------
// Vendored Mihon source-api (yalnız derleme için).
//
// Neden vendor: `.work/v3/mihon/source-api` bir KMP modülüdür ve kendi
// build-logic eklentilerini/sürüm kataloğunu ister; yayınlanan AAR ise
// Kotlin metadata 2.4 + compileSdk 37 ister. Bu modül aynı kaynak dosyaları
// Kotlin 2.1 ile derler. `:extension` bunu **compileOnly** tüketir; sınıflar
// APK'ya girmez, çalışma anında Mihon/Kototoro sağlar.
//
// Kaynak: mihon v0.20.1 `source-api`, Apache-2.0 (bkz. v3/docs/LICENSES.md).
// ---------------------------------------------------------------------------
plugins {
    id("com.android.library")
    kotlin("android")
}

android {
    namespace = "eu.kanade.tachiyomi.source"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Hepsi host tarafından sağlanır; burada yalnız derleme classpath'i için.
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly("io.reactivex:rxjava:1.3.8")
    compileOnly("org.jsoup:jsoup:1.18.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    compileOnly("com.github.mihonapp:injekt:91edab2317")
}
