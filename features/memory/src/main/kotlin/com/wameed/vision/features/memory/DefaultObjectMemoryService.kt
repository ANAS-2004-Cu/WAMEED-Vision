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
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.memory.ObjectEmbedding
import com.wameed.vision.core.contracts.memory.ObjectImageReference
import com.wameed.vision.core.contracts.memory.ObjectLocationObservation
import com.wameed.vision.core.contracts.memory.ObjectMemoryPort
import com.wameed.vision.core.contracts.memory.ObjectSearchMatch
import com.wameed.vision.core.contracts.memory.ObjectSearchQuery
import com.wameed.vision.core.contracts.memory.PersonalObject
import com.wameed.vision.core.contracts.memory.RegisterPersonalObjectRequest
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.CoordinatedDeletionPort
import com.wameed.vision.core.contracts.persistence.DeletionReceipt
import com.wameed.vision.core.contracts.persistence.LocalMemoryPersistencePort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.coordination.EventRouter
import java.util.concurrent.atomic.AtomicLong

data class ObjectMemoryCollaborators(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val persistence: LocalMemoryPersistencePort,
    val deletionPort: CoordinatedDeletionPort,
    val vectorIndex: LocalVectorIndexPort,
    val queryPlanner: HybridObjectQueryPlanner = HybridObjectQueryPlanner(),
    val eventRouter: EventRouter? = null,
)

/**
 * Pure Kotlin Object Memory service (`FR-019..025`, `P2-INT-004`, `P2-INT-022`, `AT-03`).
 */
class DefaultObjectMemoryService(
    private val deps: ObjectMemoryCollaborators,
) : ObjectMemoryPort {

    private val seq = AtomicLong(0L)

    override fun registerObject(request: RegisterPersonalObjectRequest): OperationOutcome<PersonalObject> {
        val personalObj = PersonalObject(
            objectId = request.objectId,
            profileId = request.profileId,
            primaryLabel = request.primaryLabel,
            categoryLabel = request.categoryLabel,
            aliases = request.aliases,
            attributes = request.attributes,
            imageReferences = request.imageReferences,
            embeddings = request.embeddings,
            lastSeenObservation = request.initialObservation,
            createdAtWallClockMs = deps.clock.wallClockMillis(),
            ocrTokens = request.ocrTokens,
        )
        return persistObjectRecord(request.operationId, personalObj, request.referenceBlobsByKey)
    }

    override fun addReferenceView(
        profileId: UserProfileId,
        objectId: String,
        imageRef: ObjectImageReference,
        blobBytes: ByteArray,
        embedding: ObjectEmbedding,
    ): AppResult<PersonalObject> {
        val existing = loadObject(profileId, objectId)
        return when (existing) {
            is AppResult.Failure -> existing
            is AppResult.Success -> updateExistingView(existing.value, objectId, imageRef, blobBytes, embedding)
        }
    }

    private fun updateExistingView(
        obj: PersonalObject?,
        objectId: String,
        imageRef: ObjectImageReference,
        blobBytes: ByteArray,
        embedding: ObjectEmbedding,
    ): AppResult<PersonalObject> {
        if (obj == null) {
            return AppResult.Failure(
                DomainError(
                    errorCode = "OBJECT_NOT_FOUND",
                    category = ErrorCategory.DATA_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.DEGRADE,
                    source = PRODUCER_ID,
                    occurredAtMonotonicMs = deps.clock.monotonicMillis(),
                    diagnosticMessage = "Unknown object '$objectId'",
                ),
            )
        }
        val updated = obj.copy(
            imageReferences = obj.imageReferences + imageRef,
            embeddings = obj.embeddings + embedding,
        )
        val opId = deps.idGenerator.nextOperationId()
        val blobs = mapOf(imageRef.encryptedBlobKey to blobBytes)
        val save = persistObjectRecord(opId, updated, blobs)
        return if (save.value != null && save.error == null) {
            AppResult.Success(save.value!!)
        } else {
            AppResult.Failure(
                save.error ?: DomainError(
                    errorCode = "UPDATE_VIEW_FAILED",
                    category = ErrorCategory.DATA_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.DEGRADE,
                    source = PRODUCER_ID,
                    occurredAtMonotonicMs = deps.clock.monotonicMillis(),
                    diagnosticMessage = "Save error",
                ),
            )
        }
    }

    override fun updateLastSeenObservation(
        profileId: UserProfileId,
        objectId: String,
        observation: ObjectLocationObservation,
    ): AppResult<PersonalObject> {
        return when (val existing = loadObject(profileId, objectId)) {
            is AppResult.Failure -> existing
            is AppResult.Success -> {
                val obj = existing.value
                if (obj == null) {
                    AppResult.Failure(
                        DomainError(
                            errorCode = "OBJECT_NOT_FOUND",
                            category = ErrorCategory.DATA_ERROR,
                            recoverable = false,
                            retryable = false,
                            recommendedRecovery = RecoveryMechanism.DEGRADE,
                            source = PRODUCER_ID,
                            occurredAtMonotonicMs = deps.clock.monotonicMillis(),
                            diagnosticMessage = "Unknown object '$objectId'",
                        ),
                    )
                } else {
                    val updated = obj.copy(lastSeenObservation = observation)
                    val saved = persistObjectRecord(deps.idGenerator.nextOperationId(), updated, emptyMap())
                    if (saved.value != null && saved.error == null) {
                        AppResult.Success(saved.value!!)
                    } else {
                        AppResult.Failure(
                            saved.error ?: DomainError(
                                errorCode = "OBS_UPDATE_FAILED",
                                category = ErrorCategory.DATA_ERROR,
                                recoverable = false,
                                retryable = false,
                                recommendedRecovery = RecoveryMechanism.DEGRADE,
                                source = PRODUCER_ID,
                                occurredAtMonotonicMs = deps.clock.monotonicMillis(),
                                diagnosticMessage = "Save failed",
                            ),
                        )
                    }
                }
            }
        }
    }

    override fun searchHybrid(query: ObjectSearchQuery): AppResult<ObjectSearchMatch> {
        val plan = deps.queryPlanner.planChannels(query)
        return if (plan.weightsByChannel.isEmpty()) {
            AppResult.Success(
                abstainedMatch(
                    query,
                    AbstainedMatchSpec(
                        matchState = RetrievalMatchState.INSUFFICIENT_EVIDENCE,
                        reason = "NO_RETRIEVAL_CHANNELS_AVAILABLE",
                        evaluation = "INSUFFICIENT_EVIDENCE",
                        fallbackDescription = "Insufficient cues for '${query.queryLabel}'.",
                    ),
                ),
            )
        } else {
            when (val candidatesRes = loadAllObjectsForProfile(query.profileId)) {
                is AppResult.Failure -> candidatesRes
                is AppResult.Success -> {
                    val candidates = candidatesRes.value
                    if (candidates.isEmpty()) {
                        AppResult.Success(
                            abstainedMatch(
                                query,
                                AbstainedMatchSpec(
                                    matchState = RetrievalMatchState.NO_MATCH,
                                    reason = "NO_REGISTERED_PERSONAL_OBJECTS",
                                    evaluation = "UNREGISTERED_ITEM_CATEGORY_ONLY",
                                ),
                            ),
                        )
                    } else {
                        evaluateCandidates(query, plan, candidates)
                    }
                }
            }
        }
    }

    private fun evaluateCandidates(
        query: ObjectSearchQuery,
        plan: PlannedChannelWeights,
        candidates: List<PersonalObject>,
    ): AppResult<ObjectSearchMatch> {

        val hitsById = query.queryVisualVector?.let { vec ->
            (deps.vectorIndex.search(query.profileId, MemoryDomainType.OBJECT_MEMORY, vec, TOP_VECTOR_HITS)
                as? AppResult.Success)?.value?.associateBy { it.itemId }
        }.orEmpty()

        val scored = candidates
            .map { obj -> deps.queryPlanner.scoreCandidate(obj, query, plan, hitsById[obj.objectId]) }
            .sortedByDescending { it.normalizedScore }

        val outcome = evaluateRankedCandidates(query, scored)
        publishMatchEvent(query, outcome)
        return AppResult.Success(outcome)
    }

    override fun deleteObject(
        operationId: OperationId,
        profileId: UserProfileId,
        objectId: String,
    ): AppResult<DeletionReceipt> = deps.deletionPort.deleteTargetAcrossAllStores(
        operationId = operationId,
        profileId = profileId,
        targetId = objectId,
        domainType = MemoryDomainType.OBJECT_MEMORY,
    )

    private fun evaluateRankedCandidates(
        query: ObjectSearchQuery,
        scored: List<ScoredObjectCandidate>,
    ): ObjectSearchMatch {
        val top = scored.first()
        val runnerUp = scored.getOrNull(1)
        val visualRejected = query.queryVisualVector != null &&
            top.bestVisualSimilarity < HybridObjectQueryPlanner.MIN_VISUAL_INSTANCE_SIMILARITY
        val belowAcceptScore = top.normalizedScore < HybridObjectQueryPlanner.MIN_ACCEPT_COMPOSITE_SCORE
        val ambiguousTie = runnerUp != null &&
            runnerUp.normalizedScore >= HybridObjectQueryPlanner.MIN_ACCEPT_COMPOSITE_SCORE &&
            (top.normalizedScore - runnerUp.normalizedScore) < HybridObjectQueryPlanner.AMBIGUITY_MARGIN

        return when {
            visualRejected || belowAcceptScore -> abstainedMatch(
                query,
                AbstainedMatchSpec(
                    matchState = RetrievalMatchState.NO_MATCH,
                    reason = if (visualRejected) "HARD_NEGATIVE_VISUAL_MISMATCH" else "SCORE_BELOW_ACCEPT_THRESHOLD",
                    evaluation = "UNREGISTERED_ITEM_CATEGORY_ONLY",
                    score = top.normalizedScore,
                    channels = top.channelScores,
                ),
            )
            ambiguousTie -> ObjectSearchMatch(
                matchedObject = null,
                matchState = RetrievalMatchState.MULTIPLE_MATCHES,
                normalizedScore = top.normalizedScore,
                channelScores = top.channelScores,
                inCurrentLiveScene = false,
                lastSeenObservation = null,
                fallbackCategoryDescription = "Multiple registered '${query.queryLabel}' candidates match closely.",
                abstentionReason = "AMBIGUOUS_MULTIPLE_CANDIDATES",
                observationEvaluation = "AMBIGUOUS_NEEDS_DISAMBIGUATION",
            )
            else -> buildUniqueMatch(query, top)
        }
    }

    private fun buildUniqueMatch(query: ObjectSearchQuery, top: ScoredObjectCandidate): ObjectSearchMatch {
        val lastSeen = top.personalObject.lastSeenObservation?.let { obs ->
            obs.copy(validity = EvidenceValidityNormalizer.reevaluate(obs.validity, query.nowMonotonicMs))
        }
        return ObjectSearchMatch(
            matchedObject = top.personalObject,
            matchState = RetrievalMatchState.UNIQUE_MATCH,
            normalizedScore = top.normalizedScore,
            channelScores = top.channelScores,
            inCurrentLiveScene = top.inCurrentLiveScene,
            lastSeenObservation = lastSeen,
            fallbackCategoryDescription = top.personalObject.categoryLabel,
            abstentionReason = null,
            observationEvaluation = if (top.inCurrentLiveScene) {
                "KNOWN_ITEM_NEW_OBSERVATION"
            } else {
                "KNOWN_ITEM_LAST_SEEN_ONLY"
            },
        )
    }

    private data class AbstainedMatchSpec(
        val matchState: RetrievalMatchState,
        val reason: String,
        val evaluation: String,
        val score: Float = 0f,
        val channels: Map<com.wameed.vision.core.contracts.memory.RetrievalChannel, Float> = emptyMap(),
        val fallbackDescription: String? = null,
    )

    private fun abstainedMatch(query: ObjectSearchQuery, spec: AbstainedMatchSpec): ObjectSearchMatch {
        val defaultDesc = if (query.queryLabel.isNotBlank()) {
            "Unregistered item matching category '${query.queryLabel}'; cannot confirm personal ownership."
        } else {
            null
        }
        return ObjectSearchMatch(
            matchedObject = null,
            matchState = spec.matchState,
            normalizedScore = spec.score,
            channelScores = spec.channels,
            inCurrentLiveScene = false,
            lastSeenObservation = null,
            fallbackCategoryDescription = spec.fallbackDescription ?: defaultDesc,
            abstentionReason = spec.reason,
            observationEvaluation = spec.evaluation,
        )
    }

    private fun persistObjectRecord(
        operationId: OperationId,
        obj: PersonalObject,
        extraBlobs: Map<String, ByteArray>,
    ): OperationOutcome<PersonalObject> {
        val primaryVec = obj.embeddings.firstOrNull()?.vector
        val saveOutcome = deps.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = operationId,
                profileId = obj.profileId,
                targetId = obj.objectId,
                domainType = MemoryDomainType.OBJECT_MEMORY,
                structuredPayloadJson = MemoryPayloadCodec.encodeObject(obj),
                binaryBlobsByName = extraBlobs,
                vectorEmbedding = primaryVec,
            ),
        )
        return if (saveOutcome.error != null || saveOutcome.value == null) {
            OperationOutcome(saveOutcome.executionStatus, null, saveOutcome.error)
        } else {
            OperationOutcome.completed(obj)
        }
    }

    private fun loadObject(profileId: UserProfileId, objectId: String): AppResult<PersonalObject?> =
        when (val res = deps.persistence.readRecord(profileId, objectId, MemoryDomainType.OBJECT_MEMORY)) {
            is AppResult.Failure -> res
            is AppResult.Success -> {
                val decoded = res.value?.let { MemoryPayloadCodec.decodeObject(it.structuredPayloadJson) }
                AppResult.Success(decoded)
            }
        }

    private fun loadAllObjectsForProfile(profileId: UserProfileId): AppResult<List<PersonalObject>> {
        val idsRes = deps.persistence.listTargets(profileId, MemoryDomainType.OBJECT_MEMORY)
        if (idsRes is AppResult.Failure) return idsRes
        val loaded = mutableListOf<PersonalObject>()
        var failure: AppResult.Failure? = null
        for (id in (idsRes as AppResult.Success).value) {
            when (val rec = loadObject(profileId, id)) {
                is AppResult.Failure -> {
                    failure = rec
                    break
                }
                is AppResult.Success -> rec.value?.let { loaded.add(it) }
            }
        }
        return failure ?: AppResult.Success(loaded)
    }

    private fun publishMatchEvent(query: ObjectSearchQuery, match: ObjectSearchMatch) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_OBJECT_MATCH,
                producer = PRODUCER_ID,
                sessionId = SessionId("memory-object"),
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = query.nowMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = EvidenceValidity(
                    freshness = Freshness.FRESH,
                    completeness = EvidenceCompleteness.COMPLETE,
                    captureTimeMonotonicMs = query.nowMonotonicMs,
                    validUntilMonotonicMs = nowMs + VALIDITY_WINDOW_MS,
                ),
                status = match.matchState.name,
                payload = match,
            ),
        )
    }

    companion object {
        const val PRODUCER_ID = "features.memory.object"
        const val EVENT_OBJECT_MATCH = "memory.object.match.evaluated"
        private const val TOP_VECTOR_HITS = 10
        private const val VALIDITY_WINDOW_MS = 5_000L
    }
}
