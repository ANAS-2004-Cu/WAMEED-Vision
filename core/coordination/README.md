# `:core:coordination`

Pure Kotlin JVM coordination engines for bounded event routing, context snapshots, task/resource scheduling, and buffer leases.

## Purpose & Ownership
Owns core coordination interfaces and deterministic, thread-safe in-memory engines (`DefaultEventRouter`, `DefaultContextStore`, `DefaultFreshnessManager`, `DefaultTaskCoordinator`, `DefaultResourceScheduler`, `DefaultBufferLeaseManager`, `IdempotencyGuard`, `InMemoryIdempotencyStore`, `InMemoryIsolatedResultSink`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/coordination/EventRouter.kt` & `DefaultEventRouter.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/ContextStore.kt` & `DefaultContextStore.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/FreshnessManager.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/ResourceScheduler.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/TaskCoordinator.kt` & `DefaultTaskCoordinator.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/BufferLeaseManager.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/InMemoryCoordinationStores.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/CoordinationErrors.kt`

## Public API
- `EventRouter`, `DefaultEventRouter`, `ChannelPolicy`, `EventRouterMetrics`, `SubscriptionHandle`
- `ContextStore`, `DefaultContextStore`, `ContextEntry`, `ContextUpdate`
- `FreshnessManager`, `DefaultFreshnessManager`
- `ResourceScheduler`, `DefaultResourceScheduler`, `SystemResourceState`, `PriorityClass`, `AdmissionDecision`
- `TaskCoordinator`, `DefaultTaskCoordinator`, `TaskState`, `CancellationState`, `CoordinatedTaskDescriptor`, `TaskRecord`, `IdempotencyGuard`, `IdempotentExecution`
- `DefaultBufferLeaseManager`, `InMemoryIdempotencyStore`, `InMemoryIsolatedResultSink`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `kotlinx-coroutines-core`, Kotlin stdlib, JUnit 5 & `kotlinx-coroutines-test` (test only).
- **Forbidden**: `:core:application`, `:app`, `android.*`, `androidx.*`, ML/AI/DB/Camera frameworks.

## Data Flow
Validates incoming `EventEnvelope`s via `EventValidator`, routes them over per-channel bounded `Channel`s (`SUSPEND`, `DROP_OLDEST`, `DROP_LATEST`), updates `DefaultContextStore` with monotonic ordering and conflict preservation, schedules tasks by `PriorityClass` + aging under `SystemResourceState`, and manages reference-counted `BufferLeaseManager` slots.

## Lifecycle/Resources
Enforces `TaskState` and `CancellationState` (`CANCEL_REQUESTED` vs `CANCELLED_CONFIRMED`), `BufferLeaseState` (`ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED`), immediate session invalidation, and `IdempotencyGuard` single-execution guarantees.

## Error Handling
Schema failures, late/out-of-order updates (`P2-INT-009`), and post-cancel/timeout late native results (`P2-INT-024`) are rejected with `AppResult.Failure` / `OperationOutcome` and captured in `DeadLetterOrIsolatedResultSink` without crashing or mutating `ContextStore`.

## Testing
Verified via JUnit 5 and `kotlinx-coroutines-test` in `DefaultEventRouterTest` (`P2-INT-019`), `DefaultContextStoreAndFreshnessTest` (`P2-INT-009`), `DefaultTaskCoordinatorAndSchedulerTest` (`P2-INT-024`), and `DefaultBufferLeaseManagerTest`.

## Extension/Replacement
Platform adapters and composition roots bind these engines behind their interfaces; custom persistent `IdempotencyStore` or telemetry sinks can replace the in-memory defaults without changing callers.

## Constraints
- Pure Kotlin JVM only.
- Depends ONLY on `:core:common`, `:core:contracts`, `:core:domain`, and `kotlinx-coroutines-core`.
