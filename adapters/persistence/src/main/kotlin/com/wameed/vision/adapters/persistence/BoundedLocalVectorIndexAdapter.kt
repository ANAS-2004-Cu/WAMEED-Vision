package com.wameed.vision.adapters.persistence

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.StorageStoreKind
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.persistence.VectorSearchHit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * Bounded encrypted local vector index implementing [LocalVectorIndexPort] (`P3-OD-06`, `FR-027`, `FR-031`).
 *
 * Maintains strict profile + memory-domain partitioning (`OBJECT_MEMORY` cannot read `PEOPLE_MEMORY`),
 * persists encrypted namespace snapshots at rest, and respects deletion-incomplete quarantine filters.
 */
class BoundedLocalVectorIndexAdapter internal constructor(
    rootDirPath: String,
    private val cipher: EncryptionKeyProviderPort,
    private val clock: Clock,
    private val vault: AtomicEncryptedFileVault? = null,
    private val faultController: VaultFaultController = object : VaultFaultController {},
    private val maxItemsPerNamespace: Int = DEFAULT_MAX_ITEMS_PER_NAMESPACE,
) : LocalVectorIndexPort {

    constructor(
        rootDirPath: String,
        cipher: EncryptionKeyProviderPort,
        clock: Clock,
        vault: AtomicEncryptedFileVault? = null,
    ) : this(rootDirPath, cipher, clock, vault, object : VaultFaultController {}, DEFAULT_MAX_ITEMS_PER_NAMESPACE)

    private data class StoredVectorEntry(
        val vector: FloatArray,
        val metadata: Map<String, String>,
    )

    private data class NamespaceKey(
        val profileId: UserProfileId,
        val domainType: MemoryDomainType,
    )

    private val indexDir = File(rootDirPath, "wameed_vault/vector_index").apply { mkdirs() }
    private val lock = Any()
    private val namespaces = HashMap<NamespaceKey, LinkedHashMap<String, StoredVectorEntry>>()

    override fun upsert(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        itemId: String,
        vector: FloatArray,
        metadata: Map<String, String>,
    ): AppResult<Unit> = synchronized(lock) {
        if (vector.isEmpty()) {
            AppResult.Failure(
                indexError("EMPTY_VECTOR_REJECTED", ErrorCategory.INPUT_ERROR, "Vector must not be empty"),
            )
        } else {
            val key = NamespaceKey(profileId, domainType)
            val entries = loadOrGetNamespaceLocked(key)
            if (entries == null) {
                AppResult.Failure(
                    indexError("VECTOR_NAMESPACE_DECRYPT_FAILED", ErrorCategory.DATA_ERROR, "Fail-closed vector load"),
                )
            } else {
                if (itemId !in entries && entries.size >= maxItemsPerNamespace) {
                    entries.keys.firstOrNull()?.let { entries.remove(it) }
                }
                entries[itemId] = StoredVectorEntry(vector.copyOf(), metadata.toMap())
                persistNamespaceLocked(key, entries)
            }
        }
    }

    override fun search(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        queryVector: FloatArray,
        topK: Int,
    ): AppResult<List<VectorSearchHit>> = synchronized(lock) {
        if (queryVector.isEmpty() || topK <= 0) {
            AppResult.Success(emptyList())
        } else {
            val key = NamespaceKey(profileId, domainType)
            val entries = loadOrGetNamespaceLocked(key)
            if (entries == null) {
                AppResult.Failure(
                    indexError("VECTOR_NAMESPACE_DECRYPT_FAILED", ErrorCategory.DATA_ERROR, "Fail-closed search"),
                )
            } else {
                val hits = entries.entries
                    .asSequence()
                    .filterNot { (itemId, _) -> vault?.isTargetQuarantined(profileId, domainType, itemId) == true }
                    .filter { (_, entry) -> entry.vector.size == queryVector.size }
                    .map { (itemId, entry) ->
                        VectorSearchHit(
                            itemId = itemId,
                            profileId = profileId,
                            domainType = domainType,
                            similarityScore = cosineSimilarity(queryVector, entry.vector),
                            metadata = entry.metadata,
                        )
                    }
                    .sortedByDescending { it.similarityScore }
                    .take(topK)
                    .toList()
                AppResult.Success(hits)
            }
        }
    }

    override fun delete(
        profileId: UserProfileId,
        domainType: MemoryDomainType,
        itemId: String,
    ): AppResult<Boolean> = synchronized(lock) {
        if (faultController.shouldFailDelete(StorageStoreKind.VECTOR_INDEX)) {
            AppResult.Failure(
                indexError("VECTOR_INDEX_DELETE_FAULT", ErrorCategory.RESOURCE_ERROR, "Injected vector delete fault"),
            )
        } else {
            val key = NamespaceKey(profileId, domainType)
            val entries = loadOrGetNamespaceLocked(key)
            if (entries == null) {
                AppResult.Failure(
                    indexError("VECTOR_NAMESPACE_DECRYPT_FAILED", ErrorCategory.DATA_ERROR, "Fail-closed delete"),
                )
            } else {
                val existed = entries.remove(itemId) != null
                when (val persistRes = persistNamespaceLocked(key, entries)) {
                    is AppResult.Failure -> persistRes
                    is AppResult.Success -> AppResult.Success(existed)
                }
            }
        }
    }

    override fun contains(profileId: UserProfileId, domainType: MemoryDomainType, itemId: String): Boolean =
        synchronized(lock) {
            if (vault?.isTargetQuarantined(profileId, domainType, itemId) == true) {
                false
            } else {
                loadOrGetNamespaceLocked(NamespaceKey(profileId, domainType))?.containsKey(itemId) == true
            }
        }

    private fun loadOrGetNamespaceLocked(key: NamespaceKey): LinkedHashMap<String, StoredVectorEntry>? {
        val existing = namespaces[key]
        val file = namespaceFile(key)
        return when {
            existing != null -> existing
            !file.exists() -> LinkedHashMap<String, StoredVectorEntry>().also { namespaces[key] = it }
            else -> {
                val dec = (cipher.decryptEnvelope(namespaceAad(key), file.readBytes()) as? AppResult.Success)?.value
                dec?.let { bytes ->
                    deserializeNamespace(bytes.toString(Charsets.UTF_8)).also { namespaces[key] = it }
                }
            }
        }
    }

    private fun persistNamespaceLocked(
        key: NamespaceKey,
        entries: LinkedHashMap<String, StoredVectorEntry>,
    ): AppResult<Unit> {
        val raw = serializeNamespace(entries).toByteArray(Charsets.UTF_8)
        return when (val encRes = cipher.encryptEnvelope(namespaceAad(key), raw)) {
            is AppResult.Failure -> encRes
            is AppResult.Success -> runCatching {
                VaultCodecAndPaths.writeFsyncBytes(namespaceFile(key), encRes.value)
            }.fold(
                onSuccess = { AppResult.Success(Unit) },
                onFailure = { err ->
                    AppResult.Failure(
                        indexError("VECTOR_INDEX_PERSIST_FAILED", ErrorCategory.RESOURCE_ERROR, err.message ?: "IO"),
                    )
                },
            )
        }
    }

    private fun serializeNamespace(entries: LinkedHashMap<String, StoredVectorEntry>): String {
        val root = JSONObject()
        entries.forEach { (itemId, entry) ->
            val obj = JSONObject().apply {
                put("vec", JSONArray(entry.vector.map { it.toDouble() }))
                put("meta", JSONObject(entry.metadata))
            }
            root.put(itemId, obj)
        }
        return root.toString()
    }

    private fun deserializeNamespace(raw: String): LinkedHashMap<String, StoredVectorEntry> {
        val out = LinkedHashMap<String, StoredVectorEntry>()
        val root = JSONObject(raw)
        val keys = root.keys()
        while (keys.hasNext()) {
            val itemId = keys.next()
            val obj = root.getJSONObject(itemId)
            val arr = obj.getJSONArray("vec")
            val vec = FloatArray(arr.length()) { idx -> arr.getDouble(idx).toFloat() }
            val metaObj = obj.optJSONObject("meta")
            val meta = buildMap {
                metaObj?.keys()?.forEach { mk -> put(mk, metaObj.getString(mk)) }
            }
            out[itemId] = StoredVectorEntry(vec, meta)
        }
        return out
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= MIN_NORM_EPSILON) 0f else (dot / denom).toFloat()
    }

    private fun namespaceFile(key: NamespaceKey): File =
        File(indexDir, "${VaultCodecAndPaths.hashName("${key.profileId.value}|${key.domainType.name}")}.idx.enc")

    private fun namespaceAad(key: NamespaceKey): String =
        "vec:${key.profileId.value}:${key.domainType.name}"

    private fun indexError(code: String, category: ErrorCategory, msg: String): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = category == ErrorCategory.RESOURCE_ERROR,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        source = "BoundedLocalVectorIndexAdapter",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = msg,
    )

    companion object {
        const val DEFAULT_MAX_ITEMS_PER_NAMESPACE = 2_000
        private const val MIN_NORM_EPSILON = 1e-9
    }
}
