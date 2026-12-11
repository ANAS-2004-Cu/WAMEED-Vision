# WP-03 Physical Device Validation Checklist — Samsung Galaxy A23

> **Baseline Rule (`ADR-010`, `P3-OD-08`, `P3-OD-09`)**: Host and Robolectric tests in `:adapters:android` verify contract and lifecycle logic only (`HOST_VERIFIED_DEVICE_PENDING`). None of the `AT-*`, `FR-*`, or `P2-INT-*` items below may transition to `PASSED` until executed and evidenced on a physical **Samsung Galaxy A23** reference device.

## 1. Reference Device Profile
- **Device**: Samsung Galaxy A23 (Android 13/14, CPU-first baseline `ADR-006`).
- **ARCore Depth Assumption (`P3-OD-02`)**: `arCoreDepthSupported` MUST remain `false` unless empirically proven on-device.
- **Background Camera (`P3-OD-10`)**: Screen-off / background camera awareness MUST NOT be promised until OEM FGS behavior is verified.

## 2. Physical Device Test Matrix

| Traceability ID | Verification Procedure on Galaxy A23 | Expected Evidence Artifact |
|-----------------|--------------------------------------|----------------------------|
| **`AT-09`** (`FR-001`, `FR-061`, `FR-067`) | Start user-initiated Active Awareness session; verify `CameraXSessionAdapter` binds `ImageAnalysis` (`YUV_420_888` or verified `HardwareBuffer`) cleanly, streams continuous frames while foregrounded, and stops cleanly via `stopSession`. | Logcat + `CameraCapabilityReport` dump + frame cadence trace |
| **`AT-10`** | Simulate slow downstream consumer on Galaxy A23 during continuous camera stream; verify `STRATEGY_KEEP_ONLY_LATEST` + bounded `DefaultBufferLeaseManager` drops superseded frames without queue growth or OOM (`ADR-012`). | `BufferPoolMetrics` snapshot (`highWaterMark`, `dropCountsByReason`) + PSS/RSS/Native/Graphics report |
| **`AT-13`** (`FR-059`) | Interrupt active session via incoming phone call, multi-window/screen lock, and system camera eviction; verify `INTERRUPTED` state transition and clean user-initiated recovery. | Logcat state transition trace |
| **`P2-INT-002`** | Issue `stopSession` while two consumers hold active frame leases on A23; verify frame intake stops immediately and `ImageProxy.close()` runs exactly once after both leases release. | Native/Graphics FD & `BufferPoolMetrics` verification |
| **`P2-INT-006` & `P2-INT-017`** | Revoke `CAMERA` and `RECORD_AUDIO` permissions from Android Settings while session is active (verifying real Android UID kill/revocation behavior), re-grant permissions, and verify safe session recreation. | `adb` permission revocation log + recreation trace |
| **`P2-INT-016`** | Force-kill app process (`adb shell am kill` / swipe away) during active awareness without `onDestroy`, relaunch cold, and verify `AndroidSessionEpochGuard` increments epoch and rejects all prior handles/sessions. | Cold-start epoch log + stale-handle rejection verification |
| **`FR-034`** | Record real accelerometer, gyroscope, rotation vector, and magnetometer probes on A23; confirm `CoordinateFrame.DEVICE_FRAME`, indoor magnetic interference caveat, and `authoritativeHeadingClaimed == false`. | `SensorCapabilityReport` + `MotionSample` capture |
