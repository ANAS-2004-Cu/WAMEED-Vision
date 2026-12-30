package com.wameed.vision

import com.wameed.vision.adapters.airuntime.CocoLabelsCatalog
import com.wameed.vision.adapters.airuntime.MlKitOfflineFaceDetectorAdapter
import com.wameed.vision.adapters.airuntime.OfflineFaceObservation
import com.wameed.vision.adapters.airuntime.roundConfidencePercent
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.memory.PeopleMemoryPort
import com.wameed.vision.core.contracts.memory.PersonRecognitionRequest
import com.wameed.vision.core.contracts.memory.RegisterPersonRequest
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.DetectionFrameRequest
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.spatial.SpatialHazardCandidate
import com.wameed.vision.features.perception.DetectionOutputDecoder
import com.wameed.vision.presentation.DetectedBoxUiModel
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Decodes `det_<i>_coco_id` scores emitted by LiteRT into human-readable COCO labels.
 */
class CocoAwareDetectionOutputDecoder : DetectionOutputDecoder {
    override fun decode(
        request: DetectionFrameRequest,
        output: RuntimeInferenceOutput,
    ): List<DetectedObjectObservation> {
        val count = (output.scores["detection_count"] ?: 0.0).toInt().coerceAtLeast(0)
        if (count == 0) return emptyList()
        return (0 until count).map { idx ->
            val categoryOrdinal = (output.scores["det_${idx}_category"] ?: 0.0).toInt()
                .coerceIn(0, HazardCategoryHint.entries.lastIndex)
            val category = HazardCategoryHint.entries[categoryOrdinal]
            val cocoId = output.scores["det_${idx}_coco_id"]?.toInt()
            val label = if (cocoId != null) {
                CocoLabelsCatalog.resolveLabel(cocoId)
            } else {
                category.name.lowercase()
            }
            val confidence = (output.scores["det_${idx}_confidence"] ?: DEFAULT_CONFIDENCE).coerceIn(0.0, 1.0)
            val left = (output.scores["det_${idx}_left"] ?: DEFAULT_LEFT).toFloat().coerceIn(0f, 1f)
            val top = (output.scores["det_${idx}_top"] ?: DEFAULT_TOP).toFloat().coerceIn(0f, 1f)
            val right = (output.scores["det_${idx}_right"] ?: DEFAULT_RIGHT).toFloat().coerceIn(left, 1f)
            val bottom = (output.scores["det_${idx}_bottom"] ?: DEFAULT_BOTTOM).toFloat().coerceIn(top, 1f)
            DetectedObjectObservation(
                observationId = "obs-${request.sourceSequence}-$idx",
                label = label,
                categoryHint = category,
                confidence = com.wameed.vision.core.contracts.DomainConfidence(
                    evidenceType = com.wameed.vision.core.contracts.ConfidenceEvidenceType.OBJECT_DETECTION,
                    score = confidence,
                    calibrated = !output.isDegradedFallback,
                    basisNote = output.executedEngine.name,
                ),
                boundingBox = NormalizedBoundingBox(left, top, right, bottom),
                captureTimeMonotonicMs = request.captureTimeMonotonicMs,
                sourceSequence = request.sourceSequence,
            )
        }
    }

    companion object {
        private const val DEFAULT_CONFIDENCE = 0.5
        private const val DEFAULT_LEFT = 0.35
        private const val DEFAULT_TOP = 0.35
        private const val DEFAULT_RIGHT = 0.65
        private const val DEFAULT_BOTTOM = 0.75
    }
}

/**
 * Formats qualitative proximity, relative direction, and approximate non-metric depth estimates
 * strictly tagged as `تقديري` (`DepthEstimateType.RELATIVE_DEPTH`, `Phase 2`, Sec. 8.3).
 */
internal object LiveDistanceAndSpeechFormatter {

    fun estimateRelativeDistanceArabic(band: ProximityBand, heightRatio: Float): String {
        val h = heightRatio.coerceIn(MIN_HEIGHT, 1.0f)
        return when (band) {
            ProximityBand.IMMEDIATE_CONTACT_RISK -> {
                val est = IMMEDIATE_MIN_M + ((1.0f - h.coerceIn(IMMEDIATE_H, 1.0f)) * IMMEDIATE_SPAN_SCALE)
                String.format(Locale.US, "~%.1fم (تقديري)", est.coerceIn(IMMEDIATE_MIN_M, IMMEDIATE_MAX_M))
            }
            ProximityBand.NEAR -> {
                val est = NEAR_MIN_M + ((IMMEDIATE_H - h.coerceIn(NEAR_H, IMMEDIATE_H)) * NEAR_SPAN_SCALE)
                String.format(Locale.US, "~%.1fم (تقديري)", est.coerceIn(NEAR_MIN_M, NEAR_MAX_M))
            }
            ProximityBand.MID_RANGE -> {
                val est = MID_MIN_M + ((NEAR_H - h.coerceIn(MID_H, NEAR_H)) * MID_SPAN_SCALE)
                String.format(Locale.US, "~%.1fم (تقديري)", est.coerceIn(MID_MIN_M, MID_MAX_M))
            }
            ProximityBand.FAR -> "> 4.0م (تقديري)"
            ProximityBand.UNKNOWN_PROXIMITY -> "مسافة غير محددة"
        }
    }

    fun arabicDirection(dir: RelativeDirection): String = when (dir) {
        RelativeDirection.CENTER_AHEAD -> "قدامك"
        RelativeDirection.SLIGHT_LEFT -> "ناحية الشمال شوية"
        RelativeDirection.LEFT -> "على الشمال"
        RelativeDirection.SLIGHT_RIGHT -> "ناحية اليمين شوية"
        RelativeDirection.RIGHT -> "على اليمين"
        RelativeDirection.OVERHEAD -> "فوق"
        RelativeDirection.GROUND_LEVEL -> "على الأرض"
        RelativeDirection.UNKNOWN_DIRECTION -> "غير محدد"
    }

    private val arabicLabels = mapOf(
        "person" to "شخص", "chair" to "كرسي", "couch" to "كنبة", "bed" to "سرير",
        "dining table" to "ترابيزة", "door" to "باب", "bottle" to "زجاجة", "cup" to "كوباية",
        "laptop" to "لابتوب", "cell phone" to "موبايل", "tv" to "شاشة", "car" to "عربية",
        "bus" to "أتوبيس", "truck" to "عربية نقل", "motorcycle" to "موتوسيكل", "bicycle" to "عجلة",
        "bench" to "دكة", "potted plant" to "زرعة", "dog" to "كلب", "cat" to "قطة",
        "backpack" to "شنطة", "suitcase" to "شنطة سفر", "handbag" to "شنطة إيد",
        "refrigerator" to "تلاجة", "toilet" to "تواليت", "sink" to "حوض",
        "fire hydrant" to "حنفية حريق", "stop sign" to "يافطة", "traffic light" to "إشارة مرور",
    )

    /** An unnamed or unmapped detection is still worth a warning, so it is spoken as a plain obstacle. */
    fun arabicObjectLabel(rawLabel: String): String = arabicLabels[rawLabel.lowercase()] ?: "حاجة"

    // Spoken alerts deliberately carry no distance figure: box height cannot measure metres.
    fun buildArabicSafetyAlert(candidate: SpatialHazardCandidate, rawLabel: String): String {
        val proxWord = when (candidate.proximityBand) {
            ProximityBand.IMMEDIATE_CONTACT_RISK -> "قريب جداً"
            ProximityBand.NEAR -> "قريب"
            else -> ""
        }
        val sentence = listOf(arabicObjectLabel(rawLabel), arabicDirection(candidate.direction), proxWord)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val height = candidate.boundingBox?.let { arabicHeight(it.top, it.bottom) }.orEmpty()
        return if (height.isEmpty()) sentence else "$sentence، $height"
    }

    /** The label of the object whose Arabic name appears in a sentence, with or without "ال". */
    fun mentionedLabel(sentence: String): String? {
        val words = sentence.split(' ').map { it.removePrefix("ال") }
        return arabicLabels.entries.firstOrNull { (_, name) -> name in words }?.key
    }

    /** What to add when the gap is closing; empty when it is not. */
    fun arabicClosing(rawLabel: String, closing: Closing): String = when (closing) {
        Closing.NO -> ""
        Closing.YOU_GO -> "إنت بتقرب"
        Closing.IT_COMES -> if (rawLabel.lowercase() in FEMININE) "بتقرب منك" else "بيقرب منك"
    }

    private val FEMININE = setOf("car", "truck", "bicycle")

    /**
     * Where the thing sits in the picture, with the phone held upright: entirely in the lower part is low,
     * entirely in the upper part is high, and anything spanning the middle is left unsaid.
     */
    fun arabicHeight(top: Float, bottom: Float): String = when {
        top >= LOW_TOP -> "تحت عند رجلك"
        bottom <= HIGH_BOTTOM -> "فوق عند راسك"
        else -> ""
    }

    fun buildEnglishSafetyAlert(candidate: SpatialHazardCandidate, rawLabel: String): String {
        val name = rawLabel.takeUnless { it.isBlank() || it == "object" } ?: "obstacle"
        val direction = candidate.direction.name.lowercase().replace('_', ' ')
        val close = if (candidate.proximityBand == ProximityBand.IMMEDIATE_CONTACT_RISK) "very close" else "close"
        return "$name $direction $close"
    }

    private const val LOW_TOP = 0.55f
    private const val HIGH_BOTTOM = 0.45f
    private const val MIN_HEIGHT = 0.05f
    private const val IMMEDIATE_H = 0.65f
    private const val NEAR_H = 0.40f
    private const val MID_H = 0.20f
    private const val IMMEDIATE_MIN_M = 0.5f
    private const val IMMEDIATE_MAX_M = 1.0f
    private const val IMMEDIATE_SPAN_SCALE = 1.4f
    private const val NEAR_MIN_M = 1.0f
    private const val NEAR_MAX_M = 2.0f
    private const val NEAR_SPAN_SCALE = 4.0f
    private const val MID_MIN_M = 2.0f
    private const val MID_MAX_M = 4.0f
    private const val MID_SPAN_SCALE = 10.0f
}

/**
 * Coordinates closed-set consented face matching (`ADR-014`, `FR-026..031`, `AT-04`)
 * without exposing raw ML Kit types outside `:adapters:ai-runtime`.
 */
internal class LiveConsentedFaceHelper(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val faceDetector: () -> AppResult<List<OfflineFaceObservation>>,
    private val peopleMemory: PeopleMemoryPort,
    private val consentRegistry: ConsentRegistryPort,
    val identificationEnabled: Boolean = true,
) {
    /*
     * The ML Kit descriptor is landmark geometry, not a face embedding: strangers score almost as high as the
     * registered person. Naming people is disabled for the camera until a real embedding model is integrated.
     */
    constructor(
        clock: Clock,
        idGenerator: IdGenerator,
        faceAdapter: MlKitOfflineFaceDetectorAdapter,
        peopleMemory: PeopleMemoryPort,
        consentRegistry: ConsentRegistryPort,
    ) : this(
        clock = clock,
        idGenerator = idGenerator,
        faceDetector = { faceAdapter.detectFaces() },
        peopleMemory = peopleMemory,
        consentRegistry = consentRegistry,
        identificationEnabled = false,
    )

    private val latestFaceRef = AtomicReference<OfflineFaceObservation?>(null)

    fun hasCandidateFace(): Boolean = latestFaceRef.get() != null

    fun detectAndMatchFaces(sessionId: SessionId): List<DetectedBoxUiModel> {
        val detectedRes = if (identificationEnabled) faceDetector() else null
        if (detectedRes !is AppResult.Success || detectedRes.value.isEmpty()) {
            return emptyList()
        }
        val faces = detectedRes.value
        val largestFace = faces.maxByOrNull { f ->
            (f.rightNormalized - f.leftNormalized) * (f.bottomNormalized - f.topNormalized)
        }
        latestFaceRef.set(largestFace)

        val nowMs = clock.monotonicMillis()
        return faces.map { face ->
            val matchRes = peopleMemory.recognizeClosedSet(
                PersonRecognitionRequest(
                    operationId = idGenerator.nextOperationId(),
                    profileId = DEFAULT_PROFILE_ID,
                    sessionId = sessionId,
                    probeFaceEmbedding = face.descriptor,
                    probeQualityScore = face.qualityScore,
                    capturedAtMonotonicMs = nowMs,
                ),
            )
            val outcome = (matchRes as? AppResult.Success)?.value
            val isRegistered = outcome?.matchState == RetrievalMatchState.UNIQUE_MATCH && outcome.displayName != null
            val displayLabel = if (isRegistered) {
                "${outcome!!.displayName} (مسجل)"
            } else {
                UNREGISTERED_FACE_LABEL
            }
            val dir = faceHorizontalDirection((face.leftNormalized + face.rightNormalized) / 2f)
            val faceHeight = (face.bottomNormalized - face.topNormalized).coerceIn(0f, 1f)
            val band = faceProximity(faceHeight)
            val conf = if (isRegistered) roundConfidencePercent(outcome!!.confidence.score) else DEFAULT_UNKNOWN_CONF
            DetectedBoxUiModel(
                label = displayLabel,
                confidencePercent = conf,
                leftNormalized = face.leftNormalized,
                topNormalized = face.topNormalized,
                rightNormalized = face.rightNormalized,
                bottomNormalized = face.bottomNormalized,
                directionLabel = LiveDistanceAndSpeechFormatter.arabicDirection(dir),
                proximityLabel = band.name,
                isCriticalHazard = false,
                approximateDistanceLabel =
                    LiveDistanceAndSpeechFormatter.estimateRelativeDistanceArabic(band, faceHeight),
                isFaceBox = true,
                isRegisteredFace = isRegistered,
            )
        }
    }

    fun registerLatestFaceWithConsent(displayName: String): AppResult<String> {
        val trimmed = displayName.trim()
        val nowMs = clock.monotonicMillis()
        val face = latestFaceRef.get()
        if (trimmed.isEmpty() || face == null) {
            return AppResult.Failure(
                com.wameed.vision.core.common.DomainError(
                    errorCode = if (trimmed.isEmpty()) "EMPTY_PERSON_NAME" else "NO_FACE_CAPTURED",
                    category = com.wameed.vision.core.common.ErrorCategory.INPUT_ERROR,
                    recoverable = true,
                    retryable = true,
                    recommendedRecovery = com.wameed.vision.core.common.RecoveryMechanism.RETRY,
                    source = "LiveConsentedFaceHelper",
                    occurredAtMonotonicMs = nowMs,
                    diagnosticMessage = "Face registration requires detected face and non-blank name",
                ),
            )
        }
        val personId = "person-${clock.wallClockMillis()}"
        consentRegistry.grantConsent(
            ConsentRecord(
                profileId = DEFAULT_PROFILE_ID,
                subjectId = personId,
                scope = ConsentScope.PEOPLE_RECOGNITION,
                status = ConsentStatus.GRANTED,
                updatedAtWallClockMs = clock.wallClockMillis(),
                updatedAtMonotonicMs = nowMs,
                purposeNote = "Explicit local consented face registration",
            ),
        )
        val outcome = peopleMemory.registerPerson(
            RegisterPersonRequest(
                operationId = idGenerator.nextOperationId(),
                profileId = DEFAULT_PROFILE_ID,
                personId = personId,
                displayName = trimmed,
                faceEmbeddings = listOf(face.descriptor),
                purposeNote = "User-confirmed offline recognition",
            ),
        )
        return if (outcome.executionStatus == ExecutionStatus.COMPLETED && outcome.value != null) {
            AppResult.Success(outcome.value!!.displayName)
        } else {
            AppResult.Failure(
                outcome.error ?: com.wameed.vision.core.common.DomainError(
                    errorCode = "PERSON_REGISTRATION_FAILED",
                    category = com.wameed.vision.core.common.ErrorCategory.DATA_ERROR,
                    recoverable = true,
                    retryable = false,
                    recommendedRecovery = com.wameed.vision.core.common.RecoveryMechanism.REJECT,
                    source = "LiveConsentedFaceHelper",
                    occurredAtMonotonicMs = nowMs,
                    diagnosticMessage = "Failed to register consented person",
                ),
            )
        }
    }

    private fun faceHorizontalDirection(cx: Float): RelativeDirection = when {
        cx < FACE_LEFT_BOUND -> RelativeDirection.LEFT
        cx > FACE_RIGHT_BOUND -> RelativeDirection.RIGHT
        else -> RelativeDirection.CENTER_AHEAD
    }

    private fun faceProximity(faceHeight: Float): ProximityBand = when {
        faceHeight >= FACE_IMMEDIATE_H -> ProximityBand.IMMEDIATE_CONTACT_RISK
        faceHeight >= FACE_NEAR_H -> ProximityBand.NEAR
        faceHeight >= FACE_MID_H -> ProximityBand.MID_RANGE
        else -> ProximityBand.FAR
    }

    companion object {
        const val UNREGISTERED_FACE_LABEL = "شخص غير مسجل"
        private val DEFAULT_PROFILE_ID = UserProfileId("primary-user")
        private const val DEFAULT_UNKNOWN_CONF = 75
        private const val FACE_LEFT_BOUND = 0.35f
        private const val FACE_RIGHT_BOUND = 0.65f
        private const val FACE_IMMEDIATE_H = 0.45f
        private const val FACE_NEAR_H = 0.28f
        private const val FACE_MID_H = 0.14f
    }
}
