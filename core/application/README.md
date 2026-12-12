# `:core:application`

Pure Kotlin JVM use-case orchestration boundaries.

## Purpose & Ownership
Owns application-layer use-case boundary markers (`UseCaseCommand`, `UseCaseQuery`, `UseCase`, `ApplicationOrchestrator`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/application/ApplicationBoundaries.kt`
- `src/main/kotlin/com/wameed/vision/core/application/LiveAwarenessVerticalSliceCoordinator.kt`
- `src/main/kotlin/com/wameed/vision/core/application/VoiceInteractionOrchestrator.kt`
- `src/main/kotlin/com/wameed/vision/core/application/MemoryOrchestrator.kt`
- `src/main/kotlin/com/wameed/vision/core/application/NavigationOrchestrator.kt`
- `src/main/kotlin/com/wameed/vision/core/application/AgentCoordinator.kt`
- `src/test/kotlin/com/wameed/vision/core/application/ArchitectureGuardrailTest.kt`
- `src/test/kotlin/com/wameed/vision/core/application/GovernanceAndTraceabilityTest.kt`
- `src/test/kotlin/com/wameed/vision/core/application/LiveAwarenessVerticalSliceCoordinatorTest.kt`
- `src/test/kotlin/com/wameed/vision/core/application/MemoryOrchestratorTest.kt`
- `src/test/kotlin/com/wameed/vision/core/application/NavigationOrchestratorTest.kt`
- `src/test/kotlin/com/wameed/vision/core/application/AgentCoordinatorTest.kt`

## Public API
- `UseCaseCommand`, `UseCaseQuery`, `UseCase<I, O>`, `ApplicationOrchestrator`
- `AwarenessFrameCommand`, `AwarenessVerticalStageRunner`, `LiveAwarenessVerticalSliceCoordinator`
- `VoiceTurnCommand`, `VoiceTurnOutcomeSummary`, `VoiceTurnStageRunner`, `VoiceInteractionOrchestrator`
- `MemoryQueryDomain`, `MemorySearchCommand`, `MemorySearchSummary`, `MemoryStageRunner`, `MemoryOrchestrator`
- `NavigationGuidanceCommand`, `NavigationGuidanceSummary`, `NavigationStageRunner`, `NavigationOrchestrator`
- `AgentQueryCommand`, `AgentQuerySummary`, `AgentStageRunner`, `AgentCoordinator`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:domain`, `:core:coordination`, Kotlin stdlib, JUnit 5 (test only).
- **Forbidden**: `:core:contracts` (direct dependency), `:app`, `android.*`, `androidx.*`, ML/AI/DB/Camera frameworks.

## Data Flow
Coordinates domain logic and coordination services for inbound callers via typed `UseCase<I, O>` boundaries without leaking transport envelope details.

## Lifecycle/Resources
Boundary markers only in WP-01; stateless and free of platform lifecycle coupling.

## Error Handling
All `UseCase.execute` invocations return `AppResult<O>` encapsulating `DomainError` failures cleanly.

## Testing
Hosts JUnit 5 use-case boundary tests and repository-wide WP-01 architectural, manifest, and documentation guardrail tests.

## Extension/Replacement
Feature use cases introduced in later WPs implement `UseCase<I, O>` and `ApplicationOrchestrator` using injected coordination and domain interfaces.

## Constraints
- Depends ONLY on `:core:common`, `:core:domain`, and `:core:coordination`.
- Pure Kotlin JVM only.
