# Release Readiness & Physical Device Validation Gates — WAMEED Vision

- **Host Baseline (`Gate G6` / `WP-10`)**: All 16 Gradle modules build `--offline` with zero Detekt issues, zero Android Lint errors, `ArchitectureGuardrailTest` (`P2-INT-023`), `GovernanceAndTraceabilityTest`, and full host unit + Robolectric E2E suites passing.
- **Automated CI Debug Pre-Releases**: On every `push` to `main`, [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml) runs `./gradlew clean build check` and publishes `WAMEED-Vision-pre.<run>-<sha>-debug.apk` strictly as a **GitHub Pre-release** (`--prerelease`) using `secrets.GITHUB_TOKEN`, while pull-request checks remain read-only. Production release promotion remains blocked until `P3-OD-01..P3-OD-14` close.
- **Physical Device Status**: Real **Samsung Galaxy A23 (`Snapdragon 680`, SM-A235F/DS)** hardware validation remains **PENDING** (`HOST_VERIFIED_DEVICE_PENDING` across all hardware-dependent `FR-*`, `SC-*`, and `AT-*` rows in [`traceability.csv`](traceability.csv)).

## 1. Open Research, Hardware & Release Decisions (`P3-OD-01` .. `P3-OD-14`)

| Gate ID | Scope | Current Status | Release Blocker / Required Evidence |
|---|---|---|---|
| `P3-OD-01` | CPU-first vs GPU/NPU delegate viability | `OPEN` | Benchmarked per-model latency/RAM on Galaxy A23; Snapdragon 680 lacks QNN NPU support (`npuSupported = false`). |
| `P3-OD-02` | Monocular Depth / Segmentation & ARCore Depth | `OPEN` | Galaxy A23 does not assume ARCore Depth API; benchmark cadenced `Depth Anything V2 Small` / `FastDepth` vs battery. |
| `P3-OD-03` | Hybrid Object Retrieval Accuracy | `OPEN` | Benchmark `MobileNetV3` + multi-view + attributes + OCR against known-item vs unregistered hard negatives (`AT-03`). |
| `P3-OD-04` | Egyptian Arabic / Code-Switch ASR & VAD | `OPEN` | Compare `Whisper Tiny` vs `Base` (`sherpa-onnx`) on Egyptian Arabic & noisy street audio (`AT-07`). |
| `P3-OD-05` | Offline Egyptian Arabic TTS | `OPEN` | Validate compact offline Egyptian voice on Galaxy A23 (`VoiceTut-TTS 0.6B` unverified on A23; `XTTS-v2` CPML barred). |
| `P3-OD-06` | Encrypted Local Vector Backend | `OPEN` | Benchmark candidate encrypted ANN backend at target object/face/place scale behind `LocalVectorIndexPort`. |
| `P3-OD-07` | SQLCipher + Keystore On-Device Reinstall/Restore | `OPEN` | Verify Keystore fail-closed behavior across OS upgrade, backup/restore, and device lock state on Galaxy A23. |
| `P3-OD-08` | End-to-End Tiered Latency & Thermal Throttling | `OPEN` | Measure 60-minute continuous thermal envelope (`PowerManager.getCurrentThermalStatus()`) on Galaxy A23 (`AT-08`, `P2-INT-014`). |
| `P3-OD-09` | Memory Ceiling (`800 MB + 200 MB`, `1 GB` Hard Cap) | `OPEN` | Capture `adb shell dumpsys meminfo com.wameed.vision` (`TOTAL PSS`) across multi-model peak workloads (`ADR-012`). |
| `P3-OD-10` | Background / Screen-Off Camera Continuity | `OPEN` | Android background camera restrictions remain explicitly unpromised in foreground-only MVP. |
| `P3-OD-11` | Commercial Licensing & Distribution `LICENSE` | `OPEN` | Legal sign-off for project distribution `LICENSE` and all third-party candidate weights (`SBOM_BASELINE.md`). |
| `P3-OD-12` | Human-Factors Accessibility & TalkBack Field Trial | `OPEN` | Controlled assistive walkthrough with blind/low-vision users testing TalkBack, Egyptian speech cadence, and ear-fatigue. |
| `P3-OD-13` | Signed Artifact SHA-256 Registry & OTA Rollback | `OPEN` | Pin SHA-256 digests of promoted `.tflite`/`.onnx` models and verify cold-start rollback on A23. |
| `P3-OD-14` | Camera Placement, Chest/Lanyard Tilt & Heading Calibration | `OPEN` | Empirically calibrate tilt/heading offset on worn chest/neck mount; retain `headingIsDeviceOnlyNotWalkingDirection = true`. |

## 2. Physical Samsung Galaxy A23 Validation Checklist
1. Execute [`WP03_A23_DEVICE_VALIDATION.md`](WP03_A23_DEVICE_VALIDATION.md) covering CameraX `YUV_420_888` vs `HardwareBuffer` probing, camera stop, UID permission revocation, and cold process-death epoch verification (`AT-09`, `AT-10`, `AT-13`, `P2-INT-002`, `P2-INT-006`, `P2-INT-016`, `P2-INT-017`).
2. Run 60-minute Airplane Mode soak test (`AT-08`, `AT-14`, `P2-INT-013`, `P2-INT-014`) logging `dumpsys meminfo` (`TOTAL PSS <= 1000 MB`, hard ceiling `< 1024 MB`) and `thermalstats`.
3. Conduct Egyptian Arabic noisy speech & TalkBack barge-in validation (`AT-07`, `SC-11`, `P3-OD-12`) and verify Egyptian offline TTS availability.
4. Benchmark known-place localization transitions & corridor ambiguity in controlled indoor buildings (`AT-05`, `AT-06`, `SC-08`, `SC-09`).
