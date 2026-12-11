# ADR-012: Memory Measurement Methodology & 1GB Hard Ceiling

- **Status**: `Approved (method; device results pending)`
- **Baseline Authority**: `Phase 3 Feasibility v1.2`

## Context
On Android devices such as the reference `Galaxy A23`, aggregate memory figures hide native C++ runtime allocations, GPU/graphics buffers, and Dalvik/ART heap spikes.

## Decision
Measure and track **PSS**, **RSS**, **Native Heap**, and **Graphics Memory** separately under sustained workloads against an **800 MB steady-state target + 200 MB operational margin** and a **1 GB (1024 MB) hard RAM ceiling**.

## Consequences
- Runtime/model combinations exceeding the 1 GB hard ceiling or failing thermal/memory pressure tests (`AT-08`, `P2-INT-014`) cannot pass Device Validation (`docs/model-registry/README.md`).
- Actual device measurements remain pending until `WP-04` and model benchmarking (`P3-OD-01`, `P3-OD-09`).
