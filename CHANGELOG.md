# Changelog

## 0.4.3 - 2026-12-10

- Android: with `profile: "genericCard"` the on-screen guidance no longer calls the document a DNI; the shadow, edge and focus messages now refer to "la tarjeta".

## 0.4.2 - 2026-12-10

- Android: automatic capture now waits for the inertial sensors to report a quiet phone (450 ms without rotation or acceleration above the motion thresholds) before the shutter, showing "Mantené el teléfono quieto" meanwhile. A capture whose pre-shutter delay or exposure coincides with device motion is discarded and retried, because Laplacian sharpness does not detect directional motion blur. The gate cannot block a session: it is skipped on devices without sensors, relaxed after 3 s of continuous waiting, limited to two discarded stills, and never applied to manual capture.
- Android: faster contour scoring. Edge evidence is read from a heap copy of the edge map instead of one JNI `Mat.get()` per sampled pixel, contours use `CHAIN_APPROX_SIMPLE`, and contours too small to ever pass the area/solidity gates are skipped up front. Detection results are unchanged.
- Android: preview luma extraction precomputes its rotation/scale offsets, and the optical-flow tracker keeps the current frame instead of cloning it every analysis.
- Android: document-centred AF/AE now runs once per acquired document, again only if the card moves or focus is still insufficient, and never on a `READY` frame right before the shutter, avoiding lens hunting and blurred stills.
- Android: the preview geometry used for the still crop is frozen when the exposure starts (`onCaptureStarted`) instead of after the JPEG is saved, and a still detection with clearly stronger edge evidence replaces a stale preview track.
- Android: `timeoutMs` no longer discards a still that is already being captured or validated, and tracker resets no longer block the UI thread.

## 0.4.1 - 2026-11-12

- Made the stable preview track authoritative for still-photo cropping. A valid capture is no longer rejected because the JPEG detector cannot rebuild the same closed contour or returns a slightly different quadrilateral; compatible still detection remains an optional refinement.
- Removed duplicated still-detection, preview/still-divergence, exterior-border-contrast, minimum-background-padding, margin, and pre-crop quality gates from the Android and iOS pipelines. A complete document remains mandatory, available padding is retained per side, and reduced padding is reported instead of causing another capture.
- Consolidated final quality validation into the shared policy, aligned the default sharpness threshold at 55 on Android and iOS, and kept document size, centering, perspective, stability, glare, and shadows advisory unless explicitly enabled.
- Removed the post-READY AF/AE wait on Android while retaining preventive document-centered focus and exposure metering during tracking.
- Improved tracker responsiveness by allowing fresh detections to update the visible quadrilateral immediately while preserving temporal confirmation for automatic capture.
- Removed the inactive `checks.edgeOcclusion` option and its Android/iOS diagnostics. Complete-document geometry remains part of detection without a color-based occlusion control.

## 0.3.3 - 2026-11-11

- Changed Android and iOS so `autoCapture: true` uses automatic capture without creating the native **Capturar** button, while `autoCapture: false` shows the button and preserves the existing manual capture flow.

## 0.3.2 - 2026-11-10

- Recalibrated Android and iOS for an OCR-friendly default policy: 4° capture roll, moderate 12° perspective, 0.10–0.92 area, relaxed centering, and tracking/UI hysteresis that cannot authorize the shutter.
- Decoupled the smaller dotted guide from the safe detection viewport, retained tracks for up to five missed frames, and stabilized visible instructions for 650 ms.
- Reduced visual confirmation to two frames and roughly 200–220 ms, shortened pre-capture delay to 65 ms and AF/AE fallback to 425 ms, and made inertial sensors diagnostic rather than capture gates.
- Made `checks.perspective: false` effective and ensured manual capture is never vetoed by motion sensors.
- Added adaptive per-side crop padding: 6% remains the target, 1.75% remains mandatory to prove every physical edge is complete, and reduced output padding is reported as `reduced_padding`.
- Lowered Android edge support/solidity thresholds and iOS Vision candidate scoring while retaining aspect, convexity, temporal tracking, and still-photo re-detection.
- Still-photo validation now rejects preview/still geometry disagreements, requires evidence on every side, and confirms exterior pixels beyond all four physical borders before cropping.
- Added one shared document-shape admission gate before scoring and tracking on Android and iOS, plus periodic global reacquisition when perspective remains invalid, preventing glare-generated corners from becoming stable tracks.

## 0.3.1 - 2026-10-31

- Fixed intermittent upside-down Android camera previews after rotation by observing actual display-rotation changes, including 180-degree transitions between both landscape or portrait positions.
- Waits for both the `PreviewView` layout and `Display.rotation` to stabilize before rebinding Preview, ImageAnalysis, and ImageCapture, preventing stale CameraX target rotations.
- Re-synchronizes camera orientation after a rejected capture and adds `debugMode` rotation-event, rebind, and bound-state traces.

## 0.3.0 - 2026-10-31

- Replaced the Android Sobel/Hough detector with an OpenCV 4.12 multi-strategy contour engine, four-side evidence scoring, pyramidal optical-flow tracking, temporal smoothing, and fresh-geometry shutter validation.
- Replaced the custom iOS geometric fallback with Vision document segmentation, native rectangle fallback, Vision rectangle tracking, temporal smoothing, and fresh-geometry shutter validation.
- Replaced perspective homography and corrective document rotation with a pixel-preserving axis-aligned crop and mandatory 6% safety margin; EXIF camera orientation normalization remains enabled.
- Added mandatory geometry rules on preview and still capture: rectangles allow 1.5 degrees of detection noise, clean near-isosceles trapezoids allow up to 8 degrees with at most 2.5 degrees of symmetry error, and in-plane roll is limited to 2 degrees.
- Re-runs detection on the high-resolution still with the stable preview track as a guarded prior, then evaluates and returns the unwarped crop without upscaling.
- Fixed an Android tracker race that could preserve stable observations while losing their start timestamp and leave `Mantené esta posición` stuck at 0 ms.
- Kept preview analysis active while AF/AE settles, starts metering before full stability, and added bounded recovery from movement or lost tracking.
- Added a native manual **Capturar** button and made `autoCapture: false` a supported manual-only mode on Android and iOS.
- Added a five-segment ML Kit-style progress indicator for detection, framing, quality, stability, and capture, with explicit `Enfocando…`, `Tomando foto`, `Procesando imagen…`, retry, and success stages.
- Matched Face Capture's green/yellow/red feedback palette, 500 ms live-instruction confirmation, 300 ms tracking-loss grace, and 1000 ms failed-attempt feedback.
- Balanced portrait spacing around the guide, progress bar, and labels while keeping the diagnostic panel as an independent overlay.
- Made the dotted guide an outward-tolerant aiming aid and retained mandatory full-border and crop-integrity validation.
- Reduced false overexposure rejections on pale DNI stock by requiring both a high global mean and substantial highlight clipping while preserving the localized-glare gate.
- Calibrated handheld motion sensitivity and made final JPEG sharpness more authoritative than transient post-shutter sensor spikes.
- Raised minimum compatibility to cordova-android 15 and iOS 15.5. Processing remains fully offline and does not use Google Play Services.

## 0.2.5 - 2026-10-27

- Added backward-compatible `minEffectiveDocumentLongEdge` (disabled by default) so undersized document captures are discarded and scanning resumes.
- Added `minStillSharpnessVariance` for the corrected still photo, preserving the previous Android/iOS defaults while allowing stricter values such as 155–160; enabled low-sharpness failures now force recapture.
- Added center-of-document AF/AE before the shutter with a bounded 700 ms fallback on Android and iOS.
- Expanded the landscape guide from 58% to 80% of viewport height and moved instruction/status messages inside the guide.
- Added effective resolution/sharpness thresholds and raw `quality.sharpnessVariance` to successful result metadata while retaining native dimensions, effective document resolution, final dimensions, warnings, JPEG 95, and no-upscale output.
- Added cross-platform option, retry, focus/metering, layout, sizing, and metadata tests without changing Cordova Android 13–15 or Cordova iOS 8 support.

## 0.2.4 - 2026-10-27

- Added `preferredCaptureLongEdge` on Android and iOS, defaulting to 1600 px with a closest-higher-then-lower native capture fallback.
- Added `rawWidth`, `rawHeight`, and `effectiveDocumentLongEdge` result metadata and prevented corrected-image upscaling.
- Raised the Android minimum to `cordova-android` 13 so all supported Android builds use `ResolutionSelector` directly with a compatible compile SDK.

## 0.2.3 - 2026-10-26

- Relicensed the plugin source under the MIT License. Releases through 0.2.2 remain available under Apache-2.0.

## 0.2.2 - 2026-10-26

- Added the optional `beepEnabled` confirmation sound, enabled by default on Android and iOS and suppressed when the device is in silent mode.

## 0.2.1 - 2026-10-19

- Added `profile: "genericCard"` with `side: "any"` for credit/debit cards, driver's licenses, and other ID-1-sized cards. It preserves geometry and capture-quality checks while skipping DNI layout recognition and color-based hand heuristics.
- Reduced the full geometry hold to 500 ms and the inertial-sensor quiet window to 300 ms while retaining three-frame confirmation and capture-time motion rejection.
- Prevented intermittent Android preview zoom after startup or auto-rotation by waiting for a stable `PreviewView` layout and explicitly restoring CameraX to `1x` before analysis resumes.
- Added mandatory short multi-frame geometry confirmation on Android independently of the optional motion-stability check.
- Added outward still-image edge refinement and fixed safety padding on Android to prefer extra background over clipped DNI content.
- Made four-side crop integrity mandatory on Android and replaced uniform clamping with independent per-edge expansion.
- Rechecked corrected-image exposure and clipping when the brightness control is enabled.
- Replaced the former requested-side check with `sideValidation: "off" | "advisory" | "strict"`; the high-recall `off` policy is now the default.
- Made layout, side, and DNI-generation similarity non-blocking unless strict side validation is explicitly requested. Variant estimation never blocks capture.
- Added `documentCandidate`, `usableForOcr`, `contentScore`, `qualityWarnings`, `sideMatchesRequested`, and effective side-validation metadata.
- Added a position-independent printed-content diagnostic so shifted, worn, dirty, or irregularly printed DNI cards are not rejected for missing prototype landmarks.

## 0.2.0 - 2026-10-15

- Added `orientation: "auto"` so preview, analysis, capture guide, and controls follow device rotation while scanning.
- Added effective `orientation` and requested `orientationMode` result metadata.
- Added a native iOS implementation for Cordova iOS 8 and iOS 13 or newer.
- Added AVFoundation preview, frame analysis, automatic photo capture, torch/flash control, cancellation, and timeout handling.
- Added offline Vision rectangle detection, Core Image perspective correction, quality metadata, and the existing coarse side/variant classifier.
- Added a lightweight iOS geometric fallback constrained to the visible guide for DNI edges that Vision does not return reliably.
- Added private-cache JPEG delivery through the Cordova iOS app scheme and an iOS privacy manifest.
- Added synchronized rotation for preview, analysis, capture, controls, and overlay in both landscape positions.
- Aligned iOS analysis with the visible aspect-fill preview and dotted guide.
- Matched the Android overlay layout and color-coded debug behavior on iOS.
- Added Core Motion stability gating before and during capture, visual-only sensor fallback, motion result metadata, and deterministic motion tests.
- Added Android gyroscope and acceleration stability gating before and during capture, with accelerometer and visual-only fallbacks.
- Added consistent `motion` result metadata and debug metrics on Android and iOS.

## 0.1.1

- Added the `maxOutputLongEdge` option, configurable from 640 to 2048 px.
- Changed the default corrected-image maximum long edge from 2048 to 1280 px.
- Added the effective output-size limit to the result metadata.
- Restricted geometric detection to the dotted guide with a small fixed outward tolerance.

## 0.1.0 - 2026-10-13

- Initial public implementation of the offline Android DNI scanner.
- Added automatic geometric detection, capture-quality validation, perspective correction, side and variant estimation, and local JPEG output.
- Added support for `cordova-android` 11 through 15 with toolchain-specific CameraX versions.
