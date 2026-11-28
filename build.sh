#!/bin/bash
# Builds the APK without Gradle. Usage: ./build.sh [output.apk]
# Needs: a JDK (javac/keytool), python3, and the Android SDK (platform android-28 + build-tools).
set -e
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)"
JAR="$SDK/platforms/android-28/android.jar"
[ -x "$BT/aapt2" ] || { echo "build-tools not found under $SDK — set ANDROID_SDK_ROOT"; exit 1; }
[ -f "$JAR" ] || { echo "android-28 platform not found ($JAR) — install platform android-28"; exit 1; }
SRC="$(cd "$(dirname "$0")" && pwd)"; B="$SRC/build"; OUT="${1:-$SRC/tv-remote.apk}"
KS="$SRC/keystore/app.jks"
if [ ! -f "$KS" ]; then   # first run: make a local debug signing key (change pass for a real release)
  mkdir -p "$SRC/keystore"
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias app \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=AndroidTV Pointer" >/dev/null 2>&1
fi
rm -rf "$B"; mkdir -p "$B/classes" "$B/dex" "$B/gen"
python3 "$SRC/tools/make_icons.py" "$SRC/res"
"$BT/aapt2" compile --dir "$SRC/res" -o "$B/res.zip"
"$BT/aapt2" link -o "$B/unsigned.apk" -I "$JAR" --manifest "$SRC/AndroidManifest.xml" --java "$B/gen" \
  --min-sdk-version 24 --target-sdk-version 28 "$B/res.zip"
javac -nowarn -source 8 -target 8 -Xlint:-options -bootclasspath "$JAR" -d "$B/classes" \
  $(find "$B/gen" "$SRC/src" -name '*.java')
python3 "$SRC/tools/strip_methodparams.py" "$B/classes"
"$BT/d8" --lib "$JAR" --min-api 24 --output "$B/dex" $(find "$B/classes" -name '*.class')
(cd "$B/dex" && zip -q -j "$B/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$B/unsigned.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --ks-key-alias app --key-pass pass:android --out "$OUT" "$B/aligned.apk"
"$BT/aapt2" dump badging "$OUT" | head -1
echo "Built $OUT"
