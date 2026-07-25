package com.wangzexiang.quncang.jobs.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidKeystoreSensitiveValueCodec(
    private val keyAlias: String = DEFAULT_ALIAS,
) : SensitiveValueCodec {
    init {
        require(keyAlias.isNotBlank())
    }

    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, loadOrCreateKey())
        cipher.updateAAD(associatedData)
        val ciphertext = cipher.doFinal(plaintext)
        val nonce = cipher.iv
        check(nonce.size == NONCE_BYTES)
        return EncryptedValue.fromCiphertext(
            ByteBuffer.allocate(HEADER_BYTES + nonce.size + ciphertext.size)
                .put(MAGIC)
                .put(VERSION)
                .put(nonce.size.toByte())
                .put(nonce)
                .put(ciphertext)
                .array(),
        )
    }

    override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray {
        try {
            val envelope = ByteBuffer.wrap(ciphertext.copyBytes())
            if (envelope.remaining() < HEADER_BYTES + NONCE_BYTES + TAG_BYTES) unavailable()
            val magic = ByteArray(MAGIC.size).also(envelope::get)
            if (!magic.contentEquals(MAGIC) || envelope.get() != VERSION) unavailable()
            val nonceSize = envelope.get().toInt() and 0xff
            if (nonceSize != NONCE_BYTES || envelope.remaining() < nonceSize + TAG_BYTES) unavailable()
            val nonce = ByteArray(nonceSize).also(envelope::get)
            val payload = ByteArray(envelope.remaining()).also(envelope::get)
            val key = loadExistingKey() ?: unavailable()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(associatedData)
            return cipher.doFinal(payload)
        } catch (error: SensitiveValueUnavailableException) {
            throw error
        } catch (error: AEADBadTagException) {
            throw SensitiveValueUnavailableException(error)
        } catch (error: Exception) {
            throw SensitiveValueUnavailableException(error)
        }
    }

    fun deleteKey() {
        keyStore().deleteEntry(keyAlias)
    }

    private fun loadOrCreateKey(): SecretKey = loadExistingKey() ?: synchronized(KEY_CREATION_LOCK) {
        loadExistingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            generateKey()
        }
    }

    private fun loadExistingKey(): SecretKey? = keyStore().getKey(keyAlias, null) as? SecretKey

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun unavailable(): Nothing = throw SensitiveValueUnavailableException()

    private companion object {
        const val DEFAULT_ALIAS = "telegram_archiver_job_fields_v1"
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        const val TAG_BITS = TAG_BYTES * 8
        const val HEADER_BYTES = 4
        val MAGIC = byteArrayOf('T'.code.toByte(), 'A'.code.toByte())
        val KEY_CREATION_LOCK = Any()
    }
}
