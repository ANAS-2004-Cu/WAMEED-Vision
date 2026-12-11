# ADR-003: Unified Context & Coordination + Task Coordinator / Resource Scheduler

- **Status**: `Approved`
- **Baseline Authority**: `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`

## Context
Concurrent camera perception, spatial hazard checks, voice dialogue, memory retrieval, and agent tool plans compete for CPU, RAM, thermal headroom, and buffer leases.

## Decision
Centralize cross-feature coordination behind `:core:coordination` abstractions: `EventRouter`, `ContextStore`, `TaskCoordinator`, `ResourceScheduler`, and `FreshnessManager`.

## Consequences
- Enables priority preemption (`SAFETY_CRITICAL > INTERACTIVE > BACKGROUND`), bounded resource leases, and consistent freshness evaluation (`FR-047`, `FR-049`–`FR-051`, `FR-063`, `FR-066`).
- Prevents individual features from spawning ad-hoc threads or leaking shared state.
