# `:adapters:android`

Android platform adapter gateways implementing `:core:contracts` platform ports (`ADR-005`).

## Purpose & Ownership
Sole owner of Android platform acquisition APIs (`CameraX`, `Camera2`, `AudioRecord`, `SensorManager`, `SharedPreferences` epoch storage). Implements `CameraSessionGateway`, `AudioCaptureGateway`, `SensorGateway`, `SessionEpochGuard`, and `Clock` without leaking `ImageProxy`, `HardwareBuffer`, or `AudioRecord` across module boundaries.

## Structure
- `src/main/kotlin/com/wameed/vision/adapters/android/AndroidClock.kt`
- `src/main/kotlin/com/wameed/vision/adapters/android/AndroidSessionEpochGuard.kt`
- `src/main/kotlin/com/wameed/vision/adapters/android/CameraXSessionAdapter.kt`
- `src/main/kotlin/com/wameed/vision/adapters/android/AndroidAudioCaptureAdapter.kt`
- `src/main/kotlin/com/wameed/vision/adapters/android/AndroidSensorGateway.kt`

## Public API
- `AndroidClock` (implements `com.wameed.vision.core.common.Clock`)
- `AndroidSessionEpochGuard` (implements `SessionEpochGuard`)
- `CameraXSessionAdapter` (implements `CameraSessionGateway`)
- `AndroidAudioCaptureAdapter` (implements `AudioCaptureGateway`)
- `AndroidSensorGateway` (implements `SensorGateway`)

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `androidx.core:core-ktx`, `androidx.camera:*`, `androidx.lifecycle:*`, `kotlinx-coroutines-android`, Robolectric & `androidx.test:core` (test only).
- **Forbidden**: `features:*`, ML/AI runtimes (`litert`, `onnxruntime`, `sherpa-onnx`), DB/encryption (`room`, `sqlcipher`), `android.permission.INTERNET`, or exposing `ImageProxy`/`HardwareBuffer`/`AudioRecord` in public signatures.

## Data Flow
Probes runtime capabilities, acquires bounded latest-frame camera buffers (`STRATEGY_KEEP_ONLY_LATEST`), registers immutable frame slots with `BufferLeaseManager`, emits `CameraFrameMetadata` and `MotionSample` (`CoordinateFrame.DEVICE_FRAME`), and enforces process-death session epoch validation.

## Lifecycle/Resources
Separates **Camera Stop** (draining active consumer leases before `ImageProxy` close and buffer release), **Permission Revocation** (immediate session invalidation without crashing, supporting safe recreation), and **Process Death** (monotonic epoch increment on cold startup rejecting all stale handles).

## Error Handling
Permission denial, missing hardware, invalid non-user-initiated starts, and interrupted sessions return typed `AppResult.Failure(DomainError)` and transition gateway `StateFlow`s deterministically.

## Testing
Host-verified via JUnit 4 + Robolectric + `kotlinx-coroutines-test` (`CameraXSessionAdapterTest`, `SessionEpochAndAudioSensorTest`) covering `P2-INT-002`, `P2-INT-006`, `P2-INT-016`, `P2-INT-017`, `AT-10`, and capability probing. Physical **Galaxy A23** validation remains tracked in `/docs/testing/WP03_A23_DEVICE_VALIDATION.md`.

## Extension/Replacement
Alternative acquisition backends (e.g., vendor SDK or mock simulation adapters) implement the same `:core:contracts.platform` ports and swap cleanly at the `:app` composition root.

## Constraints
- `compileSdk = 35`, `minSdk = 24`.
- Zero `android.permission.INTERNET`.
- No background/screen-off camera capture promises (`P3-OD-10` remains open).
- `arCoreDepthSupported` defaults to `false` unless empirically verified (`P3-OD-02`).
