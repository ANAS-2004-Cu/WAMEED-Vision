package com.wameed.vision.adapters.persistence

import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.persistence.CommittedMemoryRecord
import com.wameed.vision.core.contracts.persistence.DurableSaveStage
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.StorageStoreKind
import com.wameed.vision.core.contracts.persistence.UserProfileId
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal class SimulatedProcessDeathException(message: String) : RuntimeException(message)

internal interface VaultFaultController {
    fun onBeforeCommit(operationId: OperationId) {}
    fun shouldFailWrite(operationId: OperationId): Boolean = false
    fun shouldFailDelete(storeKind: StorageStoreKind): Boolean = false
}

internal object VaultCodecAndPaths {

    fun hashName(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

    fun profileDir(vaultRoot: File, profileId: UserProfileId): File =
        File(vaultRoot, hashName(profileId.value))

    fun stagingOpDir(vaultRoot: File, profileId: UserProfileId, opId: OperationId): File =
        File(profileDir(vaultRoot, profileId), "$DIR_STAGING/${hashName(opId.value)}")

    fun committedTargetDir(
        vaultRoot: File,
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        targetId: String,
    ): File = File(profileDir(vaultRoot, profileId), "$DIR_COMMITTED/${domainType.name}/${hashName(targetId)}")

    fun tempTargetDir(
        vaultRoot: File,
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        targetId: String,
    ): File = File(profileDir(vaultRoot, profileId), "$DIR_TEMP/${domainType.name}/${hashName(targetId)}")

    fun recordAad(profileId: UserProfileId, domainType: MemoryDomainType, targetId: String): String =
        "db:${profileId.value}:${domainType.name}:hash:${hashName(targetId)}"

    fun blobAad(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        targetId: String,
        name: String,
    ): String = "blob:${profileId.value}:${domainType.name}:$targetId:$name"

    fun isEmbeddingBlob(name: String): Boolean =
        name.startsWith("emb", ignoreCase = true) || name.endsWith(".emb", ignoreCase = true)

    fun quarantineToken(profileId: UserProfileId, domainType: MemoryDomainType, targetId: String): String =
        "${profileId.value}|${domainType.name}|$targetId"

    fun writeFsyncBytes(dest: File, data: ByteArray) {
        dest.parentFile?.mkdirs()
        FileOutputStream(dest).use { out ->
            out.write(data)
            out.fd.sync()
        }
    }

    fun copyDirContents(src: File, dst: File) {
        if (!src.exists()) return
        dst.mkdirs()
        src.listFiles().orEmpty().forEach { child ->
            if (child.isFile) {
                writeFsyncBytes(File(dst, child.name), child.readBytes())
            }
        }
    }

    fun serializeRecord(record: CommittedMemoryRecord): String = JSONObject().apply {
        put("opId", record.operationId.value)
        put("profileId", record.profileId.value)
        put("targetId", record.targetId)
        put("domainType", record.domainType.name)
        put("payloadJson", record.structuredPayloadJson)
        put("blobs", JSONArray(record.blobNames.toList()))
        put("stage", record.stage.name)
        put("wallMs", record.committedAtWallClockMs)
        put("monoMs", record.committedAtMonotonicMs)
    }.toString()

    fun deserializeRecord(raw: String): CommittedMemoryRecord {
        val obj = JSONObject(raw)
        val blobArr = obj.getJSONArray("blobs")
        val blobNames = buildSet {
            for (i in 0 until blobArr.length()) add(blobArr.getString(i))
        }
        return CommittedMemoryRecord(
            operationId = OperationId(obj.getString("opId")),
            profileId = UserProfileId(obj.getString("profileId")),
            targetId = obj.getString("targetId"),
            domainType = MemoryDomainType.valueOf(obj.getString("domainType")),
            structuredPayloadJson = obj.getString("payloadJson"),
            blobNames = blobNames,
            stage = DurableSaveStage.valueOf(obj.getString("stage")),
            committedAtWallClockMs = obj.getLong("wallMs"),
            committedAtMonotonicMs = obj.getLong("monoMs"),
        )
    }

    const val DIR_STAGING = "staging"
    const val DIR_COMMITTED = "committed"
    const val DIR_IMAGES = "images"
    const val DIR_EMBEDDINGS = "embeddings"
    const val DIR_CACHES = "caches"
    const val DIR_TEMP = "temp"
    const val FILE_RECORD_ENC = "record.json.enc"
    const val FILE_QUARANTINE_ENC = "quarantine.enc"
    const val QUARANTINE_AAD = "wameed_quarantine_v1"
}
