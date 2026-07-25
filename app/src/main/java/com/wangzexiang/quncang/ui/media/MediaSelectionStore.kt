package com.wangzexiang.quncang.ui.media

import android.content.Context
import android.util.Base64
import com.wangzexiang.quncang.session.AndroidKeystoreDatabaseKeyProvider
import com.wangzexiang.quncang.telegram.api.MediaBrowserFilter
import com.wangzexiang.quncang.telegram.api.MediaBrowserKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RestoredMediaSelection(
    val chatId: Long,
    val filter: MediaBrowserFilter,
    val keys: Set<MediaBrowserKey>,
    val wholeAlbumSeeds: Map<Long, MediaBrowserKey> = emptyMap(),
)

internal interface MediaSelectionStore {
    suspend fun read(accountLocalId: String, chatId: Long): RestoredMediaSelection?
    suspend fun write(accountLocalId: String, value: RestoredMediaSelection)
    suspend fun clear(accountLocalId: String, chatId: Long)
}

/** Stores only authenticated ciphertext; the wrapping key is protected by Android Keystore. */
internal class AndroidMediaSelectionStore(
    context: Context,
    private val now: () -> Long = System::currentTimeMillis,
) : MediaSelectionStore {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val keys = AndroidKeystoreDatabaseKeyProvider(app, KEY_ALIAS, KEY_MATERIAL)

    override suspend fun read(accountLocalId: String, chatId: Long): RestoredMediaSelection? = withContext(Dispatchers.IO) {
        val storageKey = storageKey(accountLocalId, chatId)
        val packed = preferences.getString(storageKey, null) ?: return@withContext null
        try {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            require(bytes.size > IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.loadOrCreate(), "AES"), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
                updateAAD(aad(accountLocalId, storageKey))
            }
            decode(cipher.doFinal(bytes.copyOfRange(IV_BYTES, bytes.size))).takeIf {
                it.selection.chatId == chatId && now() - it.createdAtMillis in 0..TTL_MILLIS
            }?.selection
        } catch (_: Throwable) {
            runCatching { keys.clear() }
            null
        }.also { restored ->
            if (restored == null) preferences.edit().remove(storageKey).commit()
        }
    }

    override suspend fun write(accountLocalId: String, value: RestoredMediaSelection) = withContext(Dispatchers.IO) {
        require(value.keys.size <= 100 && value.keys.all { it.chatId == value.chatId })
        require(value.wholeAlbumSeeds.size <= 100)
        require(value.wholeAlbumSeeds.all { (albumId, seed) ->
            albumId != 0L && seed.chatId == value.chatId && seed in value.keys
        })
        suspend fun persist() {
            val storageKey = storageKey(accountLocalId, value.chatId)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.loadOrCreate(), "AES"))
                updateAAD(aad(accountLocalId, storageKey))
            }
            val packed = cipher.iv + cipher.doFinal(encode(Stored(now(), value)))
            check(preferences.edit().putString(storageKey, Base64.encodeToString(packed, Base64.NO_WRAP)).commit())
        }
        try {
            persist()
        } catch (first: Throwable) {
            runCatching { keys.clear() }.getOrElse { throw first }
            persist()
        }
    }

    override suspend fun clear(accountLocalId: String, chatId: Long) = withContext(Dispatchers.IO) {
        check(preferences.edit().remove(storageKey(accountLocalId, chatId)).commit())
    }

    private data class Stored(val createdAtMillis: Long, val selection: RestoredMediaSelection)

    private fun encode(stored: Stored): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(VERSION)
            output.writeLong(stored.createdAtMillis)
            output.writeLong(stored.selection.chatId)
            output.writeInt(stored.selection.filter.ordinal)
            output.writeInt(stored.selection.keys.size)
            stored.selection.keys.forEach { output.writeLong(it.messageId) }
            output.writeInt(stored.selection.wholeAlbumSeeds.size)
            stored.selection.wholeAlbumSeeds.forEach { (albumId, seed) ->
                output.writeLong(albumId)
                output.writeLong(seed.messageId)
            }
        }
        bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): Stored = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val version = input.readInt().also { require(it in 1..VERSION) }
        val created = input.readLong()
        val chatId = input.readLong().also { require(it != 0L) }
        val filter = MediaBrowserFilter.entries[input.readInt()]
        val count = input.readInt().also { require(it in 0..100) }
        val keys = buildSet(count) { repeat(count) { add(MediaBrowserKey(chatId, input.readLong())) } }
        val wholeAlbums = if (version >= 2) {
            val albumCount = input.readInt().also { require(it in 0..100) }
            buildMap(albumCount) {
                repeat(albumCount) {
                    val albumId = input.readLong().also { require(it != 0L) }
                    val seed = MediaBrowserKey(chatId, input.readLong()).also { require(it in keys) }
                    put(albumId, seed)
                }
            }
        } else emptyMap()
        require(input.available() == 0)
        Stored(created, RestoredMediaSelection(chatId, filter, keys, wholeAlbums))
    }

    private fun storageKey(account: String, chatId: Long): String = "s_" + sha256("$account:$chatId").take(32)
    private fun aad(account: String, key: String) = sha256("$account:$key:media-selection-v1").encodeToByteArray()
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val VERSION = 2
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val TTL_MILLIS = 24L * 60 * 60 * 1000
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFERENCES = "media_browser_selection_v1"
        const val KEY_ALIAS = "media_browser_selection_wrapping_v1"
        const val KEY_MATERIAL = "media_browser_selection_key_material_v1"
    }
}
