# ADR-013: Least-Privilege Agent Tool Authority

- **Status**: `Approved`
- **Baseline Authority**: `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`

## Context
Agent planning and tool invocation (`FR-045`–`FR-049`, `FR-052`) orchestrate user requests across perception, memory, navigation, and speech, creating risk of over-privileged access or safety bypass.

## Decision
Grant the Agent strictly **least-privilege tool authority** via bounded application/coordination ports, with **zero direct access** to persistence databases, ML runtimes, camera hardware, or Safety Supervisor internals.

## Consequences
- Safety decisions remain strictly independent of Agent/LLM authority (`ADR-004`).
- Tool failures are isolated via `AppResult`/`DomainError` (`FR-052`) without crashing the app or compromising raw data isolation.
