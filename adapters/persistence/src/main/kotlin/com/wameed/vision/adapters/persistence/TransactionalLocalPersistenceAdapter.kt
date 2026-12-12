package com.wameed.vision.adapters.persistence

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.CommittedMemoryRecord
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.CoordinatedDeletionPort
import com.wameed.vision.core.contracts.persistence.DeletionCompletionStatus
import com.wameed.vision.core.contracts.persistence.DeletionReceipt
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.LocalMemoryPersistencePort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.StartupRecoveryReport
import com.wameed.vision.core.contracts.persistence.StorageStoreKind
import com.wameed.vision.core.contracts.persistence.StoreDeletionAudit
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.coordination.EventRouter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Collaborators injected into [TransactionalLocalPersistenceAdapter].
 */
data class PersistenceAdapterCollaborators(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val cipher: EncryptionKeyProviderPort,
    val consentRegistry: ConsentRegistryPort,
    val vault: AtomicEncryptedFileVault,
    val vectorIndex: LocalVectorIndexPort,
    val eventRouter: EventRouter? = null,
)

/**
 * Coordinated local-first persistence + 6-store deletion adapter implementing
 * [LocalMemoryPersistencePort] and [CoordinatedDeletionPort]
 * (`FR-026`, `FR-031`, `FR-053..055`, `P2-INT-010`, `P2-INT-012`, `P2-INT-015`, `P2-INT-021`).
 */
class TransactionalLocalPersistenceAdapter(
    private val deps: PersistenceAdapterCollaborators,
) : LocalMemoryPersistencePort, CoordinatedDeletionPort {

    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val receiptsByTarget = ConcurrentHashMap<String, DeletionReceipt>()

    override fun recoverOnStartup(): AppResult<StartupRecoveryReport> = deps.vault.recoverOnStartup()

    override fun saveAtomic(request: AtomicMemoryWriteRequest): OperationOutcome<CommittedMemoryRecord> {
        val scope = scopeForDomain(request.domainType)
        if (!deps.consentRegistry.isConsentActive(request.profileId, request.consentSubjectId, scope)) {
            return OperationOutcome.rejected(
                persistenceError(
                    code = "CONSENT_NOT_ACTIVE_${scope.name}",
                    category = ErrorCategory.PERMISSION_ERROR,
                    message = "Cannot persist ${request.domainType} for '${request.targetId}' without active consent",
                ),
            )
        }
        return when (val commitRes = deps.vault.stageAndCommit(request)) {
            is AppResult.Failure -> {
                publishPersistenceEvent(EVENT_MEMORY_SAVE_COMPLETED, "FAILED", null, commitRes.error)
                OperationOutcome.failed(commitRes.error)
            }
            is AppResult.Success -> indexVectorAndEmitConfirmation(request, commitRes.value)
        }
    }

    override fun readRecord(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<CommittedMemoryRecord?> {
        val readGuard = checkReadAccess(profileId, targetId, domainType)
        return if (readGuard != null) {
            AppResult.Failure(readGuard)
        } else {
            deps.vault.readRecord(profileId, targetId, domainType)
        }
    }

    override fun readBlob(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
        blobName: String,
    ): AppResult<ByteArray?> {
        val readGuard = checkReadAccess(profileId, targetId, domainType)
        return if (readGuard != null) {
            AppResult.Failure(readGuard)
        } else {
            deps.vault.readBlob(profileId, targetId, domainType, blobName)
        }
    }

    override fun listTargets(profileId: UserProfileId, domainType: MemoryDomainType): AppResult<List<String>> {
        return when (val listRes = deps.vault.listTargets(profileId, domainType)) {
            is AppResult.Failure -> listRes
            is AppResult.Success -> {
                val allowed = listRes.value.filterNot { target ->
                    isQuarantined(profileId, target, domainType) ||
                        (domainType == MemoryDomainType.PEOPLE_MEMORY &&
                            !deps.consentRegistry.isConsentActive(profileId, target, ConsentScope.PEOPLE_RECOGNITION))
                }
                AppResult.Success(allowed)
            }
        }
    }

    override fun deleteTargetAcrossAllStores(
        operationId: OperationId,
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<DeletionReceipt> = synchronized(lock) {
        val vaultAudits = deps.vault.deleteTargetStores(profileId, targetId, domainType)
        val vectorAudit = deleteVectorStoreWithAudit(profileId, domainType, targetId)
        val allAudits = vaultAudits + vectorAudit
        val allDeleted = allAudits.all { it.deleted }

        if (!allDeleted) {
            deps.vault.persistQuarantineEntry(profileId, domainType, targetId)
        }
        val status = if (allDeleted) {
            DeletionCompletionStatus.COMPLETED
        } else {
            DeletionCompletionStatus.DELETION_INCOMPLETE
        }
        val receipt = DeletionReceipt(
            operationId = operationId,
            profileId = profileId,
            targetId = targetId,
            domainType = domainType,
            status = status,
            storeAudits = allAudits,
            quarantinedFromRetrieval = !allDeleted,
        )
        receiptsByTarget["${profileId.value}|$targetId"] = receipt
        publishPersistenceEvent(EVENT_MEMORY_DELETION_COMPLETED, status.name, receipt, null)
        AppResult.Success(receipt)
    }

    override fun isQuarantined(profileId: UserProfileId, targetId: String, domainType: MemoryDomainType): Boolean =
        deps.vault.isTargetQuarantined(profileId, domainType, targetId)

    override fun lastReceipt(profileId: UserProfileId, targetId: String): DeletionReceipt? =
        receiptsByTarget["${profileId.value}|$targetId"]

    private fun indexVectorAndEmitConfirmation(
        request: AtomicMemoryWriteRequest,
        record: CommittedMemoryRecord,
    ): OperationOutcome<CommittedMemoryRecord> {
        val vec = request.vectorEmbedding
        if (vec != null) {
            val vecRes = deps.vectorIndex.upsert(
                profileId = request.profileId,
                domainType = request.domainType,
                itemId = request.targetId,
                vector = vec,
                metadata = mapOf("opId" to request.operationId.value),
            )
            if (vecRes is AppResult.Failure) {
                publishPersistenceEvent(EVENT_MEMORY_SAVE_COMPLETED, "FAILED", null, vecRes.error)
                return OperationOutcome.failed(vecRes.error)
            }
        }
        publishPersistenceEvent(EVENT_MEMORY_SAVE_COMPLETED, "COMMITTED", record, null)
        return OperationOutcome.completed(record)
    }

    private fun checkReadAccess(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): DomainError? = when {
        isQuarantined(profileId, targetId, domainType) ->
            persistenceError(
                code = "TARGET_QUARANTINED_DELETION_INCOMPLETE",
                category = ErrorCategory.DATA_ERROR,
                message = "Target '$targetId' is quarantined pending incomplete deletion cleanup",
            )
        domainType == MemoryDomainType.PEOPLE_MEMORY &&
            !deps.consentRegistry.isConsentActive(profileId, targetId, ConsentScope.PEOPLE_RECOGNITION) ->
            persistenceError(
                code = "PEOPLE_RECOGNITION_CONSENT_INACTIVE",
                category = ErrorCategory.PERMISSION_ERROR,
                message = "People recognition consent is inactive or revoked for '$targetId'",
            )
        else -> null
    }

    private fun deleteVectorStoreWithAudit(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        targetId: String,
    ): StoreDeletionAudit = when (val res = deps.vectorIndex.delete(profileId, domainType, targetId)) {
        is AppResult.Failure -> StoreDeletionAudit(
            storeKind = StorageStoreKind.VECTOR_INDEX,
            deleted = false,
            remainingArtifactIds = listOf(targetId),
            failureReason = res.error.errorCode,
        )
        is AppResult.Success -> {
            val stillPresent = deps.vectorIndex.contains(profileId, domainType, targetId)
            if (stillPresent) {
                StoreDeletionAudit(
                    storeKind = StorageStoreKind.VECTOR_INDEX,
                    deleted = false,
                    remainingArtifactIds = listOf(targetId),
                    failureReason = "VECTOR_STILL_PRESENT_POST_DELETE",
                )
            } else {
                StoreDeletionAudit(storeKind = StorageStoreKind.VECTOR_INDEX, deleted = true)
            }
        }
    }

    private fun scopeForDomain(domainType: MemoryDomainType): ConsentScope = when (domainType) {
        MemoryDomainType.OBJECT_MEMORY -> ConsentScope.PERSONAL_OBJECT_STORAGE
        MemoryDomainType.PEOPLE_MEMORY -> ConsentScope.PEOPLE_RECOGNITION
        MemoryDomainType.PLACE_MEMORY -> ConsentScope.PLACE_MEMORY
    }

    private fun <T : com.wameed.vision.core.contracts.ContractPayload> publishPersistenceEvent(
        eventType: String,
        status: String,
        payload: T?,
        error: DomainError?,
    ) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = eventType,
                producer = PRODUCER_ID,
                sessionId = SessionId("persistence-vault"),
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = nowMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                status = status,
                payload = payload,
                errorMetadata = error,
            ),
        )
    }

    private fun persistenceError(
        code: String,
        category: ErrorCategory,
        message: String,
    ): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = category == ErrorCategory.RESOURCE_ERROR,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.ISOLATE,
        source = PRODUCER_ID,
        occurredAtMonotonicMs = deps.clock.monotonicMillis(),
        diagnosticMessage = message,
    )

    companion object {
        const val PRODUCER_ID = "adapters.persistence.transactional"
        const val EVENT_MEMORY_SAVE_COMPLETED = "memory.object.save.completed"
        const val EVENT_MEMORY_DELETION_COMPLETED = "memory.deletion.completed"
    }
}
