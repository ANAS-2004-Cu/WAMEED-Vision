package com.wameed.vision.adapters.persistence

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.CommittedMemoryRecord
import com.wameed.vision.core.contracts.persistence.DurableSaveStage
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.KeyLifecycleState
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.StartupRecoveryReport
import com.wameed.vision.core.contracts.persistence.StorageStoreKind
import com.wameed.vision.core.contracts.persistence.StoreDeletionAudit
import com.wameed.vision.core.contracts.persistence.UserProfileId
import org.json.JSONArray
import java.io.File

/**
 * Encrypted atomic staging/commit file vault supporting cold-start crash recovery (`P2-INT-010`)
 * and per-store verified deletion audits (`P2-INT-015`, `P2-INT-021`).
 *
 * Keeps `java.io.File` completely encapsulated inside private/internal members (`P2-INT-023`).
 */
class AtomicEncryptedFileVault internal constructor(
    rootDirPath: String,
    private val cipher: EncryptionKeyProviderPort,
    private val clock: Clock,
    private val faultController: VaultFaultController,
) {

    constructor(
        rootDirPath: String,
        cipher: EncryptionKeyProviderPort,
        clock: Clock,
    ) : this(rootDirPath, cipher, clock, object : VaultFaultController {})

    private val vaultRoot = File(rootDirPath, "wameed_vault").apply { mkdirs() }
    private val lock = Any()

    fun recoverOnStartup(): AppResult<StartupRecoveryReport> = synchronized(lock) {
        val keyStateRes = cipher.ensureReady()
        val keyState = when (keyStateRes) {
            is AppResult.Success -> keyStateRes.value
            is AppResult.Failure -> cipher.keyLifecycleState.value
        }

        val purged = mutableListOf<String>()
        vaultRoot.listFiles().orEmpty().forEach { profileDir ->
            val stagingDir = File(profileDir, VaultCodecAndPaths.DIR_STAGING)
            if (stagingDir.exists()) {
                stagingDir.listFiles().orEmpty().forEach { opDir ->
                    if (opDir.isDirectory) {
                        opDir.deleteRecursively()
                        purged.add("${profileDir.name}/${opDir.name}")
                    }
                }
            }
        }
        val quarantined = if (keyState == KeyLifecycleState.READY) loadQuarantineSetLocked() else emptySet()
        AppResult.Success(StartupRecoveryReport(purged, quarantined, keyState))
    }

    fun stageAndCommit(request: AtomicMemoryWriteRequest): AppResult<CommittedMemoryRecord> = synchronized(lock) {
        if (faultController.shouldFailWrite(request.operationId)) {
            return@synchronized AppResult.Failure(
                vaultError("STORAGE_BACKEND_WRITE_FAULT", ErrorCategory.RESOURCE_ERROR, "Injected write failure"),
            )
        }
        val stagingDir = VaultCodecAndPaths.stagingOpDir(vaultRoot, request.profileId, request.operationId)
        return runCatching {
            stagingDir.mkdirs()
            writeEncryptedStagingLocked(stagingDir, request)
            faultController.onBeforeCommit(request.operationId)
            promoteStagingToCommittedLocked(stagingDir, request)
        }.fold(
            onSuccess = { AppResult.Success(it) },
            onFailure = { err ->
                if (err is SimulatedProcessDeathException) throw err
                stagingDir.deleteRecursively()
                val code = if (cipher.keyLifecycleState.value != KeyLifecycleState.READY) {
                    "KEY_UNAVAILABLE_FAIL_CLOSED"
                } else {
                    "ATOMIC_SAVE_FAILED"
                }
                AppResult.Failure(vaultError(code, ErrorCategory.DATA_ERROR, err.message ?: "Atomic write failed"))
            },
        )
    }

    fun readRecord(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<CommittedMemoryRecord?> = synchronized(lock) {
        val targetDir = VaultCodecAndPaths.committedTargetDir(vaultRoot, profileId, domainType, targetId)
        val dbFile = File(targetDir, VaultCodecAndPaths.FILE_RECORD_ENC)
        if (!dbFile.exists()) {
            AppResult.Success(null)
        } else {
            val aad = VaultCodecAndPaths.recordAad(profileId, domainType, targetId)
            when (val decRes = cipher.decryptEnvelope(aad, dbFile.readBytes())) {
                is AppResult.Failure -> decRes
                is AppResult.Success ->
                    AppResult.Success(VaultCodecAndPaths.deserializeRecord(decRes.value.toString(Charsets.UTF_8)))
            }
        }
    }

    fun readBlob(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
        blobName: String,
    ): AppResult<ByteArray?> = synchronized(lock) {
        val sub = if (VaultCodecAndPaths.isEmbeddingBlob(blobName)) {
            VaultCodecAndPaths.DIR_EMBEDDINGS
        } else {
            VaultCodecAndPaths.DIR_IMAGES
        }
        val targetDir = VaultCodecAndPaths.committedTargetDir(vaultRoot, profileId, domainType, targetId)
        val file = File(targetDir, "$sub/${VaultCodecAndPaths.hashName(blobName)}.enc")
        if (!file.exists()) {
            AppResult.Success(null)
        } else {
            val aad = VaultCodecAndPaths.blobAad(profileId, domainType, targetId, blobName)
            cipher.decryptEnvelope(aad, file.readBytes())
        }
    }

    fun listTargets(profileId: UserProfileId, domainType: MemoryDomainType): AppResult<List<String>> =
        synchronized(lock) {
            val profileDir = VaultCodecAndPaths.profileDir(vaultRoot, profileId)
            val domainDir = File(profileDir, "${VaultCodecAndPaths.DIR_COMMITTED}/${domainType.name}")
            if (!domainDir.exists()) {
                return@synchronized AppResult.Success(emptyList())
            }
            val results = mutableListOf<String>()
            for (targetDir in domainDir.listFiles().orEmpty()) {
                val dbFile = File(targetDir, VaultCodecAndPaths.FILE_RECORD_ENC)
                if (dbFile.exists()) {
                    val aad = "db:${profileId.value}:${domainType.name}:hash:${targetDir.name}"
                    when (val decRes = cipher.decryptEnvelope(aad, dbFile.readBytes())) {
                        is AppResult.Failure -> return@synchronized decRes
                        is AppResult.Success -> {
                            val rec = VaultCodecAndPaths.deserializeRecord(decRes.value.toString(Charsets.UTF_8))
                            results.add(rec.targetId)
                        }
                    }
                }
            }
            AppResult.Success(results)
        }

    internal fun deleteTargetStores(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): List<StoreDeletionAudit> = synchronized(lock) {
        val targetDir = VaultCodecAndPaths.committedTargetDir(vaultRoot, profileId, domainType, targetId)
        val tmpDir = VaultCodecAndPaths.tempTargetDir(vaultRoot, profileId, domainType, targetId)
        val audits = listOf(
            auditAndDeleteTarget(StorageStoreKind.STRUCTURED_DB, File(targetDir, VaultCodecAndPaths.FILE_RECORD_ENC)),
            auditAndDeleteTarget(StorageStoreKind.REFERENCE_IMAGES, File(targetDir, VaultCodecAndPaths.DIR_IMAGES)),
            auditAndDeleteTarget(StorageStoreKind.EMBEDDINGS_STORE, File(targetDir, VaultCodecAndPaths.DIR_EMBEDDINGS)),
            auditAndDeleteTarget(StorageStoreKind.CACHES, File(targetDir, VaultCodecAndPaths.DIR_CACHES)),
            auditAndDeleteTarget(StorageStoreKind.TEMP_FILES, tmpDir),
        )
        if (targetDir.exists() && targetDir.listFiles().orEmpty().isEmpty()) {
            targetDir.delete()
        }
        audits
    }

    internal fun persistQuarantineEntry(profileId: UserProfileId, domainType: MemoryDomainType, targetId: String) {
        synchronized(lock) {
            val existing = loadQuarantineSetLocked().toMutableSet()
            existing.add(VaultCodecAndPaths.quarantineToken(profileId, domainType, targetId))
            val json = JSONArray(existing.toList()).toString().toByteArray(Charsets.UTF_8)
            val enc = cipher.encryptEnvelope(VaultCodecAndPaths.QUARANTINE_AAD, json)
            if (enc is AppResult.Success) {
                VaultCodecAndPaths.writeFsyncBytes(File(vaultRoot, VaultCodecAndPaths.FILE_QUARANTINE_ENC), enc.value)
            }
        }
    }

    internal fun isTargetQuarantined(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        targetId: String,
    ): Boolean = synchronized(lock) {
        VaultCodecAndPaths.quarantineToken(profileId, domainType, targetId) in loadQuarantineSetLocked()
    }

    private fun writeEncryptedStagingLocked(stagingDir: File, request: AtomicMemoryWriteRequest) {
        val stagedRecord = CommittedMemoryRecord(
            operationId = request.operationId,
            profileId = request.profileId,
            targetId = request.targetId,
            domainType = request.domainType,
            structuredPayloadJson = request.structuredPayloadJson,
            blobNames = request.binaryBlobsByName.keys.toSet(),
            stage = DurableSaveStage.STAGED,
            committedAtWallClockMs = clock.wallClockMillis(),
            committedAtMonotonicMs = clock.monotonicMillis(),
        )
        val recAad = VaultCodecAndPaths.recordAad(request.profileId, request.domainType, request.targetId)
        val rawBytes = VaultCodecAndPaths.serializeRecord(stagedRecord).toByteArray(Charsets.UTF_8)
        val encRec = encryptOrThrow(recAad, rawBytes)
        VaultCodecAndPaths.writeFsyncBytes(File(stagingDir, VaultCodecAndPaths.FILE_RECORD_ENC), encRec)

        request.binaryBlobsByName.forEach { (name, bytes) ->
            val sub = if (VaultCodecAndPaths.isEmbeddingBlob(name)) {
                VaultCodecAndPaths.DIR_EMBEDDINGS
            } else {
                VaultCodecAndPaths.DIR_IMAGES
            }
            val aad = VaultCodecAndPaths.blobAad(request.profileId, request.domainType, request.targetId, name)
            VaultCodecAndPaths.writeFsyncBytes(
                File(stagingDir, "$sub/${VaultCodecAndPaths.hashName(name)}.enc"),
                encryptOrThrow(aad, bytes),
            )
        }
        request.cacheEntries.forEach { (cacheKey, bytes) ->
            val aad = "cache:${request.profileId.value}:${request.domainType.name}:${request.targetId}:$cacheKey"
            VaultCodecAndPaths.writeFsyncBytes(
                File(stagingDir, "${VaultCodecAndPaths.DIR_CACHES}/${VaultCodecAndPaths.hashName(cacheKey)}.enc"),
                encryptOrThrow(aad, bytes),
            )
        }
        request.tempArtifactNames.forEach { tmpName ->
            val tmpDir = VaultCodecAndPaths.tempTargetDir(
                vaultRoot,
                request.profileId,
                request.domainType,
                request.targetId,
            )
            VaultCodecAndPaths.writeFsyncBytes(
                File(tmpDir, "${VaultCodecAndPaths.hashName(tmpName)}.tmp"),
                ByteArray(0),
            )
        }
    }

    private fun promoteStagingToCommittedLocked(
        stagingDir: File,
        request: AtomicMemoryWriteRequest,
    ): CommittedMemoryRecord {
        val committedDir = VaultCodecAndPaths.committedTargetDir(
            vaultRoot,
            request.profileId,
            request.domainType,
            request.targetId,
        )
        committedDir.mkdirs()

        val finalRecord = CommittedMemoryRecord(
            operationId = request.operationId,
            profileId = request.profileId,
            targetId = request.targetId,
            domainType = request.domainType,
            structuredPayloadJson = request.structuredPayloadJson,
            blobNames = request.binaryBlobsByName.keys.toSet(),
            stage = DurableSaveStage.COMMITTED,
            committedAtWallClockMs = clock.wallClockMillis(),
            committedAtMonotonicMs = clock.monotonicMillis(),
        )
        val encFinal = encryptOrThrow(
            VaultCodecAndPaths.recordAad(request.profileId, request.domainType, request.targetId),
            VaultCodecAndPaths.serializeRecord(finalRecord).toByteArray(Charsets.UTF_8),
        )
        VaultCodecAndPaths.writeFsyncBytes(File(committedDir, VaultCodecAndPaths.FILE_RECORD_ENC), encFinal)
        VaultCodecAndPaths.copyDirContents(
            File(stagingDir, VaultCodecAndPaths.DIR_IMAGES),
            File(committedDir, VaultCodecAndPaths.DIR_IMAGES),
        )
        VaultCodecAndPaths.copyDirContents(
            File(stagingDir, VaultCodecAndPaths.DIR_EMBEDDINGS),
            File(committedDir, VaultCodecAndPaths.DIR_EMBEDDINGS),
        )
        VaultCodecAndPaths.copyDirContents(
            File(stagingDir, VaultCodecAndPaths.DIR_CACHES),
            File(committedDir, VaultCodecAndPaths.DIR_CACHES),
        )
        stagingDir.deleteRecursively()
        return finalRecord
    }

    private fun auditAndDeleteTarget(kind: StorageStoreKind, target: File): StoreDeletionAudit {
        if (!target.exists()) {
            return StoreDeletionAudit(kind, deleted = true)
        }
        val deleted = if (!faultController.shouldFailDelete(kind)) {
            target.deleteRecursively()
        } else {
            false
        }
        return if (deleted && !target.exists()) {
            StoreDeletionAudit(kind, deleted = true)
        } else {
            val remaining = if (target.isDirectory) {
                target.listFiles().orEmpty().map { it.name }.ifEmpty { listOf(target.name) }
            } else {
                listOf(target.name)
            }
            val reason = if (faultController.shouldFailDelete(kind)) "INJECTED_DELETE_FAULT" else "DELETE_VERIFY_FAILED"
            StoreDeletionAudit(kind, deleted = false, remainingArtifactIds = remaining, failureReason = reason)
        }
    }

    private fun loadQuarantineSetLocked(): Set<String> {
        val file = File(vaultRoot, VaultCodecAndPaths.FILE_QUARANTINE_ENC)
        val dec = if (file.exists()) {
            (cipher.decryptEnvelope(VaultCodecAndPaths.QUARANTINE_AAD, file.readBytes()) as? AppResult.Success)?.value
        } else {
            null
        }
        return if (dec == null) {
            emptySet()
        } else {
            val arr = JSONArray(dec.toString(Charsets.UTF_8))
            buildSet { for (i in 0 until arr.length()) add(arr.getString(i)) }
        }
    }

    private fun encryptOrThrow(aad: String, bytes: ByteArray): ByteArray =
        when (val res = cipher.encryptEnvelope(aad, bytes)) {
            is AppResult.Success -> res.value
            is AppResult.Failure -> error(res.error.diagnosticMessage)
        }

    private fun vaultError(code: String, category: ErrorCategory, message: String): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = category == ErrorCategory.RESOURCE_ERROR,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        source = "AtomicEncryptedFileVault",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = message,
    )
}
