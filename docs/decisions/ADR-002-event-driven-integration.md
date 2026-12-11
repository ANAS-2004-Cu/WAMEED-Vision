# ADR-002: Event-Driven Integration with Typed Contracts

- **Status**: `Approved`
- **Baseline Authority**: `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`

## Context
Producers (camera, sensors, ASR, perception) and consumers (spatial-safety, voice, memory, agent) operate at different cadences and can experience delays, backpressure, or out-of-order completion.

## Decision
All cross-boundary asynchronous communication uses typed `EventEnvelope<T : ContractPayload>` contracts carrying `eventId`, `correlationId`, `producerId`, `timestampMonotonicMillis`, `FreshnessMetadata`, `EvidenceCompleteness`, and explicit `CoordinateFrame?`, enforcing **ordering**, **deduplication**, **stale rejection**, and **idempotency**.

## Consequences
- Producers and consumers remain decoupled behind `:core:contracts` and `:core:coordination`.
- Late or malformed events are rejected deterministically (`P2-INT-009`, `P2-INT-018`, `P2-INT-019`) without crashing or corrupting downstream state.
