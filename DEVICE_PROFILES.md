# Device profiles

Every supported phone has a JSON file in `app/src/main/assets/device_profiles/`.
At startup the app reads `Build.MANUFACTURER` / `Build.MODEL` / `Build.DEVICE` and picks the first profile that matches.
If no profile matches it falls back to `_fallback.json` (generic): the app then uses whatever Camera2 / CameraX expose.

To support a new phone: copy `motorola_edge_60_pro.json`, rename it and change the fields.
The manufacturer, model and codename of your phone are shown in the first-run Setup screen and in Settings > Other > Device check, and in Settings > Advanced > Sensor hardware diagnostics.

## Fields

- `match`: `manufacturers`, `modelContains` (text contained in the model), `modelPrefixes` (start of the model), `devices` (`Build.DEVICE` / `Build.PRODUCT`). A manufacturer AND at least one of model/prefix/device is required.
- `engine.camera2PhysicalEngine60fps`: `true` = 60 FPS video with the Camera2 + OpenGL engine and continuous lens switching (needs a logical camera that exposes its physical sensors). Otherwise the standard CameraX engine is used.
- `engine.zoomCalibration`: `true` = converts the real HAL zoom into the nominal 0.5x / 1x / 3x factors.
- `lenses.ultraWideFactor` / `telephotoFactor`: optical factors of the lens buttons. `0` = detected from the hardware.
- `lenses.macroLens`: `ULTRAWIDE`, `WIDE` or `TELEPHOTO` to force the macro lens (if missing: automatic choice).
- `tuning`: zoom / transition engine parameters (see `TransitionTuning.kt`).
- `defaults`: default values of the settings on first install and after "Restore all default settings" (keys = names in `CameraSettings.kt`, enums by name, e.g. `"edgeMode": "HIGH_QUALITY"`).
- `ui.disabledModes`: modes to hide (`PHOTO`, `PORTRAIT`, `MACRO`, `VIDEO`).

Buttons and settings only appear when the hardware really exposes them (flash, front camera, resolutions, ISP modes, stabilization, AWB, HEVC, etc.). The 60 FPS chip stays visible and is enabled per resolution from a generic capability matrix (AE/high-speed ranges, stream minimum frame durations, CamcorderProfiles and encoder limits across logical and physical sensors); no per-device 60 FPS whitelist is needed. Lens chip factors start as optical estimates and are replaced by measured HAL switch thresholds (active physical ID transitions) saved per device/build/camera; nominal thresholds are never inferred.

## Package name per phone (Motorola)

Some vendors only expose the physical sensors to their own camera package. On Motorola phones the physical
sensors (0.5x / 1x / 3x) are only visible to the package `com.motorola.camera3`, so the Motorola APK is built with that
application id. See the README ("Build variants") for how to add another variant.
