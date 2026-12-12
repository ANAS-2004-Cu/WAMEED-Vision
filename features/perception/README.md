# `:features:perception`

Pure Kotlin JVM live perception, temporal tracking, and on-demand OCR orchestration (`FR-001..005`, `FR-009`, `FR-010`, `FR-062`).

## Purpose & Ownership
Owns frame-level object detection orchestration (`DefaultObjectDetectionService`), multi-frame temporal tracking (`TemporalObjectTracker`), on-demand snapshot OCR (`DefaultOnDemandOcrService`), and bounded live perception pipeline execution (`LivePerceptionPipeline`).

## Structure
- `src/main/kotlin/com/wameed/vision/features/perception/DefaultObjectDetectionService.kt`
- `src/main/kotlin/com/wameed/vision/features/perception/TemporalObjectTracker.kt`
- `src/main/kotlin/com/wameed/vision/features/perception/DefaultOnDemandOcrService.kt`
- `src/main/kotlin/com/wameed/vision/features/perception/LivePerceptionPipeline.kt`

## Public API
- `DefaultObjectDetectionService`, `DetectionOutputDecoder`
- `TemporalObjectTracker`
- `DefaultOnDemandOcrService`, `OcrTextDecoder`
- `LivePerceptionPipeline`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, Kotlin stdlib, `kotlinx-coroutines-core`, JUnit 5 & `:core:common` test fixtures (test only).
- **Forbidden**: `:features:spatial-safety` (or any sibling `:features:*`), `:adapters:*`, `android.*`, `androidx.*`, CameraX/LiteRT/ONNX/Room concrete APIs.

## Data Flow
Acquires read-only `LeaseToken` on incoming `CameraFrameMetadata`, validates `SessionEpochGuard`, executes `ServiceRuntimeAdapter` (`OBJECT_DETECTION`), associates detections temporally via `TemporalObjectTracker`, updates `ContextStore`, and emits `perception.batch.completed` envelopes on `EventRouter`.

## Lifecycle/Resources
Releases every acquired `LeaseToken` inside structured `try / finally` cleanup (`ADR-011`), resets tracks on session change, and executes on-demand `OCR` snapshots independently of the live loop (`ADR-009`).

## Error Handling
Invalid sessions, stale/out-of-order sequences (`P2-INT-009`), expired frames, and runtime errors return `AppResult.Failure(DomainError)` without crashing or fabricating clear-path claims.

## Testing
Unit and pipeline tests in `LivePerceptionPipelineTest` verify bounded lease release, static vs moving track differentiation (`SC-04`, `AT-11`), stale sequence rejection (`P2-INT-009`), degraded fallback metadata, and untrusted OCR tagging (`FR-010`).

## Extension/Replacement
Detection and OCR decoders accept any `ServiceRuntimeAdapter` bound at `:app` so `WP-05`+ benchmarked models swap cleanly without changing feature code (`ADR-005`).

## Constraints
- Pure Kotlin JVM only; zero `android.*`/`androidx.*` imports.
- Zero direct imports from `:features:spatial-safety` or `:adapters:*`.
- Temporal tracking outputs are explicitly marked as non-safety temporal hints (`Phase 3`, Sec. 4).
