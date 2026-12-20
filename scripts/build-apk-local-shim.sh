#!/usr/bin/env bash
# Assemble the marble Camera2 shim directly into the patched camera APK.
set -euo pipefail
dex_only=false
if [[ "${1:-}" == "--dex-only" ]]; then
    dex_only=true
    shift
fi
root="$(cd "$(dirname "$0")/.." && pwd)"
base="$(realpath "${1:?camera APK required}")"
stock="$(realpath "${2:?untouched OCS SDK JAR required}")"
output="$(realpath -m "${3:?output APK required}")"
if [[ "$base" == "$output" ]]; then
    echo "Use a different path for the output APK" >&2
    exit 1
fi
apktool="${APKTOOL_JAR:-$root/tools/apktool.jar}"
android="${ANDROID_JAR:-$root/tools/android.jar}"
r8="${R8_JAR:-$root/tools/r8.jar}"
mkdir -p "$(dirname "$output")"
stage="$(mktemp -d "$(dirname "$output")/.apk-local-shim.XXXXXX")"
trap 'rm -rf "$stage"' EXIT

unzip -p "$stock" classes.dex > "$stage/classes.dex"
(cd "$stage" && zip -q0 stock-dex.zip classes.dex)
java -jar "$apktool" d -r "$stage/stock-dex.zip" -o "$stage/sdk" >/dev/null
python3 "$root/scripts/apk-local/filter-sdk-classes.py" "$base" "$stage/classes.dex" "$stage/sdk/smali"
sdk_camera="$stage/sdk/smali/com/oplus/ocs/camera"
find "$sdk_camera" -maxdepth 1 -name 'CameraUnitImpl*.smali' -delete
cp "$root"/shim/smali/com/oplus/ocs/camera/*.smali "$sdk_camera/"

mkdir -p "$stage/classes" "$stage/d8" "$stage/assembler"
javac --release 8 -cp "$android" -d "$stage/classes" \
    "$root/shim/src/com/oplus/ocs/camera/OcsStillRequest.java"
java -cp "$r8" com.android.tools.r8.D8 --lib "$android" --min-api 29 \
    --output "$stage/d8" "$stage/classes/com/oplus/ocs/camera/OcsStillRequest.class"
(cd "$stage/d8" && zip -q0 helper.zip classes.dex)
java -jar "$apktool" d -r "$stage/d8/helper.zip" -o "$stage/helper" >/dev/null
cp "$stage/helper/smali/com/oplus/ocs/camera/OcsStillRequest.smali" "$sdk_camera/"
javac -cp "$apktool" -d "$stage/assembler" "$root/scripts/AssembleSmali.java"
java -Xmx768m -cp "$stage/assembler:$apktool" AssembleSmali "$stage/sdk/smali" "$stage/classes37.dex" 29

if "$dex_only"; then
    mv "$stage/classes37.dex" "$output"
    echo "built: $output"
    exit 0
fi

python3 "$root/scripts/apk-local/remove-sdk-library.py" "$base" "$stage/AndroidManifest.xml"
cp "$base" "$stage/camera.apk"
(cd "$stage" && zip -q0 camera.apk classes37.dex AndroidManifest.xml)
unzip -tq "$stage/camera.apk"
mv "$stage/camera.apk" "$output"
echo "built: $output"
