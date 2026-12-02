# Device profiles

Every supported phone has a JSON file in `app/src/main/assets/device_profiles/`.
At startup the app reads `Build.MANUFACTURER` / `Build.MODEL` / `Build.DEVICE` and picks the first profile that matches.
If no profile matches it falls back to `_fallback.json` (generic): the app then uses whatever Camera2 / CameraX expose.

To support a new phone: copy `motorola_edge_60_pro.json`, rename it and change the fields.
The manufacturer, model and codename of your phone are shown in the first-run Setup screen and in Settings > Other > Device check, and in Settings > Advanced > Sensor hardware diagnostics.

## Fields

- `match`: `manufacturers`, `modelContains` (text contained in the model), `modelPrefixes` (start of the model), `devices` (`Build.DEVICE` / `Build.PRODUCT`). A manufacturer AND at least one of model/prefix/device is required.
- `engine.camera2PhysicalEngine60fps`: optional, tested override for 60 FPS video with the Camera2 + OpenGL engine on devices whose physical sensor IDs need a model-specific route. Most devices do not need this flag: the app automatically enables the engine when every detected lens is an independently addressable Camera2 ID with compatible 60 FPS record/preview streams. Otherwise it uses the standard logical CameraX camera when available.
- `engine.zoomCalibration`: `true` = converts the real HAL zoom into the nominal 0.5x / 1x / 3x factors.
- `lenses.ultraWideFactor` / `telephotoFactor`: optical factors of the lens buttons. `0` = detected from sensor physical dimensions or intrinsic calibration; if both are hidden by the vendor, the app falls back to the reported focal-length ratio and the result may need a manual override.
- `lenses.macroLens`: `ULTRAWIDE`, `WIDE` or `TELEPHOTO` to force the macro lens (if missing: automatic choice).
- `tuning`: zoom / transition engine parameters (see `TransitionTuning.kt`).
- `defaults`: default values of the settings on first install and after "Restore all default settings" (keys = names in `CameraSettings.kt`, enums by name, e.g. `"edgeMode": "HIGH_QUALITY"`).
- `ui.disabledModes`: modes to hide (`PHOTO`, `PORTRAIT`, `MACRO`, `VIDEO`).

Profiles are optional for basic lens/60 FPS discovery. They are intended for per-device defaults, quirks and validated overrides, not as a prerequisite for compatible devices. Buttons and settings only appear when the hardware exposes the relevant capability (flash, front camera, 60 FPS, resolutions, ISP modes, stabilization, AWB, HEVC, etc.).

## Package name per phone (Motorola)

Some vendors only expose the physical sensors to allowlisted camera packages. For Motorola the project includes
`com.motorola.camera3`; for Samsung it includes `com.samsung.android.scan3d` and `com.samsung.android.ruler`.
The correct package is model-, chipset- and firmware-dependent. A profile cannot reveal sensors that the HAL hides
from the installed package. See the README ("Build variants") for how to add another variant.
