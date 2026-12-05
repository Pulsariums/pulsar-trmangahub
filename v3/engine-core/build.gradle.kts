plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.18.1")
}

kotlin {
    jvmToolchain(21)
}

/** `tiled-v1` permütasyon/piksel vektör kontrolü; JUnit bağımlılığı yok. */
tasks.register<JavaExec>("tileVectorCheck") {
    group = "verification"
    description = "TileScramble Node referans vektörlerini doğrular"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tr.pulsar.v3.core.TileScrambleSelfCheckKt")
}

/** İndirilmiş karışık sayfaları çözer: seeds.txt + raw-*.png -> decoded-*.png. */
tasks.register<JavaExec>("tiledLiveRecon") {
    group = "verification"
    description = "tiled-v1 canlı PNG birleştirme"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tr.pulsar.v3.core.TiledLiveReconKt")
    args(
        (project.findProperty("liveInput") as String?) ?: "",
        (project.findProperty("liveOut") as String?) ?: "",
    )
}
