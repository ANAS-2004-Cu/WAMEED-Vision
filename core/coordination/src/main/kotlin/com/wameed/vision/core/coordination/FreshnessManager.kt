package com.wameed.vision.core.coordination

import com.wameed.vision.core.contracts.Freshness
import com.wameed.vision.core.contracts.FreshnessMetadata

/**
 * Evaluates freshness of timestamped envelopes and artifacts against monotonic clock bounds.
 */
interface FreshnessManager {
    fun evaluate(
        metadata: FreshnessMetadata,
        nowMonotonicMillis: Long,
    ): Freshness
}
