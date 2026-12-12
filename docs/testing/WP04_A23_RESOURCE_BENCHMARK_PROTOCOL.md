# WP-04 Physical Device Resource & Benchmark Protocol — Samsung Galaxy A23

> **Baseline Rule (`ADR-010`, `ADR-012`, `P3-OD-01`, `P3-OD-08`, `P3-OD-09`, `P3-OD-13`)**: Host and Robolectric unit tests verify manifest verification, priority-aware residency/eviction, fallback orchestration, and thermal/thread adaptation logic (`HOST_VERIFIED_DEVICE_PENDING`). Physical **Samsung Galaxy A23** measurements are mandatory before closing `AT-08`, `AT-14`, `P2-INT-014`, and `P3-OD-01/08/09/13`.

## 1. Reference Device & Memory Ceilings (`ADR-012`)
- **Target Device**: Samsung Galaxy A23 (Snapdragon 680 — **no Qualcomm QNN NPU support assumed**; `npuDelegateVerified` MUST remain `false` unless empirically proven per model).
- **Mandatory Reporting Breakdown**: Every run MUST report `processPssMb`, `processRssMb`, `javaHeapUsedMb`, `nativeHeapAllocatedMb`, and `graphicsBuffersMb` separately (never double-counting overlapping `RSS` or `JavaHeap` on top of `PSS`).
- **Thresholds**:
  - Steady-state target: **800 MB PSS**
  - Operational safety margin ceiling: **1000 MB PSS** (`800 + 200 MB`)
  - Absolute hard ceiling: **1024 MB PSS** (`1 GB`)

## 2. Memory Profiling Procedure (`dumpsys meminfo` + `AndroidDeviceResourceProfiler`)
1. Launch WAMEED-Vision in Airplane Mode (`FR-060`, `P2-INT-013`) and confirm cold-start `residentSessions()` count is `0`.
2. Record baseline memory before model loading:
   ```bash
   adb shell dumpsys meminfo com.wameed.vision
   ```
3. Run 30-minute continuous awareness + on-demand OCR/embedding/voice workload (`AT-08`, `AT-14`, `P2-INT-014`).
4. Sample `dumpsys meminfo com.wameed.vision` and `AndroidDeviceResourceProfiler.captureMemorySnapshot()` every 60 seconds, capturing peak `TOTAL PSS`, `Native Heap`, `Dalvik Heap`, and `Graphics` (`EGL mtrack` / `GL mtrack`).
5. Trigger artificial memory pressure (`am send-trim-memory com.wameed.vision RUNNING_CRITICAL`) and verify `DefaultModelResidencyManager` evicts non-safety models (`OCR`, `IMAGE_EMBEDDING`) while keeping active `SAFETY_CRITICAL` detection resident (`P2-INT-008`).

## 3. Thermal Escalation & CPU-vs-GPU Benchmark Protocol (`FR-064`, `P3-OD-01`, `P3-OD-09`)
1. Capture baseline `PowerManager.getCurrentThermalStatus()` (`API 29+`) and battery/power-save state throughout the 30-minute soak (`P2-INT-014`).
2. Verify `AndroidDeviceResourceProfiler.evaluateResourceAdaptation()` transitions `NORMAL -> CONSTRAINED -> CRITICAL -> RECOVERY`, shifts `WorkloadProfile` to `ESSENTIAL`, reduces non-critical cadence, and enforces `totalThreadBudget <= max(1, cpuCoreCount - 1)` across concurrent engines.
3. For each candidate model (`Primary`, `Fallback 1`, `Fallback 2` per `ADR-008`):
   - Measure cold load latency, p50/p95/p99 inference latency, and peak PSS delta on **CPU** first (`ADR-006`).
   - Optionally benchmark **GPU Delegate** only after CPU baseline parity is recorded; compare output parity (`cosine` / `IoU` / `mAP` delta) before enabling `gpuDelegateVerified`.
4. Verify SHA-256 verification and pinned manifest rollback (`P3-OD-13`) on physical storage with tampered vs valid artifacts offline.
