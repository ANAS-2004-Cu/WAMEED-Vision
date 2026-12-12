package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.runtime.ModelIntegrityVerifier
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.VerifiedModelArtifact
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pairs a pinned [ModelManifest] with its local artifact bytes for rollback-aware verification.
 */
data class CandidateArtifactBundle(
    val manifest: ModelManifest,
    val bytes: ByteArray,
)

/**
 * Result of verifying a primary model candidate with optional rollback to a pinned last-known-good manifest.
 */
data class VerifiedRollbackSelection(
    val verifiedArtifact: VerifiedModelArtifact,
    val rolledBackFromModelId: String? = null,
    val rollbackReasonCode: String? = null,
)

/**
 * SHA-256 model artifact verifier enforcing checksum, ABI, and schema compatibility
 * before any runtime session is created (`P3-OD-13`).
 */
class Sha256ModelIntegrityVerifier(
    private val clock: Clock,
) : ModelIntegrityVerifier {

    private data class HashValidationContext(
        val computedHex: String,
        val byteCount: Long,
        val supportedAbis: List<String>,
        val expectedContractSchemaVersion: String,
    )

    override fun computeSha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    override fun verifyBytes(
        manifest: ModelManifest,
        artifactBytes: ByteArray,
        supportedAbis: List<String>,
        expectedContractSchemaVersion: String,
    ): AppResult<VerifiedModelArtifact> = validateMetadataAndHash(
        manifest = manifest,
        context = HashValidationContext(
            computedHex = computeSha256Hex(artifactBytes),
            byteCount = artifactBytes.size.toLong(),
            supportedAbis = supportedAbis,
            expectedContractSchemaVersion = expectedContractSchemaVersion,
        ),
        nowMs = clock.monotonicMillis(),
    )

    override fun verifyStream(
        manifest: ModelManifest,
        streamProvider: () -> InputStream,
        supportedAbis: List<String>,
        expectedContractSchemaVersion: String,
    ): AppResult<VerifiedModelArtifact> {
        val nowMs = clock.monotonicMillis()
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        streamProvider().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                totalBytes += read
            }
        }
        val computedHex = digest.digest().joinToString(separator = "") { byte -> "%02x".format(byte) }
        return validateMetadataAndHash(
            manifest = manifest,
            context = HashValidationContext(
                computedHex = computedHex,
                byteCount = totalBytes,
                supportedAbis = supportedAbis,
                expectedContractSchemaVersion = expectedContractSchemaVersion,
            ),
            nowMs = nowMs,
        )
    }

    /**
     * Verifies [primary] and automatically rolls back to [lastKnownGood]
     * if the primary artifact fails SHA-256, ABI, or contract checks (`P3-OD-13`).
     */
    fun verifyWithRollback(
        primary: CandidateArtifactBundle,
        lastKnownGood: CandidateArtifactBundle,
        supportedAbis: List<String>,
        expectedContractSchemaVersion: String,
    ): AppResult<VerifiedRollbackSelection> {
        val primaryResult = verifyBytes(
            manifest = primary.manifest,
            artifactBytes = primary.bytes,
            supportedAbis = supportedAbis,
            expectedContractSchemaVersion = expectedContractSchemaVersion,
        )
        return when (primaryResult) {
            is AppResult.Success -> AppResult.Success(VerifiedRollbackSelection(primaryResult.value))
            is AppResult.Failure -> {
                when (
                    val rollbackResult = verifyBytes(
                        manifest = lastKnownGood.manifest,
                        artifactBytes = lastKnownGood.bytes,
                        supportedAbis = supportedAbis,
                        expectedContractSchemaVersion = expectedContractSchemaVersion,
                    )
                ) {
                    is AppResult.Success -> AppResult.Success(
                        VerifiedRollbackSelection(
                            verifiedArtifact = rollbackResult.value,
                            rolledBackFromModelId = primary.manifest.modelId,
                            rollbackReasonCode = primaryResult.error.errorCode,
                        ),
                    )
                    is AppResult.Failure -> rollbackResult
                }
            }
        }
    }

    private fun validateMetadataAndHash(
        manifest: ModelManifest,
        context: HashValidationContext,
        nowMs: Long,
    ): AppResult<VerifiedModelArtifact> {
        val expectedBytes = manifest.sha256Checksum.trim().lowercase().toByteArray(StandardCharsets.US_ASCII)
        val actualBytes = context.computedHex.toByteArray(StandardCharsets.US_ASCII)
        val checksumMatches = MessageDigest.isEqual(expectedBytes, actualBytes)
        val abiCompatible = manifest.supportedAbis.any { it in context.supportedAbis }
        val schemaCompatible = manifest.contractSchemaVersion == context.expectedContractSchemaVersion
        return when {
            context.byteCount <= 0L ->
                failure("EMPTY_MODEL_ARTIFACT", "Artifact for '${manifest.modelId}' is empty", nowMs)
            !abiCompatible -> failure(
                "UNSUPPORTED_MODEL_ABI",
                "Model '${manifest.modelId}' ABIs ${manifest.supportedAbis} incompatible with ${context.supportedAbis}",
                nowMs,
            )
            !schemaCompatible -> failure(
                "INCOMPATIBLE_CONTRACT_SCHEMA",
                "Model '${manifest.modelId}' schema '${manifest.contractSchemaVersion}' != " +
                    "'${context.expectedContractSchemaVersion}'",
                nowMs,
            )
            !checksumMatches -> failure(
                "SHA256_CHECKSUM_MISMATCH",
                "SHA-256 mismatch for '${manifest.modelId}'",
                nowMs,
            )
            else -> AppResult.Success(
                VerifiedModelArtifact(
                    manifest = manifest,
                    computedSha256Hex = context.computedHex,
                    verifiedSizeBytes = context.byteCount,
                    verifiedAtMonotonicMs = nowMs,
                ),
            )
        }
    }

    private fun failure(code: String, message: String, nowMs: Long): AppResult<VerifiedModelArtifact> =
        AppResult.Failure(
            DomainError(
                errorCode = code,
                category = ErrorCategory.DATA_ERROR,
                recoverable = false,
                retryable = false,
                recommendedRecovery = RecoveryMechanism.FALLBACK,
                source = "Sha256ModelIntegrityVerifier",
                occurredAtMonotonicMs = nowMs,
                diagnosticMessage = message,
            ),
        )

    companion object {
        private const val STREAM_BUFFER_SIZE = 8192
    }
}
