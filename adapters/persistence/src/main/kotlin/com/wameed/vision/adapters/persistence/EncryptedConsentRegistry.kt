package com.wameed.vision.adapters.persistence

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.coordination.EventRouter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Encrypted local consent store enforcing revocable per-profile permissions (`FR-026`, `FR-055`).
 *
 * Persists consent states encrypted at rest via [EncryptionKeyProviderPort] and emits revocation
 * notices immediately on [revocationEvents].
 */
class EncryptedConsentRegistry(
    rootDirPath: String,
    private val cipher: EncryptionKeyProviderPort,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val eventRouter: EventRouter? = null,
) : ConsentRegistryPort {

    private val consentDir = File(rootDirPath, "wameed_vault/consent").apply { mkdirs() }
    private val lock = Any()
    private val cache = HashMap<String, ConsentRecord>()
    private val seq = AtomicLong(0L)
    private val _revocationEvents = MutableStateFlow<ConsentRecord?>(null)

    override fun revocationEvents(): StateFlow<ConsentRecord?> = _revocationEvents.asStateFlow()

    override fun grantConsent(record: ConsentRecord): AppResult<ConsentRecord> = synchronized(lock) {
        val granted = record.copy(status = ConsentStatus.GRANTED)
        persistRecordLocked(granted).let { res ->
            if (res is AppResult.Success) {
                cache[storageKey(granted.profileId, granted.subjectId, granted.scope)] = granted
            }
            res
        }
    }

    override fun revokeConsent(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): AppResult<ConsentRecord> = synchronized(lock) {
        val revoked = ConsentRecord(
            profileId = profileId,
            subjectId = subjectId,
            scope = scope,
            status = ConsentStatus.REVOKED,
            updatedAtWallClockMs = clock.wallClockMillis(),
            updatedAtMonotonicMs = clock.monotonicMillis(),
            purposeNote = "USER_REVOKED_CONSENT",
        )
        persistRecordLocked(revoked).also { res ->
            if (res is AppResult.Success) {
                cache[storageKey(profileId, subjectId, scope)] = revoked
                _revocationEvents.value = revoked
                publishRevocationEvent(revoked)
            }
        }
    }

    override fun isConsentActive(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): Boolean = getConsent(profileId, subjectId, scope)?.status == ConsentStatus.GRANTED

    override fun getConsent(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): ConsentRecord? = synchronized(lock) {
        val key = storageKey(profileId, subjectId, scope)
        cache[key] ?: loadFromDiskLocked(key)
    }

    private fun loadFromDiskLocked(key: String): ConsentRecord? {
        val file = File(consentDir, "${hashKey(key)}.enc")
        val decrypted = if (file.exists()) {
            (cipher.decryptEnvelope(aadFor(key), file.readBytes()) as? AppResult.Success)?.value
        } else {
            null
        }
        return decrypted?.let { bytes ->
            deserialize(bytes.toString(Charsets.UTF_8)).also { cache[key] = it }
        }
    }

    private fun persistRecordLocked(record: ConsentRecord): AppResult<ConsentRecord> {
        val key = storageKey(record.profileId, record.subjectId, record.scope)
        val payload = serialize(record).toByteArray(Charsets.UTF_8)
        return when (val encRes = cipher.encryptEnvelope(aadFor(key), payload)) {
            is AppResult.Failure -> encRes
            is AppResult.Success -> runCatching {
                val target = File(consentDir, "${hashKey(key)}.enc")
                val tmp = File(consentDir, "${hashKey(key)}.tmp")
                tmp.writeBytes(encRes.value)
                if (!tmp.renameTo(target)) {
                    target.writeBytes(encRes.value)
                    tmp.delete()
                }
                record
            }.fold(
                onSuccess = { AppResult.Success(it) },
                onFailure = { err ->
                    AppResult.Failure(
                        DomainError(
                            errorCode = "CONSENT_PERSISTENCE_FAILED",
                            category = ErrorCategory.RESOURCE_ERROR,
                            recoverable = true,
                            retryable = true,
                            recommendedRecovery = RecoveryMechanism.DEGRADE,
                            source = PRODUCER_ID,
                            occurredAtMonotonicMs = clock.monotonicMillis(),
                            diagnosticMessage = "Unable to persist encrypted consent: ${err.message}",
                        ),
                    )
                },
            )
        }
    }

    private fun publishRevocationEvent(record: ConsentRecord) {
        val router = eventRouter ?: return
        router.publish(
            EventEnvelope(
                eventId = idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_CONSENT_REVOKED,
                producer = PRODUCER_ID,
                sessionId = SessionId("persistence-consent"),
                correlationId = idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = record.updatedAtMonotonicMs,
                producedAtMonotonicMs = record.updatedAtMonotonicMs,
                producedAtWallClockMs = record.updatedAtWallClockMs,
                sourceSequence = seq.incrementAndGet(),
                status = "REVOKED",
                payload = record,
            ),
        )
    }

    private fun serialize(record: ConsentRecord): String = JSONObject().apply {
        put("profileId", record.profileId.value)
        put("subjectId", record.subjectId)
        put("scope", record.scope.name)
        put("status", record.status.name)
        put("wallMs", record.updatedAtWallClockMs)
        put("monoMs", record.updatedAtMonotonicMs)
        put("purpose", record.purposeNote)
    }.toString()

    private fun deserialize(json: String): ConsentRecord {
        val obj = JSONObject(json)
        return ConsentRecord(
            profileId = UserProfileId(obj.getString("profileId")),
            subjectId = obj.getString("subjectId"),
            scope = ConsentScope.valueOf(obj.getString("scope")),
            status = ConsentStatus.valueOf(obj.getString("status")),
            updatedAtWallClockMs = obj.getLong("wallMs"),
            updatedAtMonotonicMs = obj.getLong("monoMs"),
            purposeNote = obj.getString("purpose"),
        )
    }

    private fun storageKey(profileId: UserProfileId, subjectId: String, scope: ConsentScope): String =
        "${profileId.value}|$subjectId|${scope.name}"

    private fun aadFor(key: String): String = "consent:$key"

    private fun hashKey(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

    companion object {
        const val PRODUCER_ID = "adapters.persistence.consent"
        const val EVENT_CONSENT_REVOKED = "memory.consent.revoked"
    }
}
