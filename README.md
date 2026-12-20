# OnePlus / ColorOS Camera Port for Xiaomi Poco F5 (`marble`)

Port of **OnePlus / ColorOS Camera (`com.oplus.camera` v7.006.295)** to **Xiaomi Poco F5 (`marble`, SM7475 / Snapdragon 7+ Gen 2)** running a ColorOS port (`model:CPH2723`), using the **OPlus camera interface** and **`marble`'s native Xiaomi MIVI + Qualcomm Spectra ISP / Hexagon DSP hardware post-processing**.

> **Credits:** Built on top of the OCS Camera2 SDK shim and base patching framework from [`zaneeeene/oneplus-camera-port`](https://github.com/zaneeeene/oneplus-camera-port).

---

## 1. Target Device & Camera2 Sensor Map

Verified via `dumpsys media.camera` on `marble`:

| Camera2 ID | Lens | Facing | Focal Length | Max 4:3 JPEG | Video |
|---|---|---|---|---|---|
| `0` | 1x Main (OV64B40, 64MP / 16MP binned) | BACK | 4.68 mm | `4624×3472` (`9248×6944` Hi-Res) | `720p / 1080p / 4K @ 30/60fps` |
| `1` | Front (Selfie) | FRONT | 3.26 mm | `2304×1728` | `720p / 1080p @ 30/60fps` |
| `2` | 0.6x Ultrawide | BACK | 1.65 mm | `3280×2464` | `720p@60 / 1080p@30` |
| `3` | Macro | BACK | 2.00 mm | `1600×1200` | `1280×720@30` |
| `4` | Rear Portrait Bokeh (Logical `0`+`2`) | BACK | 4.68 mm + 1.65 mm | `4624×3472` | — |

**Audio HAL quirk on `marble`:** `MediaRecorder.AudioSource.CAMCORDER` records silence on `marble`'s audio HAL. `MarbleCaptureHelper` uses `MediaRecorder.AudioSource.MIC` (mono, 48 kHz, 128 kbps AAC) and records clean audio. The recorder chooses the video bitrate based on resolution, frame rate, and codec.

---

## 2. Current Architecture

### APK-Local OCS Camera2 Shim
**The APK-local build needs no system OCS SDK JAR at runtime.** The Camera2-backed OCS compatibility classes are embedded directly in `classes37.dex`, and the manifest strips the optional `com.oplus.camera.unit.sdk` `<uses-library>` declaration. `libCombineLut.so` and `libCombineLutJni.so` load from the camera app's native `lib/arm64` directory.

*(A separate experimental Vector/LSPosed zero-patch module also exists in [`runtime/`](runtime/README.md); keep it disabled when running the patched APK-local build so hooks do not duplicate.)*

### Native `marble` Xiaomi MIVI + Hexagon CDSP/NSP Post-Processing
Instead of relying on CPU software denoise or `.png` encoding, `MarbleCaptureHelper` now drives `marble`'s native **`ExtendHal3` (`camera.xiaomi.so`) + `MiAlgoEngine` (`libcamerapostproc.so`)** hardware pipeline:

1. **Vendor HAL prerequisites on `marble`:**
   - `/vendor/etc/camera/camxoverridesettings.txt`: set `algoSDKEnabled=TRUE` and `algoCameraXEnabled=TRUE` (stock defaults are `FALSE`, which forces `Xiaomi::MiCamCustomization::isPassThrough()` to bypass MIVI).
   - `/vendor/etc/camera/xiaomi/miviinfo.json`: add `{"PackageName": "com.oplus.camera"}` to `AppList` (if bind-mounting via Magisk/KernelSU `post-fs-data.d`, stage through `tmpfs` `/dev/...` with `u:object_r:vendor_configs_file:s0`).
   - `/vendor/lib64/camera/plugins/com.xiaomi.plugin.capbokeh.so`: patch stock plugin via `scripts/patch-marble-capbokeh.py` so `ArcCapBokehPlugin::setFrameParams` backfills `LeftFullWidth/Height`, `RightFullWidth/Height`, and `ptFocus` when CHI zeroes `AppliedCrop` on `ZSLSnapshotYUVHAL` (enabling `camId=4` dual-camera stereo bokeh on any object, not just humans).
2. **Warm dual-surface MIVI sessions (`onDeviceReady`):**
   - Immediately on camera launch, Gallery resume, or mode switch, `MarbleCaptureHelper` configures a warm `preview + jpeg` `SessionConfiguration` with `com.xiaomi.sessionparams.operation` (`0xff0a` `Normal`, `0xff0c` `SuperNight`, `0xff12` `Bokeh`), `com.xiaomi.sessionparams.clientName = "com.oplus.camera\0"`, and QTI `enableMFNR` / `EnableMFHDR`.
   - Night carries the same Xiaomi session keys on preview and still requests. The port recreates the JPEG surface when crossing the Night mode boundary so Camera2 applies the new stream configuration on the open device.
   - To retest, open **MORE → NIGHT** and select **1×** (camera ID `0`) or **0.6×** (ID `2`). For the selfie camera (ID `1`), switch to the front camera in **PHOTO**, then open **MORE → NIGHT**. Verify the camera ID, the offline input buffer format and count, and the saved JPEG. The frame counts below are observations from the test scenes.
   - Keeping the MIVI session warm during preview allows `UnifiedHDR_0_cam_0`, `RealTimeFeatureZSLPreviewRawForThirdPartyApp_0`, `MiAILab` scene classification, and Hexagon CDSP/NSP (`libmialgo_basic_cdsp_skel.so`, `libmialgo_rfs_cdsp_skel.so`, `libbitml_nsp_v2_skel.so`) to populate the ZSL & HDR ring buffer *before* the shutter is pressed — eliminating stream teardown on shutter tap (~370 ms capture) and preserving tap-to-focus (`CONTROL_AF_STATE_FOCUSED_LOCKED`) and EV slider compensation.
3. **Hardware JPEG capture:**
   - All photo modes (`Photo`, `Night`, `Portrait`, `0.6x`, `Front`, `64MP Hi-Res`, `Pro`, `Macro`) output native hardware JPEGs (`JPEG_QUALITY = 100`).
   - Uncropped, unfiltered HAL JPEGs without a watermark are written directly to `MediaStore`. Aspect ratio crops and watermarks use the JPEG processing path. A border watermark can increase the final canvas dimensions.
   - When watermarks are **ON**, both standard (`16MP`) and `64MP Hi-Res` (`9248×6944`) render in full 24-bit `ARGB_8888` at `JPEG quality 100` with EXIF preserved (eliminating the earlier 16-bit `RGB_565` gradient banding in `64MP`), and `OrientationEventListener` + `getJpegOrientation()` automatically orient photos, Hasselblad watermarks, and videos for both portrait and landscape captures.

### Compact Patch Footprint

| Measure | Compact APK-Local Build |
|---|---|
| Smali patch source | `patches/marble-stock.patch` (~72 KB / ~2,750 lines — 84% debloated, zero JAR patching) |
| Camera backend | `MarbleCaptureHelper.java`, `MarblePhotoFilters.java`, and `MarbleLivePhoto.java` compiled from `patches/app/` during build |
| APK footprint | 12 modified stock DEX files + `classes37.dex` embedded OCS Camera2 shim + bundled `libCombineLut*.so` |

---

## 3. Verified on Device (`marble`)

| Feature | Device Verification Status |
|---|---|
| **PHOTO (`1x` Main & Front)** | Verified in `logcat`: Rear 1× (`camId=0`) and Front (`camId=1`) run hardware QTI `enableMFNR=1` + `EnableMFHDR=1` + `requestStillMfnr=true` with Spectra ISP `MNDSv2.3` / `HDRRecon` (~330–430 ms capture). Saves native `4624×3472` (rear) / `2304×1728` (front 4-in-1 binned) `.jpg`. |
| **PHOTO aspect ratio** | Native aspect ratio selection reaches preview sizing and saved JPEG cropping. Verified `1:1` (`1200×1200` preview → `3472×3871` JPEG with border), `4:3` (`1440×1080` preview → `3472×5023` JPEG), and `16:9` (`1920×1080` preview) on rear 1×, ultrawide, and front. Hasselblad borders are added after cropping. |
| **Timer & Interval shooting** | Verified 3-second and 10-second delay, 5 shots @ 3s preset, and custom interval (`5 shots`, `2 sec` spacing — all 5 shots fired `2.005 s` apart and saved cleanly) across **Photo, Pro, Night, Portrait, Hi-Res, and Macro** using the native OPlus countdown view. |
| **PHOTO filters** | Native strip with 16 presets, live orientation-aware thumbnails, and Camera2 preview effects. Verified on rear 1× (`Mono`), 0.6× ultrawide (`camId=2`, `fuji-proNegHi.bin`), and front selfie (`camId=1`, `fuji-eterna-v2.cube.rgb.bin`) in both preview and saved JPEGs. Back closes the strip, and reopening it in the same PHOTO session keeps the selected filter highlighted. |
| **Portrait (Rear & Front)** | Verified on Rear Dual-Camera Bokeh (`camId=4`, `0xff12` -> `0x9000` with patched `com.xiaomi.plugin.capbokeh.so`) and Front selfie (`camId=1`, `0xff12`): blurs **any object** (not just humans) with natural colors, clean Rear ↔ Front ↔ Rear toggles (`camId=4 ↔ camId=1`), and race-free Gallery → Back preview resume (`AtomicLong sOpenToken` cancellation). |
| **OIS (Main Camera `camId=0`)** | Verified active at the HAL/QSEE sensor layer: `CameraCharacteristics` advertises `LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION = [0, 1]`, `MarbleCaptureHelper` enables `LENS_OPTICAL_STABILIZATION_MODE_ON` across preview, still capture, and video recording (`dumpsys media.camera` reports `[ON ]`, `still capture completed` logs `ois=1`), and Qualcomm `OIS_#0` (`sns_ois_manager`) ticks at ~`496.7 Hz` during `PHOTO` and `4K60 VIDEO`. |
| **Ultra Steady EIS** | Verified active in Video mode: applies `CONTROL_VIDEO_STABILIZATION_MODE_ON`, `LENS_OPTICAL_STABILIZATION_MODE_ON`, and `org.quic.camera.eisrealtime.EISOISMode = 1` in `SessionConfiguration.setSessionParameters()` across preview and recording sessions, and resets cleanly when leaving Video mode so other modes never freeze. |
| **Pro Mode, RAW DNG, Pro Video & Live Histogram** | Dedicated `Pro` manual ISO / shutter / Kelvin WB / focus with live OpenGL luminance **Histogram** (`glReadPixels`), native **Pro RAW DNG** (`4624×3472` `~32 MB` Bayer `.dng` via `DngCreator` alongside `.jpg`), and a native-styled **PRO Video bar** (`● VIDEO`, `720P / 1080P / 4K`, `30FPS / 60FPS`, `EIS`, live red `● 00:01` recording timer, and shutter red record/stop badge anchored cleanly below overlays), plus dedicated `2MP` Macro (`camId=3`). |
| **Live Photo (Motion Photo)** | Native Photo mode **Live Photo** toggle (`MarbleLivePhoto.java`): captures a rolling `1.6s` `720×960@30fps` H.264 MP4 clip from live GL preview and embeds standard Android/Google **Motion Photo v2 XMP + MP4** directly into full-res `16MP` MIVI JPEGs (plays natively in Gallery & Google Photos). |
| **Gallery Thumbnail Launch** | Instant 1-tap launch into `com.oneplus.gallery` using cached `sLastSavedUri` + `QUERY_ARG_LIMIT = 1` fallback, with clean Back resume to live preview and full non-priv signed-APK stability (no `OplusPreTileDecodeService` / `SystemProperties` / `Settings.System` crashes). |
| **64MP HI-RES** | Verified: displays **`64 MP`** badge and outputs true `9248×6944` quad-Bayer remosaiced hardware `.jpg` via Qualcomm Spectra ISP (`HIGH_QUALITY` NR & edge sharpening), with 24-bit `ARGB_8888` `q100` Hasselblad watermark support and clean return to `16MP` MIVI Photo mode. |
| **Settings & UX Polish** | Wired **Tap to capture** (`pref_camera_tap_shutter_key`), **Location / GPS EXIF** (`pref_camera_recordlocation_key`), clean **mode-switch lens/zoom reset** (`0.6x` `camId=2` resets back to `1x` `camId=0` on mode switch), and removed noisy toast banners. |
| **Auto Orientation & Hasselblad Watermark** | Verified automatic portrait & landscape orientation via `OrientationEventListener` + `getJpegOrientation()` across photos, Hasselblad frame watermarks, and video `setOrientationHint()`. |
| **About Camera Branding** | Displays `Ported by Twinity` under the version text plus a clickable `Twinity Updates` row (`https://t.me/trinonityupdates`) below `Open source licenses`. |
| **Night capture** | Verified live preview and valid JPEG output with Xiaomi SuperNight on the rear 1× main, rear 0.6× ultrawide, and selfie cameras. The HAL processed 8 RAW frames at 4624×3472 on 1×, 10 RAW frames at 3280×2464 on 0.6×, and 8 YUV frames at 2304×1728 on the selfie camera in the tested scenes. |
| **Night shutter progress** | Verified on rear 1×. The native OPlus ring shows estimated progress and resets when the JPEG arrives. A second tap during capture was ignored, and PHOTO preview and capture worked after leaving Night. |
| **Tap-to-Focus & EV Slider** | Verified: tapping focus locks `af=4` (`FOCUSED_LOCKED`), sliding EV keeps focus locked without resetting AF, and still capture preserves both active AF/AE metering regions and EV compensation. |
| **0.6x Ultrawide** | Switches cleanly to Camera2 ID `2` (`3280×2464`) on `< 0.95x` zoom with `0xff0a` Xiaomi MIVI session parameters, and resets cleanly back to `1x` (`camId=0`) on mode switch. |
| **VIDEO (`1080p30`, `1080p60`, `4K30`, `4K60`)** | Verified saved 1080p30/60, 4K30 (`3840×2160` @ `30.07 fps`, standard EIS), and sustained 4K60 (`3840×2160` H.264 `58.7 Mbps` + `48 kHz` AAC, **`58.74 fps`** average while zooming `1× → 2× → 1×` live during recording), plus pause/resume and live frame snapshot. |
| **Slo-mo & Time-lapse** | Camera2 high-speed `1080p@120fps` Slo-mo and `1080p` Time-lapse verified with clean return to live PHOTO preview. |
| **Flash / Torch** | Main camera `FLASH_STATE_FIRED` and torch toggle verified. |

---

## 4. Known Limits & Intentionally Omitted Modes

- **Panorama**: Intentionally left unfixed and removed from the mode selector (not worth implementing a custom stitching pipeline).
- **Video HDR**: Not needed and omitted (`marble`'s stock HAL reports `isVideoHdrSupported=FALSE`, so the port hides the HDR video toggle).
- **Movie mode (`FilmUIContainerV1`)**: Removed from the mode selector; manual video recording is provided directly inside **PRO → VIDEO** (`720P / 1080P / 4K @ 30/60FPS + EIS`).
- **Scan Docs**: Handled by a separate external app outside `com.oplus.camera`.

---

## 5. Build & Deployment

```bash
./scripts/build-marble.sh work/Camera.apk work/sdk/com.oplus.camera.unit.sdk.jar build/Camera-marble-mivi-unsigned.apk
```

To include PHOTO filters, standalone native libs (`libCombineLut.so` + `libCombineLutJni.so`), and APK Signature Scheme v3 release signing (installable via standard `adb install` / Package Installer with zero CorePatch or JAR patching):

```bash
MARBLE_FILTER_LUT_DIR=/path/to/filters_lut \
MARBLE_EXTRA_LIBS_DIR=/path/to/combine-lut-libs \
MARBLE_SIGN_KEYSTORE=$HOME/.android/release.jks \
MARBLE_SIGN_ALIAS=your-alias \
MARBLE_SIGN_PASS=your-pass \
./scripts/build-marble.sh \
    work/Camera.apk work/sdk/com.oplus.camera.unit.sdk.jar build/Camera-marble-signed.apk
```

The filtered build embeds 15 32×32×32 color LUTs. The native strip also includes Original. Builds without a donor LUT directory omit the port’s PHOTO filter strip. The local renderer uses them for thumbnails and live preview, and the JPEG pipeline applies the same LUT after Xiaomi ISP processing. The filters use APK assets and require no additional ODM mount or Meishe libraries.

- `patches/marble-stock.patch` contains the targeted smali edits to stock OPlus Camera `v7.006.295`.
- `patches/app/MarbleCaptureHelper.java` provides the Camera2 session/capture/video controller and Xiaomi MIVI HAL integration.
- `shim/` contains the Camera2-backed OCS SDK compatibility layer embedded into `classes37.dex`.
- **Standalone signed & clean-flash ROM deployment:** Because `AndroidManifest.xml` has no `android:sharedUserId` and `MARBLE_EXTRA_LIBS_DIR` bundles `libCombineLut.so` + `libCombineLutJni.so` uncompressed in `lib/arm64-v8a/`, the v3-signed APK installs cleanly via standard `adb install` / Package Installer or as `/system/app/OplusCamera/OplusCamera.apk` (non-`priv-app`, avoiding Android 15/16 `privapp-permissions` bootloops) with zero CorePatch or `services.jar` patching. For clean-flash ROM integration, include `odm/build.prop` (`com.oplus.camera` in `vendor.camera.aux.packagelist` & `persist.vendor.camera.privapp.list`), `/vendor/etc/camera/camxoverridesettings.txt`, `/vendor/etc/camera/xiaomi/miviinfo.json`, and the `scripts/patch-marble-capbokeh.py`-patched `/vendor/lib64/camera/plugins/com.xiaomi.plugin.capbokeh.so`. See [`docs/BUILD.md`](docs/BUILD.md) for details.

## Credits

- **Original OCS Camera2 SDK Shim & Base Patch Framework:** [`zaneeeene/oneplus-camera-port`](https://github.com/zaneeeene/oneplus-camera-port)
- **Poco F5 (`marble`) Native-UI Port, Capture/Video/Lens/Zoom & Xiaomi MIVI Hardware Backend:** `YumeTwinity`
