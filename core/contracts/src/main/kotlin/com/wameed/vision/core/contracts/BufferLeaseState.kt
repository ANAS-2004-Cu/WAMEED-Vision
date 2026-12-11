package com.wameed.vision.core.contracts

/**
 * Explicit ownership lifecycle for bounded zero-copy or pooled buffer leases.
 */
enum class BufferLeaseState {
    ACQUIRED,
    IN_USE,
    RELEASED,
    EXPIRED,
    REVOKED,
}
