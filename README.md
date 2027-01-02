> [!CAUTION]
> KEEP ANDROID OPEN. https://keepandroidopen.org/
>
> We oppose Google's increasing centralization of Android and restrictions that threaten developer freedom, independent app distribution, and user choice.
> Android must remain open, customizable, and accessible. Users deserve control over their devices, and developers deserve the freedom to create and distribute their software.
>
> Keep Android Open. Keep the freedom to choose.

# Camera
A feature-rich Android camera app built with **Jetpack Compose (Material 3)**, **CameraX** and **Camera2**.
It exposes every lens and tuning option your phone really supports (0.5x / 1x / 3x lenses, 60 FPS video with
seamless lens switching, Pro controls, portrait bokeh, macro mode…) and adapts itself to your phone's Material You colors.

> The code lives in the package `it.frafol.camera`. All user-facing text is in English by default and can be translated into any language
> (see [Languages](#languages)).

## Table of contents

1. [Features](#features)
2. [Live LAN Streaming](#live-lan-streaming)
3. [Supported phones and device profiles](#supported-phones-and-device-profiles)
4. [First run: Setup](#first-run-setup)
5. [Languages](#languages)
6. [Design: Material 3 and your phone's colors](#design-material-3-and-your-phones-colors)
7. [Installing a release](#installing-a-release)
8. [Building from source](#building-from-source)
9. [Performance benchmarks](#performance-benchmarks)
10. [Build variants (why there are several APKs)](#build-variants-why-there-are-several-apks)
11. [GitHub Actions: automatic releases](#github-actions-automatic-releases)
12. [Project structure](#project-structure)
13. [Adding support for a new phone](#adding-support-for-a-new-phone)
14. [Troubleshooting](#troubleshooting)
15. [Limitations](#limitations)

## Features

- **Capture modes:** Photo, Portrait (neural bokeh: on-device subject segmentation + depth estimation, adjustable aperture, blur strength and lighting; live blurred preview), Night (the phone's own night pipeline when it is exposed, otherwise multi-frame stacking), Macro (close-up lens selection, manual focus, focus peaking, macro light), Video, Horizon Lock, Dual recording, Timelapse, Photosphere 360, Live LAN Streaming and Stars (below). When there are more than four modes, the lowest-priority ones move into a **More** button at the end of the mode bar (`MAX_INLINE_MODES` / `CaptureMode.priority` in `MainActivity.kt`).
- **Lens switching:** buttons for every detected sensor (for example 0.7x / 1x / 2.8x / 9.7x) plus continuous pinch-to-zoom with a 120 Hz spring-physics zoom engine. The optical factor is only the initial chip estimate: during normal use the app measures the zoom ratio at which the logical HAL's active physical ID actually changes (discarding low-light, close-focus and jump samples). Tapping an unmeasured tele chip brackets the switch in coarse steps, dwells on fresh capture results until the returned zoom catches up, confirms the active physical ID over several results, then re-crosses in fine steps (retrying once if the activation sample was filtered) before saving it per device/build/camera, and updates chips, slider and labels to that measured threshold. No nominal threshold is inferred and no UI zoom mapping is applied. The ultra-wide chip is aligned with the logical HAL's advertised minimum zoom (for example 0.6x), so chip, click target and slider minimum are the same reachable value instead of the optical estimate (0.7x) the slider could zoom past. An experimental **Multi-Camera Switch** setting (Settings > Photo, default off) lets the app decide which sensor is shown at optical-factor zoom thresholds, with GL crop providing the zoom between sensors instead of HAL switching. It first tries an adjacent concurrent pair (for example ultra-wide+main or main+tele), because field testing showed pairs sustaining the rate while invoking a third sensor could black/stall the preview and force the original route. A larger group is only a later candidate, must sustain every sensor at about 90% of the requested rate in a hidden pre-reveal proof, and a failure is remembered for the build fingerprint and app version before downgrading to the adjacent pair containing the zoom destination: crossing to the next pair is strictly sequential and serialized: the main/anchor is first proven displayed with a recent frame and held in GL (crop following the spring zoom), the old partner is closed, the anchor session alone is closed while its device and surface stay open, the new partner device is opened, and only then are both sessions configured and restarted, because opening a partner beside an already-configured anchor session failed with ERROR_MAX_CAMERAS_IN_USE in the field; the new sensor switches in on its first valid, colour-cleared frame once the anchor is streaming again, with no full close, including while recording, and a failed swap backs off instead of retrying on every spring frame, with one automatic retry scheduled when the backoff expires (doubling, bounded) so a stationary zoom does not stay on the anchor crop; cancellation/teardown never records a failure. The incoming partner is a separate GL proof source while it streams: spring frames requesting the anchor cannot turn a YUV partner hidden and starve its colour proof, and it cannot become displayed or move the chip until repeated colour proof passes, so a green partner never flashes when the hold ends. If neither destination, previous pair nor anchor-only can be configured, adaptive state and GL sources are cleared coherently and the original route is restored at once (while recording the hold frame keeps feeding the recorder until the file is finalized). A photo shutter pressed during a swap is queued behind it and captured on the sensor displayed when it settles instead of being lost. A stale/green third sensor downgrades to a pair and a stale/green partner is removed to the anchor instead of blacking the preview. Every sensor in the group is targeted from the first repeating request and targets are never added or removed during use, because field logs showed target churn halving frame rate, killing re-added sensors and making switching intermittent. Logical-physical streams are YUV_420_888 only: Android guarantees physical-stream replacement for YUV/RAW, while PRIVATE physical buffers are implementation-defined and produced chroma-zero green in the field with a correct OES transform/shader, so they are never offered for a logical group. Photo uses two physical YUV previews plus one logical JPEG stream, exactly the guaranteed logical YUV+JPEG replacement combination, instead of a full-resolution physical JPEG reader per lens that field logs showed serialising the HAL to about half rate. Independent concurrent cameras with PRIVATE SurfaceTexture/OES zero-copy streams are tried first and YUV as fallback, even when the platform does not declare that rear+rear set; it is an isolated opt-in experiment and is only claimed from simultaneous real frames. Logical-physical YUV is a later fallback, and a cached chroma-zero-green logical group is not retried on every opening. Neither transport is trusted from configuration alone: a new group streams hidden behind a colour-proof hold, rendering nothing to preview, recorder or live, until every sensor passes repeated recent-frame colour proof over a settling span, and colour is rechecked during performance acceptance, in use and before every lens switch. A group that turns green is hidden and discarded for the next candidate or the original route without being shown. After frame and colour proof the group is revealed and performance acceptance is measured in the background for at least 2 seconds after warmup without blocking the preview: every streaming sensor and the drawn preview must sustain roughly 90% of the requested frame rate without growing frame age, and a borderline result (for example 26 fps at a requested 30) gets a second measurement instead of an immediate fallback and is never saved as a permanent failure. Zoom follows the same spring animation as normal mode for chips, slider and pinch, with GL crop updated every frame and the sensor switching at its threshold during the animation. An already-active group is never reopened for a lens inside it. Photo preview streams are a single 1280x720 variant, with no resolution retries for a group rejected on frame rate. The logical zoom ratio is requested at the widest lens factor in the group, because physical streams are field-of-view matched to the logical stream: at zoom 1 the ultra-wide stream would be cropped to the main field of view. Per-sensor effective factors are verified from physical capture-result crop region, zoom ratio, focal length, sensor size, active array and stream aspect, and GL crop uses that real factor. Switching inside the pair is only a GL source selection on an already-streaming sensor, gated on a fresh frame; a stale requested sensor holds the last frame instead of flickering to another lens. Crossing outside the pair swaps only the partner device as described above under the GL hold frame, so a recording file continues uninterrupted. A sustained frame-rate collapse or sensor death restores the original method at once and is remembered for the current build fingerprint and app version, with Settings showing the device as not supported until Retry is tapped or the app/OS updates. This is genuinely experimental and depends on the phone's hardware and HAL; switching is not guaranteed to become instant. It is separate from the earlier experimental ultra-wide GL crop setting and never inherits that opt-in: it starts off for everyone until explicitly enabled.
- **Video:** 4K / 1080p / 720p, 30 / 60 FPS / Auto, H.264 or H.265 (HEVC), bitrate presets, OIS/EIS stabilization, AE lock while recording, audio source / bitrate / sample rate.
- **60 FPS pipeline:** on supported phones a dedicated Camera2 + OpenGL pipeline records 60 FPS video with continuous lens switching in a single file (look-ahead switching, color matching, optional radial blur transition). Availability is probed per sensor and resolution from AE ranges, high-speed ranges, recorder/PRIVATE stream durations, CamcorderProfiles and encoder limits, so a HAL that caps its AE ranges at 30 FPS no longer hides a real 1080p60/4K60 mode; combinations without evidence stay disabled. Negotiation is exact: the selected resolution at 60 FPS through a required CameraX feature group, an explicit fixed-60 session range, or an exact Camera2 logical/physical session (AE range, session parameters, selected codec and MediaRecorder frame rate), never a silently lower resolution or a preferred group that drops 60 and records 30 under an Auto label. If no exact route exists for that camera and resolution, the selection drops to 30 FPS with a message and the 60 chip disables for that combination; session cadence is measured from capture timestamps and finished files are checked by frame count.
- **Image quality:** Ultra HDR JPEG output (Android 14+, vivid HDR photos in Gallery), optional full-sensor resolution, high-quality noise reduction / edge enhancement / tone mapping / chromatic-aberration correction on stills, optional on-device NAFNet neural denoising for noisy photos, high-quality tone mapping in the preview, and a wide color gamut window on capable screens. Each option is only used when the phone advertises it.
- **Pro controls:** exposure compensation (EV) with a quick on-screen bar (tap to focus, then drag up/down), white balance presets, color profiles, edge enhancement, noise reduction, distortion and shading correction (only the ones the phone exposes).
- **Viewfinder tools:** composition grids (3x3, 4x4, golden ratio, diagonals), gyroscope horizon level, zoom badge, self-timer (Off / 3s / 5s / 10s, Photo and Portrait only, tap the countdown to cancel), flash, front camera with optional selfie mirroring.
- **Controls and feedback:** volume keys as shutter or zoom, haptic feedback intensity, shutter sound, file name prefix, optional maximum screen brightness.
- **Adaptive UI:** buttons and settings only appear if the hardware really exposes them. The interface keeps a fixed standard size independent of Android font-size and display-size settings, so enlarged system settings cannot push camera controls out of place; Settings > Advanced > Interface size can explicitly increase it to 110%, 120% or 130%.
- **Sensor diagnostics:** Settings > Advanced shows the Camera2 IDs, focal lengths, physical sensors and the active engine, which is handy when adding a new phone.

## Horizon Lock and Dual recording

Two separate video modes, next to plain Video:

- **Horizon Lock** keeps the horizon level while you move. It runs only on the
  Camera2 + OpenGL pipeline (never a silent CameraX fallback, which cannot
  counter-rotate the frame): the game rotation-vector sensor tracks roll, and
  the GL vertex shader counter-rotates preview and recording alike. The frame
  is pre-cropped by a fixed factor computed once for the maximum correction
  angle, so the zoom never pumps while rotating: only the counter-rotation
  moves. Orientation is locked to portrait for the whole mode (like Stars),
  so the counter-rotation alone handles roll. The maximum angle is chosen in
  Settings > Video (10° / 20° / 30° / 360°, default 360°): at 360° the roll
  is unwrapped and the horizon stays level through a complete turn, using a
  constant inscribed crop (about 2.04x in 9:16) that never pumps, at the cost
  of field of view and effective resolution. Smaller angles crop less and
  keep a permanently wider frame, but stop correcting beyond them. Rear
  camera only in this
  version, with the usual lens switching, resolution/FPS and audio settings.
  The mode only appears when the phone has a rotation sensor.
- **Dual** records front and main 1x rear cameras together as one
  picture-in-picture video: fullscreen main camera plus a rounded-corner PiP
  window (corner and size in Settings > Video). The **Swap cameras** button
  flips fullscreen and PiP, including while recording, and the recorded
  composite is rendered by the same GL pass as the preview, so the file
  matches the screen. Dual deliberately has no ultra-wide/tele lens
  switching and no zoom slider: only the main 1x rear camera opens, which
  keeps the concurrent front+rear sessions stable. Mode transitions are
  serialized while the previous camera is awaited closed, and a
  CAMERA_IN_USE/disconnect refusal is retried with backoff after partial
  sessions are cleaned up. Audio uses the normal video audio settings.
  Dual is capped at 1080p30: concurrent-stream guarantees and thermals
  make 4K/60 unrealistic.

Dual only appears when the HAL advertises a front+rear set in
`CameraManager.concurrentCameraIds` (Android 9+); on phones without
concurrent-camera support the mode is hidden with the reason shown in
Settings, instead of failing when opened. If a phone advertises the set but
refuses to open both cameras, Dual reports that honestly and does not fake
the second camera.

## Timelapse

- Separate mode in the **More** menu (shown in the mode bar only while
  selected) that records a **30 fps MP4 without audio**: one frame is sampled
  every 0.5 / 1 / 2 / 5 / 10 / 30 seconds, with an optional maximum real-time
  duration (Settings > Video > Timelapse). Ten minutes at a 1 s interval
  gives about 600 frames, i.e. about 20 seconds of video.
- The camera streams continuously into the existing Camera2 + OpenGL
  pipeline; only selector-approved frames are drawn into the MediaCodec
  input Surface (H.264 by default, HEVC if chosen), so no JPEG is created
  per frame. Frame selection is anchored to sensor timestamps
  (`SENSOR_TIMESTAMP` / SurfaceTexture timestamp), never to accumulated
  delays, and output PTS values are consecutive (`index * 1e9 / 30` ns via
  `eglPresentationTimeANDROID`).
- After AE/AWB/AF convergence, exposure and white balance lock and focus is
  fixed (antibanding on), so a constant scene does not flicker. The optional
  adaptive-exposure setting keeps AE adapting gradually for sunsets while
  white balance and focus stay fixed. Lens, front/rear and zoom are chosen
  before recording and cannot change while it runs.
- The HUD shows real elapsed time, frames saved and the resulting video
  duration. Long sessions run under a camera-type foreground service with a
  partial wake lock and a notification Stop action that finalizes a readable
  MP4; the screen can be dimmed from the HUD. Free storage and battery are
  checked before starting.
- **Hyperlapse** style (same mode, chip in the HUD or Settings): moving
  timelapse at 2x (15 fps effective capture) or 3x (10 fps), output still
  30 fps MP4 without audio. Gyroscope samples are integrated into an
  orientation trajectory, low-pass smoothed (0.6 s time constant), and each
  selected frame is rotated in the GL shader toward the smoothed trajectory
  inside a fixed 12% crop, using the frame's own `SENSOR_TIMESTAMP`. That
  alignment needs `SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME`; when the HAL
  reports UNKNOWN (or there is no gyroscope), gyro stabilization is not
  faked: only the phone OIS/EIS runs and the app says so on start.

## Slow motion

- **Slow motion** mode (in the **More** menu, shown in the mode bar only
  while selected): 120 fps (4x) or 240 fps (8x) played back at 30 fps,
  without audio, clips limited to 10 seconds captured. Lens and zoom are
  locked while recording, and the app warns in low light because exposure
  cannot exceed 1/fps.
- **Native** when the HAL exposes a fixed [120, 120] / [240, 240]
  high-speed range with `CONSTRAINED_HIGH_SPEED_VIDEO`: a constrained
  high-speed session feeds the encoder surface directly (no GL pass), PTS
  are retimed by capture/30 while draining, and dropped frames are
  measured from sensor timestamps and reported after stop.
- **Interpolated** otherwise, and the UI and file name say so: capture at
  60 fps (or 30), the original is saved first and always kept, then a
  foreground service interpolates 2x/4x (t = 0.25/0.5/0.75 for 4x) with
  progress and cancellation. Interpolation prefers RIFE 4.25 lite
  (Practical-RIFE by hzwer, MIT) as ONNX, downloaded on first use
  (22.7 MB) and verified against its published SHA-256, running on the
  ONNX Runtime already in the app (NNAPI, then XNNPACK/CPU) at reduced
  resolution and composed at up to 1080p; a classical block-matching
  optical-flow warp is the offline fallback. Scene cuts and very large
  motion blend instead of inventing frames.
## Cinematic

- **Cinematic** mode (in the **More** menu, shown in the mode bar only
  while selected) is two-stage. Recording always saves a sharp master
  video with audio to the Gallery first; the background blur is
  rendered afterwards from that master. The master is never modified
  or deleted by rendering, cancellation or failure. Simulated
  aperture (f/1.4-f/16) is adjustable in the HUD and Settings > Video
  and drives the circle-of-confusion radius; changing it and
  retrying a render re-renders from the sharp master.
- Preview is delayed and frame-synchronised: scene frames queue in up
  to 4 GL textures and each is composed only with the mask and depth
  estimated for that exact timestamp. Analysis frames keep the
  output aspect and models letterbox instead of stretching. The
  preview matte model is the lightweight MediaPipe Selfie
  Segmentation ONNX model (462,352 bytes, pinned revision,
  size/SHA-256 verified, downloaded on first use, cached offline).
  NNAPI (which may dispatch to GPU/NPU), XNNPACK and CPU are all
  timed and the fastest measured provider on the device is kept.
  There is no hold, warp or fade of old masks and no rate gate: if
  inference is slow the preview simply updates slower, and the
  effect never turns off mid-recording.
- Subject identity is tracked separately from matte edges: a tap
  locks one subject (person, animal or object via a colour/depth
  prompt region), assignment uses predicted position, area,
  appearance and depth, and short occlusions do not jump identity
  to another person. Without a tap the largest credible person is
  selected. An empty room produces no invented subject.
- After recording, a foreground service decodes the master with
  MediaCodec and computes a MODNet person-matting mask (Apache
  License 2.0, 25,888,640 bytes, pinned/verified/downloaded on first
  use, 288x512 portrait / 512x288 landscape) for **every** frame,
  with no realtime budget and no skipped frames. A second pass
  refines the subject crop and uncertain trimap tiles. Neighbour
  mattes are aligned by optical flow before bidirectional temporal
  fusion (scene cuts reset fusion), then guided-filtered against
  the image. Frames are re-encoded at the master's PTS and the
  audio is copied sample-for-sample from the master, never
  re-encoded. Progress, ETA and cancellation are shown in a live
  notification and the in-app pill; pending jobs resume on next
  launch.
- Depth of field uses Depth Anything V2 Small quantized ONNX
  (Apache-2.0 Small weights only; 27,258,801 bytes,
  pinned/verified/downloaded on first use) for relative disparity,
  temporally stabilised and edge-aligned to the matte. The focus
  plane is the subject's median disparity with damped rack focus;
  blur radius follows circle of confusion, so objects at subject
  distance stay nearly sharp. If the depth model cannot be
  downloaded, a labelled synthetic fallback is used and logged.
- Bokeh rendering gathers a variable-radius disk kernel at two
  radii in linear light over separate background / subject /
  foreground premultiplied layers, with soft highlight recovery and
  coherent grain in blurred zones. Offline blur targets use RGBA16F
  where the driver proves the framebuffer complete, RGBA8
  otherwise. See `docs/cinematic-redesign.md` for phase notes,
  model licence decisions and the acceptance harness
  (`tools/cinematic_harness.py`).
- Known limits: selfie/portrait models are weakest on legs and feet
  filling the foreground and on very close partial bodies; the
  offline MODNet render is the quality reference, the preview is
  indicative. Robust Video Matting was not used (GPL-3.0);
  BiRefNet and EdgeTAM/EfficientTAM exports are not integrated
  until pinned and benchmarked on device (see redesign doc).

## LOG 10-bit and Flat video profiles

Settings > Video > **Color profile** is an option of normal Video mode, not a
new mode. Only profiles the phone really supports are shown:

- **LOG 10-bit** appears only when the whole chain exists: Android 13+,
  a camera with `DYNAMIC_RANGE_TEN_BIT` and the `HLG10` dynamic-range
  profile, an HEVC Main10 encoder for the selected size/rate, and a
  recordable RGB10_A2 EGL config. The camera stream is requested as HLG10
  (`OutputConfiguration.setDynamicRangeProfile`), linearized in a highp GL
  shader on a GLES3/RGB10_A2 pipeline (BT.2100 HLG inverse OETF), encoded
  with the documented Camera LOG curve
  `y = 0.08 + 0.84 * ln(1 + 24x) / ln(25)`
  (inverse `x = (exp((y - 0.08) / 0.84 * ln(25)) - 1) / 24`, where `x` is
  scene-linear), and recorded as HEVC Main10 through MediaCodec/MediaMuxer
  with the normal audio settings. Recording refuses to start if the camera
  stream does not actually report a BT.2020 HLG dataspace, and the encoder
  output profile is checked when the encoder reports it: there is no silent
  8-bit fallback.
- **Flat** is the 8-bit fallback when LOG is unavailable but the camera
  exposes `TONEMAP_MODE_CONTRAST_CURVE`: a flat `TonemapCurve`
  (`y = 0.08 + 0.84 * x^0.55`, lifted shadows, compressed highlights) is
  applied by the HAL. It is always called Flat, never LOG, and files are
  named `*_FLAT_*.mp4` (LOG files are `*_LOG_*.mp4`).
- Colour metadata is deliberate and documented: LOG files carry BT.2020
  primaries/matrix and limited range, with an SDR-video transfer tag. They
  are **not marked HLG**, because the code values are the LOG curve above,
  not an HLG signal. In DaVinci Resolve, treat the clip as BT.2020 primaries
  with no HLG input transform and apply the paired LUT as the first node.
- The paired **Camera_LOG_to_Rec709.cube** LUT (33^3) can be exported or
  shared from Settings > Video. It inverts the LOG curve, normalizes
  exposure on HLG diffuse white (signal 0.75) with a smooth highlight
  rolloff (diffuse white displays near 0.91, 18% grey near 0.49), converts
  BT.2020 to BT.709 primaries and encodes Rec.709 gamma 2.4. The optional
  **Preview LUT** shows that transform in the viewfinder only; it is never
  applied to the recorded file.
- Both profiles reduce ISP sharpening/noise reduction as far as the HAL
  allows (OFF, else MINIMAL/FAST), disable GL denoise/grading/sharpening in
  the file, and can lock exposure/ISO and white balance while recording
  (Settings > Video, on by default).
- Compatibility is gated, not assumed: 60 FPS and each resolution are only
  selectable when the camera and the Main10 encoder support that exact
  combination (regular sessions only, no constrained high-speed), lens
  switching is blocked to lenses without the selected profile (and, while
  LOG is recording, to a different size/rate), and electronic stabilization
  is disabled in LOG (optical remains) because EIS + HLG10 combinations are
  not guaranteed by the HAL. Flat keeps EIS where the phone exposes it.

## Motion Photo and RAW + JPEG

- **Motion Photo** (Settings > Photo, Photo mode): a second preview stream
  feeds an always-on 720p/1080p H.264 encoder (no audio) whose encoded
  samples live in a circular buffer with keyframes every 0.5 s. The shutter
  only records its timestamp; 1.5 s later the MP4 around the shot
  (about 1.5 s before and after, starting at a keyframe) is appended to the
  JPEG as `...MP.jpg` with Android Motion Photo XMP
  (`Camera:MotionPhoto=1`, container directory Primary + MotionPhoto, or
  Primary + GainMap + MotionPhoto with Ultra HDR, gain map preserved).
  Google Photos plays the movement; elsewhere it is a normal JPEG. The
  toggle is hidden when the phone cannot bind preview + still + encoder
  together, and the buffer closes when the app goes to background.
- **RAW + JPEG** (Settings > Photo, Photo and Pro): shown only when the
  camera exposes `REQUEST_AVAILABLE_CAPABILITIES_RAW` with `RAW_SENSOR`
  sizes. CameraX 1.7 already supports simultaneous RAW+JPEG
  (`OUTPUT_FORMAT_RAW_JPEG`), including DNG writing and result pairing, so
  that is used instead of a second Camera2 pipeline. The DNG
  (`image/x-adobe-dng`) shares the JPEG basename; multi-frame modes never
  use it.

## Photosphere 360

- Guided multi-shot spherical photo (in the **More** menu, shown in the mode
  bar only while selected), main 1x rear camera, portrait locked. Follow the
  dots: the phone auto-captures when aligned and still (44 points for the
  full sphere including zenith and nadir, 26 for Quick), the shutter captures
  the nearest point manually, and Undo/Finish early/Cancel are always
  available. Rotate the phone around the lens, not around your body, to
  avoid parallax seams.
- Exposure and white balance lock after the first frame. Stitching runs
  entirely on the phone with no downloadable model and no network: recorded
  device poses place every frame, a local yaw/pitch search refines alignment
  against already-placed frames, per-frame RGB gains compensate residual
  exposure differences, and center-weighted feather blending hides seams.
  Composition is banded and multi-threaded, so memory stays bounded at any
  output size (4096/6144/8192 px wide, Settings > Photosphere 360).
- Output is a true 2:1 equirectangular JPEG with GPano XMP metadata
  (Google Photos / Street View compatible), saved to the Gallery and shown
  in a draggable 360 viewer with the measured coverage percentage. Finishing
  early saves an honest partial sphere with black uncovered areas instead of
  pretending completeness.
- Method note: a neural stitching model was evaluated and rejected for the
  first version (pairwise research models do not solve global sphere
  alignment, poles or wrap closure, and would add a large download plus
  licensing/runtime risk); the OpenCV Maven AAR does not contain the
  stitching module, and the native SDK route would put the release build at
  risk. The pose-guided classical pipeline is deterministic and testable.

## Stars mode

An augmented-reality sky map drawn **over the live camera preview** (no sky background): stars sized and colored by magnitude and spectral type, cyan constellation lines with a translucent figure silhouette, planets, Moon, Sun, cardinal points and a horizon line. It uses only the main 1x rear camera, full-screen with hidden system bars; every camera overlay (grid, level, zoom, flash, EV, dock, shutter) is suspended only while in this mode and your saved settings are untouched. Only the mode selector stays, at the very bottom.

Orientation comes from the rotation-vector sensor with magnetic-declination correction; the projection uses the real focal length and sensor size of the 1x camera so drawn stars line up with the preview. Coarse location is requested only when entering the mode (or enter a city/coordinates manually). The object nearest the screen center is named automatically; tapping the name opens a web search for it. Works offline except for that search.

Data and licenses: star catalog is a magnitude <= 6.0 subset of the [HYG Database](https://www.astronexus.com/projects/hyg) v4.2 by David Nash, CC BY-SA 4.0 (the bundled `stars.tsv` adaptation is distributed under the same license); constellation names, centers and lines come from [d3-celestial](https://github.com/ofrohn/d3-celestial) by Olaf Frohn, BSD 3-Clause. See `app/src/main/assets/stars/ATTRIBUTION.txt`; regenerate with `tools/generate_stars_catalog.py`. Planet/Moon/Sun positions are computed on device from JPL approximate Keplerian elements. No code, images or data from Stellarium Mobile are used; the figure silhouettes are original shapes generated from the constellation outlines.

## Configs: presets, selective export/import, GCam import

Settings > Other > **Configs** is the only entry point. You can save named presets
(load, rename, duplicate, delete), restore the device-profile defaults, export or
share a config, and import one. Opening a `.camcfg` file from another app opens
the import screen directly. Import/export use the system file picker (Storage
Access Framework); sharing uses the app FileProvider. No extra storage permission.

Before exporting **and** before importing, a checklist grouped by section
(photo, video, pro, interface, live, transition tuning, image tuning) lets you tick every
single setting, with section checkboxes (partial state), Select all and
Deselect all. Import shows current and new values side by side; unsupported
items are disabled with the reason, and only ticked items are applied,
atomically and without restarting the app. Values that are specific to another or an
unknown phone model follow the GCam import preselection preferences, and
Select all only selects compatible items.
The last import can be undone from the Configs screen.

### The .camcfg format

Versioned, human-readable JSON. Enums are stored by name, never by ordinal.

```json
{
  "schemaVersion": 1,
  "appVersion": "1.6.0",
  "createdAt": "2026-12-26T00:00:00Z",
  "name": "Night street",
  "author": "optional",
  "description": "optional",
  "phoneModel": "Motorola Edge 60 Pro",
  "deviceProfileId": "motorola_edge_60_pro",
  "settings": {
    "photo": { "jpegQuality": 97, "gridStyle": "THIRDS" },
    "pro": { "saturation": 0.25 }
  }
}
```

One registry (`config/ConfigRegistry.kt`) defines every exportable setting with
its type, default and range, and drives export, import and tests. Never
exported: stream URLs, tokens, addresses and the live port, updater state,
diagnostic logs, setup/language state, learned calibration data, file paths or
personal data. Imported files are treated as untrusted: 512 KB size limit,
type/range validation, unknown keys ignored and listed.

### GCam XML import

GCam `.xml`/`.agc` configs in Android SharedPreferences `<map>` format are
accepted in the same import flow and checklist. The file is parsed
structurally with XmlPullParser, capped at 512 KB and 5,000 elements, with
DTDs and external entities rejected. Comments are not settings; CDATA,
numeric entities, typed `string`/`int`/`long`/`float`/`boolean` values,
duplicate keys and unsupported elements are handled explicitly. Malformed
or incomplete documents are rejected instead of partially imported.

Only keys whose meaning, value type and scale are verified are mapped, and
each mapping is labelled exact or approximate. The checklist shows current
and new values, warnings, hardware compatibility and a complete expandable
report for unknown, recognized-but-unsupported, invalid, duplicate,
ambiguous and hardware-incompatible keys. A file with no importable settings
still opens that report, but cannot be applied. Nothing changes during
parsing: only selected, hardware-compatible values are applied through the
same config registry as `.camcfg`, persist in the existing settings/tuning
stores, and can be undone. Unselected and absent settings are preserved.

GCam XML does not reliably identify its source phone, so its source device
is treated as unknown. Approximate mappings and device-specific mappings
start unselected by default. **Settings > Other > GCam Import** has two
persistent preferences to preselect either group; they only change the
checklist's initial state and never bypass confirmation or hardware checks.
Select all selects every hardware-compatible item, including approximate
and device-specific ones, but never an incompatible item.

| GCam key | Maps to | Quality | Conversion |
|---|---|---|---|
| `pref_qjpg_key`, `pref_quality_jpg_key` | JPEG quality | exact | percent 70-100, direct |
| `pref_video_resolution` | Video resolution | exact | `RES_2160P/1080P/720P` |
| `pref_video_fps_*_key` | Video frame rate | exact | `FPS_30/60/AUTO` |
| `pref_video_aspect_ratio` | Video aspect ratio | exact | `SIXTEEN_BY_NINE`, `FOUR_BY_THREE` |
| `pref_camera_picturesize_back_key` | Photo aspect ratio | approximate | derived from `WxH`; picture size does not prove the aspect setting |
| `pref_video_stabilization_key` | Video stabilization | approximate | on -> Auto, off -> Off |
| `pref_camera_raw_output_key` | RAW + JPEG | approximate | RAW output flag; capture pipelines differ |
| `pref_camera_sounds_key` | Shutter sound | approximate | camera-sounds flag |
| `pref_volume_key_action` | Volume keys | exact | `shutter`, `zoom` |
| `pref_camera_grid_lines_mode` | Grid | approximate | only 0 -> none and 1 -> 3x3; other styles are not guessed |
| `lib_saturation_key` (legacy integer) | Image tuning saturation (main/photo) | approximate | steps of 125, /1000; no lens/mode index in the key |

Not mapped, on purpose: HDR+ (`pref_camera_hdr_plus_key`) is computational
capture, not Ultra HDR JPEG_R; Audio Zoom and IMAX audio are not microphone
switches; `*_option_available_key` values are availability flags, not EV or
other setting values. AGC `lib_*_key_p<profile>_<lens>` saturation,
sharpness, contrast, denoise, luma and chroma values are reported as
unsupported because the profile/lens indices cannot be identified reliably
from the file, so they are never silently assigned to main-lens Photo.
BSG/MGC `pref_lib_*` patch indices, LMC/Shamim hex ARM patch values, `OFF`
sentinels, referenced `.so` libraries, LUTs and external paths are likewise
reported and never loaded. Out-of-range values are rejected rather than
clamped. This is not universal GCam compatibility: most mod-specific
processing keys have no verified equivalent here.

## Image tuning

Settings > **Image tuning** holds GCam-style controls with separate values per
lens (0.5x, 1x, tele, front) and per mode (Photo, Night, Portrait, Video),
plus named looks, copy-to-all and reset per slider, section or everything.
Neutral values change nothing and add no processing cost.

Color and tone: saturation, vibrance, contrast, brightness, gamma,
highlights, shadows, black/white points, a draggable tone-curve editor,
warmth, tint and manual white balance (Kelvin plus RGB gains). Detail:
sharpness amount/radius, luma/chroma noise reduction and ISP edge/noise
modes (only modes the phone exposes are shown). Effects: vignette, grain,
fade. Capture: merged frame count, HDR strength, night exposure/frames,
anti-banding, hot-pixel correction and AE/AF metering.

Tone and white balance also go through Camera2 (`TONEMAP_CURVE`, colour
correction gains with AWB off) where the HAL accepts them; the same math is
baked into saved photos and shown on the live preview, so preview and photo
match. In Video, ISP/white-balance controls apply to the recording while
colour and effects are preview-only, and the screen says so. Existing Pro
look values are migrated into a named look and the main/photo slot without
being removed from Pro mode. Every tuning parameter is in the config
registry (`tuning.<lens>.<mode>.<param>`), so presets and selective
import/export cover it.

## Live LAN Streaming

1. Select **LIVE** and choose **Wi-Fi** or **USB (ADB)**.
2. Choose a resolution and frame rate offered by the phone, then tap **Start transmission**. The app binds an HTTP viewer server to port 8765 and prints a tokenized URL. On Wi-Fi it also shows a QR code; copy the URL or scan the code from another device on the same network.
3. Open the URL in Chrome, or in OBS add **Browser Source** and paste the URL. Set the Browser Source dimensions to match the selected stream resolution. The page itself contains only the full-screen video; it does not load external scripts, CDNs, cloud services or relays.

On **Wi-Fi** the transport is WebRTC with host ICE candidates only (no STUN/TURN); the app sends frames from its active Camera2/OpenGL capture pipeline into libwebrtc and prefers the hardware H.264 encoder. Audio is off by default and can be enabled with microphone permission; if the browser blocks audio autoplay, tap the video once to enable it.

On **Wi-Fi with Camera Link desktop** there is no ADB wireless pairing: the
integrated Live Wi-Fi server also serves the companion H.264 stream, and the
app shows a per-session 6-digit pairing code next to the IP and port. In
Camera Link press **Connect via Wi-Fi**, enter IP, port and code; preview,
OBS and microphone audio (switched from the desktop) work as over USB.
Wrong codes are rate-limited with a lockout, and the code changes every
session. Browser WebRTC viewers keep working at the same time.

On **USB (ADB)** the stream works with the [Camera Link](https://github.com/frafol/camera-link) desktop app (Windows/macOS/Linux, with an OBS plugin): enable USB debugging on the phone, connect the cable, start Live in USB (ADB) mode, then press **Connect** in Camera Link. Selecting USB (ADB) in the app shows a short animated tutorial with those steps. Microphone audio (48 kHz PCM) travels on the same companion connection and is switched on or off from Camera Link; it stays off until the desktop enables it, and if microphone permission is denied the video continues without audio.

**Camera Link pairing (USB and Wi-Fi).** The companion connection is not
trusted just because it arrives through `adb forward` loopback or the LAN:
any local app could reach it while the forward is active. Every Live
session therefore shows a fresh 6-digit pairing code on the phone, in USB
mode as well as Wi-Fi. Enter it in Camera Link the first time; the phone
then issues that computer a trusted token (sent as the first packet of the
connection), and later connections from the same computer are accepted
automatically, over USB or Wi-Fi, without typing the code again. Five
wrong codes lock pairing for 60 seconds. The phone stores only a SHA-256
hash of each token, with the computer's device id, name and pairing date,
in private preferences; **Settings > Other > Camera Link Pairing** shows
how many computers are trusted and can revoke them all, after which each
computer must enter the session code again. An older Camera Link that does
not ask for a code is refused: update Camera Link and enter the code shown
on the phone. The token-protected browser viewer is unchanged.

There is no tethering and no network interface is created on the computer, so its internet connection and default route are untouched. The phone listens on `127.0.0.1` only and encodes H.264 with `MediaCodec`; Camera Link sets up the forwarding automatically; for the browser viewer instead, the computer reaches it through the cable with one command (USB debugging must be enabled on the phone, and the Android platform-tools installed on the computer):

```bash
adb forward tcp:8765 tcp:8765
```

Then open the URL shown by the app in Chrome or Edge on the computer; the page receives the stream over a WebSocket and decodes it with WebCodecs, showing the decoded resolution and frame rate. USB mode serves one viewer (the Camera Link companion or a browser page). Rotating the phone mid-stream restarts the USB encoder at the new aspect ratio on the same connection, keeping audio state. Because the server is loopback-only, the URL is useless to anyone who does not already have ADB access to the phone.

The selected camera resolution and FPS are limited by the detected Camera2 outputs; supported choices vary by device. At 60 FPS, LIVE opens the same physical-sensor Camera2 route that Video mode uses for 60 FPS recording on phones where the logical camera cannot sustain it; 60 FPS is tested against the active sensor and may fall back to 30 FPS if that camera rejects the session. 4K is only offered when the camera advertises it. Lens changes keep the same viewer session, and the stream settings use separate persistent preferences from video recording.

The HTTP URL includes a random session token; share it only with trusted devices on your local network. A router port-forward is neither configured nor needed. Neither transport can provide physically zero latency. The foreground service keeps LIVE running when the app is backgrounded, subject to Android's camera and microphone permissions. No glass-to-glass latency has been measured across devices; achievable latency depends on the phone encoder, browser/OBS and network or cable conditions.

### Troubleshooting

- **No address or server error:** for Wi-Fi, connect both devices to the same LAN. For USB, connect the cable, enable USB debugging, authorize the computer, and run `adb forward tcp:8765 tcp:8765` again (the forwarding is dropped when the cable is unplugged). Check that port 8765 is not already in use on the phone or the computer.
- **The page opens but has no video:** keep LIVE selected, press Start, allow the camera and (if enabled) microphone, and rescan the current QR code after a network change. On USB, use Chrome or Edge: the page needs a WebCodecs H.264 decoder.
- **OBS is black:** verify the complete URL including its `token` query, use a Chromium-based Browser Source, and try a lower resolution/FPS or bitrate if the device cannot sustain the selected format. If OBS's embedded browser cannot decode the USB stream, use Wi-Fi or capture the Chrome window instead.
- **A lens is missing:** camera IDs depend on the phone firmware and the installed application ID; inspect Settings > Advanced and try the package variant documented for that model.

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

English is the source language and the default. All **19 languages** shown in the picker are shipped as JSON catalogues in [`app/src/main/assets/lang/`](app/src/main/assets/lang/): English, Italian, Spanish, French, German, Portuguese, Dutch, Polish, Romanian, Russian, Ukrainian, Turkish, Arabic, Hindi, Indonesian, Vietnamese, Simplified Chinese, Japanese and Korean.

- **The English text is the key.** The code calls `tr("Photo saved to Gallery")`; English therefore works even without a translation lookup.
- **Every catalogue is bundled.** Choosing a language loads its local JSON file immediately. No external translation service or language download is used: changing language does not require an internet connection, and every selected language is available offline from the first launch.
- **Placeholders** such as `{0}` and `{1}` are retained in the translated values so runtime messages can safely insert device names, errors and other details.

### Adding a language

1. Add a complete `app/src/main/assets/lang/<code>.json` file using `en.json` as the source catalogue.
2. Translate the **values** only; never change the English keys and keep `{0}`, `{1}`… placeholders intact.
3. Add the language and its native display name to `I18n.LANGUAGES` in `I18n.kt`.
4. Optionally add `app/src/main/res/values-<code>/strings.xml` with the translated `app_name` for the launcher label.

### Adding new text to the app

Wrap every new user-visible string in `tr("English text")` (or `tr("Hello {0}", name)`), then add the same key to `en.json` (and `it.json`).
For enum labels, the enum entry holds the English text and exposes `label` through `tr(...)`.

## Design: Material 3 and your phone's colors

- The whole UI uses **Material 3** components, shapes and typography.
- On **Android 12+** the colors come from your wallpaper (*Material You / dynamic color*). On older versions a static palette is used.
- **Animations everywhere:** the shutter blinks and a ring radiates from the shutter button on every shot; the saved photo or video pops in as a thumbnail card (tap to open it in the Gallery) instead of a plain message; the mode selector morphs between modes, controls slide in and out per mode, buttons react to touch, the camera-flip button spins, the timer counts down with animated digits, lens changes fade through a short veil, and the Setup and Settings screens animate in (Settings tabs slide).
- The Setup and Settings screens follow the phone's **light / dark** theme. The camera overlay is always dark (but still tinted with your colors) so controls stay readable over the live preview.

## Installing and updating

The app checks the repository's **latest stable release** at startup and, when automatic updates are enabled, checks once a day in the background while connected to a network. If a newer version is found, the app sends a notification; opening it shows the update screen. Nothing is downloaded or installed until you choose Install, and Android still requires you to confirm installation. The installer may first ask you to allow this app to install unknown apps.

Automatic update checks and their notifications can be disabled at any time in **Settings > Other > App updates**. The manual version browser includes pre-releases, but automatic checks only consider stable releases.

You can also install an APK manually from the **Releases** page. Choose the file for your device from the table in [Build variants](#build-variants-why-there-are-several-apks). APKs with different package names install side by side; to update an existing installation, use the same variant and the same signing key.

## Building from source

Requirements: JDK 17+, Android SDK with *Platform 36*, and Gradle 8.11.1.

Builds and public APK releases are produced by [GitHub Actions](.github/workflows/release.yml). The Windows `.bat` build helpers have been removed; no local batch file is required. For a local debug build, use Gradle directly:

```bash
# Motorola build (default application id: com.motorola.camera3)
gradle :app:assembleDebug

# Generic build
gradle :app:assembleDebug -PappId=it.frafol.camera
```

The APK ends up in `app/build/outputs/apk/`.

## Performance benchmarks

The `macrobenchmark` module measures cold-start time with and without a generated Baseline Profile. Connect a physical
Android 13+ device (or a rooted Android 9+ device), then generate the profile and run the benchmarks using the same
application ID used by the app build:

```bash
gradle :app:generateReleaseBaselineProfile -PappId=com.motorola.camera3
gradle :macrobenchmark:connectedBenchmarkReleaseAndroidTest -PappId=com.motorola.camera3
```

Use `-PappId=it.frafol.camera` for the generic build. Profile generation is intentionally not part of ordinary release
builds, so CI does not require a connected device.

## Build variants (why there are several APKs)

Android lets the vendor's camera HAL decide which apps may see which sensors. On Motorola phones the physical sensors
(ultra-wide, wide, telephoto) are only exposed to the package `com.motorola.camera3`; with any other package the phone may show just the main camera.
Therefore the **application id** is chosen at build time with `-PappId=...` (`app/build.gradle`). GitHub Actions builds these five APKs on every run:

| APK | Package name | Intended device / use |
|---|---|---|
| `Camera-motorola.apk` | `com.motorola.camera3` | Motorola phones without the system Camera3 package preinstalled, where the HAL exposes physical lenses to this package. Included profiles: **Motorola Edge 60 Pro** and **Moto G62 5G**. |
| `Camera-generic.apk` | `it.frafol.camera` | Default for **Google Pixel, ASUS, Nothing, Sony and recent Xiaomi/Redmi** phones, and for devices that do not need a vendor package. Includes a profile for **Xiaomi Redmi Note 14 Pro 5G**. |
| `Camera-snapcam.apk` | `org.codeaurora.snapcam` | Try on Motorola phones that already have the system Camera3 app, **older Xiaomi/Redmi**, **OnePlus** and other **Qualcomm/Snapdragon** devices whose HAL exposes sensors to Snap Camera. Experimental. |
| `Camera-samsung.apk` | `com.samsung.android.scan3d` | Try on **Samsung Galaxy (especially Snapdragon variants)** when the HAL exposes extra camera sensors to Samsung 3D Scanner. Experimental; not guaranteed for every model or region. |
| `Camera-aweme.apk` | `com.ss.android.ugc.aweme` | Try on **OPPO, realme, vivo and newer OnePlus** devices whose HAL allowlists the TikTok/Aweme package. Experimental. |

All APKs contain the same app code; only the package name changes. These are intended device groups, not universal compatibility guarantees: camera HAL behavior can vary by model, chipset, firmware and region. Start with `Camera-generic.apk` unless your phone matches one of the package-specific cases. If extra lenses are missing, use **Settings > Advanced > Sensor hardware diagnostics** to inspect the camera IDs and test another variant.

## GitHub Actions: build and release channels

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs on every push to `main` (and manually from the Actions tab):

1. A matrix job builds all five APK variants in parallel and uploads them as workflow artifacts.
2. The release job checks whether a stable tag already exists for the current `versionName`.
3. The **first successful build of a new version** is published as the stable release `v<versionName>` and becomes the latest release.
4. Further builds with the **same `versionName`** are published as pre-releases named `v<versionName>-build<run number>`. They do not replace the stable release or appear in automatic update checks; the manual version browser in Settings includes compatible pre-releases at the installed version or newer. The workflow also recognizes older `v<versionName>-buildN` tags, so versions that already had builds before this change are treated as existing versions.
5. When starting a new app version, increment both `versionCode` and `versionName` in `app/build.gradle`. Its first successful build becomes the next stable release.

The release description lists every APK, package id and intended device class. Keep that table in sync with the workflow matrix whenever a variant is added or removed.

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
│   ├── I18n.kt                   Offline bundled translations (tr())
│   ├── UpdateChecker.kt          Stable GitHub release checks and APK installation hand-off
│   ├── SettingsScreen.kt         Settings (Photo, Video, Pro & Color, Advanced, Other)
│   ├── CameraSettings.kt         Persistent settings state and option enums
│   ├── DeviceProfile.kt          Loads and matches device profile JSON files
│   ├── DeviceCapabilities.kt     Probes what the phone really supports
│   ├── MultiCameraHelper.kt      Back-camera analysis: logical / physical sensors, macro lens
│   ├── Camera2VideoEngine.kt     60 FPS Camera2 engine
│   ├── GlVideoPipeline.kt        OpenGL pipeline (lens transitions, sharpening)
│   ├── PortraitBokehProcessor.kt Software portrait bokeh
│   ├── NativePortrait.kt         Phone's own bokeh (CameraX BOKEH extension / Camera2 scene mode)
│   ├── NativeNight.kt            Phone's own night mode (CameraX NIGHT extension / Camera2 night scene mode)
│   ├── NightProcessor.kt         Software night mode: burst alignment + stacking + night tone mapping
│   └── TransitionTuning.kt       Zoom / transition tuning values
├── assets/
│   ├── device_profiles/*.json    One file per phone
│   └── lang/*.json               Bundled translations (19 languages)
└── res/                          app_name and FileProvider cache paths
```

## Adding support for a new phone

1. Install the generic APK on the phone and open **Settings > Advanced > Sensor hardware diagnostics**. Note the manufacturer, model, device codename, Camera2 IDs and physical sensors.
2. Copy `device_profiles/motorola_edge_60_pro.json`, rename it (for example `my_phone.json`) and edit `match`, `lenses`, `engine` and `defaults`.
3. If the phone hides its physical sensors from third-party apps, add a build variant with the package it needs (see [Build variants](#build-variants-why-there-are-several-apks)).
4. Rebuild and test the lens buttons, 60 FPS video and macro mode. Pull requests are welcome.

## Troubleshooting

- **Only the main camera shows up (no 0.5x / 3x).** The phone probably hides the physical sensors from your package name. On Motorola use the Motorola APK (`com.motorola.camera3`). On other phones see [Build variants](#build-variants-why-there-are-several-apks).
- **Automatic update does not install.** Android requires confirmation in its package installer and may require enabling **Allow from this source** for Camera. The downloaded APK must use the same package variant and signing key as the installed app.
- **The app does not update over an older install.** Releases signed with a different key cannot update each other. Uninstall first, or configure the signing secrets once and keep using the same key.
- **A setting is missing.** Settings only appear when the phone exposes the matching Camera2 capability.

## Limitations

- **Stock camera look.** Phone makers' own camera apps use private multi-frame HDR / night pipelines that no third-party API exposes. This app gets the best that Camera2 / CameraX allow (see *Image quality* above); results can still differ from the stock app. CameraX Extensions (vendor HDR / Night) are the next step where a phone provides them.

- The 60 FPS multi-lens pipeline needs a logical camera that exposes its physical sensors.
- Horizon Lock is rear-camera only and crops into the frame (more at larger correction angles); Dual recording needs HAL concurrent-camera support and is capped at 1080p30.
- The app is developed and tested mainly on the Motorola Edge 60 Pro; other profiles may need tuning.


## Night mode

Night picks the best source the phone offers, in this order (the active one is shown in the mode subtitle):

1. **Phone night mode**: CameraX Extensions `ExtensionMode.NIGHT`, the manufacturer's multi-frame pipeline, applied to the live preview and the photo.
2. **Night scene + multi-frame**: Camera2 `CONTROL_SCENE_MODE_NIGHT`, when the camera HAL advertises it, combined with the software stack below.
3. **Multi-frame**: if the phone exposes nothing, `NightProcessor` does it: a burst of 8 frames, the sharpest one becomes the reference,
   the others are aligned to it (coarse-to-fine translation search), merged with ghost-rejecting weights (moving subjects do not double),
   then tone mapped in linear light (black point, exposure lift to a night-time target, soft highlight roll-off) and chroma-denoised.
   Hold the phone still while the counter runs.

If the phone's pipeline fails to bind, the app falls back to the next source automatically. Flash and full-sensor resolution are not used in Night.
A phone profile can hide the mode with `"disabledModes": ["NIGHT"]`.

## Portrait bokeh (neural)

Portrait mode uses three small ONNX networks through ONNX Runtime, all running on the phone:

| Model | Size | Where | Used for |
|-------|------|-------|----------|
| u2netp | 4.5 MB | bundled in `assets/bokeh/` | live preview + fallback segmentation |
| silueta | 44 MB | downloaded once on first Portrait use | final-photo segmentation (more accurate edges) |
| MiDaS small | 67 MB | downloaded once on first Portrait use | depth: the further the background, the stronger the blur |

The big models are fetched from GitHub releases into the app's private storage the first time you open Portrait
(a small chip shows the progress). Until they are present the app still works with u2netp and a uniform blur.
The renderer (`BokehRenderer.kt`) refines the mask with a guided filter and gathers a disc-shaped bokeh in linear light
with occlusion-aware weights (no halo around the subject, bright highlights become round bokeh balls).
