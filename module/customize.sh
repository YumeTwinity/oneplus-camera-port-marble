#!/system/bin/sh
# Recreate the SDK aliases as regular files at the original mount paths.
link_sdk_jar() {
  source_jar="$MODPATH/system/framework/$1"
  target_jar="$MODPATH/$2"
  mkdir -p "${target_jar%/*}" || abort "! Could not create SDK library directory"
  ln -f "$source_jar" "$target_jar" || cp -f "$source_jar" "$target_jar" ||
    abort "! Could not prepare $2"
}

ui_print "- Preparing camera SDK library aliases"
link_sdk_jar com.oplus.camera.unit.sdk.cam2.jar system/framework/com.oplus.camera.unit.sdk.jar
link_sdk_jar com.oplus.camera.unit.sdk.cam2.jar product/framework/com.oplus.camera.unit.sdk.cam2.jar
link_sdk_jar com.oplus.camera.unit.sdk.cam2.jar product/framework/com.oplus.camera.unit.sdk.jar
link_sdk_jar com.oplus.camera.unit.sdk.adapter.jar product/framework/com.oplus.camera.unit.sdk.adapter.jar
