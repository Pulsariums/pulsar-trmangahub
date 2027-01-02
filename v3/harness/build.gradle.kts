plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

dependencies {
    implementation(project(":engine-core"))
    implementation(project(":engines:initmanga"))
    implementation(project(":engines:madara"))
    implementation(project(":engines:mangathemesia"))
    implementation(project(":engines:uzaymanga"))
    implementation(project(":engines:duckscans"))
    implementation(project(":engines:zeistmanga"))
    implementation(project(":engines:mangatr"))
    implementation(project(":engines:seitoon"))
    implementation(project(":engines:okutoon"))
    implementation(project(":engines:mangitto"))
    implementation(project(":engines:hattori"))
    implementation(project(":engines:hattorimanga"))
    implementation(project(":engines:hentaiturk"))
    implementation(project(":engines:generic-html"))
    implementation(project(":engines:webtoonoku"))
    implementation(project(":engines:gigaviewer"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}

application {
    mainClass.set("tr.pulsar.v3.harness.HarnessMainKt")
}

// `live` varsayılan veri seti `v3/data/sources.json`; görev repo kökünden koşmalı.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir.parentFile
}

kotlin {
    jvmToolchain(21)
}
