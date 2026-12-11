# `:core:coordination`

Pure Kotlin JVM coordination contracts for routing, state snapshots, scheduling, and freshness.

## Purpose & Ownership
Owns core coordination interfaces (`EventRouter`, `ContextStore`, `TaskCoordinator`, `ResourceScheduler`, `FreshnessManager`) and their structural descriptors (`SubscriptionHandle`, `CoordinatedTaskDescriptor`, `TaskPriority`, `BufferLease`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/coordination/EventRouter.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/ContextStore.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/TaskCoordinator.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/ResourceScheduler.kt`
- `src/main/kotlin/com/wameed/vision/core/coordination/FreshnessManager.kt`

## Public API
- `EventRouter`, `SubscriptionHandle`
- `ContextStore`
- `TaskCoordinator`, `CoordinatedTaskDescriptor`, `TaskPriority`
- `ResourceScheduler`, `BufferLease`
- `FreshnessManager`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, Kotlin stdlib, JUnit 5 (test only).
- **Forbidden**: `:core:application`, `:app`, `android.*`, `androidx.*`, ML/AI/DB/Camera frameworks.

## Data Flow
Bridges typed `EventEnvelope` traffic (`:core:contracts`) and `SafetyDecisionState` snapshots (`:core:domain`) across decoupled producers and consumers.

## Lifecycle/Resources
Defines explicit `SubscriptionHandle.dispose()`, `TaskCoordinator.cancel(...)`, and `ResourceScheduler.releaseLease(...)` contracts for bounded resource management.

## Error Handling
All mutating and fallible coordination operations return `AppResult<T>` with typed `DomainError` failures.

## Testing
Verified via JUnit 5 contract tests, Detekt, and module dependency cycle checks.

## Extension/Replacement
Runtime coordination implementations in later WPs implement these interfaces and are bound at the `:app` composition root.

## Constraints
- Pure Kotlin JVM only.
- Depends ONLY on `:core:common`, `:core:contracts`, and `:core:domain`.
