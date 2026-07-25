package com.wangzexiang.quncang.ui.archive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.wangzexiang.quncang.telegram.api.SenderRef
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class HistoricalSenderCheckpoint(
    val chatId: Long,
    val cursor: Long,
    val rawMessageCount: Long,
    val senders: Set<SenderRef>,
    val completed: Boolean = false,
) {
    override fun toString(): String =
        "HistoricalSenderCheckpoint(chatId=***, cursor=***, rawMessageCount=$rawMessageCount, senders=***)"
}

internal enum class CheckpointFailure { READ, WRITE, CLEAR, CORRUPT, CRYPTO }
internal enum class CheckpointCryptoState { READY, NEEDS_USER_RECOVERY }
internal enum class RecoveryStage { MARKED, PREFS_CLEARED, KEY_DELETED, KEY_CREATED, CANARY_WRITTEN, CANARY_VERIFIED }

internal sealed interface CheckpointResult<out T> {
    data class Success<T>(val value: T) : CheckpointResult<T>
    data class Failure(val reason: CheckpointFailure) : CheckpointResult<Nothing>
}

internal interface HistoricalSenderCheckpointStore {
    suspend fun read(accountLocalId: String, chatId: Long): CheckpointResult<HistoricalSenderCheckpoint?>
    suspend fun write(accountLocalId: String, checkpoint: HistoricalSenderCheckpoint): CheckpointResult<Unit>
    suspend fun clear(accountLocalId: String, chatId: Long): CheckpointResult<Unit>
    suspend fun clearAccount(accountLocalId: String): CheckpointResult<Unit>
    suspend fun clearAll(): CheckpointResult<Unit>
    suspend fun cryptoState(): CheckpointResult<CheckpointCryptoState>
    suspend fun recoverFromCryptoFailure(): CheckpointResult<Unit>
}

internal class AndroidHistoricalSenderCheckpointStore(
    context: Context,
    private val keyAlias: String = KEY_ALIAS,
    preferencesName: String = PREFERENCES,
    recoveryPreferencesName: String = RECOVERY_PREFERENCES,
    private val recoveryStageHook: (RecoveryStage) -> Unit = {},
) : HistoricalSenderCheckpointStore {
    private val preferences = context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val recoveryPreferences = context.applicationContext.getSharedPreferences(recoveryPreferencesName, Context.MODE_PRIVATE)
    private val legacyPreferences = context.applicationContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)
    override suspend fun read(accountLocalId: String, chatId: Long) = safely(CheckpointFailure.READ) {
        globalMutex.withLock {
            ensureKeyReadyLocked()
            val key = key(accountLocalId, chatId)
            val encrypted = preferences.getString(key, null) ?: return@withLock null
            decode(decrypt(encrypted, aad(accountLocalId, key))).also { require(it.chatId == chatId) }
        }
    }

    override suspend fun write(accountLocalId: String, checkpoint: HistoricalSenderCheckpoint) =
        safely(CheckpointFailure.WRITE) {
            globalMutex.withLock {
                ensureKeyReadyLocked()
                val key = key(accountLocalId, checkpoint.chatId)
                val encrypted = encrypt(encode(checkpoint), aad(accountLocalId, key))
                check(preferences.edit().putString(key, encrypted).commit())
            }
        }

    override suspend fun clear(accountLocalId: String, chatId: Long) = safely(CheckpointFailure.CLEAR) {
        globalMutex.withLock { check(preferences.edit().remove(key(accountLocalId, chatId)).commit()) }
    }

    override suspend fun clearAccount(accountLocalId: String) = safely(CheckpointFailure.CLEAR) {
        globalMutex.withLock {
            val prefix = prefix(accountLocalId)
            val editor = preferences.edit()
            preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
            check(editor.commit())
        }
    }

    override suspend fun clearAll() = safely(CheckpointFailure.CLEAR) {
        globalMutex.withLock { recoverLocked() }
    }

    override suspend fun cryptoState() = safely(CheckpointFailure.CRYPTO) {
        globalMutex.withLock {
            if (recoveryPreferences.getBoolean(markerKey(), false)) return@withLock CheckpointCryptoState.NEEDS_USER_RECOVERY
            val keyExists = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.containsAlias(keyAlias)
            val canary = preferences.getString(KEY_CANARY, null)
            if (!keyExists && canary == null) return@withLock CheckpointCryptoState.READY
            if (!keyExists || canary == null) return@withLock CheckpointCryptoState.NEEDS_USER_RECOVERY
            try {
                if (decrypt(canary, CANARY_AAD).contentEquals(CANARY_ENVELOPE)) {
                    CheckpointCryptoState.READY
                } else {
                    CheckpointCryptoState.NEEDS_USER_RECOVERY
                }
            } catch (_: Throwable) {
                CheckpointCryptoState.NEEDS_USER_RECOVERY
            }
        }
    }

    override suspend fun recoverFromCryptoFailure() = safely(CheckpointFailure.CLEAR) {
        globalMutex.withLock { recoverLocked() }
    }

    private suspend fun <T> safely(defaultFailure: CheckpointFailure, block: suspend () -> T): CheckpointResult<T> =
        withContext(Dispatchers.IO) {
            try {
                CheckpointResult.Success(block())
            } catch (_: javax.crypto.AEADBadTagException) {
                CheckpointResult.Failure(CheckpointFailure.CORRUPT)
            } catch (_: java.security.GeneralSecurityException) {
                CheckpointResult.Failure(CheckpointFailure.CRYPTO)
            } catch (_: IllegalArgumentException) {
                CheckpointResult.Failure(CheckpointFailure.CORRUPT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                CheckpointResult.Failure(defaultFailure)
            }
        }

    private fun encrypt(plaintext: ByteArray, aad: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, loadExistingKey())
            updateAAD(aad)
        }
        val ciphertext = cipher.doFinal(plaintext)
        return Base64.encodeToString(cipher.iv + ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String, aad: ByteArray): ByteArray {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.size > IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, loadExistingKey(), GCMParameterSpec(TAG_BITS, packed.copyOfRange(0, IV_BYTES)))
            updateAAD(aad)
        }
        return cipher.doFinal(packed.copyOfRange(IV_BYTES, packed.size))
    }

    private fun loadExistingKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return store.getKey(keyAlias, null) as? SecretKey
            ?: throw java.security.KeyStoreException("Checkpoint key is unavailable")
    }

    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }

    private fun ensureKeyReadyLocked() {
        if (recoveryPreferences.getBoolean(markerKey(), false)) {
            throw java.security.KeyStoreException("Checkpoint recovery is pending user confirmation")
        }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val keyExists = keyStore.containsAlias(keyAlias)
        val canary = preferences.getString(KEY_CANARY, null)
        if (!keyExists && canary == null) {
            createKey()
            check(preferences.edit().putString(KEY_CANARY, encrypt(CANARY_ENVELOPE, CANARY_AAD)).commit())
            return
        }
        if (!keyExists || canary == null) {
            throw java.security.KeyStoreException("Checkpoint key/canary state is incomplete")
        }
        if (!decrypt(canary, CANARY_AAD).contentEquals(CANARY_ENVELOPE)) {
            throw java.security.KeyStoreException("Checkpoint canary is invalid")
        }
    }

    private fun recoverLocked() {
        check(recoveryPreferences.edit().putBoolean(markerKey(), true).commit())
        recoveryStageHook(RecoveryStage.MARKED)
        check(preferences.edit().clear().commit())
        check(legacyPreferences.edit().clear().commit())
        recoveryStageHook(RecoveryStage.PREFS_CLEARED)
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(keyAlias)
        recoveryStageHook(RecoveryStage.KEY_DELETED)
        createKey()
        recoveryStageHook(RecoveryStage.KEY_CREATED)
        check(preferences.edit().putString(KEY_CANARY, encrypt(CANARY_ENVELOPE, CANARY_AAD)).commit())
        recoveryStageHook(RecoveryStage.CANARY_WRITTEN)
        val canary = checkNotNull(preferences.getString(KEY_CANARY, null))
        check(decrypt(canary, CANARY_AAD).contentEquals(CANARY_ENVELOPE))
        recoveryStageHook(RecoveryStage.CANARY_VERIFIED)
        check(recoveryPreferences.edit().remove(markerKey()).commit())
    }

    private fun markerKey(): String = "recovery_" + MessageDigest.getInstance("SHA-256")
        .digest(keyAlias.encodeToByteArray()).take(12)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun encode(value: HistoricalSenderCheckpoint): ByteArray = ByteArrayOutputStream().use { buffer ->
        DataOutputStream(buffer).use { output ->
            output.writeInt(VERSION)
            output.writeLong(value.chatId)
            output.writeLong(value.cursor)
            output.writeLong(value.rawMessageCount)
            output.writeBoolean(value.completed)
            output.writeInt(value.senders.size)
            value.senders.forEach { sender ->
                output.writeByte(if (sender is SenderRef.User) USER else CHAT)
                output.writeLong(sender.stableId)
            }
        }
        buffer.toByteArray()
    }

    private fun decode(bytes: ByteArray): HistoricalSenderCheckpoint =
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == VERSION)
            val chatId = input.readLong()
            val cursor = input.readLong()
            val count = input.readLong().also { require(it >= 0) }
            val completed = input.readBoolean()
            val size = input.readInt().also { require(it in 0..MAX_SENDERS) }
            val senders = buildSet(size) {
                repeat(size) {
                    val type = input.readByte().toInt().also { require(it == USER || it == CHAT) }
                    val id = input.readLong()
                    add(if (type == USER) SenderRef.User(id) else SenderRef.Chat(id))
                }
            }
            HistoricalSenderCheckpoint(chatId, cursor, count, senders, completed)
        }

    private fun prefix(accountLocalId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(accountLocalId.encodeToByteArray())
        return "a_" + digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) } + "_"
    }
    private fun key(accountLocalId: String, chatId: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$accountLocalId:$chatId".encodeToByteArray())
        val suffix = digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return prefix(accountLocalId) + suffix
    }
    private fun aad(accountLocalId: String, key: String) = "$accountLocalId:$key".encodeToByteArray()

    companion object {
        internal const val PREFERENCES = "historical_sender_scan_encrypted_v2"
        internal const val KEY_ALIAS = "telegram_archiver_sender_scan_v2"
        internal const val RECOVERY_PREFERENCES = "historical_sender_scan_recovery_v1"
        internal const val LEGACY_PREFERENCES = "historical_sender_scan_v1"
        private const val KEY_CANARY = "__authenticated_canary_v2"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val IV_BYTES = 12
        private const val VERSION = 2
        private const val USER = 1
        private const val CHAT = 2
        private const val MAX_SENDERS = 1_000_000
        private val CANARY_AAD = "telegram-archiver-checkpoint-canary:v2".encodeToByteArray()
        private val CANARY_ENVELOPE = byteArrayOf(0x54, 0x41, 0x43, 0x50, 0x00, 0x02)
        private val globalMutex = Mutex()
    }
}
