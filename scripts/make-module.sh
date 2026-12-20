#!/usr/bin/env bash
# Package one copy of each SDK JAR and recreate the aliases during install.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODULE="$(realpath "${1:-$ROOT/module}")"
OUTPUT="$(realpath -m "${2:-$ROOT/build/oplus-camera-sdk-optimized.zip}")"
cd "$MODULE"

sdk=system/framework/com.oplus.camera.unit.sdk.cam2.jar
adapter=system/framework/com.oplus.camera.unit.sdk.adapter.jar
aliases=(
    system/framework/com.oplus.camera.unit.sdk.jar
    product/framework/com.oplus.camera.unit.sdk.cam2.jar
    product/framework/com.oplus.camera.unit.sdk.jar
    product/framework/com.oplus.camera.unit.sdk.adapter.jar
)

for alias in "${aliases[@]}"; do
    source_jar="$sdk"
    if [[ "$alias" == */com.oplus.camera.unit.sdk.adapter.jar ]]; then
        source_jar="$adapter"
    fi
    if ! cmp -s "$source_jar" "$alias"; then
        echo "SDK alias differs from its source: $alias" >&2
        exit 1
    fi
done

mkdir -p "$(dirname "$OUTPUT")"
stage="$(mktemp -d "$(dirname "$OUTPUT")/.camera-sdk.XXXXXX")"
trap 'rm -rf "$stage"' EXIT
zip -qr9 "$stage/module.zip" module.prop customize.sh install.sh META-INF system product -x "${aliases[@]}"
unzip -tq "$stage/module.zip"
mv -f "$stage/module.zip" "$OUTPUT"
echo "built: $OUTPUT"
