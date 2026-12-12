package com.wameed.vision.core.contracts.persistence

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.OutboundPort
import com.wameed.vision.core.contracts.Port
import kotlinx.coroutines.flow.StateFlow

/**
 * Strongly-typed local user profile identifier enforcing multi-profile data isolation (`FR-031`, `FR-053`).
 */
@JvmInline
value class UserProfileId(val value: String) {
    init {
        require(value.isNotBlank()) { "UserProfileId must not be blank" }
    }
}

/**
 * Distinct persistent memory domains preventing cross-domain mixing (`FR-027`).
 */
enum class MemoryDomainType {
    OBJECT_MEMORY,
    PEOPLE_MEMORY,
    PLACE_MEMORY,
}

/**
 * Explicit revocable user consent scopes (`FR-026`, `FR-055`, `ADR-014`).
 */
enum class ConsentScope {
    PEOPLE_RECOGNITION,
    PERSONAL_OBJECT_STORAGE,
    PLACE_MEMORY,
    DIAGNOSTIC_EXPORT,
}

/**
 * Explicit consent lifecycle status.
 */
enum class ConsentStatus {
    NOT_GRANTED,
    GRANTED,
    REVOKED,
}

/**
 * Auditable local consent record (`FR-026`, `FR-055`).
 */
data class ConsentRecord(
    val profileId: UserProfileId,
    val subjectId: String,
    val scope: ConsentScope,
    val status: ConsentStatus,
    val updatedAtWallClockMs: Long,
    val updatedAtMonotonicMs: Long,
    val purposeNote: String,
) : ContractPayload {
    init {
        require(subjectId.isNotBlank()) { "subjectId must not be blank" }
        require(purposeNote.isNotBlank()) { "purposeNote must not be blank" }
    }
}

/**
 * Encrypted local consent store enforcing revocable permissions (`FR-026`, `FR-055`, `ADR-014`).
 */
interface ConsentRegistryPort : Port {
    fun grantConsent(record: ConsentRecord): AppResult<ConsentRecord>

    fun revokeConsent(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): AppResult<ConsentRecord>

    fun isConsentActive(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): Boolean

    fun getConsent(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): ConsentRecord?

    fun revocationEvents(): StateFlow<ConsentRecord?>
}

/**
 * Key lifecycle state enforcing fail-closed key invalidation semantics (`P3-OD-07`, `FR-054`).
 */
enum class KeyLifecycleState {
    READY,
    KEY_MISSING_UNINITIALIZED,
    KEY_INVALIDATED_FAIL_CLOSED,
    DECRYPTION_FAILED_FAIL_CLOSED,
}

/**
 * Envelope encryption port backed by AndroidKeyStore + wrapped DEK without leaking raw key material.
 */
interface EncryptionKeyProviderPort : Port {
    val keyLifecycleState: StateFlow<KeyLifecycleState>

    fun ensureReady(): AppResult<KeyLifecycleState>

    fun encryptEnvelope(associatedData: String, plaintext: ByteArray): AppResult<ByteArray>

    fun decryptEnvelope(associatedData: String, ciphertext: ByteArray): AppResult<ByteArray>

    fun markKeyInvalidated(reason: String)
}

/**
 * All 6 coordinated storage locations audited during deletion (`Phase 2`, Sec. 9.4, `P2-INT-021`).
 */
enum class StorageStoreKind {
    STRUCTURED_DB,
    REFERENCE_IMAGES,
    EMBEDDINGS_STORE,
    VECTOR_INDEX,
    CACHES,
    TEMP_FILES,
}

/**
 * Explicit multi-store deletion outcome preventing silent partial leftovers (`ADR-014`).
 */
enum class DeletionCompletionStatus {
    COMPLETED,
    DELETION_INCOMPLETE,
}

/**
 * Per-store verification audit produced by [CoordinatedDeletionPort].
 */
data class StoreDeletionAudit(
    val storeKind: StorageStoreKind,
    val deleted: Boolean,
    val remainingArtifactIds: List<String> = emptyList(),
    val failureReason: String? = null,
) : ContractPayload

/**
 * Coordinated 6-store deletion receipt (`P2-INT-015`, `P2-INT-021`).
 */
data class DeletionReceipt(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val targetId: String,
    val domainType: MemoryDomainType,
    val status: DeletionCompletionStatus,
    val storeAudits: List<StoreDeletionAudit>,
    val quarantinedFromRetrieval: Boolean,
) : ContractPayload

/**
 * Coordinated verifiable deletion across structured records, images, embeddings, vector index,
 * caches, and temp files (`P2-INT-015`, `P2-INT-021`, `ADR-014`).
 */
interface CoordinatedDeletionPort : OutboundPort {
    fun deleteTargetAcrossAllStores(
        operationId: OperationId,
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<DeletionReceipt>

    fun isQuarantined(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): Boolean

    fun lastReceipt(profileId: UserProfileId, targetId: String): DeletionReceipt?
}

/**
 * Atomic write staging lifecycle (`P2-INT-010`, `Phase 2`, Sec. 4.5).
 */
enum class DurableSaveStage {
    STAGED,
    COMMITTED,
    ROLLED_BACK_OR_PURGED,
}

/**
 * Encrypted atomic write payload across DB metadata, binary blobs, and optional vector embedding.
 */
data class AtomicMemoryWriteRequest(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val targetId: String,
    val domainType: MemoryDomainType,
    val consentSubjectId: String = targetId,
    val structuredPayloadJson: String,
    val binaryBlobsByName: Map<String, ByteArray> = emptyMap(),
    val vectorEmbedding: FloatArray? = null,
    val tempArtifactNames: Set<String> = emptySet(),
    val cacheEntries: Map<String, ByteArray> = emptyMap(),
) : ContractPayload {
    init {
        require(targetId.isNotBlank()) { "targetId must not be blank" }
        require(structuredPayloadJson.isNotBlank()) { "structuredPayloadJson must not be blank" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AtomicMemoryWriteRequest) return false
        return operationId == other.operationId &&
            profileId == other.profileId &&
            targetId == other.targetId &&
            domainType == other.domainType &&
            consentSubjectId == other.consentSubjectId &&
            structuredPayloadJson == other.structuredPayloadJson &&
            binaryBlobsByName.keys == other.binaryBlobsByName.keys &&
            vectorEmbedding.contentEquals(other.vectorEmbedding)
    }

    override fun hashCode(): Int {
        var result = operationId.hashCode()
        result = 31 * result + profileId.hashCode()
        result = 31 * result + targetId.hashCode()
        result = 31 * result + domainType.hashCode()
        return result
    }
}

/**
 * Durable confirmation record returned ONLY after committed persistence (`Phase 2`, Sec. 4.5).
 */
data class CommittedMemoryRecord(
    val operationId: OperationId,
    val profileId: UserProfileId,
    val targetId: String,
    val domainType: MemoryDomainType,
    val structuredPayloadJson: String,
    val blobNames: Set<String>,
    val stage: DurableSaveStage,
    val committedAtWallClockMs: Long,
    val committedAtMonotonicMs: Long,
) : ContractPayload

/**
 * Cold-start recovery summary showing purged uncommitted staging operations and quarantined IDs (`P2-INT-010`).
 */
data class StartupRecoveryReport(
    val purgedStagingOperations: List<String>,
    val quarantinedTargets: Set<String>,
    val keyState: KeyLifecycleState,
) : ContractPayload

/**
 * Offline local-first encrypted persistence port (`ADR-007`, `FR-053`, `FR-054`, `P2-INT-010`, `P2-INT-012`).
 */
interface LocalMemoryPersistencePort : OutboundPort {
    fun recoverOnStartup(): AppResult<StartupRecoveryReport>

    fun saveAtomic(request: AtomicMemoryWriteRequest): OperationOutcome<CommittedMemoryRecord>

    fun readRecord(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<CommittedMemoryRecord?>

    fun readBlob(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
        blobName: String,
    ): AppResult<ByteArray?>

    fun listTargets(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
    ): AppResult<List<String>>
}

/**
 * Bounded similarity search hit scoped by [profileId] and [domainType] (`FR-027`, `FR-031`).
 */
data class VectorSearchHit(
    val itemId: String,
    val profileId: UserProfileId,
    val domainType: MemoryDomainType,
    val similarityScore: Float,
    val metadata: Map<String, String> = emptyMap(),
) : ContractPayload

/**
 * Replaceable local vector backend adapter port (`P3-OD-06`, `ADR-005`).
 */
interface LocalVectorIndexPort : OutboundPort {
    fun upsert(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        itemId: String,
        vector: FloatArray,
        metadata: Map<String, String> = emptyMap(),
    ): AppResult<Unit>

    fun search(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        queryVector: FloatArray,
        topK: Int = DEFAULT_TOP_K,
    ): AppResult<List<VectorSearchHit>>

    fun delete(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        itemId: String,
    ): AppResult<Boolean>

    fun contains(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        itemId: String,
    ): Boolean

    companion object {
        const val DEFAULT_TOP_K = 5
    }
}
