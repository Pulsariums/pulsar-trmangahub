plugins {
    kotlin("jvm")
}

dependencies {
    implementation(project(":engine-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jsoup:jsoup:1.18.1")
}

kotlin {
    jvmToolchain(21)
}
