# ADR-005: Replaceable Model, Runtime, Service, and Platform Adapters

- **Status**: `Approved`
- **Baseline Authority**: `Phase 1 Architecture v1.2`, `Phase 3 Feasibility v1.2`

## Context
Model choices (`P3-OD-01`–`P3-OD-05`), ML runtimes (`LiteRT`, `ONNX Runtime`, `sherpa-onnx`), vector stores (`P3-OD-06`), and Android hardware capabilities evolve independently across device tiers.

## Decision
All ML models, inference runtimes, persistence engines, and Android platform APIs sit behind explicit port interfaces in `:core:contracts` / `:core:coordination` and live exclusively in `:adapters:*` modules.

## Consequences
- Swapping a model, runtime, or storage backend requires zero changes to `:core:domain` or `:features:*`.
- Replacement compatibility is verified via contract and replacement gates (`ADR-010`).
