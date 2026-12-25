#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
BT="$ANDROID_HOME/build-tools/33.0.2"; [ -x "$BT/aapt2" ] || BT=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)
AJ="$ANDROID_HOME/platforms/android-33/android.jar"; [ -f "$AJ" ] || AJ=$(ls "$ANDROID_HOME"/platforms/*/android.jar | sort -V | tail -1)
rm -rf build dist; mkdir -p build/classes dist
"$BT/aapt2" link -o build/base.apk -I "$AJ" --manifest android/AndroidManifest.xml --min-sdk-version 26 --target-sdk-version 33
find android/src -name '*.java' > build/sources.txt
javac -source 8 -target 8 -cp "$AJ" -d build/classes @build/sources.txt
"$BT/d8" --lib "$AJ" --output build build/classes/com/homeview/frame/*.class
cp build/base.apk build/unsigned.apk
cd build && zip -q unsigned.apk classes.dex && cd ..
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
base64 -d android/debug.keystore.b64 > build/debug.jks
"$BT/apksigner" sign --ks build/debug.jks --ks-pass pass:android --key-pass pass:android --out dist/homeview.apk build/aligned.apk
"$BT/apksigner" verify --print-certs dist/homeview.apk
ls -l dist/
