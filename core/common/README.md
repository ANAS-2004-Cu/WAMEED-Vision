# `:core:common`

Pure Kotlin JVM foundational primitives shared across all modules.

## Purpose & Ownership
Owns deterministic time (`Clock`), strongly-typed identifiers (`IdGenerator` and `@JvmInline` ID value classes), orthogonal validity primitives (`Freshness`, `EvidenceCompleteness`, `EvidenceValidity`), and explicit error/result modeling (`AppResult`, `OperationOutcome`, `ExecutionStatus`, `DomainError`, `ErrorCategory`, `RecoveryMechanism`). Contains zero Android or framework dependencies.

## Structure
- `src/main/kotlin/com/wameed/vision/core/common/Clock.kt`
- `src/main/kotlin/com/wameed/vision/core/common/IdGenerator.kt`
- `src/main/kotlin/com/wameed/vision/core/common/EvidenceValidity.kt`
- `src/main/kotlin/com/wameed/vision/core/common/AppResult.kt`
- `src/main/kotlin/com/wameed/vision/core/common/DomainError.kt`
- `src/testFixtures/kotlin/com/wameed/vision/core/common/FakeClock.kt`
- `src/testFixtures/kotlin/com/wameed/vision/core/common/DeterministicIdGenerator.kt`

## Public API
- `Clock` (`monotonicMillis()`, `wallClockMillis()`) and test fixture `FakeClock`
- `IdGenerator` (`nextId()`, `nextEventId()`, `nextSessionId()`, `nextTaskId()`, `nextCorrelationId()`, `nextOperationId()`, `nextIdempotencyKey()`, `nextBufferId()`, `nextLeaseId()`) and test fixture `DeterministicIdGenerator`
- Typed IDs: `EventId`, `SessionId`, `TaskId`, `CorrelationId`, `OperationId`, `IdempotencyKey`, `BufferId`, `LeaseId`
- `ExecutionStatus` (`COMPLETED`, `PARTIAL`, `FAILED`, `REJECTED`, `TIMED_OUT`, `CANCELLED`)
- `AppResult<T>` (`Success`, `Failure`, `map`, `getOrNull`, `errorOrNull`) and `OperationOutcome<T>`
- `DomainError`, `ErrorCategory`, `RecoveryMechanism`
- `Freshness` (`FRESH`, `STALE`, `UNKNOWN`, `CONFLICT`, `INVALID`), `EvidenceCompleteness` (`COMPLETE`, `PARTIAL`, `NOT_ASSESSED`), `EvidenceValidity`

## Allowed & Forbidden Dependencies
- **Allowed**: Kotlin standard library, JUnit 5 (test only), and `java-test-fixtures`.
- **Forbidden**: Any internal project module, `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, `androidx.room.*`, or network libraries.

## Data Flow
Provides passive value types, clock/ID abstractions, and execution outcome models consumed by `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`, and `:app`.

## Lifecycle/Resources
Stateless value types and pure interfaces; allocates no threads, files, or native buffers.

## Error Handling
Defines the canonical `AppResult<T>`, `OperationOutcome<T>`, and PII-free `DomainError` data model with `ErrorCategory` and `RecoveryMechanism`.

## Testing
Unit-tested with JUnit 5 in `src/test/kotlin` (`AppResultTest`, `CommonPrimitivesTest`) and checked by Detekt and architecture boundary tests.

## Extension/Replacement
Platform adapters implement `Clock` and `IdGenerator` outside this module; downstream tests consume `FakeClock` and `DeterministicIdGenerator` via `testFixtures(project(":core:common"))`.

## Constraints
- Pure Kotlin JVM only.
- Zero `android.*` or `androidx.*` imports or dependencies.
- `DomainError.diagnosticMessage` must remain strictly PII-free.
