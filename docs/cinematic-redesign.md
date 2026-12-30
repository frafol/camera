# Cinematic redesign (PR #89)

This document records what was measured, what was changed in each
phase, which models were rejected and why, and what is still not
verified on hardware. Nothing here claims a device result that was
not observed on a device.

## Phase 0 — measurement first

Verified in code before changing behaviour:

- **Geometry bug (offline):** the renderer passed
  `outWidth >= outHeight` as the *portrait* flag to
  `analysisDimensions`, so a 1080x1920 portrait master was analysed
  as a 512x288 landscape bitmap. Fixed to `outHeight >= outWidth`.
- **Geometry bug (preview):** analysis frames were read back square
  (256x256) and stretched into the Selfie model. Analysis is now
  rectangular (144x256 / 256x144) and both matte models letterbox
  with aspect preserved, cropping the output mask back to the
  content rectangle.
- **Preview contract (1.10.21):** the preview draws the current
  camera frame every frame and GPU-blurs it with the latest Selfie
  mask only while that mask is at most 200 ms old; older, absent or
  toggled off ("Preview effect" switch) means a sharp preview and
  the effect is applied after recording. The delayed exact-timestamp
  frame queue is removed: together with depth, tracking, Kotlin
  guided filtering, background estimation, provider benchmarking and
  model downloads on the mask thread it made the preview move at
  about 1 fps. Preview is Selfie + GPU blur only; depth, tracker,
  guided refinement, background estimate and foreground layer are
  offline-render only. Device log lines report preview FPS, frame/
  compose/readback/preprocess/inference/upload ms, mask age, subject
  found/area, discarded masks, shader/GL errors and composedReady.
  Offline, every decoded frame is rendered once with its own matte;
  neighbours only contribute through flow-aligned temporal fusion.
- **Harness:** `tools/cinematic_harness.py` evaluates a clip
  directory (frames, predicted/annotated masks, optional depth,
  render and per-stage timings) and reports IoU, boundary F-score,
  mean boundary distance, motion-compensated flicker, empty-room
  false-positive area, subject-loss frames, preview/render IoU,
  timing percentiles and 100% boundary crops for A/B inspection.
  `python3 tools/cinematic_harness.py --self-test` checks the
  metric implementations on synthetic data.
- **Proposed acceptance thresholds** (to confirm on the annotated
  clip set; not claimed as met): mean IoU >= 0.90 over >= 100
  annotated frames, boundary F >= 0.85, mean boundary distance
  <= 2 px at analysis resolution, compensated flicker <= 0.03,
  zero subject-loss frames, zero identity switches, empty-room
  false-positive area <= 0.1%.
- **Test clip set required** (not yet captured/annotated): moving
  hair, glasses, open hands/fingers, two people, back of head,
  full body, animal, object, backlight, low light, background the
  same colour as the subject, subject leaving/re-entering, moving
  camera.

## Phase 1 — subject recognition and tracking

- "Which subject" (`SubjectTracker`) is separated from "where are
  its edges" (matte refinement). Identity assignment scores
  predicted position (velocity model), area, mean colour and mean
  depth, with an occlusion gate and a minimum-similarity rule that
  never expires: after 45+ missed frames a different candidate
  still cannot inherit the identity (unit-tested); the real subject
  reacquires on re-entry when appearance matches.
- Tap works outside the person category: a tap outside the person
  matte seeds a prompt region from colour + relative depth
  (animal/object), which the same tracker then carries.
- Automatic selection is the largest credible person component.
  Automatic animal/object detection is **not** claimed: no
  permissive detector for that is integrated.
- EdgeTAM / EfficientTAM were evaluated: Apache-2.0 code and
  weights, ONNX exports exist, but they are multi-graph
  (encoder/decoder/memory), produce hard 256x256 masks (not alpha),
  need app-managed memory banks, and third-party encoder timings
  are ~0.7-2.7 s/frame. They are not integrated until an export is
  pinned, hashed and benchmarked on the target phone; integrating
  them unverified would repeat the "declared working, broken in
  the field" pattern.

## Phase 2 — matte

- Offline second pass: subject-crop MODNet refinement plus up to
  two uncertain-trimap tiles, merged only where the base matte is
  uncertain (trimap: foreground >= 0.92, background <= 0.06).
- Temporal fusion is flow-aligned: neighbour mattes are warped by
  pyramidal coarse-to-fine optical flow into centre coordinates,
  weighted by match confidence and agreement, reset on scene cuts.
  The old exhaustive Kotlin block search (441 candidates/block,
  21.4 ms median per neighbour pair at 288x512 on the host JVM) is
  replaced by a native (JNI/C++) pyramidal search with an identical
  Kotlin fallback: 5.7 ms median Kotlin pyramidal, 3.3 ms median
  native, same host/synthetic shift, flow recovered exactly.
  Device timings are logged (`flowBackend=`, `flowAlignedMs=`) and
  not yet measured on the Edge 60 Pro.
- Guided filter (box form) snaps the matte to luma edges in both
  stages; the GL compose keeps its colour-gated guided taps.
- Foreground decontamination is a **low-frequency chromatic
  correction only**: a **local** background estimate B
  (box-filtered confident-background colour at two radii, not a
  global average) is estimated at analysis resolution and uploaded
  as a texture in both preview and offline render, and the GL
  compose solves `observed = alpha*F + (1-alpha)*B` for F from the
  full-resolution sharp pixel in linear light, blended only in the
  uncertain alpha band. No upscaled analysis-resolution foreground
  colour ever replaces the sharp pixel, so hair/finger detail is
  preserved (`dF/dObserved = 1/alpha`); without a B estimate the
  subject stays exactly sharp. Premultiplied layer exclusion keeps
  subject colour out of the background.
- Model comparison: MODNet fp32 (Apache-2.0, 25.9 MB, pinned) stays
  the offline matte; Selfie (Apache-2.0, 0.46 MB) stays preview and
  fusion partner. BiRefNet lite-matting (MIT weights) was rejected
  for now: stock ONNX exports emulate deformable convolution with
  huge intermediates/OOM, the native DeformConv op needs ORT >=
  1.20 (app ships 1.19.2), and fp16 CPU kernels are unreliable.
  Robust Video Matting is GPL-3.0 and MatAnyone is
  non-commercial: both excluded. No permissive recurrent video
  matting model was found; temporal coherence comes from flow
  alignment + identity tracking instead.

## Phase 3 — depth

- Depth Anything V2 **Small** quantized ONNX (Apache-2.0; Base/
  Large are CC-BY-NC-4.0 and excluded), 27,258,801 bytes, SHA-256
  `fcf51f1b...f20d`, pinned revision, downloaded on first use,
  verified and cached like the matte models.
- Aspect-preserving letterbox, sides multiple of 14, ImageNet
  normalisation, output cropped to content.
- Temporal stabilisation: robust percentile normalisation plus
  affine scale/offset alignment to the previous frame; depth is
  guided-filtered against luma so it aligns with matte edges.
- Focus plane is the robust median disparity inside the subject;
  rack focus is critically damped. Circle of confusion is
  proportional to disparity difference from the focus plane, so
  floor/objects at subject distance stay nearly sharp.
- If the depth model cannot be downloaded, a labelled synthetic
  fallback (distance-from-subject) is used and logged; it is never
  presented as measured depth.

## Phase 4 — bokeh rendering

- Uniform Kawase blur replaced by a golden-angle disk gather at two
  radii (bokeh pyramid), selected per pixel by CoC.
- Separate premultiplied layers: background (subject and nearer
  foreground excluded), subject, foreground (nearer than focus,
  blurred back over the subject edge).
- Linear-light accumulation, soft highlight shoulder with
  controlled highlight recovery, coherent grain in blurred zones.
- Offline blur targets request RGBA16F and fall back to RGBA8 when
  the driver cannot complete the FBO (logged). Preview stays RGBA8.
- Simulated aperture f/1.4-f/16 in HUD and Settings, stored and
  exported in config; it drives CoC radius in preview and render.
  Changing aperture and retrying a render re-renders from the sharp
  master at the new aperture (the old "re-render last" HUD link
  stays removed, per field feedback).

## Constraints honoured

- Licences checked for code and weights of every model considered;
  GPL/non-commercial models excluded and named above.
- Downloads pinned by revision, byte size and SHA-256; providers
  (NNAPI/XNNPACK/CPU) benchmarked on device with warmup discarded
  and logged by name. ORT Android 1.19.2 has no GPU provider;
  NNAPI may dispatch to GPU/NPU per driver and is reported as NNAPI.
- Master video + audio always saved sharp first; audio copied
  compressed; render cancellation/failure never touches the master.
- Other modes untouched except shared Cinematic shaders/settings.

## Not verified on hardware (Edge 60 Pro)

- Depth model download, provider timings and depth quality.
- Preview rate with Selfie + depth per frame; thermal behaviour.
- Render time per 10 s with crop/tile refinement + depth + flow.
- Acceptance clips and annotated metrics (IoU/boundary/flicker).
- RGBA16F FBO support on the device driver.
- Tap-object tracking quality on animals/objects.
- Native flow library load/timing on device (Kotlin pyramidal
  fallback is unit-tested; the renderer logs which backend ran).

## Debug tooling

Settings > Cinematic > "Cinematic debug overlay" (works in release
builds): preview views Off / Mask / Overlay / Depth / CoC / Subject
(chosen-subject tint + centroid crosshair), HUD metrics including
depth provider/ms, focus disparity, subject identity/locked/missed
frames, and verbose Cinematic logs (preview 1 s cadence, render
flow backend + timing).
