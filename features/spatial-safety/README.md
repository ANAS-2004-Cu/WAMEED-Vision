# `:features:spatial-safety`

Pure Kotlin JVM spatial reasoning and sole preventive Safety Supervisor (`ADR-004`, `FR-003`, `FR-006..008`, `FR-011`, `FR-056..058`).

## Purpose & Ownership
Owns geometric/motion spatial fusion (`DefaultSpatialReasoningService`) and the independent preventive Safety Supervisor (`DefaultSafetySupervisor`) that gates freshness/completeness, prioritizes hazards, records `SafetyDecisionRecord` in `ContextStore`, and dispatches critical speech alerts.

## Structure
- `src/main/kotlin/com/wameed/vision/features/spatialsafety/DefaultSpatialReasoningService.kt`
- `src/main/kotlin/com/wameed/vision/features/spatialsafety/DefaultSafetySupervisor.kt`

## Public API
- `DefaultSpatialReasoningService` (implements `SpatialReasoningService`)
- `DefaultSafetySupervisor` (implements `SafetySupervisorService`)

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, Kotlin stdlib, `kotlinx-coroutines-core`, JUnit 5 & `:core:common` test fixtures (test only).
- **Forbidden**: `:features:perception`, `:features:agent` (or any sibling `:features:*`), `:adapters:*`, `android.*`, `androidx.*`, LLM/Agent authority, or `isSafe: Boolean` collapses.

## Data Flow
Receives `PerceptionBatchResult`, optional `MotionSample`, and optional `OptionalSpatialSignals` -> produces `SpatialFrameAssessment` (`spatial.assessment.updated`) -> evaluated by `DefaultSafetySupervisor` -> persists `SafetyDecisionRecord` to `ContextStore`, emits `safety.decision.issued`, and interrupts speech via `SpeechPolicyPort` for critical hazards.

## Lifecycle/Resources
Stateless per-frame evaluation; delegates temporal state and snapshot fencing to `ContextStore` and `EventRouter`.

## Error Handling
Stale, unknown, conflicting, or invalid evidence never emits `NO_HAZARD_OBSERVED_IN_VALID_REGION`; degrades deterministically to `INSUFFICIENT_EVIDENCE` or `CONFLICTING_EVIDENCE`.

## Testing
Unit tests in `SafetySupervisorAndSpatialReasoningTest` verify `FR-056` evidence gating, `STAIRS_DOWN` / obstacle preemption (`P2-INT-003`), conflict preservation, and `RELATIVE_DEPTH` non-metric safety (`AT-02`).

## Extension/Replacement
Alternative spatial fusion heuristics or calibrated depth mappers implement `SpatialReasoningService` behind `:core:contracts.spatial` without altering `DefaultSafetySupervisor`.

## Constraints
- Pure Kotlin JVM only; zero `android.*`/`androidx.*` imports.
- Zero direct imports from `:features:perception` or `:adapters:*`.
- `SafetyDecisionState` NEVER collapses to `isSafe: Boolean`.
- `RELATIVE_DEPTH` NEVER exposes metric meters.
