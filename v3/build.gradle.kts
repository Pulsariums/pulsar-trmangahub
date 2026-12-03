plugins {
    kotlin("jvm") version "2.1.0" apply false
    kotlin("android") version "2.1.0" apply false
    kotlin("plugin.serialization") version "2.1.0" apply false
    // AGP, Kotlin Android eklentisiyle AYNI buildscript classloader'ında olmalı:
    // aksi halde Kotlin 2.1 `com.android.build.gradle.api.BaseVariant`'ı göremez
    // (NoClassDefFoundError). `apply false` yalnız classpath'e koyar; JVM
    // modülleri Android eklentisini uygulamaz.
    id("com.android.application") version "8.10.1" apply false
}

allprojects {
    group = "tr.pulsar.v3"
    version = "0.1.0"
}
