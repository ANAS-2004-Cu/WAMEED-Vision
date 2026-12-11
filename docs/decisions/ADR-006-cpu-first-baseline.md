# ADR-006: CPU-First Baseline; GPU/NPU Optional After Device Benchmarking

- **Status**: `Approved`
- **Baseline Authority**: `Phase 3 Feasibility v1.2`

## Context
Mid-tier and entry-level Android devices (including the reference `Galaxy A23`) exhibit inconsistent GPU/NPU delegate stability, operator coverage, and thermal throttling.

## Decision
Establish **CPU execution as the mandatory baseline** across all on-device ML runtimes (`LiteRT`, `ONNX Runtime`, `sherpa-onnx`). GPU/NPU acceleration is strictly optional and permitted only after validated device benchmarking proves accuracy parity, memory safety, and thermal stability.

## Consequences
- Guarantees deterministic baseline execution on reference devices (`P3-OD-01`, `P3-OD-08`).
- Eliminates early dependency on unverified vendor delegates.
