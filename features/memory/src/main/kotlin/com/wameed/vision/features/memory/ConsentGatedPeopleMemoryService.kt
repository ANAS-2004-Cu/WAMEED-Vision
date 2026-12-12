package com.wameed.vision.features.memory

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.memory.PeopleMemoryPort
import com.wameed.vision.core.contracts.memory.PersonRecognitionOutcome
import com.wameed.vision.core.contracts.memory.PersonRecognitionRequest
import com.wameed.vision.core.contracts.memory.RegisterPersonRequest
import com.wameed.vision.core.contracts.memory.RegisteredPersonProfile
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.CoordinatedDeletionPort
import com.wameed.vision.core.contracts.persistence.DeletionReceipt
import com.wameed.vision.core.contracts.persistence.LocalMemoryPersistencePort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.coordination.EventRouter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PeopleMemoryCollaborators(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val consentRegistry: ConsentRegistryPort,
    val persistence: LocalMemoryPersistencePort,
    val deletionPort: CoordinatedDeletionPort,
    val vectorIndex: LocalVectorIndexPort,
    val eventRouter: EventRouter? = null,
    val onBeforeDecisionCommit: (OperationId) -> Unit = {},
)

/**
 * Consent-gated closed-set People Memory service (`FR-026..031`, `AT-04`, `P2-INT-015`, `P2-INT-020`).
 *
 * Isolates face embeddings inside [MemoryDomainType.PEOPLE_MEMORY], enforces strict closed-set
 * similarity + margin floors, and cancels in-flight recognition immediately when consent is revoked
 * so late matches never leak identity.
 */
class ConsentGatedPeopleMemoryService(
    private val deps: PeopleMemoryCollaborators,
) : PeopleMemoryPort {

    private data class InFlightOp(
        val profileId: UserProfileId,
        val cancelledByRevocation: AtomicBoolean = AtomicBoolean(false),
    )

    private val seq = AtomicLong(0L)
    private val inFlight = ConcurrentHashMap<OperationId, InFlightOp>()

    override fun registerPerson(request: RegisterPersonRequest): OperationOutcome<RegisteredPersonProfile> {
        val consent = deps.consentRegistry.getConsent(
            request.profileId,
            request.personId,
            ConsentScope.PEOPLE_RECOGNITION,
        )
        if (consent == null || consent.status != ConsentStatus.GRANTED) {
            return OperationOutcome.rejected(
                peopleError(
                    "PEOPLE_CONSENT_REQUIRED",
                    ErrorCategory.PERMISSION_ERROR,
                    "Explicit active consent is required before registering '${request.personId}'",
                ),
            )
        }
        val profile = RegisteredPersonProfile(
            personId = request.personId,
            profileId = request.profileId,
            displayName = request.displayName,
            consentRecord = consent,
            faceEmbeddings = request.faceEmbeddings,
            registeredAtWallClockMs = deps.clock.wallClockMillis(),
        )
        val save = deps.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = request.operationId,
                profileId = request.profileId,
                targetId = request.personId,
                domainType = MemoryDomainType.PEOPLE_MEMORY,
                consentSubjectId = request.personId,
                structuredPayloadJson = MemoryPayloadCodec.encodePerson(profile),
                vectorEmbedding = request.faceEmbeddings.first(),
            ),
        )
        return if (save.error != null || save.value == null) {
            OperationOutcome(save.executionStatus, null, save.error)
        } else {
            OperationOutcome.completed(profile)
        }
    }

    override fun recognizeClosedSet(request: PersonRecognitionRequest): AppResult<PersonRecognitionOutcome> {
        val nowMs = deps.clock.monotonicMillis()
        if (request.probeQualityScore < MIN_PROBE_QUALITY || request.probeFaceEmbedding.isEmpty()) {
            val lowQuality = rejectedOutcome(
                request,
                RetrievalMatchState.INSUFFICIENT_EVIDENCE,
                0.0,
                "LOW_FACE_PROBE_QUALITY",
                nowMs,
            )
            return AppResult.Success(lowQuality)
        }

        val flight = InFlightOp(request.profileId)
        inFlight[request.operationId] = flight
        return try {
            executeClosedSetMatchLocked(request, flight, nowMs)
        } finally {
            inFlight.remove(request.operationId)
        }
    }

    override fun deletePerson(
        operationId: OperationId,
        profileId: UserProfileId,
        personId: String,
    ): AppResult<DeletionReceipt> = deps.deletionPort.deleteTargetAcrossAllStores(
        operationId = operationId,
        profileId = profileId,
        targetId = personId,
        domainType = MemoryDomainType.PEOPLE_MEMORY,
    )

    private fun executeClosedSetMatchLocked(
        request: PersonRecognitionRequest,
        flight: InFlightOp,
        nowMs: Long,
    ): AppResult<PersonRecognitionOutcome> = when (val candidatesRes = loadConsentedProfiles(request.profileId)) {
        is AppResult.Failure -> candidatesRes
        is AppResult.Success -> evaluatePersonCandidates(request, flight, candidatesRes.value, nowMs)
    }

    private fun evaluatePersonCandidates(
        request: PersonRecognitionRequest,
        flight: InFlightOp,
        candidates: List<RegisteredPersonProfile>,
        nowMs: Long,
    ): AppResult<PersonRecognitionOutcome> {
        if (candidates.isEmpty()) {
            val noConsentOut = rejectedOutcome(
                request, RetrievalMatchState.NO_MATCH, 0.0, "NO_CONSENTED_PROFILES", nowMs,
            )
            publishMatchEvent(request, noConsentOut, "NO_MATCH")
            return AppResult.Success(noConsentOut)
        }

        val ranked = candidates.map { person ->
            val maxSim = person.faceEmbeddings.maxOf { emb ->
                MemoryPayloadCodec.cosineSimilarity(request.probeFaceEmbedding, emb)
            }
            person to maxSim
        }.sortedByDescending { it.second }

        deps.onBeforeDecisionCommit(request.operationId)
        val top = ranked.first()
        val runnerUp = ranked.getOrNull(1)
        syncCheckRevocationEvents(flight, top.first.personId)

        val consentStillActive = !flight.cancelledByRevocation.get() && deps.consentRegistry.isConsentActive(
            request.profileId,
            top.first.personId,
            ConsentScope.PEOPLE_RECOGNITION,
        )

        val finalized = if (!consentStillActive) {
            rejectedOutcome(
                request,
                RetrievalMatchState.INSUFFICIENT_EVIDENCE,
                0.0,
                "CONSENT_REVOKED_DURING_RECOGNITION",
                nowMs,
            ).also { publishMatchEvent(request, it, "CONSENT_REVOKED") }
        } else {
            buildThresholdedOutcome(request, top, runnerUp, nowMs).also {
                publishMatchEvent(request, it, it.matchState.name)
            }
        }
        return AppResult.Success(finalized)
    }

    private fun buildThresholdedOutcome(
        request: PersonRecognitionRequest,
        top: Pair<RegisteredPersonProfile, Float>,
        runnerUp: Pair<RegisteredPersonProfile, Float>?,
        nowMs: Long,
    ): PersonRecognitionOutcome {
        val ambiguous = runnerUp != null &&
            runnerUp.second >= MIN_FACE_SIMILARITY &&
            (top.second - runnerUp.second) < MIN_CLOSED_SET_MARGIN
        return when {
            top.second < MIN_FACE_SIMILARITY -> rejectedOutcome(
                request, RetrievalMatchState.NO_MATCH, top.second.toDouble(), "BELOW_CLOSED_SET_THRESHOLD", nowMs,
            )
            ambiguous -> rejectedOutcome(
                request, RetrievalMatchState.INSUFFICIENT_EVIDENCE, top.second.toDouble(), "AMBIGUOUS_MARGIN", nowMs,
            )
            else -> PersonRecognitionOutcome(
                operationId = request.operationId,
                matchedPersonId = top.first.personId,
                displayName = top.first.displayName,
                matchState = RetrievalMatchState.UNIQUE_MATCH,
                confidence = DomainConfidence(ConfidenceEvidenceType.FACE_RECOGNITION, top.second.toDouble(), false),
                validity = EvidenceValidity(
                    Freshness.FRESH,
                    EvidenceCompleteness.COMPLETE,
                    request.capturedAtMonotonicMs,
                    nowMs + VALIDITY_WINDOW_MS,
                ),
            )
        }
    }

    private fun syncCheckRevocationEvents(flight: InFlightOp, subjectId: String) {
        val latest = deps.consentRegistry.revocationEvents().value ?: return
        val sameTarget = latest.profileId == flight.profileId && latest.subjectId == subjectId
        if (sameTarget && latest.status == ConsentStatus.REVOKED && latest.scope == ConsentScope.PEOPLE_RECOGNITION) {
            flight.cancelledByRevocation.set(true)
        }
    }

    private fun loadConsentedProfiles(profileId: UserProfileId): AppResult<List<RegisteredPersonProfile>> {
        val idsRes = deps.persistence.listTargets(profileId, MemoryDomainType.PEOPLE_MEMORY)
        if (idsRes is AppResult.Failure) return idsRes
        val out = mutableListOf<RegisteredPersonProfile>()
        for (id in (idsRes as AppResult.Success).value) {
            if (deps.consentRegistry.isConsentActive(profileId, id, ConsentScope.PEOPLE_RECOGNITION)) {
                val readRes = deps.persistence.readRecord(profileId, id, MemoryDomainType.PEOPLE_MEMORY)
                if (readRes is AppResult.Success && readRes.value != null) {
                    out.add(MemoryPayloadCodec.decodePerson(readRes.value!!.structuredPayloadJson))
                }
            }
        }
        return AppResult.Success(out)
    }

    private fun rejectedOutcome(
        request: PersonRecognitionRequest,
        state: RetrievalMatchState,
        score: Double,
        reason: String,
        nowMs: Long,
    ): PersonRecognitionOutcome = PersonRecognitionOutcome(
        operationId = request.operationId,
        matchedPersonId = null,
        displayName = null,
        matchState = state,
        confidence = DomainConfidence(ConfidenceEvidenceType.FACE_RECOGNITION, score.coerceIn(0.0, 1.0), false),
        validity = EvidenceValidity(
            Freshness.UNKNOWN,
            EvidenceCompleteness.PARTIAL,
            request.capturedAtMonotonicMs,
            nowMs,
            listOf(reason),
        ),
        rejectionReason = reason,
    )

    private fun publishMatchEvent(
        request: PersonRecognitionRequest,
        outcome: PersonRecognitionOutcome,
        status: String,
    ) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_PERSON_MATCH,
                producer = PRODUCER_ID,
                sessionId = request.sessionId,
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = request.capturedAtMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = outcome.validity,
                status = status,
                payload = outcome,
            ),
        )
    }

    private fun peopleError(code: String, category: ErrorCategory, message: String): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.REJECT,
        source = PRODUCER_ID,
        occurredAtMonotonicMs = deps.clock.monotonicMillis(),
        diagnosticMessage = message,
    )

    companion object {
        const val PRODUCER_ID = "features.memory.people"
        const val EVENT_PERSON_MATCH = "memory.person.match.evaluated"
        private const val MIN_PROBE_QUALITY = 0.50f
        private const val MIN_FACE_SIMILARITY = 0.84f
        private const val MIN_CLOSED_SET_MARGIN = 0.08f
        private const val VALIDITY_WINDOW_MS = 3_000L
    }
}
