package com.wameed.vision.core.contracts

/**
 * Declares how complete the underlying sensor or multi-modal evidence is for downstream consumers.
 */
enum class EvidenceCompleteness {
    COMPLETE,
    PARTIAL,
    INSUFFICIENT,
    ABSENT,
}
