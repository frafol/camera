# Camera Pro

A feature-rich Android camera app built with **Jetpack Compose (Material 3)**, **CameraX** and **Camera2**.
It exposes every lens and tuning option your phone really supports (0.5x / 1x / 3x lenses, 60 FPS video with
seamless lens switching, Pro controls, portrait bokeh, macro mode…) and adapts itself to your phone's Material You colors.

> The code lives in the package `it.frafol.camera`. All user-facing text is in English by default and can be translated into any language
> (see [Languages](#languages)).

## Table of contents

1. [Features](#features)
2. [Supported phones and device profiles](#supported-phones-and-device-profiles)
3. [First run: Setup](#first-run-setup)
4. [Languages](#languages)
5. [Design: Material 3 and your phone's colors](#design-material-3-and-your-phones-colors)
6. [Installing a release](#installing-a-release)
7. [Building from source](#building-from-source)
8. [Build variants (why there are several APKs)](#build-variants-why-there-are-several-apks)
9. [GitHub Actions: automatic releases](#github-actions-automatic-releases)
10. [Project structure](#project-structure)
11. [Adding support for a new phone](#adding-support-for-a-new-phone)
12. [Troubleshooting](#troubleshooting)
13. [Limitations](#limitations)

## Features

- **Capture modes:** Photo, Portrait (software bokeh with adjustable aperture, blur strength and lighting), Macro (close-up lens selection, manual focus, focus peaking, macro light) and Video.
- **Lens switching:** 0.5x / 1x / 3x buttons plus continuous pinch-to-zoom with a 120 Hz spring-physics zoom engine.
- **Video:** 4K / 1080p / 720p, 30 / 60 FPS / Auto, H.264 or H.265 (HEVC), bitrate presets, OIS/EIS stabilization, AE lock while recording, audio source / bitrate / sample rate.
- **60 FPS pipeline:** on supported phones a dedicated Camera2 + OpenGL pipeline records 60 FPS video with continuous lens switching in a single file (look-ahead switching, color matching, optional radial blur transition).
- **Image quality:** Ultra HDR JPEG output (Android 14+, vivid HDR photos in Gallery), optional full-sensor resolution, high-quality noise reduction / edge enhancement / tone mapping / chromatic-aberration correction on stills, high-quality tone mapping in the preview, and a wide color gamut window on capable screens. Each option is only used when the phone advertises it.
- **Pro controls:** exposure compensation (EV) with a quick on-screen bar (tap to focus, then drag up/down), white balance presets, color profiles, edge enhancement, noise reduction, distortion and shading correction (only the ones the phone exposes).
- **Viewfinder tools:** composition grids (3x3, 4x4, golden ratio, diagonals), gyroscope horizon level, zoom badge, self-timer, flash, front camera with optional selfie mirroring.
- **Controls and feedback:** volume keys as shutter or zoom, haptic feedback intensity, shutter sound, file name prefix, optional maximum screen brightness.
- **Adaptive UI:** buttons and settings only appear if the hardware really exposes them.
- **Sensor diagnostics:** Settings > Advanced shows the Camera2 IDs, focal lengths, physical sensors and the active engine, which is handy when adding a new phone.

## Supported phones and device profiles

Phone-specific values live in JSON files, not in code. Each file in
[`app/src/main/assets/device_profiles/`](app/src/main/assets/device_profiles) describes one phone:

| Profile | Phone |
|---|---|
| `motorola_edge_60_pro.json` | Motorola Edge 60 Pro |
| `moto_g62_5g.json` | Motorola Moto G62 5G |
| `redmi_note_14_pro_5g.json` | Xiaomi Redmi Note 14 Pro 5G |
| `_fallback.json` | Any other phone (generic) |

At startup the app matches `Build.MANUFACTURER`, `Build.MODEL` and `Build.DEVICE` against the profiles. If none matches, the
generic profile is used and the app shows what Camera2 and CameraX expose on that phone. See
[`DEVICE_PROFILES.md`](DEVICE_PROFILES.md) for every field.

## First run: Setup

The first time the app starts it shows a Setup screen that:

1. **Checks your device**: manufacturer, model and Android version, whether a dedicated profile exists, the Camera2 hardware level, the number of rear cameras, the detected lenses and the permission status. The verdict is one of *supported*, *compatible* (generic profile) or *limited compatibility* (legacy camera API).
2. **Lets you pick a language** (English is the default).
3. Continues to the permission request and then to the camera.

You can see the device check and change the language again at any time in **Settings > Other**.

## Languages

English is the source language and the default. The translation system is deliberately simple:

- **The English text is the key.** The code calls `tr("Photo saved to Gallery")`; with no language file at all you simply get English.
- **Bundled languages** are flat JSON files in [`app/src/main/assets/lang/`](app/src/main/assets/lang):
  `en.json` (the full list of strings, identity map) and `it.json` (Italian). They switch instantly.
- **Any other language is downloaded on demand.** When you pick a language that is not bundled, the app machine-translates every string with a
  free online service, shows a progress dialog and saves the result to the app's private storage
  (`files/lang/<code>.json`). From then on that language works offline and is remembered.
- **Placeholders** such as `{0}` and `{1}` are kept intact. If a machine translation loses or changes a placeholder, the app keeps the English text for that string.
- **Translation service.** The downloader (`Translator` in [`I18n.kt`](app/src/main/java/it/frafol/camera/I18n.kt)) first uses the public Google Translate web
  endpoint (no API key, *unofficial*, may be rate-limited or change) and falls back to MyMemory. Swap the implementation of `Translator.translate()` if you prefer another service.
  Internet access is only used for this download.

### Adding a language permanently (recommended for quality)

Machine translation is good but not perfect. To ship a reviewed translation:

1. Copy `app/src/main/assets/lang/en.json` to `app/src/main/assets/lang/<code>.json` (for example `de.json`).
2. Translate the **values** only; never change the keys and keep `{0}`, `{1}`… placeholders.
3. Make sure the language is listed in `I18n.LANGUAGES` in `I18n.kt` (the picker list). Bundled files are picked up automatically.
4. Optionally add `app/src/main/res/values-<code>/strings.xml` with the translated `app_name` for the launcher label.

### Adding new text to the app

Wrap every new user-visible string in `tr("English text")` (or `tr("Hello {0}", name)`), then add the same key to `en.json` (and `it.json`).
For enum labels, the enum entry holds the English text and exposes `label` through `tr(...)`.

## Design: Material 3 and your phone's colors

- The whole UI uses **Material 3** components, shapes and typography.
- On **Android 12+** the colors come from your wallpaper (*Material You / dynamic color*). On older versions a static palette is used.
- **Animations everywhere:** the shutter blinks and a ring radiates from the shutter button on every shot; the saved photo or video pops in as a thumbnail card (tap to open it in the Gallery) instead of a plain message; the mode selector morphs between modes, controls slide in and out per mode, buttons react to touch, the camera-flip button spins, the timer counts down with animated digits, lens changes fade through a short veil, and the Setup and Settings screens animate in (Settings tabs slide).
- The Setup and Settings screens follow the phone's **light / dark** theme. The camera overlay is always dark (but still tinted with your colors) so controls stay readable over the live preview.

## Installing a release

1. Open the **Releases** page of this repository and download the APK for your phone:
   - `Camera-motorola.apk` for Motorola phones (package `com.motorola.camera3`, exposes all sensors),
   - `Camera-generic.apk` for every other phone.
2. Allow installation from unknown sources, open the APK and install it.
3. The two APKs have different package names, so they install side by side. Install only the one that fits your phone.

## Building from source

Requirements: JDK 17+, Android SDK with *Platform 36*, Gradle 8.11.1 (the Windows helper downloads it for you).

**Windows:** double-click `BUILD_CAMERA.bat`. It checks Java and the Android SDK, installs missing SDK parts, downloads Gradle and builds the debug APK.

**Any OS:**

```bash
# Motorola build (default application id: com.motorola.camera3)
gradle :app:assembleDebug

# Generic build
gradle :app:assembleDebug -PappId=it.frafol.camera
```

The APK ends up in `app/build/outputs/apk/`.

## Build variants (why there are several APKs)

Android lets the vendor's camera HAL decide which apps may see which sensors. On Motorola phones the physical sensors
(ultra-wide, wide, telephoto) are only exposed to the package `com.motorola.camera3`; with any other package the phone shows just the main camera.
Therefore the **application id** is chosen at build time with `-PappId=...` (`app/build.gradle`):

- default: `com.motorola.camera3` (Motorola variant),
- `-PappId=it.frafol.camera`: generic variant.

The code itself is identical; only the package name changes. Other vendors may have similar restrictions or none at all. If a phone only shows
its main camera, build a variant with another package and check whether more sensors appear.
Using another app's package name is a workaround intended for personal use.

## GitHub Actions: automatic releases

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs on every push to `main` (and manually from the Actions tab):

1. A matrix job builds one APK per variant (`generic`, `motorola`, …).
2. A release job creates a **new GitHub release** (tag `v<versionName>-build<run number>`) and attaches all APKs.

**Add a variant:** add a row to the matrix, for example `- { name: new-phone, appId: com.example.camera }`, and mention it in the release body.

**Repository setup**

1. *Settings > Actions > General > Workflow permissions*: select **Read and write permissions** (needed to create releases).
2. Optional but recommended: sign releases with your own key, otherwise every build is signed with a debug key and Android will refuse to update an installed app signed with a different key.

   ```bash
   keytool -genkeypair -v -keystore release.jks -alias camera -keyalg RSA -keysize 2048 -validity 10000
   base64 -w0 release.jks    # copy the output
   ```

   Add these repository secrets: `KEYSTORE_BASE64` (the base64 output), `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. Keep `release.jks` safe and never commit it.

## Project structure

```
app/src/main/
├── java/it/frafol/camera/
│   ├── MainActivity.kt           Camera UI, CameraX / Camera2 orchestration, zoom engine, capture
│   ├── Setup.kt                  First-run Setup: device check + language picker
│   ├── Animations.kt             Shutter blink / ripple, captured-media card, staggered entrance
│   ├── Theme.kt                  Material 3 theme (dynamic colors, shapes, typography)
│   ├── I18n.kt                   Translation system (tr(), language download, machine translation)
│   ├── SettingsScreen.kt         Settings (Photo, Video, Pro & Color, Advanced, Other)
│   ├── CameraSettings.kt         Persistent settings state and option enums
│   ├── DeviceProfile.kt          Loads and matches device profile JSON files
│   ├── DeviceCapabilities.kt     Probes what the phone really supports
│   ├── MultiCameraHelper.kt      Back-camera analysis: logical / physical sensors, macro lens
│   ├── Camera2VideoEngine.kt     60 FPS Camera2 engine
│   ├── GlVideoPipeline.kt        OpenGL pipeline (lens transitions, sharpening)
│   ├── PortraitBokehProcessor.kt Software portrait bokeh
│   └── TransitionTuning.kt       Zoom / transition tuning values
├── assets/
│   ├── device_profiles/*.json    One file per phone
│   └── lang/*.json               Bundled translations (en, it)
└── res/                          app_name (values/ and values-it/)
```

## Adding support for a new phone

1. Install the generic APK on the phone and open **Settings > Advanced > Sensor hardware diagnostics**. Note the manufacturer, model, device codename, Camera2 IDs and physical sensors.
2. Copy `device_profiles/motorola_edge_60_pro.json`, rename it (for example `my_phone.json`) and edit `match`, `lenses`, `engine` and `defaults`.
3. If the phone hides its physical sensors from third-party apps, add a build variant with the package it needs (see [Build variants](#build-variants-why-there-are-several-apks)).
4. Rebuild and test the lens buttons, 60 FPS video and macro mode. Pull requests are welcome.

## Troubleshooting

- **Only the main camera shows up (no 0.5x / 3x).** The phone probably hides the physical sensors from your package name. On Motorola use the Motorola APK (`com.motorola.camera3`). On other phones see [Build variants](#build-variants-why-there-are-several-apks).
- **Language download fails.** Check the internet connection and try again; the free translation services can be rate-limited. Nothing is saved when most strings fail.
- **The app does not update over an older install.** Releases signed with a different key cannot update each other. Uninstall first, or configure the signing secrets once and keep using the same key.
- **A setting is missing.** Settings only appear when the phone exposes the matching Camera2 capability.

## Limitations

- **Stock camera look.** Phone makers' own camera apps use private multi-frame HDR / night pipelines that no third-party API exposes. This app gets the best that Camera2 / CameraX allow (see *Image quality* above); results can still differ from the stock app. CameraX Extensions (vendor HDR / Night) are the next step where a phone provides them.

- Machine-translated languages can contain mistakes; bundle a reviewed JSON for a better result.
- The 60 FPS multi-lens pipeline needs a logical camera that exposes its physical sensors.
- The app is developed and tested mainly on the Motorola Edge 60 Pro; other profiles may need tuning.
