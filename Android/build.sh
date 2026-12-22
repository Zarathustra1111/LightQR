#!/bin/bash
# JDK 17, Android SDK platform 35, Build Tools 35.0.0
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="${BT:-$SDK/build-tools/35.0.0}"
PLATFORM="${PLATFORM:-$SDK/platforms/android-35/android.jar}"
OUT="${OUT:-$PWD/build}"
mkdir -p "$OUT"
ZX="${ZX:-$OUT/core-3.5.3.jar}"
if [[ ! -f "$ZX" ]]; then
    curl -fLsS https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar -o "$ZX"
fi
echo "8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82  $ZX" | shasum -a 256 -c -
TMP=$(mktemp -d "$OUT/tmp.XXXXXX")
mkdir -p "$TMP/classes"
"$BT/aapt2" compile --dir res -o "$TMP/res.zip"
"$BT/aapt2" link -I "$PLATFORM" --manifest AndroidManifest.xml -A assets -o "$TMP/app.apk" "$TMP/res.zip"
javac -encoding UTF-8 --release 8 -classpath "$PLATFORM:$ZX" -d "$TMP/classes" src/cn/lightqr/receiver/*.java
jar cf "$TMP/code.jar" -C "$TMP/classes" .
"$BT/d8" --release --min-api 29 --lib "$PLATFORM" --output "$TMP" "$TMP/code.jar" "$ZX"
(cd "$TMP" && zip -q -0 app.apk classes.dex)
"$BT/zipalign" -f 4 "$TMP/app.apk" "$TMP/aligned.apk"
KEY="${KEY:-$OUT/local.p12}"
if [[ ! -f "$KEY" ]]; then
    (umask 077
     keytool -genkeypair -keystore "$KEY" -storepass changeit -keypass changeit -alias lightqr -keyalg RSA -keysize 3072 -validity 9125 -dname 'CN=LightQR Local Build')
fi
"$BT/apksigner" sign --ks "$KEY" --ks-pass pass:changeit --out "$OUT/LightQR.apk" "$TMP/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/LightQR.apk"
"$BT/aapt2" dump badging "$OUT/LightQR.apk" | head -20
