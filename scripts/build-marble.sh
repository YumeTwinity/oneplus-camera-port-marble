#!/usr/bin/env bash
# Build the unsigned Poco F5 APK from stock and the compact source patch.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
stock="$(realpath "${1:?stock OPlus Camera v7.006.295 APK required}")"
sdk="$(realpath "${2:?untouched OCS SDK JAR required}")"
output="$(realpath -m "${3:?output APK required}")"
if [[ "$output" == "$stock" || "$output" == "$sdk" ]]; then
    echo "Choose a different path for the output APK." >&2
    exit 1
fi
if [[ "$(sha256sum < "$stock" | cut -d' ' -f1)" != "5d69459b7b2b15fbe7ea3b1912e16bbb0041ef24ce5b3f064bf9d3aba535e4da" ]]; then
    echo "The camera APK does not match the stock build used for this patch." >&2
    exit 1
fi

apktool="${APKTOOL_JAR:-$root/tools/apktool.jar}"
android="${ANDROID_JAR:-$root/tools/android.jar}"
r8="${R8_JAR:-$root/tools/r8.jar}"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

mapfile -t smali_dirs < <(sed -n 's|^+++ b/\(smali[^/]*\)/.*|\1|p' "$root/patches/marble-stock.patch" | sort -u)
dex_files=()
for dir in "${smali_dirs[@]}"; do
    dex_files+=("classes${dir#smali_classes}.dex")
    if [[ "$dir" == "smali" ]]; then dex_files[-1]="classes.dex"; fi
done

python3 - "$stock" "$stage/stock-dex.zip" "${dex_files[@]}" <<'PY'
import sys
from zipfile import ZipFile

source, output, *names = sys.argv[1:]
with ZipFile(source) as apk, ZipFile(output, "w") as subset:
    for name in names:
        subset.writestr(name, apk.read(name))
PY
java -jar "$apktool" d -r "$stage/stock-dex.zip" -o "$stage/decoded" >/dev/null
patch --batch --forward --fuzz=0 -d "$stage/decoded" -p1 < "$root/patches/marble-stock.patch" >/dev/null

mkdir "$stage/classes" "$stage/d8" "$stage/asm"
javac --release 8 -cp "$android" -d "$stage/classes" "$root/patches/app/MarbleCaptureHelper.java" \
    "$root/patches/app/MarblePhotoFilters.java" \
    "$root/patches/app/MarbleLivePhoto.java"
jar cf "$stage/helper.jar" -C "$stage/classes" .
java -cp "$r8" com.android.tools.r8.D8 --lib "$android" --min-api 29 \
    --output "$stage/d8" "$stage/helper.jar"
(cd "$stage/d8" && zip -q0 helper.zip classes.dex)
java -jar "$apktool" d -r "$stage/d8/helper.zip" -o "$stage/helper" >/dev/null
cp "$stage/helper/smali/com/oplus/camera/"*.smali "$stage/decoded/smali_classes23/com/oplus/camera/"

javac -cp "$apktool" -d "$stage/asm" "$root/scripts/AssembleSmali.java"
for i in "${!smali_dirs[@]}"; do
    java -Xmx768m -cp "$stage/asm:$apktool" AssembleSmali \
        "$stage/decoded/${smali_dirs[$i]}" "$stage/${dex_files[$i]}" 29
done
cp "$stock" "$stage/camera.apk"
(cd "$stage" && zip -q0 camera.apk "${dex_files[@]}")
if [[ -n "${MARBLE_FILTER_LUT_DIR:-}" ]]; then
    python3 - "$stage/camera.apk" "$MARBLE_FILTER_LUT_DIR" <<'LUTS'
from pathlib import Path
import sys
from zipfile import ZipFile, ZIP_DEFLATED

apk, directory = sys.argv[1:]
directory = Path(directory)
names = """blackandwhite.cube.rgb.bin cyberpunk-kitsch-3.1.CUBE.rgb.bin
fuji-eterna-v2.cube.rgb.bin fuji.cube.rgb.bin gourmet.cube.rgb.bin kodak.cube.rgb.bin
mono.cube.rgb.bin morandi.cube.rgb.bin natural.cube.rgb.bin
vivid-cool.cube.rgb.bin vivid-lut.cube.rgb.bin vivid-warm.cube.rgb.bin""".split()
# Use a donor look when the matching version of a Fuji LUT is unavailable.
fallbacks = {"fuji_cc.bin": "type_fuji_chrome", "fuji-nc.bin": "type_fuji_astia",
             "fuji-proNegHi.bin": "type_fuji_provia"}
with ZipFile(apk, "a", ZIP_DEFLATED) as archive:
    for name in names + list(fallbacks):
        source = directory / name
        if not source.is_file() and name in fallbacks:
            source = directory / fallbacks[name]
        if source.stat().st_size != 32 ** 3 * 4:
            raise SystemExit(f"Unsupported PHOTO LUT: {source}")
        archive.write(source, f"assets/marble/photo-luts/{name}")
LUTS
fi
if [ -n "${MARBLE_EXTRA_LIBS_DIR:-}" ]; then
    python3 - "$stage/camera.apk" "$MARBLE_EXTRA_LIBS_DIR" <<'LIBS'
import pathlib, sys, zipfile
apk = pathlib.Path(sys.argv[1])
lib_dir = pathlib.Path(sys.argv[2])
with zipfile.ZipFile(apk, "a") as archive:
    existing = set(archive.namelist())
    for so in sorted(lib_dir.glob("*.so")):
        arc = f"lib/arm64-v8a/{so.name}"
        if arc not in existing:
            archive.write(so, arc, compress_type=zipfile.ZIP_STORED)
LIBS
fi
"$root/scripts/build-apk-local-shim.sh" "$stage/camera.apk" "$sdk" "$output"
if [ -n "${MARBLE_SIGN_KEYSTORE:-}" ]; then
    signer="${UBER_APK_SIGNER_JAR:-$root/tools/uber-apk-signer.jar}"
    sign_out="$stage/signed"
    mkdir -p "$sign_out"
    java -jar "$signer" \
        --apks "$output" \
        --ks "$MARBLE_SIGN_KEYSTORE" \
        --ksAlias "${MARBLE_SIGN_ALIAS:?set MARBLE_SIGN_ALIAS}" \
        --ksPass "${MARBLE_SIGN_PASS:?set MARBLE_SIGN_PASS}" \
        --ksKeyPass "${MARBLE_SIGN_KEY_PASS:-$MARBLE_SIGN_PASS}" \
        --out "$sign_out"
    signed_apk="$(find "$sign_out" -maxdepth 1 -name '*-aligned-signed.apk' | head -n 1)"
    if [ -z "$signed_apk" ]; then
        echo "uber-apk-signer did not produce a signed APK" >&2
        exit 1
    fi
    mv -f "$signed_apk" "$output"
    echo "signed: $output"
fi
