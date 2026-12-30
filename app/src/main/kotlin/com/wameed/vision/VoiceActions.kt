package com.wameed.vision

/** Executes the spoken intents that have a real backing capability, so a voice command is never a no-op. */
internal fun LivePipelineRuntimeBridge.performVoiceIntent(
    intentName: String,
    boxes: List<com.wameed.vision.presentation.DetectedBoxUiModel>,
    onText: (String) -> Unit,
) {
    when (intentName) {
        "READ_TEXT_OCR" -> triggerOnDemandOcr(onText)
        "DESCRIBE_ENVIRONMENT", "CHECK_OBSTACLES_AHEAD" -> describeScene(boxes, onText)
        "FIND_PERSONAL_OBJECT", "RECOGNIZE_PERSON", "WHERE_AM_I_PLACE" -> {
            announcer.say("الأمر ده لسه مش متاح", "That command is not available yet")
            onText("الأمر ده لسه مش متاح")
        }
        "UNKNOWN_INTENT", "NO_SPEECH" -> announcer.say("مفهمتش، قول تاني", "I did not understand")
    }
}

private fun LivePipelineRuntimeBridge.describeScene(
    boxes: List<com.wameed.vision.presentation.DetectedBoxUiModel>,
    onText: (String) -> Unit,
) {
    val status = health.status()
    val (arabic, english) = when {
        status != AwarenessHealth.OK -> {
            val problem = if (status == AwarenessHealth.STARTING) AwarenessHealth.NO_FRAMES else status
            problem.arabic to problem.english
        }
        boxes.isEmpty() ->
            "مش شايف حاجة أعرفها، بس ده مش معناه إن الطريق فاضي" to
                "I see nothing I recognise, which does not mean the path is clear"
        else -> {
            val visible = mostImportant(boxes)
            visible.joinToString("، ") { box ->
                val name = LiveDistanceAndSpeechFormatter.arabicObjectLabel(box.label)
                val height = LiveDistanceAndSpeechFormatter.arabicHeight(box.topNormalized, box.bottomNormalized)
                listOf("$name ${box.directionLabel}", height).filter { it.isNotEmpty() }.joinToString("، ")
            } to visible.joinToString(", ") { it.label }
        }
    }
    announcer.say(arabic, english)
    onText(arabic)
}

/** The two things that matter most: the nearest (largest in view) and most central ones come first. */
internal fun mostImportant(
    boxes: List<com.wameed.vision.presentation.DetectedBoxUiModel>,
): List<com.wameed.vision.presentation.DetectedBoxUiModel> = boxes.sortedByDescending {
    val height = it.bottomNormalized - it.topNormalized
    val offCentre = kotlin.math.abs((it.leftNormalized + it.rightNormalized) / 2f - CENTRE)
    height - offCentre * OFF_CENTRE_PENALTY
}.take(MAX_DESCRIBED_OBJECTS)

private const val CENTRE = 0.5f
private const val OFF_CENTRE_PENALTY = 0.5f
private const val MAX_DESCRIBED_OBJECTS = 2
