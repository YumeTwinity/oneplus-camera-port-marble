# Runtime camera shim for marble

This prototype keeps OPlus Camera v7.006.295 signed and byte-for-byte unchanged.
The separate Marble Camera Runtime APK is an LSPosed-compatible module tested
with Vector on the rooted Poco F5. It loads the OCS compatibility DEX and
the Camera2 helper into the camera process and installs version-specific Java
hooks. The OCS system JAR module can stay disabled.

## Build the separate module

Obtain the original OPlus Camera APK, the untouched OCS SDK JAR from the donor
ROM, and the compile-time [Xposed API 82 jar](https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar).
From the repository root, run:

```sh
scripts/build-runtime-shim.sh work/Camera.apk \
  work/sdk/com.oplus.camera.unit.sdk.jar /path/to/api-82.jar \
  build/MarbleCameraRuntime.apk
```

The build reads the original APK to check SDK class overlap. It outputs only
the module APK. Local test builds sign the module with the bundled debug key.
Use a stable release key for any ROM distribution so future module builds can
update the preloaded package.

## ROM integration and updates

Preload the untouched Camera APK where the target ROM expects
`com.oplus.camera`. Preload `MarbleCameraRuntime.apk` as a separate app, for
example under `product/app/MarbleCameraRuntime/`. The composition and signing
rules for Camera come from the target ROM's existing package and shared-user
configuration. Keep only one system copy of the camera package.

Include a compatible Vector or LSPosed runtime and enable the module only for
`com.oplus.camera`. On the tested Vector build, bootstrap the scope after
Android has registered the packages:

```sh
adb shell su -c '/data/adb/lspd/cli modules enable com.marble.camerashim'
adb shell su -c '/data/adb/lspd/cli scope set com.marble.camerashim com.oplus.camera/0'
```

The module is scoped by package, so the scope can persist when Android replaces
the camera APK during an update. The module checks the app's DEX and manifest
fingerprints before enabling hooks. An unsupported camera release can install
normally, but it needs a matching compatibility profile before this port's
features will run. A clean ROM flash also needs to verify native library
availability and reapply the scope if the loader's configuration was wiped.

Use the module's `lib/arm64/` sidecar directory when preloading the runtime
APK as a system app. It contains the two CombineLut libraries from the donor
ROM. For a normal package install, Android extracts the same libraries from
the runtime APK. The camera APK requires no files copied into its private
installation directory for this runtime path.

## Device test status

A normal package reinstall of OPlus Camera v7.006.295 preserved the module's
Vector scope. The on-device camera SHA-256 matched the untouched source APK.
Separate tests saved a main-camera 4624 × 3472 photo and a 1920 × 1080
30 fps H.264 clip with AAC audio. One VIDEO → PHOTO transition left a black
preview, so continue using the established build for the daily camera.
The staged ROM files have yet to be tested in a flashed image.
