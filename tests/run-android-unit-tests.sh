#!/bin/bash
# Run the Android unit tests with kotlinc directly, without Gradle or the
# Android SDK. Set TELE_DOCK_TOOLCHAINS to a directory holding jdk17/,
# kotlinc/, gradle-8.9/ and deps/ (the jars named below). With Android
# Studio or the SDK available, prefer: cd android && ./gradlew testDebugUnitTest
set -e
TC=${TELE_DOCK_TOOLCHAINS:?set TELE_DOCK_TOOLCHAINS to your toolchain directory}
APP=$(cd "$(dirname "$0")/../android" && pwd)
OUT=$(mktemp -d)
CP="$TC/deps/kotlinx-serialization-core-jvm-1.7.3.jar:$TC/deps/kotlinx-serialization-json-jvm-1.7.3.jar:$TC/deps/kotlinx-coroutines-core-jvm-1.9.0.jar:$TC/deps/noise-java-0.1.1.jar:$TC/gradle-8.9/lib/junit-4.13.2.jar:$TC/gradle-8.9/lib/hamcrest-core-1.3.jar:$TC/kotlinc/lib/kotlin-stdlib.jar"
"$TC/jdk17/bin/java" -Xmx1536m -cp "$TC/deps/kotlin-compiler-embeddable-2.0.21.jar:$TC/deps/trove4j-1.0.20200330.jar:$TC/deps/kotlinx-coroutines-core-jvm-1.9.0.jar:$TC/kotlinc/lib/kotlin-stdlib.jar:$TC/kotlinc/lib/annotations-13.0.jar" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 17 -no-stdlib -no-reflect \
  -Xplugin="$TC/kotlinc/lib/kotlinx-serialization-compiler-plugin.jar" \
  -cp "$CP" -d "$OUT" \
  "$APP"/app/src/main/java/com/teledock/app/protocol/*.kt \
  "$APP/app/src/main/java/com/teledock/app/data/Settings.kt" \
  "$APP/app/src/main/java/com/teledock/app/data/PairedPc.kt" \
  "$APP/app/src/main/java/com/teledock/app/data/UpdateCheck.kt" \
  "$APP/app/src/main/java/com/teledock/app/voice/VoiceCatalog.kt" \
  "$APP"/app/src/test/java/com/teledock/app/*.kt
# Suites run separately so results stay attributable.
echo "== Protocol / Noise =="
"$TC/jdk17/bin/java" -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.teledock.app.ProtocolTest com.teledock.app.NoiseSessionTest
echo "== Keyboard =="
"$TC/jdk17/bin/java" -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.teledock.app.KeyboardTest
echo "== Update =="
"$TC/jdk17/bin/java" -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.teledock.app.UpdateTest
echo "== Voice =="
"$TC/jdk17/bin/java" -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.teledock.app.VoiceTest
echo "== Transport =="
"$TC/jdk17/bin/java" -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.teledock.app.TransportTest
