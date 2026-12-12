package com.wameed.vision.core.contracts.memory

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.DeletionReceipt
import com.wameed.vision.core.contracts.persistence.UserProfileId

/**
 * Consented closed-set registered person entity (`FR-026..031`).
 */
data class RegisteredPersonProfile(
    val personId: String,
    val profileId: UserProfileId,
    val displayName: String,
    val consentRecord: ConsentRecord,
    val faceEmbeddings: List<FloatArray>,
    val registeredAtWallClockMs: Long,
) : ContractPayload {
    init {
        require(personId.isNotBlank() && displayName.isNotBlank()) { "personId and displayName must not be blank" }
        require(faceEmbeddings.isNotEmpty()) { "RegisteredPersonProfile requires at least one face embedding" }
    }
}

data class RegisterPersonRequest(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val personId: String,
    val displayName: String,
    val faceEmbeddings: List<FloatArray>,
    val purposeNote: String = "USER_CONSENTED_PEOPLE_MEMORY",
) : ContractPayload {
    init {
        require(personId.isNotBlank() && displayName.isNotBlank()) { "personId and displayName must not be blank" }
    }
}

data class PersonRecognitionRequest(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val sessionId: SessionId,
    val probeFaceEmbedding: FloatArray,
    val probeQualityScore: Float,
    val capturedAtMonotonicMs: Long,
) : ContractPayload {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PersonRecognitionRequest &&
                operationId == other.operationId &&
                profileId == other.profileId &&
                sessionId == other.sessionId &&
                probeFaceEmbedding.contentEquals(other.probeFaceEmbedding)
            )

    override fun hashCode(): Int = operationId.hashCode()
}

/**
 * Strict closed-set person recognition outcome rejecting doubt (`FR-028`, `FR-029`, `AT-04`).
 */
data class PersonRecognitionOutcome(
    val operationId: OperationId,
    val matchedPersonId: String?,
    val displayName: String?,
    val matchState: RetrievalMatchState,
    val confidence: DomainConfidence,
    val validity: EvidenceValidity,
    val rejectionReason: String? = null,
) : ContractPayload {
    init {
        require(confidence.evidenceType == ConfidenceEvidenceType.FACE_RECOGNITION) {
            "PersonRecognitionOutcome confidence must be FACE_RECOGNITION"
        }
        if (matchState != RetrievalMatchState.UNIQUE_MATCH) {
            require(matchedPersonId == null && displayName == null) {
                "Non-unique recognition outcomes MUST NOT disclose a person's identity"
            }
        }
    }
}

/**
 * Consent-gated People Memory contract enforcing immediate revocation cancellation (`P2-INT-020`)
 * and 6-store coordinated deletion (`P2-INT-015`).
 */
interface PeopleMemoryPort : Port {
    fun registerPerson(request: RegisterPersonRequest): OperationOutcome<RegisteredPersonProfile>

    fun recognizeClosedSet(request: PersonRecognitionRequest): AppResult<PersonRecognitionOutcome>

    fun deletePerson(
        operationId: OperationId,
        profileId: UserProfileId,
        personId: String,
    ): AppResult<DeletionReceipt>
}
