# Open Decisions Register — WAMEED-Vision

> All items below (`P3-OD-01` through `P3-OD-14` from `Phase 3 Feasibility v1.2`, plus `Gradle Module Count`) remain **explicitly OPEN** at Gate `G0`. No Work Package may assume a closed choice without meeting the documented closure criteria and updating this register.

## 1. Structural Open Decision (WP-01 / WP-02+)

| ID | Topic | Status | Closure Criteria |
|----|-------|--------|------------------|
| `Gradle Module Count` | Physical Gradle module granularity beyond the initial 6 `WP-01` modules (`:app`, `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`) to host the remaining 10 logical boundaries in `MODULE_OWNERSHIP_MAP.md` | **OPEN** | Decide per upcoming WP (`WP-02+`) whether each logical feature/adapter boundary becomes its own Gradle submodule or a strictly enforced sub-package, while preserving zero Feature-to-Adapter dependencies (`P2-INT-023`). |

## 2. Phase 3 Feasibility Open Decisions (`P3-OD-01` to `P3-OD-14`)

| ID | Topic & Current Scope | Status | Closure Criteria |
|----|-----------------------|--------|------------------|
| `P3-OD-01` | Model/runtime pairings per service (`LiteRT` / `ONNX Runtime` / `sherpa-onnx` on CPU baseline) | **OPEN** | Pinned artifact, license, operator coverage, conversion parity, and device benchmark per service. |
| `P3-OD-02` | Depth and walkable areas (`Depth Anything V2 Small`, `FastDepth`, `YOLO26n-sem`, `Fast-SCNN/STDC`; no ARCore Depth assumed on A23) | **OPEN** | Calibrated tests across distances, surfaces, lighting, motion, camera tilt, and hazard scenarios. |
| `P3-OD-03` | Personal-item hybrid retrieval (`MobileNetV3/MediaPipe` + color/geometry/OCR + multi-view + hard-negative rejection) | **OPEN** | Real consented item set, hard negatives, new-view tests, false-match/rejection metrics, deletion tests. |
| `P3-OD-04` | Egyptian ASR & VAD (`Whisper Tiny/Base`, `Silero VAD` via `sherpa-onnx`) | **OPEN** | WAMEED Egyptian/noisy/code-switch test set and false activation/command accuracy measurements. |
| `P3-OD-05` | Egyptian offline TTS (no primary selected; `VoiceTut-TTS` 0.6B reference unproven on A23; `XTTS-v2` CPML license restricted) | **OPEN** | Redistributable model demonstrably running offline on target devices with acceptable intelligibility, latency, memory, and battery. |
| `P3-OD-06` | Local vector backend (custom bounded local index vs Android-compatible SQLite vector extension) | **OPEN** | Android/Room compatibility, migration, realistic scale benchmarks, crash recovery, verifiable deletion. |
| `P3-OD-07` | At-rest encryption (`SQLCipher for Android` + `Android Keystore`-backed key + file/cache encryption) | **OPEN** | Threat model, key lifecycle, migration, backup/restore, key invalidation, deletion, performance validation. |
| `P3-OD-08` | Device tiers (Economic, Mid-range, High-end beyond reference Galaxy A23) | **OPEN** | Representative devices and repeatable capability/performance profiles. |
| `P3-OD-09` | Numerical acceptance targets (FPS, latency, battery, thermal, accuracy thresholds) | **OPEN** | Baseline measurements and supervised user-centered safety evaluation. |
| `P3-OD-10` | Background / screen-off awareness under Android 14/15 FGS & OEM restrictions | **OPEN** | Proven Android/OEM behavior and UX; not a core promise until proven. |
| `P3-OD-11` | Model/data commercial licensing (`YOLO26` AGPL-3.0/Enterprise, `COCO`/`Objects365` image rights, `XTTS-v2` CPML) — Release Gate | **OPEN (Release Gate)** | Legal/license review for actual distribution scenario. (`LICENSE` file intentionally omitted until closed.) |
| `P3-OD-12` | Human factors & accessible alert design | **OPEN** | Participant testing protocol with blind/low-vision users, accessibility review, comprehension/trust/workload results. |
| `P3-OD-13` | Model integrity, manifest signing/pinning, SHA-256 verification, SBOM, and rollback | **OPEN** | Signed/pinned manifest, hash verification, SBOM, update policy, rollback tests. |
| `P3-OD-14` | Camera intrinsics/placement geometry calibration and multi-sensor evidence fusion | **OPEN** | Coordinate calibration, device placement cases, conflict handling, end-to-end hazard tests. |
