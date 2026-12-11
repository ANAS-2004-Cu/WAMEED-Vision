package com.wameed.vision.core.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class SafetyDecisionStateTest {
    @Test
    fun `safety decision state does not expose isSafe boolean collapse`() {
        val stateClasses = listOf(
            SafetyDecisionState::class.java,
            SafetyDecisionState.Clear::class.java,
            SafetyDecisionState.Caution::class.java,
            SafetyDecisionState.HazardDetected::class.java,
            SafetyDecisionState.Indeterminate::class.java,
        )

        val forbiddenNames = setOf("isSafe", "getIsSafe", "safe")
        for (clazz in stateClasses) {
            val methodNames = clazz.declaredMethods.map { it.name }.toSet()
            val fieldNames = clazz.declaredFields.map { it.name }.toSet()
            for (forbidden in forbiddenNames) {
                assertFalse(forbidden in methodNames, "${clazz.simpleName} must not declare $forbidden()")
                assertFalse(forbidden in fieldNames, "${clazz.simpleName} must not declare field $forbidden")
            }
        }
    }

    @Test
    fun `indeterminate state preserves explicit blocker and confidence basis`() {
        val state = SafetyDecisionState.Indeterminate(
            confidenceBasis = ConfidenceBasis.NO_EVIDENCE,
            blockerCode = "CAMERA_UNAVAILABLE",
        )
        assertEquals(ConfidenceBasis.NO_EVIDENCE, state.confidenceBasis)
        assertEquals("CAMERA_UNAVAILABLE", state.blockerCode)
    }
}
