package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.domain.SafetyDecisionState

/**
 * Bounded coordination state snapshot store decoupling producers from consumers.
 */
interface ContextStore {
    fun recordSafetyState(
        state: SafetyDecisionState,
        recordedAtMonotonicMillis: Long,
    ): AppResult<Unit>

    fun currentSafetyState(): SafetyDecisionState
}
