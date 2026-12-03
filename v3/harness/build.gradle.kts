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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}

application {
    mainClass.set("tr.pulsar.v3.harness.HarnessMainKt")
}

kotlin {
    jvmToolchain(21)
}
