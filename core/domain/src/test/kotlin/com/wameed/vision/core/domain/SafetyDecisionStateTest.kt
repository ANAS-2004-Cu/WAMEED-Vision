package com.wameed.vision.core.domain

import com.wameed.vision.core.common.DepthEstimate as CommonDepthEstimate
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SafetyDecisionStateTest {
    @Test
    fun `safety decision state and record do not expose isSafe boolean collapse`() {
        val stateClasses = listOf(
            SafetyDecisionState::class.java,
            SafetyDecisionRecord::class.java,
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
    fun `NO_HAZARD_OBSERVED_IN_VALID_REGION rejects UNKNOWN STALE CONFLICT INVALID and PARTIAL validity`() {
        val ref = EvidenceReference(EventId("evt-1"), "spatial-fusion", 1_000L)
        val nonFreshStates = listOf(Freshness.UNKNOWN, Freshness.STALE, Freshness.CONFLICT, Freshness.INVALID)

        for (badFreshness in nonFreshStates) {
            assertThrows(IllegalArgumentException::class.java) {
                SafetyDecisionRecord(
                    decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
                    evidenceRefs = listOf(ref),
                    reasonCodes = emptyList(),
                    validity = EvidenceValidity(
                        freshness = badFreshness,
                        completeness = EvidenceCompleteness.COMPLETE,
                        captureTimeMonotonicMs = 1_000L,
                        validUntilMonotonicMs = 1_500L,
                    ),
                    validUntilMonotonicMs = 1_500L,
                )
            }
        }

        // PARTIAL completeness cannot confirm NO_HAZARD_OBSERVED_IN_VALID_REGION
        assertThrows(IllegalArgumentException::class.java) {
            SafetyDecisionRecord(
                decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
                evidenceRefs = listOf(ref),
                reasonCodes = listOf("DEPTH_MISSING"),
                validity = EvidenceValidity(
                    freshness = Freshness.FRESH,
                    completeness = EvidenceCompleteness.PARTIAL,
                    captureTimeMonotonicMs = 1_000L,
                    validUntilMonotonicMs = 1_500L,
                ),
                validUntilMonotonicMs = 1_500L,
            )
        }

        // Valid FRESH + COMPLETE record constructs cleanly and degrades to INSUFFICIENT_EVIDENCE after expiry
        val validRecord = SafetyDecisionRecord(
            decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
            evidenceRefs = listOf(ref),
            reasonCodes = listOf("CLEAR_CORRIDOR"),
            validity = EvidenceValidity(
                freshness = Freshness.FRESH,
                completeness = EvidenceCompleteness.COMPLETE,
                captureTimeMonotonicMs = 1_000L,
                validUntilMonotonicMs = 1_500L,
            ),
            validUntilMonotonicMs = 1_500L,
        )
        assertEquals(
            SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
            validRecord.evaluateAt(1_200L).decisionState,
        )

        val expired = validRecord.evaluateAt(1_500L)
        assertEquals(SafetyDecisionState.INSUFFICIENT_EVIDENCE, expired.decisionState)
        assertEquals(Freshness.STALE, expired.validity.freshness)
    }

    @Test
    fun `depth estimate relative type cannot expose metric meters`() {
        val relative = CommonDepthEstimate.Relative(relativeScore = 0.42)
        assertEquals(DepthEstimateType.RELATIVE_DEPTH, relative.estimateType)
        assertNull(relative.metricMetersOrNull())

        val relativeClass = CommonDepthEstimate.Relative::class.java
        assertFalse("distanceMeters" in relativeClass.declaredFields.map { it.name })
        assertFalse("getDistanceMeters" in relativeClass.declaredMethods.map { it.name })

        val metric = CommonDepthEstimate.Metric(distanceMeters = 2.4, uncertaintyMeters = 0.25)
        assertEquals(DepthEstimateType.METRIC_DEPTH, metric.estimateType)
        assertEquals(2.4, metric.metricMetersOrNull())

        assertEquals(6, WalkableAreaState.entries.size)
    }
}
