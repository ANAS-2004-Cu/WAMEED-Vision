package com.wameed.vision.features.memory

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceMapVersion
import com.wameed.vision.core.contracts.memory.PlaceMatchOutcome
import com.wameed.vision.core.contracts.memory.PlaceMemoryPort
import com.wameed.vision.core.contracts.memory.PlaceObservationUpdate
import com.wameed.vision.core.contracts.memory.PlaceRecognitionQuery
import com.wameed.vision.core.contracts.memory.RegisterPlaceRequest
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.LocalMemoryPersistencePort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.coordination.EventRouter
import java.util.concurrent.atomic.AtomicLong

data class PlaceMemoryCollaborators(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val persistence: LocalMemoryPersistencePort,
    val vectorIndex: LocalVectorIndexPort,
    val eventRouter: EventRouter? = null,
)

/**
 * Pure Kotlin Place Memory service supporting multi-lighting/viewpoint matching (`FR-036`),
 * incremental spatial map evolution (`FR-035`, `SC-09`), and ambiguity rejection (`FR-037`, `AT-05`).
 */
class DefaultPlaceMemoryService(
    private val deps: PlaceMemoryCollaborators,
) : PlaceMemoryPort {

    private val seq = AtomicLong(0L)

    override fun registerPlace(request: RegisterPlaceRequest): OperationOutcome<Place> {
        val place = Place(
            placeId = request.placeId,
            profileId = request.profileId,
            name = request.name,
            regions = listOf(request.initialRegion),
            fingerprints = listOf(request.initialFingerprint),
            anchors = request.anchors,
            currentMapVersion = PlaceMapVersion(
                mapVersionId = "${request.placeId}-v1",
                versionNumber = 1,
                createdAtWallClockMs = deps.clock.wallClockMillis(),
            ),
        )
        return persistPlace(request.operationId, place, request.initialFingerprint.visualDescriptor)
    }

    override fun addIncrementalObservation(update: PlaceObservationUpdate): AppResult<Place> =
        when (val existingRes = loadPlace(update.profileId, update.placeId)) {
            is AppResult.Failure -> existingRes
            is AppResult.Success -> applyObservationUpdate(existingRes.value, update)
        }

    private fun applyObservationUpdate(existing: Place?, update: PlaceObservationUpdate): AppResult<Place> {
        if (existing == null) {
            return AppResult.Failure(
                placeError("PLACE_NOT_FOUND", ErrorCategory.DATA_ERROR, "Unknown place '${update.placeId}'"),
            )
        }

        val nextVersionNum = existing.currentMapVersion.versionNumber + 1
        val updated = existing.copy(
            regions = update.newRegion?.let { existing.regions + it } ?: existing.regions,
            connections = update.newConnection?.let { existing.connections + it } ?: existing.connections,
            fingerprints = update.newFingerprint?.let { existing.fingerprints + it } ?: existing.fingerprints,
            anchors = existing.anchors + update.newAnchors,
            currentMapVersion = PlaceMapVersion(
                mapVersionId = "${existing.placeId}-v$nextVersionNum",
                versionNumber = nextVersionNum,
                createdAtWallClockMs = deps.clock.wallClockMillis(),
            ),
        )
        val saveRes = persistPlace(
            deps.idGenerator.nextOperationId(),
            updated,
            update.newFingerprint?.visualDescriptor ?: updated.fingerprints.firstOrNull()?.visualDescriptor,
        )
        return if (saveRes.value != null && saveRes.error == null) {
            AppResult.Success(saveRes.value!!)
        } else {
            AppResult.Failure(saveRes.error ?: placeError("PLACE_UPDATE_FAILED", ErrorCategory.DATA_ERROR, "IO"))
        }
    }

    override fun recognizePlace(query: PlaceRecognitionQuery): AppResult<PlaceMatchOutcome> {
        val nowMs = deps.clock.monotonicMillis()
        if (query.queryVisualDescriptor.isEmpty()) {
            val spec = PlaceOutcomeSpec(
                null, RetrievalMatchState.INSUFFICIENT_EVIDENCE, 0.0, nowMs, "EMPTY_DESCRIPTOR",
            )
            return AppResult.Success(buildPlaceOutcome(spec, query))
        }
        return when (val placesRes = loadAllPlaces(query.profileId)) {
            is AppResult.Failure -> placesRes
            is AppResult.Success -> AppResult.Success(evaluatePlaces(placesRes.value, query, nowMs))
        }
    }

    private fun evaluatePlaces(
        places: List<Place>,
        query: PlaceRecognitionQuery,
        nowMs: Long,
    ): PlaceMatchOutcome {
        if (places.isEmpty()) {
            return buildPlaceOutcome(
                PlaceOutcomeSpec(null, RetrievalMatchState.NO_MATCH, 0.0, nowMs, "NO_KNOWN_PLACES"),
                query,
            )
        }
        val scored = places.map { place -> place to scorePlace(place, query) }.sortedByDescending { it.second }
        val top = scored.first()
        val runnerUp = scored.getOrNull(1)
        val ambiguous = runnerUp != null &&
            runnerUp.second >= MIN_PLACE_MATCH_SCORE &&
            (top.second - runnerUp.second) < MIN_PLACE_MARGIN

        val spec = when {
            top.second < MIN_PLACE_MATCH_SCORE -> PlaceOutcomeSpec(
                null, RetrievalMatchState.NO_MATCH, top.second.toDouble(), nowMs, "BELOW_PLACE_THRESHOLD",
            )
            ambiguous -> PlaceOutcomeSpec(
                null, RetrievalMatchState.INSUFFICIENT_EVIDENCE, top.second.toDouble(), nowMs,
                "AMBIGUOUS_CORRIDOR_OR_LIGHTING",
            )
            else -> PlaceOutcomeSpec(
                top.first, RetrievalMatchState.UNIQUE_MATCH, top.second.toDouble(), nowMs, null,
            )
        }
        val outcome = buildPlaceOutcome(spec, query)
        publishPlaceMatch(query, outcome)
        return outcome
    }

    private fun scorePlace(place: Place, query: PlaceRecognitionQuery): Float {
        val bestVisual = place.fingerprints.maxOfOrNull { fp ->
            val raw = MemoryPayloadCodec.cosineSimilarity(query.queryVisualDescriptor, fp.visualDescriptor)
            if (fp.lightingConditionTag.equals(query.lightingConditionTag, ignoreCase = true)) {
                (raw + LIGHTING_BONUS).coerceIn(0f, 1f)
            } else {
                raw
            }
        } ?: 0f

        val landmarkLabels = place.regions.flatMap { it.landmarks }.map { it.label.lowercase() }.toSet()
        val landmarkBonus = if (query.observedLandmarks.isNotEmpty() && landmarkLabels.isNotEmpty()) {
            val hits = query.observedLandmarks.count { it.lowercase() in landmarkLabels }
            (hits.toFloat() / query.observedLandmarks.size.toFloat()) * MAX_LANDMARK_BONUS
        } else {
            0f
        }
        return (bestVisual + landmarkBonus).coerceIn(0f, 1f)
    }

    private data class PlaceOutcomeSpec(
        val matched: Place?,
        val state: RetrievalMatchState,
        val score: Double,
        val nowMs: Long,
        val ambiguityNote: String?,
    )

    private fun buildPlaceOutcome(
        spec: PlaceOutcomeSpec,
        query: PlaceRecognitionQuery,
    ): PlaceMatchOutcome {
        val sensorCaveat = if (query.sensorSample?.authoritativeHeadingClaimed == false) {
            "IMU_HEADING_NOT_AUTHORITATIVE"
        } else {
            null
        }
        val notes = listOfNotNull(spec.ambiguityNote, sensorCaveat).distinct()
        return PlaceMatchOutcome(
            matchedPlace = spec.matched,
            matchState = spec.state,
            confidence = DomainConfidence(
                ConfidenceEvidenceType.PLACE_RECOGNITION, spec.score.coerceIn(0.0, 1.0), false,
            ),
            validity = EvidenceValidity(
                freshness = if (spec.state == RetrievalMatchState.UNIQUE_MATCH) Freshness.FRESH else Freshness.UNKNOWN,
                completeness = if (spec.state == RetrievalMatchState.UNIQUE_MATCH) {
                    EvidenceCompleteness.COMPLETE
                } else {
                    EvidenceCompleteness.PARTIAL
                },
                captureTimeMonotonicMs = query.nowMonotonicMs,
                validUntilMonotonicMs = spec.nowMs + VALIDITY_WINDOW_MS,
                missingOrUncertainReasons = notes,
            ),
            ambiguityNote = spec.ambiguityNote,
        )
    }

    private fun persistPlace(
        opId: com.wameed.vision.core.common.OperationId,
        place: Place,
        vec: FloatArray?,
    ): OperationOutcome<Place> {
        val saveOutcome = deps.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = opId,
                profileId = place.profileId,
                targetId = place.placeId,
                domainType = MemoryDomainType.PLACE_MEMORY,
                structuredPayloadJson = MemoryPayloadCodec.encodePlace(place),
                vectorEmbedding = vec,
            ),
        )
        return if (saveOutcome.error != null || saveOutcome.value == null) {
            OperationOutcome(saveOutcome.executionStatus, null, saveOutcome.error)
        } else {
            OperationOutcome.completed(place)
        }
    }

    private fun loadPlace(profileId: UserProfileId, placeId: String): AppResult<Place?> =
        when (val res = deps.persistence.readRecord(profileId, placeId, MemoryDomainType.PLACE_MEMORY)) {
            is AppResult.Failure -> res
            is AppResult.Success -> {
                val decoded = res.value?.let { MemoryPayloadCodec.decodePlace(it.structuredPayloadJson) }
                AppResult.Success(decoded)
            }
        }

    private fun loadAllPlaces(profileId: UserProfileId): AppResult<List<Place>> =
        when (val idsRes = deps.persistence.listTargets(profileId, MemoryDomainType.PLACE_MEMORY)) {
            is AppResult.Failure -> idsRes
            is AppResult.Success -> readPlacesList(profileId, idsRes.value)
        }

    private fun readPlacesList(profileId: UserProfileId, ids: List<String>): AppResult<List<Place>> {
        val out = mutableListOf<Place>()
        for (id in ids) {
            when (val r = loadPlace(profileId, id)) {
                is AppResult.Failure -> return r
                is AppResult.Success -> r.value?.let { out.add(it) }
            }
        }
        return AppResult.Success(out)
    }

    private fun publishPlaceMatch(query: PlaceRecognitionQuery, outcome: PlaceMatchOutcome) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_PLACE_MATCH,
                producer = PRODUCER_ID,
                sessionId = SessionId("memory-place"),
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = query.nowMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = outcome.validity,
                status = outcome.matchState.name,
                payload = outcome,
            ),
        )
    }

    private fun placeError(code: String, category: ErrorCategory, msg: String): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        source = PRODUCER_ID,
        occurredAtMonotonicMs = deps.clock.monotonicMillis(),
        diagnosticMessage = msg,
    )

    companion object {
        const val PRODUCER_ID = "features.memory.place"
        const val EVENT_PLACE_MATCH = "memory.place.match.evaluated"
        private const val MIN_PLACE_MATCH_SCORE = 0.78f
        private const val MIN_PLACE_MARGIN = 0.08f
        private const val LIGHTING_BONUS = 0.04f
        private const val MAX_LANDMARK_BONUS = 0.12f
        private const val VALIDITY_WINDOW_MS = 5_000L
    }
}
