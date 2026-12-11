# `:core:contracts`

Pure Kotlin JVM boundary contracts, event envelopes, and port markers.

## Purpose & Ownership
Owns canonical cross-boundary metadata and port marker contracts (`EventEnvelope`, `Freshness`, `FreshnessMetadata`, `EvidenceCompleteness`, `ExecutionStatus`, `CoordinateFrame`, `BufferLeaseState`, `ContractPayload`, `Port`, `InboundPort`, `OutboundPort`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/contracts/EventEnvelope.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/Freshness.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/EvidenceCompleteness.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/ExecutionStatus.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/CoordinateFrame.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/BufferLeaseState.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/Ports.kt`

## Public API
- `EventEnvelope<T : ContractPayload>`
- `Freshness`, `FreshnessMetadata`
- `EvidenceCompleteness`, `ExecutionStatus`, `CoordinateFrame`, `BufferLeaseState`
- `ContractPayload`, `Port`, `InboundPort`, `OutboundPort`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, Kotlin stdlib, JUnit 5 (test only).
- **Forbidden**: `:core:domain`, `:core:coordination`, `:core:application`, `:app`, `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, `androidx.room.*`.

## Data Flow
Defines typed envelopes and metadata enums passed between producers and consumers via `:core:coordination` without exposing concrete runtime implementations.

## Lifecycle/Resources
Pure immutable contracts and state enums (`BufferLeaseState`, `ExecutionStatus`); manages no live runtime resources itself.

## Error Handling
Contracts rely on `ExecutionStatus`, `EvidenceCompleteness`, and `:core:common` `AppResult` / `DomainError` when carried through ports.

## Testing
Verified via JUnit 5 unit tests, Detekt, and architectural dependency guardrail tests.

## Extension/Replacement
New domain/adapter payloads extend `ContractPayload` and new adapter interfaces extend `InboundPort` or `OutboundPort`.

## Constraints
- Depends ONLY on `:core:common`.
- Must preserve explicit `CoordinateFrame` and `FreshnessMetadata` semantics.
