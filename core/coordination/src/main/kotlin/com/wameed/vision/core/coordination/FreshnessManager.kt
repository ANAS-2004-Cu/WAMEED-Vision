package com.wameed.vision.core.coordination

import com.wameed.vision.core.contracts.EvidenceValidity
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.Freshness

/**
 * Evaluates freshness and decomposes composite validity against monotonic clock bounds.
 */
interface FreshnessManager {
    fun evaluate(
        validity: EvidenceValidity,
        nowMonotonicMillis: Long,
    ): EvidenceValidity

    fun decomposeLegacy(
        legacyStatus: String,
        captureTimeMonotonicMs: Long?,
        validUntilMonotonicMs: Long?,
        nowMonotonicMillis: Long,
        missingOrUncertainReasons: List<String> = emptyList(),
    ): EvidenceValidity

    fun isFresh(
        validity: EvidenceValidity,
        nowMonotonicMillis: Long,
    ): Boolean
}

/**
 * Default deterministic [FreshnessManager] delegating to [EvidenceValidityNormalizer].
 */
class DefaultFreshnessManager : FreshnessManager {
    override fun evaluate(
        validity: EvidenceValidity,
        nowMonotonicMillis: Long,
    ): EvidenceValidity = EvidenceValidityNormalizer.reevaluate(validity, nowMonotonicMillis)

    override fun decomposeLegacy(
        legacyStatus: String,
        captureTimeMonotonicMs: Long?,
        validUntilMonotonicMs: Long?,
        nowMonotonicMillis: Long,
        missingOrUncertainReasons: List<String>,
    ): EvidenceValidity = EvidenceValidityNormalizer.decompose(
        legacyStatus = legacyStatus,
        captureTimeMonotonicMs = captureTimeMonotonicMs,
        validUntilMonotonicMs = validUntilMonotonicMs,
        monotonicNowMs = nowMonotonicMillis,
        missingOrUncertainReasons = missingOrUncertainReasons,
    )

    override fun isFresh(
        validity: EvidenceValidity,
        nowMonotonicMillis: Long,
    ): Boolean = evaluate(validity, nowMonotonicMillis).freshness == Freshness.FRESH
}
