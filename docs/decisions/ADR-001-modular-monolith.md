# ADR-001: Modular Monolith

- **Status**: `Approved`
- **Baseline Authority**: `Phase 1 Architecture v1.2`

## Context
WAMEED-Vision requires strict separation between pure domain logic, typed contracts, coordination, feature orchestration, platform adapters, and UI on a resource-constrained Android device (`Galaxy A23`, 1GB hard RAM ceiling).

## Decision
Implement WAMEED-Vision as a **Modular Monolith**: a single local Android application with compile-time module/package boundaries and automated dependency guardrails, with **no in-app microservices**, IPC service splits, or network-style serialization overhead.

## Consequences
- Preserves low-latency, bounded zero-copy data handoff inside one process while enforcing strict compile-time dependency rules (`:core:*`, `:features:*`, `:adapters:*`, `:presentation`, `:app`).
- Any cross-boundary violation is caught deterministically by build-time Gradle wiring and `ArchitectureGuardrailTest` (`P2-INT-023`).
