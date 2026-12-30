package com.wameed.vision

/** Executes the spoken intents that have a real backing capability, so a voice command is never a no-op. */
internal fun LivePipelineRuntimeBridge.performVoiceIntent(
    intentName: String,
    boxes: List<com.wameed.vision.presentation.DetectedBoxUiModel>,
    transcript: String = "",
    onText: (String) -> Unit,
) {
    when (intentName) {
        "READ_TEXT_OCR" -> triggerOnDemandOcr(onText)
        "DESCRIBE_ENVIRONMENT", "CHECK_OBSTACLES_AHEAD" -> describeScene(boxes, onText)
        "FIND_PERSONAL_OBJECT" -> find(transcript, boxes, onText)
        "STOP_SPEAKING" -> Unit
        else -> describeScene(boxes, onText)
    }
}

/** Looks for the thing named in the sentence among what the camera sees right now. */
private fun LivePipelineRuntimeBridge.find(
    transcript: String,
    boxes: List<com.wameed.vision.presentation.DetectedBoxUiModel>,
    onText: (String) -> Unit,
) {
    val wanted = LiveDistanceAndSpeechFormatter.mentionedLabel(transcript)
    val found = boxes.filter { it.label.lowercase() == wanted }
    when {
        wanted == null -> describeScene(boxes, onText)
        found.isEmpty() -> {
            announcer.say("مش شايف اللي بتدور عليه قدامي دلوقتي", "I cannot see it from here")
            onText("مش شايف اللي بتدور عليه قدامي دلوقتي")
        }
        else -> describeScene(found, onText)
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
