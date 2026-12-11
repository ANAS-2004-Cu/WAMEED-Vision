package com.wameed.vision.core.contracts

/**
 * Explicit monotonic ownership lifecycle for bounded zero-copy or pooled buffers
 * (`Phase 2 Detailed Technical Design v1.3`, Sec. 7 & Appendix C.3, `ADR-011`).
 *
 * Canonical progression: `ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED`.
 */
enum class BufferLeaseState {
    /** Buffer slot reserved in the bounded pool; writer is populating it and it is not yet readable. */
    ALLOCATED,

    /** Writer finished populating immutable data; ready for consumers to acquire read-only leases. */
    PUBLISHED,

    /** One or more consumers (or native workers) currently hold active reference-counted leases. */
    LEASED,

    /** TTL elapsed or superseded/session-closed; new leases are blocked while active leases drain. */
    EXPIRED,

    /** Terminal state reached only after active consumer leases AND attached native work reach zero. */
    RELEASED,
}
