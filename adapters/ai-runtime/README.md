# `:adapters:ai-runtime`

CPU-first AI runtime orchestration, SHA-256 manifest verification, priority-aware model residency, and device resource profiling (`ADR-005`, `ADR-006`, `ADR-008`, `ADR-012`).

## Purpose & Ownership
Implements `:core:contracts.runtime` ports (`ModelIntegrityVerifier`, `ModelResidencyManager`, `ServiceRuntimeAdapter`, `DeviceResourceProfiler`) to govern offline model verification, lazy residency/eviction, runtime fallback (`Primary -> Fallback 1 -> Fallback 2 -> CPU_REFERENCE`), thermal/memory pressure adaptation, and native thread budgeting.

## Structure
- `src/main/kotlin/com/wameed/vision/adapters/airuntime/Sha256ModelIntegrityVerifier.kt`
- `src/main/kotlin/com/wameed/vision/adapters/airuntime/DefaultModelResidencyManager.kt`
- `src/main/kotlin/com/wameed/vision/adapters/airuntime/ResilientServiceRuntimeOrchestrator.kt`
- `src/main/kotlin/com/wameed/vision/adapters/airuntime/AndroidDeviceResourceProfiler.kt`
- `src/main/kotlin/com/wameed/vision/adapters/airuntime/CpuReferenceRuntimeAdapter.kt`

## Public API
- `Sha256ModelIntegrityVerifier` (with pinned rollback manifest resolution)
- `DefaultModelResidencyManager`
- `ResilientServiceRuntimeOrchestrator`, `ServiceExecutionRequest`, `ServiceCandidateSpec`
- `AndroidDeviceResourceProfiler`, `NativeThreadBudgetCoordinator`
- `CpuReferenceRuntimeAdapter` (deterministic CPU baseline adapter)

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `androidx.core:core-ktx`, `androidx.lifecycle:*`, `kotlinx-coroutines-*`, Robolectric & `androidx.test:core` (test only).
- **Forbidden**: `:adapters:android`, `features:*`, `:adapters:persistence`, `android.permission.INTERNET`, uncached/unbenchmarked native ML AARs in `WP-04`, or leaking native pointers/`OrtSession`/`CompiledModel` across boundaries.

## Data Flow
Verifies local model bytes/streams via constant-time SHA-256 comparison before load (`P3-OD-13`), admits resident sessions under `800 MB + 200 MB` / `1024 MB` PSS ceilings (`ADR-012`), orchestrates candidate fallbacks (`P2-INT-007`), and feeds `DeviceResourceProfiler` recommendations into `ResourceScheduler`.

## Lifecycle/Resources
Guarantees zero models auto-loaded at cold startup, tracks `NativeWorkToken` pins so active models are never unloaded mid-inference (`ADR-011`), never evicts active `SAFETY_CRITICAL` models (`P2-INT-008`), and caps total native threads below `max(1, cpuCoreCount - 1)`.

## Error Handling
Tampered/corrupted artifacts, ABI/schema mismatches, RAM ceiling violations, and runtime execution errors return typed `AppResult.Failure(DomainError)` or trigger deterministic fallback with degraded metadata.

## Testing
Host-verified via JUnit 4 + Robolectric (`Sha256AndResidencyTest`, `RuntimeFallbackAndProfilerTest`) covering `P2-INT-007`, `P2-INT-008`, `P2-INT-013`, `P2-INT-014`, `AT-08`, `AT-14`, `FR-060`, `FR-064`, and `ADR-012`. Physical **Galaxy A23** benchmarks remain tracked in `/docs/testing/WP04_A23_RESOURCE_BENCHMARK_PROTOCOL.md`.

## Extension/Replacement
`WP-05` and `WP-06` plug concrete `LiteRT`, `ONNX Runtime`, and `sherpa-onnx` implementations of `ServiceRuntimeAdapter` into `ResilientServiceRuntimeOrchestrator` without changing `:core:contracts`.

## Constraints
- `compileSdk = 35`, `minSdk = 24`.
- Zero `android.permission.INTERNET`, zero bundled `.tflite`/`.onnx`/`.bin` binaries.
- `npuDelegateVerified` defaults to `false` unless empirically verified per model on target hardware.
