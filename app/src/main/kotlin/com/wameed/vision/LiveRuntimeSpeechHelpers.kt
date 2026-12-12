package com.wameed.vision

import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState

internal fun deliverBridgeDirective(
    deps: RuntimeBridgeDeps,
    directive: SpeechDirective,
    faceLabel: String?,
    onFaceSpoken: (spokenAtMs: Long, spokenLabel: String) -> Unit,
) {
    val outcome = deps.playbackCoordinator.speakIfEligible(directive)
    if (faceLabel != null && outcome.spoken && outcome.failureError == null) {
        onFaceSpoken(deps.clock.monotonicMillis(), faceLabel)
    }
}

internal fun resolveLocalizedSafetyText(
    deps: RuntimeBridgeDeps,
    spatial: SpatialFrameAssessment?,
    directive: SpeechDirective,
): String {
    val candidates = spatial?.hazardCandidates.orEmpty()
    val topCandidate = candidates.firstOrNull { candidate ->
        directive.deduplicationKey.contains(candidate.candidateId)
    } ?: candidates.firstOrNull()
    val objectBoxes = deps.accessibilityStateHolder.uiState.value.detectedBoxes.filterNot { it.isFaceBox }
    val candidateIndex = topCandidate?.let(candidates::indexOf) ?: -1
    val matchingLabel = objectBoxes.getOrNull(candidateIndex)?.label.orEmpty()
    return if (topCandidate != null &&
        deps.ttsEngine.availabilityState.value == TtsAvailabilityState.READY_VERIFIED_OFFLINE
    ) {
        LiveDistanceAndSpeechFormatter.buildArabicSafetyAlert(topCandidate, matchingLabel)
    } else {
        directive.textPayload
    }
}
