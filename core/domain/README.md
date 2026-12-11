# `:core:domain`

Pure Kotlin JVM domain models and safety invariant markers.

## Purpose & Ownership
Owns core domain entities and safety state abstractions (`SafetyDecisionState`, `HazardSeverity`, `ConfidenceBasis`, `DomainEntity`, `DomainInvariant`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/domain/SafetyDecisionState.kt`
- `src/main/kotlin/com/wameed/vision/core/domain/DomainMarkers.kt`

## Public API
- `SafetyDecisionState` (`Clear`, `Caution`, `HazardDetected`, `Indeterminate`)
- `HazardSeverity` (`LOW`, `MEDIUM`, `HIGH`, `CRITICAL`)
- `ConfidenceBasis` (`SUFFICIENT_FRESH_EVIDENCE`, `PARTIAL_EVIDENCE`, `STALE_OR_DEGRADED`, `NO_EVIDENCE`)
- `DomainEntity`, `DomainInvariant`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, Kotlin stdlib, JUnit 5 (test only).
- **Forbidden**: `:core:contracts`, `:core:coordination`, `:core:application`, `:app`, `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, `androidx.room.*`.

## Data Flow
Represents pure domain state evaluated from validated evidence and returned across application/coordination boundaries without coupling to transport envelopes.

## Lifecycle/Resources
Pure immutable Kotlin models; zero runtime allocations, threads, or platform handles.

## Error Handling
Uncertainty and missing/stale evidence are modeled explicitly as `SafetyDecisionState.Indeterminate` and `ConfidenceBasis` rather than collapsing to booleans or exceptions.

## Testing
Unit-tested with JUnit 5 (including structural verification that `SafetyDecisionState` exposes no `isSafe: Boolean`) and checked by Detekt.

## Extension/Replacement
Domain invariants and pure safety decision policies added in later WPs implement `DomainInvariant` and operate strictly on `:core:domain` + `:core:common` types.

## Constraints
- Depends ONLY on `:core:common`.
- `SafetyDecisionState` MUST NOT expose any `isSafe: Boolean` property or method.
