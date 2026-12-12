# WAMEED Vision Recovery Status

Updated: 2026-12-13 (Africa/Cairo)

## Overall status

Recovery is in progress. Existing repair branch changes and untracked work were preserved. Toolchain is available through the Gradle wrapper on JDK 21 and the Android SDK; the offline model asset and packaged APK model match the configured SHA-256. UI restoration and the latest safety/TTS changes pass host verification and debug APK assembly. No Android device is attached, so install/launch and hardware runtime validation are blocked.

## Phase status

| Phase | Status | Notes |
| --- | --- | --- |
| 0 — Workspace recovery | Complete (baseline) | Git state captured; toolchain, SDK, model hash, manifests, build files and architecture docs inspected. Durable status established here. |
| 1 — Task coordination and speech | Implemented and host verified; audit continues | Existing serialized playback work plus actual asynchronous Android TTS completion are covered by passing focused and app integration tests. Long TTS text is split at whitespace within the platform limit without dropping text. PTT now requires on-device ASR (API 31+) and recognizer cleanup is tied to Activity destruction. Language selection and device behavior remain to verify. |
| 2 — Safety evidence and spatial reasoning | Partially implemented and host verified | Missing/mismatched input is now partial evidence, the staged frame is one-shot, track identity reaches spatial hazard candidates, and unchanged hazards are announced once per event. New hazard, escalation, direction change, partial-frame continuity, disappearance/reappearance, and registered-face visibility lifecycle have regression coverage. Broader path-intersection/stationary-object audit remains. |
| 3 — Model capability and hazard classification | Partially implemented and host verified | Bundled model is an EfficientDet Lite0 COCO candidate, not a dedicated stairs/drop-off detector. SHA-256 verified in source and APK. Tensor allocation fails closed and inference/unload are serialized; regression tests pass. Device performance and class-level validation remain. |
| 4 — Localization and navigation | Not started in this recovery | Existing implementation and tests still require source audit. |
| 5 — Agent and voice integration | Partially verified | Existing Phase 1 changes have full host baseline coverage; live device scenarios remain. |
| 6 — Camera, sensors, and perception | Partially audited | Composition path and CameraX lease ownership inspected. Coordinate/rotation/frame freshness and complete lifecycle integration need continued audit. |
| 7 — OCR, AI runtime, and speech recognition | Partially implemented and host verified | Detector fail-closed behavior and TTS playback completion pass host tests. Android on-device ASR rejects unsupported/pre-31 paths. The recognizer is pinned to `ar-EG`; reliable English selection and physical behavior remain limitations. |
| 8 — Persistence and memory | Not started in this recovery | Existing encrypted local adapter composition observed; full failover/consent/retention audit remains. |
| 9 — Full integration | Host verified; device validation blocked | Full `check`, Detekt, lint, Kotlin compilation, and debug APK assembly pass after UI, safety announcement, and TTS changes. Device installation, launch, Logcat, camera/audio and performance checks remain blocked because no device is attached. |

## Completed in this recovery

- Confirmed branch `repair/structured-fixes`; preserved all pre-existing modified and untracked files.
- Verified Gradle 8.9 wrapper launches on JetBrains JDK 21.0.11. The shell's `java` command is not on `PATH`, but Gradle successfully uses its configured JDK.
- Verified `app/src/main/assets/models/efficientdet_lite0.tflite` SHA-256 is `2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b`.
- Confirmed the merged app manifest source strips INTERNET and ACCESS_NETWORK_STATE permissions.
- Added fail-closed tensor allocation and input shape/output count checks to the LiteRT detector. Interpreter is closed if initialization fails.
- Serialized LiteRT inference against the reusable input buffer and interpreter, including unload.
- Marked missing/mismatched staged camera frames as degraded detector evidence instead of successful complete empty output.
- Added detector tests for tensor allocation failure and missing staged frame.
- Switched Android ASR to `createOnDeviceSpeechRecognizer`; API <31 or unavailable on-device recognizers report unavailable. MainActivity destroys the app-scoped recognizer when destroyed.
- Inspected the private Rafiq Vision source UI and documented its camera-first visual mode, HUD, black tactile surface, and gestures in `RAFIQ_UI_RESTORATION.md`.
- Restored a camera-first WAMEED surface with a high contrast bilingual mode control, black tactile mode, long-press PTT, double-tap OCR, swipe-down speech interruption, and single-tap camera restore. Existing awareness, OCR, person registration, safety badge, and console controls remain wired to WAMEED's capabilities.
- Preserved matched tracker IDs as spatial hazard candidate IDs. Safety speech now tracks the currently announced candidate and emits for a new event, a severity/proximity escalation, or direction change; a clear frame resets the lifecycle so reappearance can alert again.
- Blocked duplicate playback submissions for the same active safety message, tied localized alert text to the prioritized candidate, and stopped registered-face announcements from repeating while continuously visible.
- Added bounded platform-aware TTS chunking at whitespace boundaries, with completion tracked across all chunks and no semantic truncation.

## Verification

- `:core:coordination:test --offline '-Pkotlin.compiler.execution.strategy=in-process'` — passed (pre-existing Phase 1 changes).
- `check detekt lintDebug compileDebugKotlin --offline '-Pkotlin.compiler.execution.strategy=in-process' --quiet` — passed before this recovery's edits.
- `:core:coordination:test :adapters:ai-runtime:testDebugUnitTest :adapters:android:testDebugUnitTest :features:spatial-safety:test --offline '-Pkotlin.compiler.execution.strategy=in-process'` — passed after detector and ASR changes.
- `:core:coordination:test :adapters:ai-runtime:testDebugUnitTest :adapters:android:testDebugUnitTest :app:testDebugUnitTest detekt --offline '-Pkotlin.compiler.execution.strategy=in-process' --quiet` — passed.
- `check detekt lintDebug compileDebugKotlin assembleDebug --offline '-Pkotlin.compiler.execution.strategy=in-process' --quiet` — passed.
- `:features:spatial-safety:test :adapters:android:testDebugUnitTest :app:testDebugUnitTest assembleDebug --offline '-Pkotlin.compiler.execution.strategy=in-process' --quiet` — passed after the final speech visibility test. Focused suites: spatial safety (4 tests), Android adapters (9 tests), app unit tests (25 tests), all passing.
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk` (111,180,720 bytes; SHA-256 `240bc09423043fd9ecbc28b93910216fe5e6caaa37a4f05c68efd1a36f6e1cf9`). `aapt dump permissions` confirms only CAMERA and RECORD_AUDIO plus the package-scoped AndroidX receiver permission; neither INTERNET nor ACCESS_NETWORK_STATE is present. The packaged model SHA-256 is `2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b`, matching the configured asset.
- `git diff --check` — passed; Git emitted only LF/CRLF normalization warnings.
- `adb devices -l` — no connected devices; APK install/launch and Logcat validation could not run.

## Known limitations and blockers

- No Android device is connected; APK install/launch, camera/audio behavior, Logcat, and constrained-device performance cannot be verified yet.
- The EfficientDet Lite0 asset is explicitly a candidate. Its COCO labels do not provide dedicated stairs-down/drop-off/glass/overhead classes; application mapping cannot create those model capabilities.
- Android's on-device ASR API requires API 31+. Older supported Android versions now fail closed for PTT rather than silently relying on a network-capable recognizer. A bundled local ASR model would be needed for offline speech on API 24–30 and predictable Egyptian Arabic/English behavior.
- Physical Galaxy A23/model license and sustained RAM/latency gates are not verified.

## Architecture decisions

- Keep model integrity verification before interpreter allocation; initialization errors must return a typed failure and release native state.
- Keep one interpreter's mutable input tensor and native handle serialized; allow frame staging to remain latest-frame atomic.
- Treat absent/mismatched image input as partial evidence; never turn it into a complete empty detection batch.
- Require Android's explicit on-device speech API on supported platform versions. Do not silently invoke a potentially network-backed recognizer.

## Exact next actions

1. Continue the remaining source audits for navigation, consent/persistence, bilingual voice, spatial prioritization, and lifecycle corner cases.
2. When a device is connected, install/launch this APK and complete camera, ASR/TTS, Logcat, latency, and RAM verification; update device gates with measured results.
3. When a device is connected, install the verified APK and complete the device validation gates.
