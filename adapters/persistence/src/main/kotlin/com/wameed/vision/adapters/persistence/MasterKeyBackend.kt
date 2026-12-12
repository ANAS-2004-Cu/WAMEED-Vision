package com.wameed.vision.adapters.persistence

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal interface MasterKeyBackend {
    fun loadExistingMasterKey(alias: String): SecretKey?

    fun getOrCreateMasterKey(alias: String): SecretKey

    fun deleteMasterKey(alias: String)
}

internal class AndroidOrJvmMasterKeyBackend : MasterKeyBackend {
    private val inMemoryFallbackKeys = ConcurrentHashMap<String, SecretKey>()

    override fun loadExistingMasterKey(alias: String): SecretKey? {
        val androidKs = openAndroidKeyStoreOrNull()
        return if (androidKs != null) {
            androidKs.getKey(alias, null) as? SecretKey
        } else {
            inMemoryFallbackKeys[alias]
        }
    }

    override fun getOrCreateMasterKey(alias: String): SecretKey {
        loadExistingMasterKey(alias)?.let { return it }
        val androidKs = openAndroidKeyStoreOrNull()
        return if (androidKs != null) {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(AES_KEY_BITS)
                .build()
            generator.init(spec)
            generator.generateKey()
        } else {
            val generator = KeyGenerator.getInstance("AES")
            generator.init(AES_KEY_BITS)
            val key = generator.generateKey()
            inMemoryFallbackKeys.putIfAbsent(alias, key)
            inMemoryFallbackKeys.getValue(alias)
        }
    }

    override fun deleteMasterKey(alias: String) {
        inMemoryFallbackKeys.remove(alias)
        val androidKs = openAndroidKeyStoreOrNull()
        if (androidKs != null && androidKs.containsAlias(alias)) {
            androidKs.deleteEntry(alias)
        }
    }

    private fun openAndroidKeyStoreOrNull(): KeyStore? = runCatching {
        KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
    }.getOrNull()

    companion object {
        private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val AES_KEY_BITS = 256
    }
}
