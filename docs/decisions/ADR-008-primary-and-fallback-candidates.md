# ADR-008: Primary + Fallback 1 + Fallback 2 per Service with Targeted Research

- **Status**: `Approved (policy; candidates pending)`
- **Baseline Authority**: `Phase 3 Feasibility v1.2`

## Context
Single-model or single-runtime commitments carry high risk of conversion failures, unsupported operators, excessive RAM/latency on Galaxy A23, or commercial licensing blocks (`P3-OD-11`).

## Decision
Maintain a **Primary + Fallback 1 + Fallback 2** candidate track for every ML/AI service, backed by targeted empirical benchmarking (`docs/model-registry/README.md`) before promoting any candidate.

## Consequences
- Specific model/runtime selections remain open under `P3-OD-01` through `P3-OD-05` until device-validated.
- Runtime fallback paths (`P2-INT-007`) are planned into `:adapters:ai-runtime` and `:core:coordination`.
