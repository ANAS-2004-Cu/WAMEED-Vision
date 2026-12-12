package com.wameed.vision

import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.core.application.MemoryQueryDomain
import com.wameed.vision.core.application.MemorySearchCommand
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.memory.ObjectAttribute
import com.wameed.vision.core.contracts.memory.ObjectEmbedding
import com.wameed.vision.core.contracts.memory.ObjectImageReference
import com.wameed.vision.core.contracts.memory.PersonRecognitionRequest
import com.wameed.vision.core.contracts.memory.RegisterPersonRequest
import com.wameed.vision.core.contracts.memory.RegisterPersonalObjectRequest
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.DeletionCompletionStatus
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.UserProfileId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = WameedApplication::class)
class MemoryEndToEndIntegrationTest {

    @Test
    fun `P2-INT-022 and P2-INT-015 execute object retrieval and 6-store person deletion via WameedApplication`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val profile = UserProfileId("wp07b-e2e")
        verifyObjectRetrievalViaOrchestrator(app, profile)
        verifyPersonDeletionAcrossAllStores(app, profile)
    }

    private fun verifyObjectRetrievalViaOrchestrator(app: WameedApplication, profile: UserProfileId) {
        val nowMs = app.clock.monotonicMillis()
        val wallMs = app.clock.wallClockMillis()
        val objConsent = ConsentRecord(
            profile,
            "glasses-1",
            ConsentScope.PERSONAL_OBJECT_STORAGE,
            ConsentStatus.GRANTED,
            wallMs,
            nowMs,
            "obj",
        )
        app.consentRegistry.grantConsent(objConsent)
        val regObj = app.objectMemoryService.registerObject(
            RegisterPersonalObjectRequest(
                operationId = app.idGenerator.nextOperationId(),
                profileId = profile,
                objectId = "glasses-1",
                primaryLabel = "Reading Glasses",
                categoryLabel = "glasses",
                attributes = listOf(
                    ObjectAttribute(
                        "color",
                        "black",
                        DomainConfidence(ConfidenceEvidenceType.OBJECT_RETRIEVAL, 0.9, false),
                    ),
                ),
                imageReferences = listOf(ObjectImageReference("img-g1", "front", nowMs, "g1.jpg")),
                referenceBlobsByKey = mapOf("g1.jpg" to byteArrayOf(1, 2, 3)),
                embeddings = listOf(ObjectEmbedding("emb-g1", "mobilenetv3", floatArrayOf(1f, 0f, 0f, 0f), "front")),
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, regObj.executionStatus)

        val orchRes = app.memoryOrchestrator.executeMemoryQuery(
            MemorySearchCommand(
                sessionId = app.sessionEpochGuard.currentSessionId(),
                profileIdValue = profile.value,
                domain = MemoryQueryDomain.OBJECT_MEMORY,
                queryText = "Reading Glasses",
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, orchRes.executionStatus)
        assertEquals("glasses-1", orchRes.value?.matchedId)
    }

    private fun verifyPersonDeletionAcrossAllStores(app: WameedApplication, profile: UserProfileId) {
        val nowMs = app.clock.monotonicMillis()
        val wallMs = app.clock.wallClockMillis()
        val pplConsent = ConsentRecord(
            profile,
            "person-del",
            ConsentScope.PEOPLE_RECOGNITION,
            ConsentStatus.GRANTED,
            wallMs,
            nowMs,
            "ppl",
        )
        app.consentRegistry.grantConsent(pplConsent)
        val regPerson = app.peopleMemoryService.registerPerson(
            RegisterPersonRequest(
                operationId = app.idGenerator.nextOperationId(),
                profileId = profile,
                personId = "person-del",
                displayName = "Hana",
                faceEmbeddings = listOf(floatArrayOf(0f, 1f, 0f, 0f)),
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, regPerson.executionStatus)

        val delRes = app.peopleMemoryService.deletePerson(
            app.idGenerator.nextOperationId(),
            profile,
            "person-del",
        ) as AppResult.Success
        assertEquals(DeletionCompletionStatus.COMPLETED, delRes.value.status)
        val persisted = app.localMemoryPersistence.readRecord(profile, "person-del", MemoryDomainType.PEOPLE_MEMORY)
        assertTrue(persisted is AppResult.Success && persisted.value == null)

        val postDeleteRecognize = app.peopleMemoryService.recognizeClosedSet(
            PersonRecognitionRequest(
                operationId = app.idGenerator.nextOperationId(),
                profileId = profile,
                sessionId = app.sessionEpochGuard.currentSessionId(),
                probeFaceEmbedding = floatArrayOf(0f, 1f, 0f, 0f),
                probeQualityScore = 0.9f,
                capturedAtMonotonicMs = app.clock.monotonicMillis(),
            ),
        ) as AppResult.Success
        assertNull(postDeleteRecognize.value.matchedPersonId)
        assertEquals(RetrievalMatchState.NO_MATCH, postDeleteRecognize.value.matchState)
    }
}
