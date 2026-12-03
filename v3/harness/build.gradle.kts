plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

dependencies {
    implementation(project(":engine-core"))
    implementation(project(":engines:initmanga"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}

application {
    mainClass.set("tr.pulsar.v3.harness.HarnessMainKt")
}

kotlin {
    jvmToolchain(21)
}
