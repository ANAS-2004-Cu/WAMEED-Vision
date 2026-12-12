package com.wameed.vision.core.contracts.memory

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.persistence.DeletionReceipt
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag

/**
 * Multi-channel object retrieval cues planned by the Query Planner (`Phase 2`, Sec. 9.3).
 */
enum class RetrievalChannel {
    VISUAL,
    SEMANTIC,
    COLOR,
    OCR,
    ATTRIBUTES,
    LOCATION_CONTEXT,
}

/**
 * Explicit calibrated retrieval match outcome allowing safe abstention on ambiguity (`AT-03`, `AT-04`).
 */
enum class RetrievalMatchState {
    UNIQUE_MATCH,
    MULTIPLE_MATCHES,
    NO_MATCH,
    INSUFFICIENT_EVIDENCE,
}

data class ObjectAttribute(
    val key: String,
    val value: String,
    val confidence: DomainConfidence,
) : ContractPayload {
    init {
        require(key.isNotBlank() && value.isNotBlank()) { "ObjectAttribute key and value must not be blank" }
        require(confidence.evidenceType == ConfidenceEvidenceType.OBJECT_RETRIEVAL) {
            "ObjectAttribute confidence must be OBJECT_RETRIEVAL"
        }
    }
}

data class ObjectImageReference(
    val imageRefId: String,
    val viewAngleTag: String,
    val capturedAtMonotonicMs: Long,
    val encryptedBlobKey: String,
) : ContractPayload

data class ObjectEmbedding(
    val embeddingId: String,
    val modelId: String,
    val vector: FloatArray,
    val viewAngleTag: String,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is ObjectEmbedding &&
                embeddingId == other.embeddingId &&
                modelId == other.modelId &&
                viewAngleTag == other.viewAngleTag &&
                vector.contentEquals(other.vector)
            )

    override fun hashCode(): Int = embeddingId.hashCode() * 31 + vector.contentHashCode()
}

data class ObjectLocationObservation(
    val observationId: String,
    val relativeDirection: RelativeDirection,
    val proximityBand: ProximityBand,
    val placeId: String? = null,
    val observedAtMonotonicMs: Long,
    val observedAtWallClockMs: Long,
    val validity: EvidenceValidity,
) : ContractPayload

data class ObjectAlias(
    val alias: String,
    val language: SpeechLanguageTag,
) : ContractPayload

/**
 * Transient observation distinct from persistent [PersonalObject] identity (`Phase 2`, Sec. 9.2).
 */
data class ObjectObservation(
    val observationId: String,
    val objectId: String? = null,
    val detectedLabel: String,
    val attributes: List<ObjectAttribute> = emptyList(),
    val ocrSnippets: List<String> = emptyList(),
    val embeddingVector: FloatArray? = null,
    val locationObservation: ObjectLocationObservation? = null,
    val observedAtMonotonicMs: Long,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is ObjectObservation &&
                observationId == other.observationId &&
                objectId == other.objectId &&
                detectedLabel == other.detectedLabel
            )

    override fun hashCode(): Int = observationId.hashCode()
}

/**
 * Persistent user-registered personal object entity (`FR-019`, `FR-020`, `FR-023`).
 */
data class PersonalObject(
    val objectId: String,
    val profileId: UserProfileId,
    val primaryLabel: String,
    val categoryLabel: String,
    val aliases: List<ObjectAlias> = emptyList(),
    val attributes: List<ObjectAttribute> = emptyList(),
    val imageReferences: List<ObjectImageReference> = emptyList(),
    val embeddings: List<ObjectEmbedding> = emptyList(),
    val lastSeenObservation: ObjectLocationObservation? = null,
    val createdAtWallClockMs: Long,
    val ocrTokens: Set<String> = emptySet(),
) : ContractPayload

data class RegisterPersonalObjectRequest(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val objectId: String,
    val primaryLabel: String,
    val categoryLabel: String,
    val aliases: List<ObjectAlias> = emptyList(),
    val attributes: List<ObjectAttribute> = emptyList(),
    val imageReferences: List<ObjectImageReference> = emptyList(),
    val referenceBlobsByKey: Map<String, ByteArray> = emptyMap(),
    val embeddings: List<ObjectEmbedding> = emptyList(),
    val initialObservation: ObjectLocationObservation? = null,
    val ocrTokens: Set<String> = emptySet(),
) : ContractPayload {
    init {
        require(objectId.isNotBlank() && primaryLabel.isNotBlank() && categoryLabel.isNotBlank()) {
            "objectId, primaryLabel, and categoryLabel must not be blank"
        }
    }
}

data class ObjectSearchQuery(
    val profileId: UserProfileId,
    val queryLabel: String,
    val requestedChannels: Set<RetrievalChannel> = RetrievalChannel.entries.toSet(),
    val queryAttributes: Map<String, String> = emptyMap(),
    val queryVisualVector: FloatArray? = null,
    val liveFrameDetections: List<DetectedObjectObservation> = emptyList(),
    val liveOcrSnippets: List<String> = emptyList(),
    val nowMonotonicMs: Long,
    val queryLanguage: SpeechLanguageTag = SpeechLanguageTag.UNKNOWN_LANGUAGE,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is ObjectSearchQuery &&
                profileId == other.profileId &&
                queryLabel == other.queryLabel &&
                nowMonotonicMs == other.nowMonotonicMs &&
                queryVisualVector.contentEquals(other.queryVisualVector)
            )

    override fun hashCode(): Int = profileId.hashCode() * 31 + queryLabel.hashCode()
}

/**
 * Calibrated retrieval outcome separating known-item re-observation from unregistered hard negatives (`P2-INT-022`).
 */
data class ObjectSearchMatch(
    val matchedObject: PersonalObject?,
    val matchState: RetrievalMatchState,
    val normalizedScore: Float,
    val channelScores: Map<RetrievalChannel, Float>,
    val inCurrentLiveScene: Boolean,
    val lastSeenObservation: ObjectLocationObservation?,
    val fallbackCategoryDescription: String? = null,
    val abstentionReason: String? = null,
    val observationEvaluation: String = "UNSPECIFIED",
) : ContractPayload

/**
 * Personal Object Memory & hybrid retrieval contract (`FR-019..025`, `P2-INT-004`, `P2-INT-022`).
 */
interface ObjectMemoryPort : Port {
    fun registerObject(request: RegisterPersonalObjectRequest): OperationOutcome<PersonalObject>

    fun addReferenceView(
        profileId: UserProfileId,
        objectId: String,
        imageRef: ObjectImageReference,
        blobBytes: ByteArray,
        embedding: ObjectEmbedding,
    ): AppResult<PersonalObject>

    fun updateLastSeenObservation(
        profileId: UserProfileId,
        objectId: String,
        observation: ObjectLocationObservation,
    ): AppResult<PersonalObject>

    fun searchHybrid(query: ObjectSearchQuery): AppResult<ObjectSearchMatch>

    fun deleteObject(
        operationId: OperationId,
        profileId: UserProfileId,
        objectId: String,
    ): AppResult<DeletionReceipt>
}
