# `:core:common`

Pure Kotlin JVM foundational primitives shared across all modules.

## Purpose & Ownership
Owns deterministic time (`Clock`), identifier generation (`IdGenerator`), and explicit error/result modeling (`AppResult`, `DomainError`). Contains zero Android or framework dependencies.

## Structure
- `src/main/kotlin/com/wameed/vision/core/common/Clock.kt`
- `src/main/kotlin/com/wameed/vision/core/common/IdGenerator.kt`
- `src/main/kotlin/com/wameed/vision/core/common/AppResult.kt`
- `src/main/kotlin/com/wameed/vision/core/common/DomainError.kt`

## Public API
- `Clock` (`monotonicMillis()`, `wallEpochMillis()`)
- `IdGenerator` (`nextId()`)
- `AppResult<T>` (`Success`, `Failure`, `map`, `getOrNull`, `errorOrNull`)
- `DomainError` (`Validation`, `StaleEvidence`, `ResourceUnavailable`, `PolicyViolation`, `Unexpected`)

## Allowed & Forbidden Dependencies
- **Allowed**: Kotlin standard library and JUnit 5 test dependencies.
- **Forbidden**: Any internal project module, `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, `androidx.room.*`, or network libraries.

## Data Flow
Provides passive value types and clock/ID abstractions consumed by `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`, and `:app`.

## Lifecycle/Resources
Stateless value types and pure interfaces; allocates no threads, files, or native buffers.

## Error Handling
Defines the canonical `AppResult<T>` and sealed `DomainError` hierarchy used across module boundaries instead of throwing unchecked exceptions.

## Testing
Unit-tested with JUnit 5 in `src/test/kotlin` and checked by Detekt and architecture boundary tests.

## Extension/Replacement
Platform adapters (e.g., Android `SystemClock` or deterministic test clocks) implement `Clock` and `IdGenerator` outside this module.

## Constraints
- Pure Kotlin JVM only.
- Zero `android.*` or `androidx.*` imports or dependencies.
