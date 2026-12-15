#!/usr/bin/env bash
# droidstage thin-shell app: manual build pipeline (no Gradle):
# aapt2 -> javac -> d8 -> zipalign -> apksigner
#
# Required env:
#   ANDROID_HOME   SDK root (build-tools + platforms/android-35/android.jar)
# Optional env:
#   BUILD_TOOLS_VERSION  default: newest under $ANDROID_HOME/build-tools
#   KEYSTORE, KEY_ALIAS, KEYSTORE_PASS  release signing; without KEYSTORE a
#                                       debug keystore is generated locally
set -euo pipefail
APP="$(cd "$(dirname "$0")" && pwd)"
: "${ANDROID_HOME:?set ANDROID_HOME to your Android SDK root}"
BTV="${BUILD_TOOLS_VERSION:-$(ls "$ANDROID_HOME/build-tools" | sort -V | tail -n 1)}"
BT="$ANDROID_HOME/build-tools/$BTV"
JAR="$ANDROID_HOME/platforms/android-35/android.jar"
[ -f "$JAR" ] || { echo "missing $JAR (install platforms;android-35)"; exit 1; }
OUT="$APP/build"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/core-classes" "$OUT/core-dex" "$OUT/assets"

echo '[core] build vscreen core dex -> assets/core.dex'
find "$APP/core-src" -name '*.java' > "$OUT/core-sources.txt"
javac --release 8 -cp "$JAR" -d "$OUT/core-classes" @"$OUT/core-sources.txt"
"$BT/d8" --lib "$JAR" --min-api 26 --output "$OUT/core-dex" $(find "$OUT/core-classes" -name '*.class')
cp "$OUT/core-dex/classes.dex" "$OUT/assets/core.dex"

echo '[1/6] aapt2 compile+link'
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/compiled.zip"
"$BT/aapt2" link -o "$OUT/app-unsigned.apk" -I "$JAR" \
  --manifest "$APP/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -A "$OUT/assets" \
  --min-sdk-version 26 --target-sdk-version 35 \
  "$OUT/compiled.zip"

echo '[2/6] javac'
find "$APP/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 8 -cp "$JAR" -d "$OUT/classes" @"$OUT/sources.txt"

echo '[3/6] d8'
"$BT/d8" --lib "$JAR" --min-api 26 --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo '[4/6] package dex'
cp "$OUT/app-unsigned.apk" "$OUT/app-dex.apk"
(cd "$OUT/dex" && zip -q -u "$OUT/app-dex.apk" classes.dex)

echo '[5/6] zipalign'
"$BT/zipalign" -p -f 4 "$OUT/app-dex.apk" "$OUT/app-aligned.apk"

echo '[6/6] sign'
if [ -n "${KEYSTORE:-}" ]; then
  KS="$KEYSTORE"; ALIAS="${KEY_ALIAS:?set KEY_ALIAS}"; PASS="${KEYSTORE_PASS:?set KEYSTORE_PASS}"
else
  KS="$OUT/debug.keystore"; ALIAS=debug; PASS=android
  [ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass "$PASS" \
    -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=droidstage debug" >/dev/null 2>&1
  echo "WARNING: debug-signed build; set KEYSTORE/KEY_ALIAS/KEYSTORE_PASS for release"
fi
"$BT/apksigner" sign --ks "$KS" --ks-key-alias "$ALIAS" --ks-pass "pass:$PASS" \
  --out "$APP/droidstage.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" verify "$APP/droidstage.apk"
"$BT/aapt2" dump badging "$APP/droidstage.apk" | sed -n "1,4p"
ls -la "$APP/droidstage.apk"
echo BUILD_OK
