package com.wameed.vision.features.memory

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.memory.Landmark
import com.wameed.vision.core.contracts.memory.ObjectAlias
import com.wameed.vision.core.contracts.memory.ObjectAttribute
import com.wameed.vision.core.contracts.memory.ObjectEmbedding
import com.wameed.vision.core.contracts.memory.ObjectImageReference
import com.wameed.vision.core.contracts.memory.ObjectLocationObservation
import com.wameed.vision.core.contracts.memory.ObjectSearchQuery
import com.wameed.vision.core.contracts.memory.PersonRecognitionRequest
import com.wameed.vision.core.contracts.memory.PlaceFingerprint
import com.wameed.vision.core.contracts.memory.PlaceObservationUpdate
import com.wameed.vision.core.contracts.memory.PlaceRecognitionQuery
import com.wameed.vision.core.contracts.memory.PlaceRegion
import com.wameed.vision.core.contracts.memory.RegisterPersonRequest
import com.wameed.vision.core.contracts.memory.RegisterPersonalObjectRequest
import com.wameed.vision.core.contracts.memory.RegisterPlaceRequest
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.CommittedMemoryRecord
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.CoordinatedDeletionPort
import com.wameed.vision.core.contracts.persistence.DeletionCompletionStatus
import com.wameed.vision.core.contracts.persistence.DeletionReceipt
import com.wameed.vision.core.contracts.persistence.DurableSaveStage
import com.wameed.vision.core.contracts.persistence.KeyLifecycleState
import com.wameed.vision.core.contracts.persistence.LocalMemoryPersistencePort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.StartupRecoveryReport
import com.wameed.vision.core.contracts.persistence.StorageStoreKind
import com.wameed.vision.core.contracts.persistence.StoreDeletionAudit
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.persistence.VectorSearchHit
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.platform.SensorSampleReliability
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag
import com.wameed.vision.core.coordination.DefaultEventRouter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MemoryFeaturesTest {

    @Test
    fun `P2-INT-022 and AT-03 match known object from new view while abstaining on unregistered hard negative`() {
        val h = MemoryTestHarness()
        val service = h.objectService()
        grantObjectConsent(h, PROFILE_ALPHA, "keys-1")
        grantObjectConsent(h, PROFILE_ALPHA, "mug-2")
        registerKeysAndMug(h, service)

        val knownNewViewRes = service.searchHybrid(
            ObjectSearchQuery(
                profileId = PROFILE_ALPHA,
                queryLabel = "House Keys",
                queryAttributes = mapOf("color" to "silver"),
                queryVisualVector = floatArrayOf(VEC_QUERY_NEAR, VEC_QUERY_TILT, 0f, 0f),
                liveFrameDetections = listOf(detection("keys", SCORE_DET)),
                liveOcrSnippets = listOf("YALE"),
                nowMonotonicMs = T_BASE + TWO_STEP_MS,
            ),
        ) as AppResult.Success
        assertEquals(RetrievalMatchState.UNIQUE_MATCH, knownNewViewRes.value.matchState)
        assertEquals("keys-1", knownNewViewRes.value.matchedObject?.objectId)
        assertEquals("KNOWN_ITEM_NEW_OBSERVATION", knownNewViewRes.value.observationEvaluation)

        val unregisteredHardNegative = service.searchHybrid(
            ObjectSearchQuery(
                profileId = PROFILE_ALPHA,
                queryLabel = "keys",
                queryAttributes = mapOf("color" to "brass"),
                queryVisualVector = floatArrayOf(VEC_HARD_NEG_X, VEC_HARD_NEG_Y, VEC_HARD_NEG_Z, 0f),
                liveFrameDetections = listOf(detection("keys", SCORE_DET)),
                nowMonotonicMs = T_BASE + THREE_STEP_MS,
            ),
        ) as AppResult.Success
        assertNull(unregisteredHardNegative.value.matchedObject)
        assertEquals("UNREGISTERED_ITEM_CATEGORY_ONLY", unregisteredHardNegative.value.observationEvaluation)
        assertNotNull(unregisteredHardNegative.value.fallbackCategoryDescription)
    }

    private fun registerKeysAndMug(h: MemoryTestHarness, service: DefaultObjectMemoryService) {
        val regKeys = RegisterPersonalObjectRequest(
            operationId = h.ids.nextOperationId(),
            profileId = PROFILE_ALPHA,
            objectId = "keys-1",
            primaryLabel = "House Keys",
            categoryLabel = "keys",
            aliases = listOf(ObjectAlias("المفاتيح", SpeechLanguageTag.EGYPTIAN_ARABIC)),
            attributes = listOf(
                ObjectAttribute("color", "silver", conf(ConfidenceEvidenceType.OBJECT_RETRIEVAL, SCORE_HIGH)),
            ),
            imageReferences = listOf(ObjectImageReference("img-k1", "front", T_BASE, "k1-front.jpg")),
            referenceBlobsByKey = mapOf("k1-front.jpg" to byteArrayOf(BYTE_ONE, BYTE_TWO)),
            embeddings = listOf(ObjectEmbedding("emb-k1", "mobilenetv3", floatArrayOf(1f, 0f, 0f, 0f), "front")),
            ocrTokens = setOf("YALE"),
        )
        assertEquals(ExecutionStatus.COMPLETED, service.registerObject(regKeys).executionStatus)

        val addSideView = service.addReferenceView(
            PROFILE_ALPHA,
            "keys-1",
            ObjectImageReference("img-k2", "angled_low_light", T_BASE + STEP_MS, "k1-side.jpg"),
            byteArrayOf(BYTE_THREE, BYTE_FOUR),
            ObjectEmbedding("emb-k2", "mobilenetv3", floatArrayOf(VEC_STRONG, VEC_MINOR, 0f, 0f), "angled"),
        )
        assertTrue(addSideView is AppResult.Success)

        val mugReg = RegisterPersonalObjectRequest(
            operationId = h.ids.nextOperationId(),
            profileId = PROFILE_ALPHA,
            objectId = "mug-2",
            primaryLabel = "Coffee Mug",
            categoryLabel = "cup",
            attributes = listOf(
                ObjectAttribute("color", "red", conf(ConfidenceEvidenceType.OBJECT_RETRIEVAL, SCORE_HIGH)),
            ),
            embeddings = listOf(ObjectEmbedding("emb-m1", "mobilenetv3", floatArrayOf(0f, 0f, 1f, 0f), "front")),
        )
        assertEquals(ExecutionStatus.COMPLETED, service.registerObject(mugReg).executionStatus)
    }

    @Test
    fun `P2-INT-004 and FR-023 fall back to timestamped lastSeenObservation after live scene change`() {
        val h = MemoryTestHarness()
        val service = h.objectService()
        grantObjectConsent(h, PROFILE_ALPHA, "wallet-1")

        val initialLoc = ObjectLocationObservation(
            observationId = "obs-1",
            relativeDirection = RelativeDirection.LEFT,
            proximityBand = ProximityBand.NEAR,
            placeId = "kitchen",
            observedAtMonotonicMs = T_BASE,
            observedAtWallClockMs = WALL_BASE,
            validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, T_BASE, T_BASE + VALID_TTL_MS),
        )
        service.registerObject(
            RegisterPersonalObjectRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                objectId = "wallet-1",
                primaryLabel = "Brown Wallet",
                categoryLabel = "wallet",
                attributes = listOf(
                    ObjectAttribute("color", "brown", conf(ConfidenceEvidenceType.OBJECT_RETRIEVAL, SCORE_HIGH)),
                ),
                embeddings = listOf(ObjectEmbedding("emb-w1", "mobilenetv3", floatArrayOf(0f, 1f, 0f, 0f), "front")),
                initialObservation = initialLoc,
            ),
        )

        val afterSceneChange = service.searchHybrid(
            ObjectSearchQuery(
                profileId = PROFILE_ALPHA,
                queryLabel = "Brown Wallet",
                queryAttributes = mapOf("color" to "brown"),
                queryVisualVector = floatArrayOf(0f, 1f, 0f, 0f),
                liveFrameDetections = listOf(detection("chair", SCORE_DET)),
                nowMonotonicMs = T_BASE + SCENE_LATER_MS,
            ),
        ) as AppResult.Success

        assertEquals(RetrievalMatchState.UNIQUE_MATCH, afterSceneChange.value.matchState)
        assertFalse(afterSceneChange.value.inCurrentLiveScene)
        val lastSeen = afterSceneChange.value.lastSeenObservation
        assertNotNull(lastSeen)
        assertEquals(T_BASE, lastSeen?.observedAtMonotonicMs)
        assertEquals(Freshness.STALE, lastSeen?.validity?.freshness)
    }

    @Test
    fun `P2-INT-020 blocks late person identity leak when consent is revoked during active processing`() {
        val h = MemoryTestHarness()
        h.grantConsent(PROFILE_ALPHA, "person-1", ConsentScope.PEOPLE_RECOGNITION)

        var serviceRef: ConsentGatedPeopleMemoryService? = null
        val service = h.peopleService {
            h.consent.revokeConsent(PROFILE_ALPHA, "person-1", ConsentScope.PEOPLE_RECOGNITION)
            assertNotNull(serviceRef)
        }.also { serviceRef = it }

        val regRes = service.registerPerson(
            RegisterPersonRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                personId = "person-1",
                displayName = "Omar",
                faceEmbeddings = listOf(floatArrayOf(1f, 0f, 0f, 0f)),
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, regRes.executionStatus)

        val matchRes = service.recognizeClosedSet(
            PersonRecognitionRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                sessionId = SessionId("sess-1"),
                probeFaceEmbedding = floatArrayOf(1f, 0f, 0f, 0f),
                probeQualityScore = SCORE_HIGH.toFloat(),
                capturedAtMonotonicMs = T_BASE + STEP_MS,
            ),
        ) as AppResult.Success

        assertNull(matchRes.value.matchedPersonId)
        assertNull(matchRes.value.displayName)
        assertEquals(RetrievalMatchState.INSUFFICIENT_EVIDENCE, matchRes.value.matchState)
        assertEquals("CONSENT_REVOKED_DURING_RECOGNITION", matchRes.value.rejectionReason)
    }

    @Test
    fun `AT-04 and P2-INT-015 reject unregistered strangers and delete person across all 6 stores`() {
        val h = MemoryTestHarness()
        val service = h.peopleService()
        h.grantConsent(PROFILE_ALPHA, "person-1", ConsentScope.PEOPLE_RECOGNITION)

        service.registerPerson(
            RegisterPersonRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                personId = "person-1",
                displayName = "Nour",
                faceEmbeddings = listOf(floatArrayOf(1f, 0f, 0f, 0f)),
            ),
        )

        val strangerRes = service.recognizeClosedSet(
            PersonRecognitionRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                sessionId = SessionId("sess-2"),
                probeFaceEmbedding = floatArrayOf(0f, 0f, 1f, 0f),
                probeQualityScore = SCORE_HIGH.toFloat(),
                capturedAtMonotonicMs = T_BASE,
            ),
        ) as AppResult.Success
        assertNull(strangerRes.value.matchedPersonId)
        assertEquals(RetrievalMatchState.NO_MATCH, strangerRes.value.matchState)

        val delRes = service.deletePerson(h.ids.nextOperationId(), PROFILE_ALPHA, "person-1") as AppResult.Success
        assertEquals(DeletionCompletionStatus.COMPLETED, delRes.value.status)
        assertEquals(SIX_STORES, delRes.value.storeAudits.size)
        assertTrue(delRes.value.storeAudits.all { it.deleted })

        val afterDelete = service.recognizeClosedSet(
            PersonRecognitionRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                sessionId = SessionId("sess-2"),
                probeFaceEmbedding = floatArrayOf(1f, 0f, 0f, 0f),
                probeQualityScore = SCORE_HIGH.toFloat(),
                capturedAtMonotonicMs = T_BASE + STEP_MS,
            ),
        ) as AppResult.Success
        assertNull(afterDelete.value.matchedPersonId)
    }

    @Test
    fun `AT-05 and SC-09 support incremental place maps lighting changes and ambiguous corridor abstention`() {
        val h = MemoryTestHarness()
        val service = h.placeService()
        grantPlaceConsent(h, PROFILE_ALPHA, "place-home")
        grantPlaceConsent(h, PROFILE_ALPHA, "place-hall-b")
        registerAndUpdateHomePlace(h, service)

        val motion = MotionSample(
            sessionId = SessionId("sess-place"),
            sampleSequence = 1L,
            captureTimeMonotonicMs = T_BASE,
            reliability = SensorSampleReliability.VALID_CALIBRATED,
            authoritativeHeadingClaimed = false,
        )
        val lowLightMatch = service.recognizePlace(
            PlaceRecognitionQuery(
                profileId = PROFILE_ALPHA,
                queryVisualDescriptor = floatArrayOf(VEC_STRONG, VEC_MINOR, 0f, 0f),
                sensorSample = motion,
                observedLandmarks = listOf("coat_hook"),
                lightingConditionTag = "LOW_LIGHT",
                nowMonotonicMs = T_BASE + TWO_STEP_MS,
            ),
        ) as AppResult.Success
        assertEquals(RetrievalMatchState.UNIQUE_MATCH, lowLightMatch.value.matchState)
        assertEquals("place-home", lowLightMatch.value.matchedPlace?.placeId)
        val uncertaintyReasons = lowLightMatch.value.validity.missingOrUncertainReasons
        assertTrue("IMU_HEADING_NOT_AUTHORITATIVE" in uncertaintyReasons)

        registerLookalikeCorridor(h, service)
        val ambiguousCorridor = service.recognizePlace(
            PlaceRecognitionQuery(
                profileId = PROFILE_ALPHA,
                queryVisualDescriptor = floatArrayOf(VEC_STRONG, VEC_MINOR, 0f, 0f),
                lightingConditionTag = "LOW_LIGHT",
                nowMonotonicMs = T_BASE + THREE_STEP_MS,
            ),
        ) as AppResult.Success
        assertNull(ambiguousCorridor.value.matchedPlace)
        assertEquals(RetrievalMatchState.INSUFFICIENT_EVIDENCE, ambiguousCorridor.value.matchState)
        assertEquals("AMBIGUOUS_CORRIDOR_OR_LIGHTING", ambiguousCorridor.value.ambiguityNote)
    }

    private fun registerAndUpdateHomePlace(h: MemoryTestHarness, service: DefaultPlaceMemoryService) {
        val regRes = service.registerPlace(
            RegisterPlaceRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                placeId = "place-home",
                name = "Apartment Entry",
                initialRegion = PlaceRegion(
                    "reg-1",
                    "Foyer",
                    listOf(Landmark("lm-1", "shoe_rack", HazardCategoryHint.GENERAL_OBSTACLE)),
                ),
                initialFingerprint = PlaceFingerprint("fp-day", floatArrayOf(1f, 0f, 0f, 0f), null, "DAYLIGHT"),
            ),
        )
        assertEquals(1, regRes.value?.currentMapVersion?.versionNumber)

        val updated = service.addIncrementalObservation(
            PlaceObservationUpdate(
                profileId = PROFILE_ALPHA,
                placeId = "place-home",
                newRegion = PlaceRegion(
                    "reg-2",
                    "Hallway",
                    listOf(Landmark("lm-2", "coat_hook", HazardCategoryHint.GENERAL_OBSTACLE)),
                ),
                newFingerprint = PlaceFingerprint(
                    "fp-night",
                    floatArrayOf(VEC_STRONG, VEC_MINOR, 0f, 0f),
                    null,
                    "LOW_LIGHT",
                ),
            ),
        ) as AppResult.Success
        assertEquals(2, updated.value.currentMapVersion.versionNumber)
    }

    private fun registerLookalikeCorridor(h: MemoryTestHarness, service: DefaultPlaceMemoryService) {
        val fpCorridor = PlaceFingerprint(
            "fp-b",
            floatArrayOf(VEC_STRONG, VEC_MINOR, 0f, 0f),
            null,
            "LOW_LIGHT",
        )
        service.registerPlace(
            RegisterPlaceRequest(
                operationId = h.ids.nextOperationId(),
                profileId = PROFILE_ALPHA,
                placeId = "place-hall-b",
                name = "Office Corridor",
                initialRegion = PlaceRegion(
                    "reg-b",
                    "North",
                    listOf(Landmark("lm-b", "elevator", HazardCategoryHint.DOOR)),
                ),
                initialFingerprint = fpCorridor,
            ),
        )
    }

    private fun grantObjectConsent(h: MemoryTestHarness, profileId: UserProfileId, targetId: String) {
        h.grantConsent(profileId, targetId, ConsentScope.PERSONAL_OBJECT_STORAGE)
    }

    private fun grantPlaceConsent(h: MemoryTestHarness, profileId: UserProfileId, targetId: String) {
        h.grantConsent(profileId, targetId, ConsentScope.PLACE_MEMORY)
    }

    private fun conf(type: ConfidenceEvidenceType, score: Double) = DomainConfidence(type, score, false)

    private fun detection(label: String, score: Double) = DetectedObjectObservation(
        observationId = "det-$label",
        label = label,
        categoryHint = HazardCategoryHint.GENERAL_OBSTACLE,
        confidence = conf(ConfidenceEvidenceType.OBJECT_DETECTION, score),
        boundingBox = NormalizedBoundingBox(BOX_MIN, BOX_MIN, BOX_MAX, BOX_MAX),
        captureTimeMonotonicMs = T_BASE,
        sourceSequence = 1L,
    )

    companion object {
        private val PROFILE_ALPHA = UserProfileId("user-alpha")
        private const val T_BASE = 10_000L
        private const val WALL_BASE = 1_700_000_000_000L
        private const val STEP_MS = 500L
        private const val TWO_STEP_MS = 1_000L
        private const val THREE_STEP_MS = 1_500L
        private const val VALID_TTL_MS = 2_000L
        private const val SCENE_LATER_MS = 6_000L
        private const val SCORE_HIGH = 0.92
        private const val SCORE_DET = 0.85
        private const val VEC_STRONG = 0.96f
        private const val VEC_MINOR = 0.28f
        private const val VEC_QUERY_NEAR = 0.94f
        private const val VEC_QUERY_TILT = 0.34f
        private const val VEC_HARD_NEG_X = 0.25f
        private const val VEC_HARD_NEG_Y = 0.25f
        private const val VEC_HARD_NEG_Z = 0.93f
        private const val BYTE_ONE: Byte = 1
        private const val BYTE_TWO: Byte = 2
        private const val BYTE_THREE: Byte = 3
        private const val BYTE_FOUR: Byte = 4
        private const val BOX_MIN = 0.2f
        private const val BOX_MAX = 0.6f
        private const val SIX_STORES = 6
    }
}

private class MemoryTestHarness {
    val clock: Clock = FakeClock(initialMonotonicMs = 10_000L, initialWallClockMs = 1_700_000_000_000L)
    val ids = DeterministicIdGenerator("memtest")
    val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
    val consent = InMemoryConsentRegistry()
    val vector = InMemoryVectorIndex()
    val persistence = InMemoryPersistenceAndDeletion(clock, consent, vector)

    fun grantConsent(profileId: UserProfileId, subjectId: String, scope: ConsentScope) {
        val record = ConsentRecord(
            profileId = profileId,
            subjectId = subjectId,
            scope = scope,
            status = ConsentStatus.GRANTED,
            updatedAtWallClockMs = clock.wallClockMillis(),
            updatedAtMonotonicMs = clock.monotonicMillis(),
            purposeNote = "test",
        )
        consent.grantConsent(record)
    }

    fun objectService() = DefaultObjectMemoryService(
        ObjectMemoryCollaborators(clock, ids, persistence, persistence, vector, eventRouter = router),
    )

    fun peopleService(onBeforeCommit: (OperationId) -> Unit = {}) = ConsentGatedPeopleMemoryService(
        PeopleMemoryCollaborators(clock, ids, consent, persistence, persistence, vector, router, onBeforeCommit),
    )

    fun placeService() = DefaultPlaceMemoryService(
        PlaceMemoryCollaborators(clock, ids, persistence, vector, router),
    )
}

private class InMemoryConsentRegistry : ConsentRegistryPort {
    private val records = LinkedHashMap<String, ConsentRecord>()
    private val revocations = MutableStateFlow<ConsentRecord?>(null)

    private fun key(p: UserProfileId, s: String, scope: ConsentScope) = "${p.value}::$s::${scope.name}"

    override fun grantConsent(record: ConsentRecord): AppResult<ConsentRecord> {
        records[key(record.profileId, record.subjectId, record.scope)] = record
        return AppResult.Success(record)
    }

    override fun revokeConsent(
        profileId: UserProfileId,
        subjectId: String,
        scope: ConsentScope,
    ): AppResult<ConsentRecord> {
        val prev = records[key(profileId, subjectId, scope)]
        val revoked = ConsentRecord(
            profileId,
            subjectId,
            scope,
            ConsentStatus.REVOKED,
            (prev?.updatedAtWallClockMs ?: 0L) + 1L,
            (prev?.updatedAtMonotonicMs ?: 0L) + 1L,
            prev?.purposeNote ?: "revoked",
        )
        records[key(profileId, subjectId, scope)] = revoked
        revocations.value = revoked
        return AppResult.Success(revoked)
    }

    override fun isConsentActive(profileId: UserProfileId, subjectId: String, scope: ConsentScope): Boolean =
        records[key(profileId, subjectId, scope)]?.status == ConsentStatus.GRANTED

    override fun getConsent(profileId: UserProfileId, subjectId: String, scope: ConsentScope): ConsentRecord? =
        records[key(profileId, subjectId, scope)]

    override fun revocationEvents(): StateFlow<ConsentRecord?> = revocations.asStateFlow()
}

private class InMemoryVectorIndex : LocalVectorIndexPort {
    private val vectors = LinkedHashMap<String, Triple<UserProfileId, MemoryDomainType, FloatArray>>()

    private fun key(p: UserProfileId, d: MemoryDomainType, id: String) = "${p.value}::${d.name}::$id"

    override fun upsert(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        itemId: String,
        vector: FloatArray,
        metadata: Map<String, String>,
    ): AppResult<Unit> {
        vectors[key(profileId, domainType, itemId)] = Triple(profileId, domainType, vector.copyOf())
        return AppResult.Success(Unit)
    }

    override fun search(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        queryVector: FloatArray,
        topK: Int,
    ): AppResult<List<VectorSearchHit>> {
        val hits = vectors.entries
            .filter { it.value.first == profileId && it.value.second == domainType }
            .map { entry ->
                val id = entry.key.substringAfterLast("::")
                val score = MemoryPayloadCodec.cosineSimilarity(queryVector, entry.value.third)
                VectorSearchHit(id, profileId, domainType, score)
            }
            .sortedByDescending { it.similarityScore }
            .take(topK)
        return AppResult.Success(hits)
    }

    override fun delete(profileId: UserProfileId, domainType: MemoryDomainType, itemId: String): AppResult<Boolean> =
        AppResult.Success(vectors.remove(key(profileId, domainType, itemId)) != null)

    override fun contains(profileId: UserProfileId, domainType: MemoryDomainType, itemId: String): Boolean =
        vectors.containsKey(key(profileId, domainType, itemId))
}

private class InMemoryPersistenceAndDeletion(
    private val clock: Clock,
    private val consent: ConsentRegistryPort,
    private val vectorIndex: InMemoryVectorIndex,
) : LocalMemoryPersistencePort, CoordinatedDeletionPort {
    private val records = LinkedHashMap<String, CommittedMemoryRecord>()
    private val blobs = LinkedHashMap<String, ByteArray>()
    private val quarantined = HashSet<String>()
    private val receipts = LinkedHashMap<String, DeletionReceipt>()

    private fun key(p: UserProfileId, d: MemoryDomainType, t: String) = "${p.value}::${d.name}::$t"

    override fun recoverOnStartup(): AppResult<StartupRecoveryReport> =
        AppResult.Success(StartupRecoveryReport(emptyList(), quarantined.toSet(), KeyLifecycleState.READY))

    override fun saveAtomic(request: AtomicMemoryWriteRequest): OperationOutcome<CommittedMemoryRecord> {
        val scope = when (request.domainType) {
            MemoryDomainType.OBJECT_MEMORY -> ConsentScope.PERSONAL_OBJECT_STORAGE
            MemoryDomainType.PEOPLE_MEMORY -> ConsentScope.PEOPLE_RECOGNITION
            MemoryDomainType.PLACE_MEMORY -> ConsentScope.PLACE_MEMORY
        }
        if (!consent.isConsentActive(request.profileId, request.consentSubjectId, scope)) {
            return OperationOutcome.rejected(
                DomainError(
                    errorCode = "CONSENT_REQUIRED",
                    category = ErrorCategory.PERMISSION_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.REJECT,
                    source = "test.persistence",
                    occurredAtMonotonicMs = clock.monotonicMillis(),
                    diagnosticMessage = "Consent missing",
                ),
            )
        }
        val k = key(request.profileId, request.domainType, request.targetId)
        request.binaryBlobsByName.forEach { (name, bytes) -> blobs["$k::$name"] = bytes.copyOf() }
        request.vectorEmbedding?.let { vectorIndex.upsert(request.profileId, request.domainType, request.targetId, it) }
        val committed = CommittedMemoryRecord(
            request.operationId,
            request.profileId,
            request.targetId,
            request.domainType,
            request.structuredPayloadJson,
            request.binaryBlobsByName.keys,
            DurableSaveStage.COMMITTED,
            clock.wallClockMillis(),
            clock.monotonicMillis(),
        )
        records[k] = committed
        return OperationOutcome.completed(committed)
    }

    override fun readRecord(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<CommittedMemoryRecord?> {
        val k = key(profileId, domainType, targetId)
        return AppResult.Success(if (k in quarantined) null else records[k])
    }

    override fun readBlob(
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
        blobName: String,
    ): AppResult<ByteArray?> = AppResult.Success(blobs["${key(profileId, domainType, targetId)}::$blobName"])

    override fun listTargets(profileId: UserProfileId, domainType: MemoryDomainType): AppResult<List<String>> {
        val prefix = "${profileId.value}::${domainType.name}::"
        val ids = records.keys.filter { it.startsWith(prefix) && it !in quarantined }.map { it.removePrefix(prefix) }
        return AppResult.Success(ids)
    }

    override fun deleteTargetAcrossAllStores(
        operationId: OperationId,
        profileId: UserProfileId,
        targetId: String,
        domainType: MemoryDomainType,
    ): AppResult<DeletionReceipt> {
        val k = key(profileId, domainType, targetId)
        records.remove(k)
        blobs.keys.removeAll { it.startsWith("$k::") }
        vectorIndex.delete(profileId, domainType, targetId)
        val audits = StorageStoreKind.entries.map { StoreDeletionAudit(it, deleted = true) }
        val receipt = DeletionReceipt(
            operationId,
            profileId,
            targetId,
            domainType,
            DeletionCompletionStatus.COMPLETED,
            audits,
            quarantinedFromRetrieval = false,
        )
        receipts["${profileId.value}::$targetId"] = receipt
        return AppResult.Success(receipt)
    }

    override fun isQuarantined(profileId: UserProfileId, targetId: String, domainType: MemoryDomainType): Boolean =
        key(profileId, domainType, targetId) in quarantined

    override fun lastReceipt(profileId: UserProfileId, targetId: String): DeletionReceipt? =
        receipts["${profileId.value}::$targetId"]
}
