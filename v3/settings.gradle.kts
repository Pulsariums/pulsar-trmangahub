pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // Injekt (host kütüphanesi, compileOnly) JitPack'te yayınlanıyor.
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "pulsar-v3"

include(":engine-core")
include(":engines:initmanga")
include(":engines:mangathemesia")
include(":engines:madara")
include(":engines:uzaymanga")
include(":engines:duckscans")
include(":engines:zeistmanga")
include(":engines:mangareader")
include(":engines:comiciviewer")
include(":engines:gigaviewer")
include(":engines:webtoonoku")
include(":engines:generic-html")
include(":engines:mangatr")
include(":engines:seitoon")
include(":engines:okutoon")
include(":engines:mangitto")
include(":engines:hattori")
include(":engines:hattorimanga")
include(":engines:hentaiturk")
include(":harness")

// Android modülleri yalnız SDK varsa yapılandırılır; JVM derlemesi AGP'ye bağımlı olmaz.
if (!System.getenv("ANDROID_HOME").isNullOrBlank() || !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank()) {
    include(":source-api")
    include(":extension")
}
