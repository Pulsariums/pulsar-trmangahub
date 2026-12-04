#!/usr/bin/env bash
# Kototoro masaüstü çalışma zamanıyla eklenti JAR'ını yerelde koşturur.
# Kullanım: bash tools/harness/run.sh <domain> [domain...]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

JDK_BIN="/c/Users/pulsa/Desktop/PrismLauncher-Windows-MinGW-w64-Portable-11.1.0/java/java-runtime-delta/bin"
APP_DIR="C:/Users/pulsa/Desktop/Kototoro/app"
# APK seçimi: APK env değişkeni (varsayılan test paketi). JAR önbelleği paket
# başına tutulur; aksi hâlde sonraki paket ilk paketin JAR'ıyla koşardı.
APK="${APK:-pulsar-v2/repo/apk/eu.kanade.tachiyomi.extension.all.pulsar.test.apk}"
JAR="${EXTENSION_JAR:-.work/extension-$(basename "$APK" .apk).jar}"
# Paralel koşu desteği: her süreç kendi sınıf dizinini kullanır (HARNESS_CLASSES),
# aksi hâlde ikinci süreç birincinin derlenmiş sınıflarını silerdi.
CLASSES="${HARNESS_CLASSES:-.work/harness-classes}"

if command -v javac >/dev/null 2>&1; then
    JAVAC="javac"
    JAVA="java"
else
    JAVAC="$JDK_BIN/javac"
    JAVA="$JDK_BIN/java"
fi

# JAR dönüşümü serileştirilir: paralel süreçler aynı hedefi aynı anda yazmasın.
if [ ! -f "$JAR" ] || [ "$APK" -nt "$JAR" ]; then
    mkdir -p "$(dirname "$JAR")"
    LOCK="$JAR.lock"
    while ! mkdir "$LOCK" 2>/dev/null; do sleep 2; done
    trap 'rmdir "$LOCK" 2>/dev/null' EXIT
    if [ ! -f "$JAR" ] || [ "$APK" -nt "$JAR" ]; then
        "$JAVA" -cp "$APP_DIR/*" org.skepsun.kototoro.dex.DexConvertCliKt "$APK" "$JAR"
    fi
    rmdir "$LOCK" 2>/dev/null || true
    trap - EXIT
fi

mkdir -p "$CLASSES"

# Derleme yalnız sınıf yoksa ya da kaynak yeniyse. Eski hâl her çağrıda
# javac çalıştırıyordu; 60 kaynaklık tarama bu yüzden ~60 dakika sürüyordu.
if [ ! -f "$CLASSES/Harness.class" ] || [ tools/harness/Harness.java -nt "$CLASSES/Harness.class" ]; then
    rm -rf "$CLASSES"
    mkdir -p "$CLASSES"
    "$JAVAC" -encoding UTF-8 -cp "$APP_DIR/*" -d "$CLASSES" \
        tools/harness/Harness.java \
        tools/harness/stub/suwayomi/tachidesk/server/ServerConfig.java \
        tools/harness/stub/suwayomi/tachidesk/server/ServerConfigKt.java
fi

# Eklenti JAR'ı BİLİNÇLİ olarak sınıf yolunda değil: registry onu kendi
# URLClassLoader'ıyla açar.
# Motor kaynakları (PulsarKotatsuSource) APK'daki kotatsu-parsers-redo
# sürümüne karşı derlenmiş; uygulamanın gömülü parser-api'si eski imzayı
# taşıyor (newParserInstance(MangaSource) vs MangaParserSource). Redo JAR'ı
# uygulama JAR'larından ÖNCE koyulur ki aynı paket adındaki sınıflar oradan
# yüklensin. Yoksa motor kaynakları NoSuchMethodError verir.
PARSERS_JAR="${PARSERS_JAR:-C:/Users/pulsa/AppData/Local/Temp/kotatsu-parsers-redo.jar}"
CP="$CLASSES"
if [ -f "$PARSERS_JAR" ]; then
    CP="$CP;$PARSERS_JAR"
fi
CP="$CP;$APP_DIR/*"

exec "$JAVA" -Dkototoro.source.diagnostics=stderr -cp "$CP" Harness "$JAR" "$@"
