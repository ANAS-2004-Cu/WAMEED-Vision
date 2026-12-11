# ADR-011: Typed Buffer/Tensor Lifecycle and Lease Safety

- **Status**: `Approved`
- **Baseline Authority**: `Phase 2 Detailed Design v1.3`

## Context
Sharing camera frames, audio PCM buffers, and ML tensors across Kotlin coordination and native C++/JNI runtimes risks use-after-free crashes or buffer leaks on cancellation/timeout.

## Decision
Govern all pooled/zero-copy buffers using a typed state lifecycle (`ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED`) paired with explicit `CANCEL_REQUESTED` vs `CANCELLED_CONFIRMED` native cancellation semantics (`docs/contracts/README.md`).

## Consequences
- Native workers hold explicit leases (`P2-INT-024`) and buffers cannot be reclaimed early on caller timeout.
- Bounded pools enforce strict upper memory bounds aligned with `ADR-012`.
