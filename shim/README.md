# OCS Camera2 shim

`src/` is the human-readable Java implementation. `smali/` is the assembled form
used by the legacy OCS SDK JAR build. These directories contain the shim implementation.

The tested `marble` APK-local build embeds the working OCS compatibility DEX
and runs with the shared SDK module disabled. The direct build reads the untouched SDK from the ROM and assembles this shim
into the APK without writing a patched JAR. See the [build guide](../docs/BUILD.md).

Classes:
- `CameraUnitImpl` — implements `CameraUnitInterface`; opens Camera2 camera 0/1 and
  initializes `CameraConfigHelper`.
- `OcsCamera2Device` — implements `CameraDeviceInterface`; builds the Camera2 session
  from `SdkCameraDeviceConfig` and the app's preview Surface.
- `OcsCamera2Info` — implements `CameraDeviceInfoInterface` from
  `CameraManager.getCameraCharacteristics()`.
- `OcsStillRequest` — builds the Camera2 still request used by the APK helper.

The shim was compiled against the stock OCS SDK class stubs. Rebuild it when the
target SDK changes; see `docs/BUILD.md`.
