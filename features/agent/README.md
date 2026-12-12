# `:features:agent`

Pure Kotlin JVM least-privilege multi-system Agent orchestrator module.

## Purpose & Ownership
Implements deterministic intent decomposition, bounded planning, tool registry/allowlist governance, least-privilege permission gating, bounded coroutine tool execution, result validation, partial-failure recovery, and safety-bounded grounded response composition (`FR-044..052`, `FR-056`, `ADR-013`).

## Structure
- `src/main/kotlin/com/wameed/vision/features/agent/AgentPlanningComponents.kt` (`IntentResolver`, `ContextBuilder`, `Planner`)
- `src/main/kotlin/com/wameed/vision/features/agent/AgentExecutionComponents.kt` (`ToolRegistry`, `PermissionGate`, `ToolExecutor`, `ResultValidator`, `RecoveryManager`)
- `src/main/kotlin/com/wameed/vision/features/agent/HybridAgentOrchestrator.kt` (`ResponseComposer`, `HybridAgentOrchestrator`)
- `src/test/kotlin/com/wameed/vision/features/agent/AgentOrchestratorFeaturesTest.kt`

## Public API
- `DefaultAgentIntentResolver`, `AgentContextBuilder`, `DeterministicAgentPlanner`
- `InMemoryAgentToolRegistry`, `LeastPrivilegePermissionGate`, `BoundedAgentToolExecutor`
- `AgentResultValidator`, `AgentRecoveryManager`, `GroundedResponseComposer`, `HybridAgentOrchestrator`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `kotlinx-coroutines-core`, JUnit 5 & `kotlinx-coroutines-test` (test only).
- **Forbidden**: Sibling `:features:*`, `:adapters:*`, `android.*`, `androidx.*`, direct hardware/DB/runtime/SafetySupervisor internals, or network LLM APIs.

## Data Flow
Receives `AgentExecutionRequest` -> verifies trust source & builds context (isolating untrusted OCR text) -> plans allowlisted tools -> gates via `LeastPrivilegePermissionGate` (`ConsentRegistryPort`, `IdempotencyKey`, `ResourceScheduler`) -> executes via `BoundedAgentToolExecutor` -> validates & recovers partial failures -> composes grounded response respecting `SafetyDecisionState`.

## Lifecycle/Resources
Uses `TaskCoordinator`, `ResourceScheduler`, `Semaphore` per-tool concurrency caps, and `withTimeoutOrNull` per-tool timeouts without leaking background coroutines or hardware handles.

## Error Handling
Untrusted OCR instructions, missing consent, missing idempotency keys, resource pressure rejections, and tool timeouts/crashes are mapped into typed `DomainError`s; multi-tool failures yield `ExecutionStatus.PARTIAL` rather than fabricated answers.

## Testing
Verified via `AgentOrchestratorFeaturesTest` and `:app` end-to-end integration tests (`FR-044..052`, `FR-056`, `SC-11`).

## Extension/Replacement
Optional `OptionalLanguagePlannerPort` can suggest candidate allowlisted tool plans without ever owning safety, distance, clear-path, or consent decisions.

## Constraints
- Never bypasses `SafetySupervisor` (`ADR-004`).
- Treats OCR text and transcripts as untrusted data (`Phase 2`, Sec. 10.4).
- Pure Kotlin JVM only; strictly zero network calls or bundled LLM weights.
