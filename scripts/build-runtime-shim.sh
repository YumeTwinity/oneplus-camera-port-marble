#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
camera="$(realpath "${1:?stock camera APK required}")"
sdk="$(realpath "${2:?untouched ROM SDK JAR required}")"
xposed_api="$(realpath "${3:?Xposed API jar required}")"
output="$(realpath -m "${4:?module APK output path required}")"
android="$root/tools/android.jar"
mkdir -p "$(dirname "$output")"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

unzip -p "$root/tools/apktool.jar" prebuilt/linux/aapt_64 > "$stage/aapt"
chmod +x "$stage/aapt"
mkdir "$stage/classes" "$stage/dex"
javac --release 8 -cp "$android:$xposed_api" -d "$stage/classes" \
    "$root"/runtime/src/com/marble/camerashim/*.java \
    "$root/patches/app/MarbleCaptureHelper.java" \
    "$root/patches/app/MarblePhotoFilters.java"
jar cf "$stage/runtime.jar" -C "$stage/classes" .
java -cp "$root/tools/r8.jar" com.android.tools.r8.D8 --lib "$android" \
    --classpath "$xposed_api" --min-api 29 --output "$stage/dex" "$stage/runtime.jar"
"$root/scripts/build-apk-local-shim.sh" --dex-only "$camera" "$sdk" "$stage/dex/classes2.dex"
"$stage/aapt" package -f -M "$root/runtime/AndroidManifest.xml" \
    -I "$android" -A "$root/runtime/assets" -F "$stage/runtime.apk"
mkdir -p "$stage/dex/lib/arm64-v8a"
cp "$root/module/system/my_product/lib64/libCombineLut.so" \
    "$root/module/system/my_product/lib64/libCombineLutJni.so" "$stage/dex/lib/arm64-v8a/"
(cd "$stage/dex" && zip -q0 "$stage/runtime.apk" classes.dex classes2.dex lib/arm64-v8a/*.so)
java -jar "$root/tools/uber-apk-signer.jar" --apks "$stage/runtime.apk" --out "$stage/signed"
cp "$stage/signed/runtime-aligned-debugSigned.apk" "$output"
