plugins {
    kotlin("jvm")
}

dependencies {
    implementation(project(":engine-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}

kotlin {
    jvmToolchain(21)
}

/** Kaydedilmiş MangaDenizi HTML'inde seed → X-Pulsar-Tile eşleşmesini doğrular. */
tasks.register<JavaExec>("tiledPagesCheck") {
    group = "verification"
    description = "GenericHtmlEngine tiled-v1 seed/başlık kontrolü"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tr.pulsar.v3.engines.generichtml.TiledPagesSelfCheckKt")
    args((project.findProperty("htmlFile") as String?) ?: "")
}
