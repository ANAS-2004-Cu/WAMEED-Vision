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
            val visible = boxes.take(MAX_DESCRIBED_OBJECTS)
            visible.joinToString("، ") {
                "${LiveDistanceAndSpeechFormatter.arabicObjectLabel(it.label)} ${it.directionLabel}"
            } to visible.joinToString(", ") { it.label }
        }
    }
    announcer.say(arabic, english)
    onText(arabic)
}

private const val MAX_DESCRIBED_OBJECTS = 3
