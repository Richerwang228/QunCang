package com.wangzexiang.quncang.session

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun interface DatabaseEncryptionKeyProvider {
    suspend fun loadOrCreate(): ByteArray
}

/** Stores only AES-GCM wrapped key material in preferences; the wrapping key never leaves Keystore. */
class AndroidKeystoreDatabaseKeyProvider(
    context: Context,
    private val keyAlias: String = "telegram_archiver_tdlib_database_wrapping_v1",
    preferencesName: String = "tdlib_database_key_material",
) : DatabaseEncryptionKeyProvider {
    private val preferences = context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val lock = Any()

    override suspend fun loadOrCreate(): ByteArray = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val ciphertext = preferences.getString(KEY_CIPHERTEXT, null)
            val iv = preferences.getString(KEY_IV, null)
            if (ciphertext != null && iv != null) {
                return@synchronized decrypt(ciphertext, iv)
            }

            check(ciphertext == null && iv == null) { "Encrypted database key material is incomplete" }
            val rawKey = ByteArray(DATABASE_KEY_SIZE_BYTES).also(SecureRandom()::nextBytes)
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.ENCRYPT_MODE, loadOrCreateWrappingKey())
                }
                val wrapped = cipher.doFinal(rawKey)
                check(
                    preferences.edit()
                        .putString(KEY_CIPHERTEXT, Base64.encodeToString(wrapped, Base64.NO_WRAP))
                        .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                        .commit(),
                ) { "Unable to persist encrypted database key material" }
                rawKey
            } catch (error: Throwable) {
                rawKey.fill(0)
                throw error
            }
        }
    }

    suspend fun clear(): Unit = withContext(Dispatchers.IO) {
        synchronized(lock) {
            check(preferences.edit().clear().commit()) { "Unable to clear encrypted key material" }
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(keyAlias)
        }
    }

    private fun decrypt(ciphertext: String, iv: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(
                Cipher.DECRYPT_MODE,
                loadOrCreateWrappingKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, Base64.decode(iv, Base64.NO_WRAP)),
            )
        }
        return cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)).also {
            check(it.size == DATABASE_KEY_SIZE_BYTES) { "Unexpected database key length" }
        }
    }

    private fun loadOrCreateWrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val DATABASE_KEY_SIZE_BYTES = 32
        private const val KEY_CIPHERTEXT = "wrapped_key"
        private const val KEY_IV = "wrapping_iv"
    }
}
