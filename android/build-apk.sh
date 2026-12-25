#!/usr/bin/env bash
# Build the full standalone HomeView APK: frame/ pages + sample photos/wallpapers are
# copied into APK assets, and the Java LocalServer serves them (plus /api/*) on
# 127.0.0.1 inside the app. No computer, no address to type in.
set -euo pipefail
cd "$(dirname "$0")/.."
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$ANDROID_HOME/build-tools/33.0.2"; [ -x "$BT/aapt2" ] || BT=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)
AJ="$ANDROID_HOME/platforms/android-33/android.jar"; [ -f "$AJ" ] || AJ=$(ls "$ANDROID_HOME"/platforms/*/android.jar | sort -V | tail -1)
rm -rf build dist; mkdir -p build/classes dist

# --- assets: the whole frame app, sample photos, wallpapers, fonts (if supplied)
mkdir -p build/assets/frame build/assets/samples/photos build/assets/wallpapers build/assets/fonts
cp -r frame/. build/assets/frame/
cp samples/photos/*.jpg build/assets/samples/photos/ 2>/dev/null || true
cp samples/photos/*.jpg build/assets/wallpapers/ 2>/dev/null || true
for f in wallpapers/*.jpg wallpapers/*.jpeg wallpapers/*.png wallpapers/*.webp; do
  [ -f "$f" ] && cp "$f" build/assets/wallpapers/
done
for f in fonts/*.woff2; do
  [ -f "$f" ] && cp "$f" build/assets/fonts/
done
echo "assets: $(find build/assets -type f | wc -l) files, $(du -sh build/assets | cut -f1)"

"$BT/aapt2" link -o build/base.apk -I "$AJ" --manifest android/AndroidManifest.xml \
  -A build/assets --min-sdk-version 26 --target-sdk-version 33
find android/src -name '*.java' > build/sources.txt
javac -source 8 -target 8 -cp "$AJ" -d build/classes @build/sources.txt
"$BT/d8" --lib "$AJ" --min-api 26 --output build build/classes/com/homeview/frame/*.class
cp build/base.apk build/unsigned.apk
cd build && zip -q unsigned.apk classes.dex && cd ..
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
base64 -d android/debug.keystore.b64 > build/debug.jks
"$BT/apksigner" sign --ks build/debug.jks --ks-pass pass:android --key-pass pass:android --out dist/homeview.apk build/aligned.apk
"$BT/apksigner" verify --print-certs dist/homeview.apk
# the frame app must really be inside the APK, not just referenced
unzip -l dist/homeview.apk > build/apk-contents.txt
grep -q 'assets/frame/hv/index.html' build/apk-contents.txt || { echo "ERROR: frame assets missing from APK"; exit 1; }
grep -q 'assets/samples/photos/' build/apk-contents.txt || { echo "ERROR: sample photos missing from APK"; exit 1; }
ls -l dist/
