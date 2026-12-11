# `:core:domain`

Pure Kotlin JVM domain models and safety/spatial invariant policies.

## Purpose & Ownership
Owns core safety and spatial domain entities and invariants (`SafetyDecisionState`, `SafetyDecisionRecord`, `EvidenceReference`, `HazardSeverity`, `WalkableAreaState`, `DepthEstimateType`, `DepthEstimate`, `DomainEntity`, `DomainInvariant`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/domain/SafetyDecisionState.kt`
- `src/main/kotlin/com/wameed/vision/core/domain/SpatialModels.kt`
- `src/main/kotlin/com/wameed/vision/core/domain/DomainMarkers.kt`

## Public API
- `SafetyDecisionState` (`HAZARD_DETECTED`, `POTENTIAL_HAZARD`, `INSUFFICIENT_EVIDENCE`, `CONFLICTING_EVIDENCE`, `NO_HAZARD_OBSERVED_IN_VALID_REGION`)
- `SafetyDecisionRecord`, `EvidenceReference`, `HazardSeverity`
- `WalkableAreaState` (`OBSERVED_CANDIDATE`, `OBSERVED_BLOCKED`, `OBSERVED_HAZARD`, `UNKNOWN`, `CONFLICTING`, `STALE`)
- `DepthEstimateType` (`RELATIVE_DEPTH`, `SCALED_DEPTH`, `METRIC_DEPTH`, `UNKNOWN_DEPTH`) and `DepthEstimate` (`Relative`, `Scaled`, `Metric`, `Unknown`, `metricMetersOrNull()`)
- `DomainEntity`, `DomainInvariant`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, Kotlin stdlib, JUnit 5 (test only).
- **Forbidden**: `:core:contracts`, `:core:coordination`, `:core:application`, `:app`, `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, `androidx.room.*`.

## Data Flow
Represents pure domain safety and spatial truth evaluated from monotonic `EvidenceValidity` without coupling to transport envelopes.

## Lifecycle/Resources
Pure immutable Kotlin models; zero runtime allocations, threads, or platform handles.

## Error Handling
Uncertainty, conflict, and stale/insufficient evidence are modeled explicitly via `SafetyDecisionState`, `WalkableAreaState`, and `DepthEstimate` variants; invalid `NO_HAZARD_OBSERVED_IN_VALID_REGION` construction fails fast via invariant checks.

## Testing
Unit-tested with JUnit 5 in `SafetyDecisionStateTest` (verifying absence of `isSafe: Boolean`, rejection of non-fresh/partial validity for `NO_HAZARD_OBSERVED_IN_VALID_REGION`, automatic expiry degradation, and `DepthEstimate.Relative` non-metric safety) and checked by Detekt.

## Extension/Replacement
Additional pure domain invariants and spatial/safety policies implement `DomainInvariant` and depend strictly on `:core:domain` + `:core:common`.

## Constraints
- Depends ONLY on `:core:common`.
- `SafetyDecisionState` and `SafetyDecisionRecord` MUST NOT expose any `isSafe: Boolean` property or method.
- `DepthEstimateType.RELATIVE_DEPTH` MUST NOT expose metric meters.
