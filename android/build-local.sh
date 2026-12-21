#!/bin/bash
# Gradle-free local build: javac -> d8 -> aapt2 compile/link -> zipalign -> apksigner.
#
# Why this exists: the app has zero library dependencies and no R-class references
# in code (the UI is built programmatically; resources are only named from the
# manifest and XML), so the whole Gradle job is these five tools. CI still builds
# with Gradle/AGP; this is for a machine that has the SDK tools but no Gradle.
#
# Tools are found in this order:
#   $MUSEDIVE_TOOLS, then $ANDROID_HOME
# Expected inside a tools dir: jdk/ (JDK 17), android-14/ (build-tools 34),
# android-34/android.jar. With ANDROID_HOME: build-tools/34.0.0, platforms/android-34.
#
# Usage: ./build-local.sh [output.apk]     (default: ./musedive-android.apk)
# The APK is debug-signed with a keystore generated next to this script.
set -euo pipefail
cd "$(dirname "$0")"
OUT="${1:-$PWD/musedive-android.apk}"
case "$OUT" in /*) ;; *) OUT="$PWD/$OUT" ;; esac

TOOLS="${MUSEDIVE_TOOLS:-}"
if [ -n "$TOOLS" ] && [ -x "$TOOLS/jdk/bin/javac" ] && [ -f "$TOOLS/android-34/android.jar" ]; then
  JAVA_HOME="$TOOLS/jdk"
  BT="$TOOLS/android-14"
  JAR="$TOOLS/android-34/android.jar"
elif [ -n "${ANDROID_HOME:-}" ] && [ -f "$ANDROID_HOME/platforms/android-34/android.jar" ]; then
  JAVA_HOME="${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
  BT="$ANDROID_HOME/build-tools/34.0.0"
  JAR="$ANDROID_HOME/platforms/android-34/android.jar"
else
  echo "Android tools not found." >&2
  echo "Set MUSEDIVE_TOOLS to a dir with jdk/, android-14/ (build-tools 34)," >&2
  echo "android-34/android.jar - or set ANDROID_HOME + JAVA_HOME (JDK 17)." >&2
  exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
for t in "$BT/d8" "$BT/aapt2" "$BT/zipalign" "$BT/apksigner"; do
  [ -x "$t" ] || { echo "missing tool: $t" >&2; exit 1; }
done

SRC="app/src/main"
rm -rf build && mkdir -p build/classes build/dex build/res

echo "[1/6] javac (Java 11, android-34)"
find "$SRC/java" -name '*.java' > build/sources.txt
wc -l < build/sources.txt | xargs echo "  sources:"
"$JAVA_HOME/bin/javac" -J-Xmx512m -source 11 -target 11 -encoding UTF-8 \
  -Xlint:-options -classpath "$JAR" -d build/classes @build/sources.txt

echo "[2/6] d8 (min-api 30)"
find build/classes -name '*.class' > build/classes.txt
JAVA_OPTS="-Xmx512m" "$BT/d8" --lib "$JAR" --min-api 30 --output build/dex @build/classes.txt

echo "[3/6] aapt2 compile resources"
"$BT/aapt2" compile --dir "$SRC/res" -o build/res/

echo "[4/6] aapt2 link"
# The repo manifest has no package= (AGP takes it from namespace); aapt2 alone
# needs it, so link against a copy with the attribute put back.
sed 's|<manifest |<manifest package="io.github.papilion.musedive" |' \
  "$SRC/AndroidManifest.xml" > build/AndroidManifest.xml
# versionCode/Name live here and in app/build.gradle - keep them in step.
"$BT/aapt2" link -o build/unsigned.apk -I "$JAR" \
  --manifest build/AndroidManifest.xml \
  --min-sdk-version 30 --target-sdk-version 34 \
  --version-code 1 --version-name 0.1.0 \
  build/res/*.flat
(cd build/dex && zip -q ../unsigned.apk classes.dex)

echo "[5/6] zipalign + debug sign"
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f debug.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore debug.keystore -storepass android \
    -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=MuseDive,C=KR" >/dev/null 2>&1
fi
JAVA_OPTS="-Xmx512m" "$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out "$OUT" build/aligned.apk

echo "[6/6] verify"
JAVA_OPTS="-Xmx512m" "$BT/apksigner" verify --verbose "$OUT" | sed -n '1,6p'
"$BT/aapt2" dump badging "$OUT" | sed -n '1,8p'
sha256sum "$OUT"
ls -lh "$OUT"
