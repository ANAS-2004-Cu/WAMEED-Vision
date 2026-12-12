# ADR-017: Build-Time SHA-256 Model Provisioning, Real On-Device Runtimes, and 3-Screen OLED Dark UI

- **Status**: Accepted (`WP-11`)
- **Date**: 2026-12-12
- **Drivers**: `FR-010`, `FR-038..044`, `FR-060`, `AT-09`, `ADR-004`, `ADR-005`, `ADR-006`, `ADR-007`, `ADR-008`, `ADR-012`, `ADR-016`, `P3-OD-04`, `P3-OD-05`, `P3-OD-13`

## Context
Following Gate G6 (`WP-10`), all 16 logical boundaries existed with complete pure-JVM and host-verified contracts, coordination pipelines, and stubs. To deliver an immediately runnable offline Android APK with real on-device object detection, OCR, system TTS, offline Push-to-Talk ASR, and an accessible battery-aware UI—without committing large binary weights to Git or adding runtime internet permissions—a clean build-time provisioning and adapter realization boundary is required.

## Decision
1. **Gitignore-Excluded Build-Time Model Provisioning (`:app:provisionOfflineModels`)**:
   - Binary weights (`.tflite`, `.onnx`, `.bin`, `.gguf`) stay strictly out of Git via `.gitignore` (`.gradle/wameed-models/` and `app/src/main/assets/models/`).
   - `:app:provisionOfflineModels` runs during build/CI to download the pinned `Apache-2.0` `EfficientDet-Lite0 (int8-v1)` model into `.gradle/wameed-models/`, verifies exact `SHA-256` checksum (`0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb`), aborts on mismatch, and copies it into APK assets (`androidResources { noCompress += "tflite" }`). Pure `--offline` host test runs without cached assets fall back cleanly to `CpuReferenceRuntimeAdapter`.
2. **Real Offline Engine Implementations Inside Adapter Modules (`ADR-005`)**:
   - `:adapters:ai-runtime`: `LiteRtObjectDetectorAdapter` (`com.google.ai.edge.litert:litert:1.4.2`, XNNPACK CPU baseline, `Sha256ModelIntegrityVerifier` before load, `YuvFramePixels` decoupled from `ImageProxy`) and `MlKitOfflineOcrAdapter` (bundled `com.google.mlkit:text-recognition:16.0.1` tagging every result `isUntrustedContent = true`).
   - `:adapters:android`: `AndroidSystemTtsAdapter` (`android.speech.tts.TextToSpeech` with offline probing and priority `QUEUE_FLUSH` safety preemption, honestly reporting `TtsAvailabilityState`), `AndroidOfflineSpeechRecognizerAdapter` (`SpeechRecognizer` + `EXTRA_PREFER_OFFLINE = true` Push-to-Talk only), and dynamic `Preview` attach/detach on `CameraXSessionAdapter` keeping `ImageAnalysis` running (`AT-09`).
   - Merged-manifest enforcement: transitive `INTERNET` / `ACCESS_NETWORK_STATE` declarations from AAR dependencies are explicitly stripped via `tools:node="remove"` in `app/src/main/AndroidManifest.xml` and verified by `ArchitectureGuardrailTest`.
3. **3-Screen OLED-Dark UI Strictly Inside `:presentation` & `:app` (`ADR-016`)**:
   - `:presentation` retains strict inward dependency purity (`:core:common`, `:core:domain`, `:core:application`) via `ActiveScreenTab` (`LIVE_VISION`, `OLED_BLACK_SAVER`, `SYSTEM_CONSOLE`), `DetectedBoxUiModel`, and `SystemConsoleTelemetry`.
   - `:app` renders Screen 1 (`CameraX PreviewView` + `BoundingBoxOverlayView` with non-color-only symbol tags/strokes), Screen 2 (pure `#000000` OLED Black Battery Saver detaching `Preview` while keeping `ImageAnalysis` + `SafetySupervisor` + TTS active, switchable by touch or Arabic/English voice commands), and Screen 3 (`Execution & System Activity Console` showing PSS/thermal/manifest/safety state without hidden Chain-of-Thought or raw PII).

## Consequences
- Every GitHub Actions push build bundles a SHA-256-verified `.tflite` detector inside the debug pre-release APK while Git remains clean of model binaries and `INTERNET` remains absent from the APK.
- Physical **Samsung Galaxy A23** soak, model accuracy/FPS, and Egyptian offline TTS/ASR acceptance gates (`P3-OD-01..P3-OD-14`) remain explicitly open (`HOST_VERIFIED_DEVICE_PENDING`).
