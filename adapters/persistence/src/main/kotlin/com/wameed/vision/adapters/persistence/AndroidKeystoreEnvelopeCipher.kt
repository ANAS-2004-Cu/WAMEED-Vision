package com.wameed.vision.adapters.persistence

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.KeyLifecycleState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Envelope AES-256-GCM encryption provider implementing [EncryptionKeyProviderPort] (`FR-054`, `P3-OD-07`).
 *
 * Wraps a randomly generated Data Encryption Key (DEK) with a hardware-backed `AndroidKeyStore`
 * master key (falling back cleanly to an isolated JVM AES-256 master key only when the AndroidKeyStore
 * provider is absent in host Robolectric/JVM tests). Never persists raw plaintext keys and **fails closed**
 * whenever a wrapped DEK cannot be unwrapped or ciphertext authentication fails.
 */
class AndroidKeystoreEnvelopeCipher internal constructor(
    context: Context,
    private val clock: Clock,
    private val keyAlias: String,
    private val masterBackend: MasterKeyBackend,
) : EncryptionKeyProviderPort {

    constructor(
        context: Context,
        clock: Clock,
        keyAlias: String = DEFAULT_KEY_ALIAS,
    ) : this(
        context = context,
        clock = clock,
        keyAlias = keyAlias,
        masterBackend = AndroidOrJvmMasterKeyBackend(),
    )

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val secureRandom = SecureRandom()
    private val _keyLifecycleState = MutableStateFlow(KeyLifecycleState.KEY_MISSING_UNINITIALIZED)
    override val keyLifecycleState: StateFlow<KeyLifecycleState> = _keyLifecycleState.asStateFlow()
    private var cachedDek: SecretKey? = null

    override fun ensureReady(): AppResult<KeyLifecycleState> = synchronized(lock) {
        when (val dekRes = resolveOrCreateDekLocked()) {
            is AppResult.Failure -> dekRes
            is AppResult.Success -> {
                _keyLifecycleState.value = KeyLifecycleState.READY
                AppResult.Success(KeyLifecycleState.READY)
            }
        }
    }

    override fun encryptEnvelope(associatedData: String, plaintext: ByteArray): AppResult<ByteArray> =
        synchronized(lock) {
            when (val dekRes = resolveOrCreateDekLocked()) {
                is AppResult.Failure -> dekRes
                is AppResult.Success -> runCatching {
                    _keyLifecycleState.value = KeyLifecycleState.READY
                    gcmEncrypt(dekRes.value, associatedData, plaintext)
                }.fold(
                    onSuccess = { AppResult.Success(it) },
                    onFailure = { AppResult.Failure(handleCryptoFailureLocked(it, "ENCRYPT_FAILED")) },
                )
            }
        }

    override fun decryptEnvelope(associatedData: String, ciphertext: ByteArray): AppResult<ByteArray> =
        synchronized(lock) {
            when (val dekRes = resolveExistingDekForDecryptLocked()) {
                is AppResult.Failure -> dekRes
                is AppResult.Success -> runCatching {
                    gcmDecrypt(dekRes.value, associatedData, ciphertext)
                }.fold(
                    onSuccess = {
                        _keyLifecycleState.value = KeyLifecycleState.READY
                        AppResult.Success(it)
                    },
                    onFailure = { AppResult.Failure(handleCryptoFailureLocked(it, "DECRYPT_FAILED")) },
                )
            }
        }

    override fun markKeyInvalidated(reason: String) {
        synchronized(lock) {
            cachedDek = null
            _keyLifecycleState.value = KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED
        }
    }

    /** Test/host simulation helper verifying fail-closed behavior when master key is destroyed. */
    fun simulateMasterKeyLossForFailClosedTest() {
        synchronized(lock) {
            cachedDek = null
            masterBackend.deleteMasterKey(keyAlias)
            _keyLifecycleState.value = KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED
        }
    }

    private fun resolveOrCreateDekLocked(): AppResult<SecretKey> {
        val state = _keyLifecycleState.value
        val existingCached = cachedDek
        return when {
            state == KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED ||
                state == KeyLifecycleState.DECRYPTION_FAILED_FAIL_CLOSED ->
                AppResult.Failure(failClosedError(state.name))
            existingCached != null -> AppResult.Success(existingCached)
            else -> {
                val wrappedEncoded = prefs.getString(PREF_WRAPPED_DEK, null)
                if (wrappedEncoded != null) unwrapPersistedDekLocked(wrappedEncoded) else mintAndWrapNewDekLocked()
            }
        }
    }

    private fun resolveExistingDekForDecryptLocked(): AppResult<SecretKey> {
        val state = _keyLifecycleState.value
        val existingCached = cachedDek
        val wrappedEncoded = prefs.getString(PREF_WRAPPED_DEK, null)
        return when {
            state == KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED ->
                AppResult.Failure(failClosedError(KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED.name))
            existingCached != null -> AppResult.Success(existingCached)
            wrappedEncoded == null ->
                AppResult.Failure(
                    cryptoError("KEY_MISSING_UNINITIALIZED", "No wrapped encryption key exists for decryption"),
                )
            else -> unwrapPersistedDekLocked(wrappedEncoded)
        }
    }

    private fun unwrapPersistedDekLocked(wrappedEncoded: String): AppResult<SecretKey> {
        val masterKey = masterBackend.loadExistingMasterKey(keyAlias)
        if (masterKey == null) {
            _keyLifecycleState.value = KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED
            return AppResult.Failure(
                failClosedError("MASTER_KEY_MISSING_WITH_EXISTING_CIPHERTEXT"),
            )
        }
        return runCatching {
            val wrappedBytes = Base64.decode(wrappedEncoded, Base64.NO_WRAP)
            val rawDek = gcmDecrypt(masterKey, "$WRAPPED_DEK_AAD:$keyAlias", wrappedBytes)
            SecretKeySpec(rawDek, "AES")
        }.fold(
            onSuccess = { dek ->
                cachedDek = dek
                _keyLifecycleState.value = KeyLifecycleState.READY
                AppResult.Success(dek)
            },
            onFailure = { err ->
                AppResult.Failure(handleCryptoFailureLocked(err, "DEK_UNWRAP_FAILED"))
            },
        )
    }

    private fun mintAndWrapNewDekLocked(): AppResult<SecretKey> = runCatching {
        val masterKey = masterBackend.getOrCreateMasterKey(keyAlias)
        val rawDek = ByteArray(AES_KEY_BYTES).also { secureRandom.nextBytes(it) }
        val wrapped = gcmEncrypt(masterKey, "$WRAPPED_DEK_AAD:$keyAlias", rawDek)
        prefs.edit().putString(PREF_WRAPPED_DEK, Base64.encodeToString(wrapped, Base64.NO_WRAP)).apply()
        SecretKeySpec(rawDek, "AES")
    }.fold(
        onSuccess = { dek ->
            cachedDek = dek
            _keyLifecycleState.value = KeyLifecycleState.READY
            AppResult.Success(dek)
        },
        onFailure = { err ->
            AppResult.Failure(handleCryptoFailureLocked(err, "DEK_CREATION_FAILED"))
        },
    )

    private fun handleCryptoFailureLocked(err: Throwable, code: String): DomainError {
        cachedDek = null
        val nextState = if (err is KeyPermanentlyInvalidatedException) {
            KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED
        } else if (err is AEADBadTagException || err is GeneralSecurityException || err is IllegalArgumentException) {
            KeyLifecycleState.DECRYPTION_FAILED_FAIL_CLOSED
        } else {
            KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED
        }
        _keyLifecycleState.value = nextState
        return cryptoError(code, "Fail-closed security state ${nextState.name}: ${err.message}")
    }

    private fun gcmEncrypt(key: SecretKey, aad: String, plaintext: ByteArray): ByteArray {
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plaintext)
        return ByteBuffer.allocate(INT_BYTES + iv.size + encrypted.size)
            .putInt(iv.size)
            .put(iv)
            .put(encrypted)
            .array()
    }

    private fun gcmDecrypt(key: SecretKey, aad: String, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(payload)
        require(buf.remaining() > INT_BYTES + GCM_IV_BYTES) { "Malformed encrypted envelope" }
        val ivLen = buf.int
        require(ivLen == GCM_IV_BYTES && buf.remaining() > ivLen) { "Invalid GCM IV length" }
        val iv = ByteArray(ivLen)
        buf.get(iv)
        val ciphertext = ByteArray(buf.remaining())
        buf.get(ciphertext)
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    private fun failClosedError(reason: String): DomainError = cryptoError(
        code = "ENCRYPTION_FAIL_CLOSED_$reason",
        message = "Fail closed ($reason): existing encrypted data cannot be accessed cleanly; " +
            "key regeneration is refused to prevent silent data loss",
    )

    private fun cryptoError(code: String, message: String): DomainError = DomainError(
        errorCode = code,
        category = ErrorCategory.DATA_ERROR,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.ISOLATE,
        source = "AndroidKeystoreEnvelopeCipher",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = message,
    )

    companion object {
        private const val PREFS_NAME = "wameed_keystore_envelope_prefs"
        private const val PREF_WRAPPED_DEK = "wrapped_dek_b64"
        private const val DEFAULT_KEY_ALIAS = "wameed_vision_master_wrapping_key_v1"
        private const val WRAPPED_DEK_AAD = "wameed_dek_wrap_v1"
        private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val AES_KEY_BYTES = 32
        private const val INT_BYTES = 4
    }
}
