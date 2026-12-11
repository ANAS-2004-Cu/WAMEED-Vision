# Contracts & Lifecycle Rules — WAMEED-Vision

This document defines binding semantic rules for cross-boundary contracts in `:core:contracts` and coordination protocols in `:core:coordination` (`ADR-002`, `ADR-009`, `ADR-011`, `P2-INT-018`, `P2-INT-019`, `P2-INT-024`).

## 1. `EventEnvelope` Rules (`ADR-002`)

Every asynchronous cross-boundary event MUST be wrapped in `EventEnvelope<T : ContractPayload>` carrying:
- `eventId`: Unique immutable identifier for deduplication and auditability.
- `correlationId`: End-to-end trace identifier linking user request / frame capture to downstream outputs.
- `producerId`: Bounded logical producer identifier.
- `timestampMonotonicMillis`: Monotonic clock capture/emission timestamp (never wall-clock for ordering or TTL).
- `freshness`: Explicit `FreshnessMetadata(capturedAtMonotonicMillis, maxValidAgeMillis, state)`.
- `completeness`: Explicit `EvidenceCompleteness`.
- `coordinateFrame`: Explicit `CoordinateFrame?` whenever spatial coordinates or directions are represented (preventing implicit 2D/3D/body/world frame mixing).
- `payload`: Typed `ContractPayload`.

Consumers MUST enforce **ordering**, **deduplication** (`eventId`), **stale rejection** (`Freshness`), and **idempotency**.

## 2. `Freshness` vs `EvidenceCompleteness` (`P2-INT-018`)

`Freshness` and `EvidenceCompleteness` are **orthogonal axes** and MUST NEVER be collapsed or substituted for one another:

| Axis | Values | Semantics |
|------|--------|-----------|
| **`Freshness`** | `FRESH`, `AGING`, `STALE`, `EXPIRED` | Temporal validity evaluated strictly against monotonic time and `maxValidAgeMillis`. |
| **`EvidenceCompleteness`** | `COMPLETE`, `PARTIAL`, `INSUFFICIENT`, `ABSENT` | Structural/sensor coverage of the observation (e.g., depth missing or occluded). |

**Non-substitution invariants**:
- `EvidenceCompleteness.PARTIAL` MUST NEVER be treated as `Freshness.FRESH` or `Freshness.STALE`, nor substituted for complete evidence on safety confirmations (`FR-056`).
- Composite decision states MUST decompose freshness and completeness explicitly (`ConfidenceBasis`, `SafetyDecisionState.Indeterminate`) rather than hiding degradation behind a single boolean.

## 3. `event.status` vs `result.executionStatus` (`P2-INT-019`)

- **`event.status` (Delivery / Envelope Lifecycle)**: Tracks schema validity, routing status, and envelope acceptance/rejection at the bus or port boundary. Unknown or disallowed status values MUST be rejected explicitly without crashing or treating the event as a successful outcome.
- **`result.executionStatus` (`ExecutionStatus`)**: Tracks execution outcome of a coordinated task or port call (`PENDING`, `RUNNING`, `COMPLETED`, `DEGRADED`, `CANCELLED`, `FAILED`).
  - `DEGRADED` is NOT equivalent to `COMPLETED` and MUST carry degraded/partial evidence disclosures downstream.
  - `CANCELLED` is NOT equivalent to `FAILED` or `COMPLETED` and MUST NOT trigger stale context updates.

## 4. `Buffer / Lease` State Machine (`ADR-009`, `ADR-011`)

Bounded zero-copy frame/tensor/audio buffers follow a strict, monotonic state machine:

```text
ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED
```

(In `:core:contracts` WP-01 marker enum `BufferLeaseState`: `ACQUIRED`, `IN_USE`, `RELEASED`, `EXPIRED`, `REVOKED` represent the consumer-facing lease states mapped onto the runtime pool lifecycle.)

**Lease Safety Invariants**:
1. **Bounded live queue (`ADR-009`)**: Live perception queues retain only bounded latest frames; snapshot leases for on-demand tasks (e.g., OCR, object registration) are leased independently without stalling the live safety loop.
2. **No premature release (`P2-INT-024`)**: A buffer or native session MUST NEVER be released while native inference still holds an active lease.
3. **No post-expiry use**: Consumers MUST NOT read from an `EXPIRED`, `REVOKED`, or `RELEASED` lease.

## 5. Native Cancellation Protocol (`CANCEL_REQUESTED` vs `CANCELLED_CONFIRMED`)

Native runtime adapters (`LiteRT`, `ONNX Runtime`, `sherpa-onnx`) cannot safely reclaim buffers synchronously on caller cancellation:
1. **`CANCEL_REQUESTED`**: Coordinator issues cancellation due to timeout, preemption (`FR-050`), resource pressure (`FR-051`), or consent revocation (`P2-INT-020`). Context updates from this task are fenced off immediately.
2. **`CANCELLED_CONFIRMED`**: Emitted ONLY after the native worker exits or confirms cancellation and releases all active buffer/tensor leases (`P2-INT-024`).
3. **Rule**: Buffer/session reclamation waits for `CANCELLED_CONFIRMED`; meanwhile, any late inference result arriving between `CANCEL_REQUESTED` and `CANCELLED_CONFIRMED` MUST be discarded at the boundary and MUST NOT update `ContextStore` or trigger user-facing speech.
