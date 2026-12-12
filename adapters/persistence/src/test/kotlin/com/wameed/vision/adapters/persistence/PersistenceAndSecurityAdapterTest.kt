package com.wameed.vision.adapters.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.DeletionCompletionStatus
import com.wameed.vision.core.contracts.persistence.KeyLifecycleState
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.StorageStoreKind
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.coordination.DefaultEventRouter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PersistenceAndSecurityAdapterTest {

    private lateinit var context: Context
    private lateinit var vaultRootPath: String

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val testDir = File(context.filesDir, "wp07a_test_${System.nanoTime()}")
        testDir.mkdirs()
        vaultRootPath = testDir.absolutePath
    }

    @Test
    fun `P2-INT-010 process death purges staging and keeps committed data without premature event`() {
        var crashOnOp: OperationId? = null
        val h1 = createHarness(
            faultController = object : VaultFaultController {
                override fun onBeforeCommit(operationId: OperationId) {
                    if (operationId == crashOnOp) {
                        throw SimulatedProcessDeathException("Simulated SIGKILL during atomic save")
                    }
                }
            },
        )
        grantScope(h1, PROFILE_A, "item-committed", ConsentScope.PERSONAL_OBJECT_STORAGE)
        grantScope(h1, PROFILE_A, "item-crashed", ConsentScope.PERSONAL_OBJECT_STORAGE)

        val okOutcome = h1.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = OperationId("op-ok"),
                profileId = PROFILE_A,
                targetId = "item-committed",
                domainType = MemoryDomainType.OBJECT_MEMORY,
                structuredPayloadJson = """{"name":"house_keys"}""",
                binaryBlobsByName = mapOf("ref.jpg" to byteArrayOf(1, 2, 3, 4)),
                vectorEmbedding = floatArrayOf(1f, 0f, 0f),
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, okOutcome.executionStatus)
        assertEquals(1L, h1.router.metrics().totalPublished)

        crashOnOp = OperationId("op-crash")
        val crashed = runCatching {
            h1.persistence.saveAtomic(
                AtomicMemoryWriteRequest(
                    operationId = OperationId("op-crash"),
                    profileId = PROFILE_A,
                    targetId = "item-crashed",
                    domainType = MemoryDomainType.OBJECT_MEMORY,
                    structuredPayloadJson = """{"name":"wallet"}""",
                    binaryBlobsByName = mapOf("ref_crash.jpg" to byteArrayOf(9, 8, 7)),
                ),
            )
        }
        assertTrue(crashed.exceptionOrNull() is SimulatedProcessDeathException)
        assertEquals(1L, h1.router.metrics().totalPublished)

        // Simulate cold restart sharing the same master backend & directory
        val h2 = createHarness(sharedBackend = h1.masterBackend)
        val report = (h2.persistence.recoverOnStartup() as AppResult.Success).value
        assertEquals(1, report.purgedStagingOperations.size)
        assertEquals(KeyLifecycleState.READY, report.keyState)

        val committedRead = (
            h2.persistence.readRecord(PROFILE_A, "item-committed", MemoryDomainType.OBJECT_MEMORY) as AppResult.Success
            ).value
        assertNotNull(committedRead)
        assertEquals("""{"name":"house_keys"}""", committedRead?.structuredPayloadJson)
        val missingCrashed = (
            h2.persistence.readRecord(PROFILE_A, "item-crashed", MemoryDomainType.OBJECT_MEMORY) as AppResult.Success
            ).value
        assertNull(missingCrashed)
    }

    @Test
    fun `P2-INT-021 coordinated 6-store deletion removes cleanly and quarantines on store fault`() {
        var failStore: StorageStoreKind? = null
        val h = createHarness(
            faultController = object : VaultFaultController {
                override fun shouldFailDelete(storeKind: StorageStoreKind): Boolean = storeKind == failStore
            },
        )
        grantScope(h, PROFILE_A, "person-1", ConsentScope.PEOPLE_RECOGNITION)
        grantScope(h, PROFILE_A, "person-2", ConsentScope.PEOPLE_RECOGNITION)

        saveFullSample(h, PROFILE_A, "person-1", MemoryDomainType.PEOPLE_MEMORY, floatArrayOf(1f, 0f, 0f))
        saveFullSample(h, PROFILE_A, "person-2", MemoryDomainType.PEOPLE_MEMORY, floatArrayOf(0f, 1f, 0f))

        // Case A: clean deletion across all 6 stores
        val cleanReceipt = (
            h.persistence.deleteTargetAcrossAllStores(
                OperationId("del-1"), PROFILE_A, "person-1", MemoryDomainType.PEOPLE_MEMORY,
            ) as AppResult.Success
            ).value
        assertEquals(DeletionCompletionStatus.COMPLETED, cleanReceipt.status)
        assertEquals(6, cleanReceipt.storeAudits.size)
        assertTrue(cleanReceipt.storeAudits.all { it.deleted })
        assertFalse(cleanReceipt.quarantinedFromRetrieval)

        // Case B: injected failure in VECTOR_INDEX triggers DELETION_INCOMPLETE quarantine
        failStore = StorageStoreKind.VECTOR_INDEX
        val incompleteReceipt = (
            h.persistence.deleteTargetAcrossAllStores(
                OperationId("del-2"), PROFILE_A, "person-2", MemoryDomainType.PEOPLE_MEMORY,
            ) as AppResult.Success
            ).value
        assertEquals(DeletionCompletionStatus.DELETION_INCOMPLETE, incompleteReceipt.status)
        assertTrue(incompleteReceipt.quarantinedFromRetrieval)
        assertTrue(h.persistence.isQuarantined(PROFILE_A, "person-2", MemoryDomainType.PEOPLE_MEMORY))
        assertTrue(
            incompleteReceipt.storeAudits.any {
                it.storeKind == StorageStoreKind.VECTOR_INDEX && !it.deleted && "person-2" in it.remainingArtifactIds
            },
        )

        val hits = (
            h.vectorIndex.search(PROFILE_A, MemoryDomainType.PEOPLE_MEMORY, floatArrayOf(0f, 1f, 0f))
                as AppResult.Success
            ).value
        assertTrue(hits.isEmpty())
        assertTrue(h.persistence.readRecord(PROFILE_A, "person-2", MemoryDomainType.PEOPLE_MEMORY) is AppResult.Failure)
    }

    @Test
    fun `FR-054 envelope encryption protects at rest and fails closed on tampering or key loss`() {
        val h = createHarness()
        grantScope(h, PROFILE_A, "secret-obj", ConsentScope.PERSONAL_OBJECT_STORAGE)
        val secretPhrase = "secret-keys-location-hallway-drawer"
        h.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = OperationId("op-enc"),
                profileId = PROFILE_A,
                targetId = "secret-obj",
                domainType = MemoryDomainType.OBJECT_MEMORY,
                structuredPayloadJson = """{"note":"$secretPhrase"}""",
            ),
        )

        // Verify zero plaintext exists on disk
        val allVaultFiles = File(vaultRootPath, "wameed_vault").walkTopDown().filter { it.isFile }.toList()
        assertTrue(allVaultFiles.isNotEmpty())
        assertTrue(allVaultFiles.none { file -> file.readText().contains(secretPhrase) })

        // Tamper with encrypted record file -> DECRYPTION_FAILED_FAIL_CLOSED
        val recordFile = allVaultFiles.first { it.name == "record.json.enc" }
        val bytes = recordFile.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0xFF).toByte()
        recordFile.writeBytes(bytes)
        val tamperRead = h.persistence.readRecord(PROFILE_A, "secret-obj", MemoryDomainType.OBJECT_MEMORY)
        assertTrue(tamperRead is AppResult.Failure)
        assertEquals(KeyLifecycleState.DECRYPTION_FAILED_FAIL_CLOSED, h.cipher.keyLifecycleState.value)

        // Simulate master key loss -> fail closed WITHOUT regenerating a new DEK
        h.cipher.simulateMasterKeyLossForFailClosedTest()
        val reopenedCipher = AndroidKeystoreEnvelopeCipher(context, h.clock, KEY_ALIAS, h.masterBackend)
        assertTrue(reopenedCipher.ensureReady() is AppResult.Failure)
        assertEquals(KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED, reopenedCipher.keyLifecycleState.value)
    }

    @Test
    fun `FR-053 user profiles are isolated and PEOPLE_MEMORY is separated from OBJECT_MEMORY`() {
        val h = createHarness()
        grantScope(h, PROFILE_A, "keys-1", ConsentScope.PERSONAL_OBJECT_STORAGE)
        grantScope(h, PROFILE_A, "person-ali", ConsentScope.PEOPLE_RECOGNITION)

        saveFullSample(h, PROFILE_A, "keys-1", MemoryDomainType.OBJECT_MEMORY, floatArrayOf(1f, 0f, 0f))
        saveFullSample(h, PROFILE_A, "person-ali", MemoryDomainType.PEOPLE_MEMORY, floatArrayOf(0f, 1f, 0f))

        val crossRead = (
            h.persistence.readRecord(PROFILE_B, "keys-1", MemoryDomainType.OBJECT_MEMORY) as AppResult.Success
            ).value
        assertNull(crossRead)
        val crossList = (
            h.persistence.listTargets(PROFILE_B, MemoryDomainType.OBJECT_MEMORY) as AppResult.Success
            ).value
        assertTrue(crossList.isEmpty())

        // Cross-domain query in OBJECT_MEMORY must not surface PEOPLE_MEMORY embeddings
        val objectHits = (
            h.vectorIndex.search(PROFILE_A, MemoryDomainType.OBJECT_MEMORY, floatArrayOf(0f, 1f, 0f))
                as AppResult.Success
            ).value
        assertTrue(objectHits.none { it.itemId == "person-ali" })

        val blob = (
            h.persistence.readBlob(PROFILE_A, "keys-1", MemoryDomainType.OBJECT_MEMORY, "ref.jpg")
                as AppResult.Success
            ).value
        assertArrayEquals(byteArrayOf(7, 8, 9), blob)
    }

    @Test
    fun `FR-055 consent grant and immediate revocation block access and emit revocation event`() {
        val h = createHarness()
        // Save without consent -> REJECTED with PERMISSION_ERROR
        val deniedWrite = h.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = OperationId("op-noconsent"),
                profileId = PROFILE_A,
                targetId = "person-no",
                domainType = MemoryDomainType.PEOPLE_MEMORY,
                structuredPayloadJson = """{"name":"Anon"}""",
            ),
        )
        assertEquals(ExecutionStatus.REJECTED, deniedWrite.executionStatus)
        assertEquals(ErrorCategory.PERMISSION_ERROR, deniedWrite.error?.category)

        grantScope(h, PROFILE_A, "person-ok", ConsentScope.PEOPLE_RECOGNITION)
        val allowedWrite = h.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = OperationId("op-consent"),
                profileId = PROFILE_A,
                targetId = "person-ok",
                domainType = MemoryDomainType.PEOPLE_MEMORY,
                structuredPayloadJson = """{"name":"Omar"}""",
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, allowedWrite.executionStatus)

        h.consent.revokeConsent(PROFILE_A, "person-ok", ConsentScope.PEOPLE_RECOGNITION)
        assertEquals(ConsentStatus.REVOKED, h.consent.revocationEvents().value?.status)
        assertFalse(h.consent.isConsentActive(PROFILE_A, "person-ok", ConsentScope.PEOPLE_RECOGNITION))
        val postRevokeRead = h.persistence.readRecord(PROFILE_A, "person-ok", MemoryDomainType.PEOPLE_MEMORY)
        assertTrue(postRevokeRead is AppResult.Failure)
    }

    private fun saveFullSample(
        h: TestHarness,
        profileId: UserProfileId,
        targetId: String,
        domain: MemoryDomainType,
        vector: FloatArray,
    ) {
        val res = h.persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = h.ids.nextOperationId(),
                profileId = profileId,
                targetId = targetId,
                domainType = domain,
                structuredPayloadJson = """{"id":"$targetId"}""",
                binaryBlobsByName = mapOf("ref.jpg" to byteArrayOf(7, 8, 9), "emb_0.emb" to byteArrayOf(1, 3, 5)),
                vectorEmbedding = vector,
                tempArtifactNames = setOf("scratch_crop"),
                cacheEntries = mapOf("thumb" to byteArrayOf(2, 4)),
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, res.executionStatus)
    }

    private fun grantScope(h: TestHarness, profileId: UserProfileId, subjectId: String, scope: ConsentScope) {
        h.consent.grantConsent(
            ConsentRecord(
                profileId = profileId,
                subjectId = subjectId,
                scope = scope,
                status = ConsentStatus.GRANTED,
                updatedAtWallClockMs = h.clock.wallClockMillis(),
                updatedAtMonotonicMs = h.clock.monotonicMillis(),
                purposeNote = "USER_EXPLICIT_GRANT",
            ),
        )
    }

    private fun createHarness(
        faultController: VaultFaultController = object : VaultFaultController {},
        sharedBackend: MasterKeyBackend = AndroidOrJvmMasterKeyBackend(),
    ): TestHarness {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("per")
        val cipher = AndroidKeystoreEnvelopeCipher(context, clock, KEY_ALIAS, sharedBackend)
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val vault = AtomicEncryptedFileVault(vaultRootPath, cipher, clock, faultController)
        val consent = EncryptedConsentRegistry(vaultRootPath, cipher, clock, ids, router)
        val vectorIndex = BoundedLocalVectorIndexAdapter(vaultRootPath, cipher, clock, vault, faultController)
        val persistence = TransactionalLocalPersistenceAdapter(
            PersistenceAdapterCollaborators(clock, ids, cipher, consent, vault, vectorIndex, router),
        )
        return TestHarness(clock, ids, sharedBackend, cipher, consent, vectorIndex, persistence, router)
    }

    private data class TestHarness(
        val clock: FakeClock,
        val ids: DeterministicIdGenerator,
        val masterBackend: MasterKeyBackend,
        val cipher: AndroidKeystoreEnvelopeCipher,
        val consent: EncryptedConsentRegistry,
        val vectorIndex: BoundedLocalVectorIndexAdapter,
        val persistence: TransactionalLocalPersistenceAdapter,
        val router: DefaultEventRouter,
    )

    companion object {
        private val PROFILE_A = UserProfileId("profile-a")
        private val PROFILE_B = UserProfileId("profile-b")
        private const val KEY_ALIAS = "wp07a_test_master_key"
    }
}
