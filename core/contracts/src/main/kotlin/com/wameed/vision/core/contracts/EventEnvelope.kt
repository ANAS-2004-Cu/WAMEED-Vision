package com.wameed.vision.core.contracts

/**
 * Canonical envelope carrying typed contract payloads with explicit provenance and freshness metadata.
 */
data class EventEnvelope<out T : ContractPayload>(
    val eventId: String,
    val correlationId: String,
    val producerId: String,
    val timestampMonotonicMillis: Long,
    val freshness: FreshnessMetadata,
    val completeness: EvidenceCompleteness,
    val coordinateFrame: CoordinateFrame?,
    val payload: T,
)
