# Architecture Decision Record (ADR) Index — WAMEED-Vision

| ID | Decision Title | Status | File |
|----|----------------|--------|------|
| `ADR-001` | Modular Monolith (single local app with module boundaries; no in-app microservices) | `Approved` | [`ADR-001-modular-monolith.md`](ADR-001-modular-monolith.md) |
| `ADR-002` | Event-driven integration with typed contracts, ordering, deduplication, stale rejection, idempotency | `Approved` | [`ADR-002-event-driven-integration.md`](ADR-002-event-driven-integration.md) |
| `ADR-003` | Unified Context & Coordination + Task Coordinator / Resource Scheduler | `Approved` | [`ADR-003-context-coordination-and-scheduling.md`](ADR-003-context-coordination-and-scheduling.md) |
| `ADR-004` | Strict separation of Perception, Spatial Reasoning, Safety Supervisor, and Speech Policy; Safety independent of Agent/LLM | `Approved` | [`ADR-004-safety-separation-from-agent.md`](ADR-004-safety-separation-from-agent.md) |
| `ADR-005` | Replaceable Model, Runtime, Service, and Platform Adapters | `Approved` | [`ADR-005-replaceable-adapters.md`](ADR-005-replaceable-adapters.md) |
| `ADR-006` | CPU-first baseline; GPU/NPU optional after device benchmarking | `Approved` | [`ADR-006-cpu-first-baseline.md`](ADR-006-cpu-first-baseline.md) |
| `ADR-007` | Offline core / Local-first data ownership | `Approved` | [`ADR-007-offline-core-local-first.md`](ADR-007-offline-core-local-first.md) |
| `ADR-008` | Primary + Fallback 1 + Fallback 2 per service with targeted research | `Approved (policy; candidates pending)` | [`ADR-008-primary-and-fallback-candidates.md`](ADR-008-primary-and-fallback-candidates.md) |
| `ADR-009` | Bounded latest-frame processing for live queue + independent snapshot leases | `Approved` | [`ADR-009-bounded-latest-frame-and-snapshots.md`](ADR-009-bounded-latest-frame-and-snapshots.md) |
| `ADR-010` | Contract / Quality / Integration / Device / Replacement gates | `Approved` | [`ADR-010-multi-tier-verification-gates.md`](ADR-010-multi-tier-verification-gates.md) |
| `ADR-011` | Typed buffer/tensor lifecycle (`ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED`) and lease safety | `Approved` | [`ADR-011-buffer-tensor-lease-lifecycle.md`](ADR-011-buffer-tensor-lease-lifecycle.md) |
| `ADR-012` | Memory measurement methodology (separate PSS/RSS/Native/Graphics; 800MB target + 200MB margin / 1GB hard ceiling) | `Approved (method; device results pending)` | [`ADR-012-memory-measurement-methodology.md`](ADR-012-memory-measurement-methodology.md) |
| `ADR-013` | Least-privilege Agent tool authority; no direct DB/runtime/camera/Safety access | `Approved` | [`ADR-013-least-privilege-agent-authority.md`](ADR-013-least-privilege-agent-authority.md) |
| `ADR-014` | Privacy isolation, explicit revocable consent, closed-set matching, and coordinated multi-store deletion (`DELETION_INCOMPLETE` on partial failure) for People Memory | `Approved` | [`ADR-014-people-memory-privacy-and-deletion.md`](ADR-014-people-memory-privacy-and-deletion.md) |
| `ADR-015` | Verified WP-01 Toolchain Lock & Initial 6-Module Gradle Foundation | `Approved` | [`ADR-015-wp01-toolchain-and-initial-module-layout.md`](ADR-015-wp01-toolchain-and-initial-module-layout.md) |
| `ADR-016` | Final 16-Module Gradle Architecture Layout | `Approved` | [`ADR-016-final-16-module-gradle-layout.md`](ADR-016-final-16-module-gradle-layout.md) |
| `ADR-017` | Build-Time SHA-256 Model Provisioning, Real On-Device Runtimes, and 3-Screen OLED Dark UI | `Approved` | [`ADR-017-build-time-model-bundling-and-oled-dark-ui.md`](ADR-017-build-time-model-bundling-and-oled-dark-ui.md) |
