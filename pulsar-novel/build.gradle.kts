plugins {
    kotlin("jvm") version "2.2.10"
}

group = "tr.pulsar"
version = "1.0.1"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.RequiresOptIn",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=org.skepsun.kototoro.parsers.InternalParsersApi",
        )
    }
}

dependencies {
    implementation("com.github.skepsun:kototoro-parsers:master-SNAPSHOT")
    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("org.json:json:20240303")
}

tasks.named<Jar>("jar") {
    archiveFileName.set("pulsar-novel-raw.jar")
}

tasks.register<JavaExec>("runPilot") {
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tr.pulsar.novel.PilotRunnerKt")
    workingDir = projectDir
    jvmArgs("-Dfile.encoding=UTF-8")
}
