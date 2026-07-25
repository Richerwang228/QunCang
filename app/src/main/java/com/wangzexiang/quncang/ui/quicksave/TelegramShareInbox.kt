package com.wangzexiang.quncang.ui.quicksave

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.probe.TelegramMessageLinkParser
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SharedTelegramLink(
    val eventId: Long,
    val canonicalLink: String,
) {
    override fun toString(): String = "SharedTelegramLink(eventId=$eventId, canonicalLink=<redacted>)"
}

internal enum class ShareIntentResult {
    IGNORED, ACCEPTED, DUPLICATE, INVALID_TEXT, QUEUE_FULL, PERSISTENCE_ERROR,
}

/**
 * Encrypted saved-state hand-off for Android's share sheet. Plain shared text is never persisted or logged.
 * Keeping the encrypted event pending lets a user finish Telegram login, including after process recreation.
 */
internal class TelegramShareInbox(
    private val savedStateHandle: SavedStateHandle,
    private val persistEncryptedQueue: (SavedStateHandle, ByteArray) -> Unit,
) : ViewModel() {
    /**
     * Constructor contract used by Lifecycle's SavedStateViewModelFactory.
     *
     * Keep this as a real JVM (SavedStateHandle) constructor: a Kotlin default argument on the
     * two-argument constructor only creates a synthetic default-argument bridge, which Lifecycle
     * cannot use when restoring this ViewModel after a production process restart.
     */
    constructor(savedStateHandle: SavedStateHandle) : this(savedStateHandle, { state, encrypted ->
        state[KEY_ENCRYPTED_QUEUE] = encrypted
    })

    private val codec = AndroidKeystoreSensitiveValueCodec()
    private var queue = restoreQueue()
    private val nextEventId = AtomicLong(queue.maxOfOrNull(SharedTelegramLink::eventId) ?: 0L)
    private val mutablePending = MutableStateFlow(queue.firstOrNull())
    val pending: StateFlow<SharedTelegramLink?> = mutablePending.asStateFlow()
    private val mutablePendingCount = MutableStateFlow(queue.size)
    val pendingCount: StateFlow<Int> = mutablePendingCount.asStateFlow()

    @Synchronized
    fun accept(intent: Intent?): ShareIntentResult {
        if (intent?.action != Intent.ACTION_SEND || !intent.type.orEmpty().startsWith("text/", true)) {
            return ShareIntentResult.IGNORED
        }
        val canonicalLink = TelegramSharedTextParser.extract(intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
        if (canonicalLink == null) {
            return ShareIntentResult.INVALID_TEXT
        }
        if (queue.any { it.canonicalLink == canonicalLink }) return ShareIntentResult.DUPLICATE
        if (queue.size >= MAX_QUEUE_SIZE) return ShareIntentResult.QUEUE_FULL
        val eventId = nextEventId.updateAndGet { previous ->
            if (previous == Long.MAX_VALUE) 1L else previous + 1L
        }
        val encryptedBytes = try {
            codec.encrypt(encodeQueue(queue + SharedTelegramLink(eventId, canonicalLink)), QUEUE_AAD).copyBytes()
                .also { check(it.size <= MAX_ENCRYPTED_BYTES) }
        } catch (_: Throwable) {
            return ShareIntentResult.PERSISTENCE_ERROR
        }
        try {
            // One SavedStateHandle replacement is the commit point. The previous encrypted event
            // remains intact if encryption or persistence fails before this assignment completes.
            persistEncryptedQueue(savedStateHandle, encryptedBytes)
        } catch (_: Throwable) {
            return ShareIntentResult.PERSISTENCE_ERROR
        }
        queue = queue + SharedTelegramLink(eventId, canonicalLink)
        publishHead()
        return ShareIntentResult.ACCEPTED
    }

    @Synchronized
    fun consume(eventId: Long): String? {
        val event = queue.firstOrNull()?.takeIf { it.eventId == eventId } ?: return null
        val remaining = queue.drop(1)
        val encrypted = try {
            codec.encrypt(encodeQueue(remaining), QUEUE_AAD).copyBytes()
        } catch (_: Throwable) { return null }
        try { persistEncryptedQueue(savedStateHandle, encrypted) } catch (_: Throwable) { return null }
        queue = remaining
        publishHead()
        return event.canonicalLink
    }

    private fun restoreQueue(): List<SharedTelegramLink> {
        val hasQueue = runCatching { KEY_ENCRYPTED_QUEUE in savedStateHandle.keys() }.getOrDefault(true)
        if (hasQueue) {
            val restored = runCatching {
                val bytes = savedStateHandle.get<ByteArray>(KEY_ENCRYPTED_QUEUE)
                    ?.takeIf { it.isNotEmpty() && it.size <= MAX_ENCRYPTED_BYTES }
                    ?: return@runCatching emptyList()
                decodeQueue(codec.decrypt(EncryptedValue.fromCiphertext(bytes), QUEUE_AAD))
            }.getOrNull()
            if (restored == null) clearAllPersistedStateBestEffort() else clearLegacyStateBestEffort()
            return restored.orEmpty()
        }
        val hasCurrentEnvelope = runCatching { KEY_ENCRYPTED_EVENT in savedStateHandle.keys() }
            .getOrDefault(true)
        if (hasCurrentEnvelope) {
            val restored = runCatching {
                val bytes = savedStateHandle.get<ByteArray>(KEY_ENCRYPTED_EVENT)
                    ?.takeIf { it.isNotEmpty() && it.size <= MAX_ENCRYPTED_BYTES }
                    ?: return@runCatching null
                decodeEnvelope(codec.decrypt(EncryptedValue.fromCiphertext(bytes), AAD))
            }.getOrNull()
            if (restored == null) {
                clearAllPersistedStateBestEffort()
                return emptyList()
            }
            clearLegacyStateBestEffort()
            return listOf(restored).also { migrateToQueueBestEffort(it) }
        }

        // One-time migration from v1's two-key state. Never combine a lone id or ciphertext with
        // another event: both must authenticate and parse before the event is exposed.
        val legacy = runCatching {
            val eventId = savedStateHandle.get<Long>(KEY_LEGACY_EVENT_ID)
                ?.takeIf { it > 0L } ?: return@runCatching null
            val bytes = savedStateHandle.get<ByteArray>(KEY_LEGACY_ENCRYPTED_LINK)
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_ENCRYPTED_BYTES }
                ?: return@runCatching null
            val link = decodeUtf8Strict(codec.decrypt(EncryptedValue.fromCiphertext(bytes), LEGACY_AAD))
            val canonical = TelegramSharedTextParser.extract(link) ?: return@runCatching null
            SharedTelegramLink(eventId, canonical)
        }.getOrNull()
        if (legacy == null) {
            clearLegacyStateBestEffort()
            return emptyList()
        }
        return listOf(legacy).also { migrateToQueueBestEffort(it) }
    }

    private fun migrateToQueueBestEffort(events: List<SharedTelegramLink>) {
        runCatching {
            persistEncryptedQueue(
                savedStateHandle,
                codec.encrypt(encodeQueue(events), QUEUE_AAD).copyBytes(),
            )
            savedStateHandle.remove<ByteArray>(KEY_ENCRYPTED_EVENT)
            clearLegacyStateBestEffort()
        }
    }

    private fun publishHead() {
        mutablePending.value = queue.firstOrNull()
        mutablePendingCount.value = queue.size
    }

    private fun clearLegacyStateBestEffort() {
        runCatching {
            savedStateHandle.remove<ByteArray>(KEY_LEGACY_ENCRYPTED_LINK)
            savedStateHandle.remove<Long>(KEY_LEGACY_EVENT_ID)
        }
    }

    private fun clearAllPersistedStateBestEffort() {
        runCatching { savedStateHandle.remove<ByteArray>(KEY_ENCRYPTED_QUEUE) }
        runCatching { savedStateHandle.remove<ByteArray>(KEY_ENCRYPTED_EVENT) }
        clearLegacyStateBestEffort()
    }

    private fun encodeEnvelope(eventId: Long, canonicalLink: String): ByteArray {
        require(eventId > 0L)
        val linkBytes = canonicalLink.toByteArray(Charsets.UTF_8)
        require(linkBytes.isNotEmpty() && linkBytes.size <= MAX_LINK_BYTES)
        return ByteBuffer.allocate(Int.SIZE_BYTES + Long.SIZE_BYTES + Int.SIZE_BYTES + linkBytes.size)
            .putInt(ENVELOPE_MAGIC)
            .putLong(eventId)
            .putInt(linkBytes.size)
            .put(linkBytes)
            .array()
    }

    private fun encodeQueue(events: List<SharedTelegramLink>): ByteArray {
        require(events.size <= MAX_QUEUE_SIZE)
        val envelopes = events.map { encodeEnvelope(it.eventId, it.canonicalLink) }
        val total = Int.SIZE_BYTES * 2 + envelopes.sumOf { Int.SIZE_BYTES + it.size }
        require(total <= MAX_PLAINTEXT_BYTES)
        return ByteBuffer.allocate(total).putInt(QUEUE_MAGIC).putInt(envelopes.size).apply {
            envelopes.forEach { putInt(it.size).put(it) }
        }.array()
    }

    private fun decodeQueue(payload: ByteArray): List<SharedTelegramLink>? {
        return try {
            if (payload.size < Int.SIZE_BYTES * 2 || payload.size > MAX_PLAINTEXT_BYTES) return null
            val buffer = ByteBuffer.wrap(payload)
            if (buffer.int != QUEUE_MAGIC) return null
            val count = buffer.int
            if (count !in 0..MAX_QUEUE_SIZE) return null
            val events = ArrayList<SharedTelegramLink>(count)
            repeat(count) {
                if (buffer.remaining() < Int.SIZE_BYTES) return null
                val envelopeSize = buffer.int
                if (envelopeSize !in 1..buffer.remaining()) return null
                val bytes = ByteArray(envelopeSize)
                buffer.get(bytes)
                events += decodeEnvelope(bytes) ?: return null
            }
            if (buffer.hasRemaining() || events.distinctBy { it.eventId }.size != events.size ||
                events.distinctBy { it.canonicalLink }.size != events.size
            ) null else events
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeEnvelope(payload: ByteArray): SharedTelegramLink? = runCatching {
        if (payload.size < Int.SIZE_BYTES + Long.SIZE_BYTES + Int.SIZE_BYTES) return@runCatching null
        val buffer = ByteBuffer.wrap(payload)
        if (buffer.int != ENVELOPE_MAGIC) return@runCatching null
        val eventId = buffer.long.takeIf { it > 0L } ?: return@runCatching null
        val linkLength = buffer.int
        if (linkLength !in 1..MAX_LINK_BYTES || linkLength != buffer.remaining()) return@runCatching null
        val linkBytes = ByteArray(linkLength).also(buffer::get)
        val link = decodeUtf8Strict(linkBytes)
        val canonical = TelegramSharedTextParser.extract(link) ?: return@runCatching null
        if (canonical != link) return@runCatching null
        SharedTelegramLink(eventId, canonical)
    }.getOrNull()

    private fun decodeUtf8Strict(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

    private companion object {
        const val KEY_ENCRYPTED_EVENT = "share_event_ciphertext_v2"
        const val KEY_ENCRYPTED_QUEUE = "share_queue_ciphertext_v3"
        const val KEY_LEGACY_EVENT_ID = "share_event_id"
        const val KEY_LEGACY_ENCRYPTED_LINK = "share_link_ciphertext"
        const val MAX_ENCRYPTED_BYTES = 64 * 1_024
        const val MAX_LINK_BYTES = 4 * 1_024
        const val MAX_QUEUE_SIZE = 8
        const val MAX_PLAINTEXT_BYTES = 48 * 1_024
        const val ENVELOPE_MAGIC = 0x51534932 // QSI2
        const val QUEUE_MAGIC = 0x51534933 // QSI3
        val AAD = "quncang:share-inbox:v2".toByteArray(Charsets.UTF_8)
        val QUEUE_AAD = "quncang:share-inbox:v3".toByteArray(Charsets.UTF_8)
        val LEGACY_AAD = "quncang:share-inbox:v1".toByteArray(Charsets.UTF_8)
    }
}

internal object TelegramSharedTextParser {
    private const val MAX_SHARED_CODE_POINTS = 8_192
    private const val MAX_SHARED_UTF8_BYTES = 32 * 1_024
    private val candidate = Regex(
        "(?i)(?<![A-Za-z0-9._/-])(?:https://)?(?:t\\.me|telegram\\.me)/" +
            "(?:c/[0-9]+/(?:[0-9]+/)?[0-9]+|[A-Za-z0-9_]{5,}/(?:[0-9]+/)?[0-9]+)" +
            "(?:\\?single)?",
    )
    private val allowedSeparators = setOf('\r'.code, '\n'.code, '\t'.code)

    fun extract(sharedText: CharSequence?): String? {
        val raw = sharedText?.toString() ?: return null
        if (raw.length > MAX_SHARED_CODE_POINTS * 2 ||
            raw.codePointCount(0, raw.length) > MAX_SHARED_CODE_POINTS ||
            raw.toByteArray(Charsets.UTF_8).size > MAX_SHARED_UTF8_BYTES ||
            raw.codePoints().anyMatch { Character.isISOControl(it) && it !in allowedSeparators }
        ) return null

        canonicalize(raw.trim())?.let { return it }
        return candidate.findAll(raw).mapNotNull { match ->
            canonicalize(match.value.trimEnd(*TRAILING_PUNCTUATION))
        }.firstOrNull()
    }

    private fun canonicalize(value: String): String? =
        TelegramMessageLinkParser.parse(value).getOrNull()?.originalLink

    private val TRAILING_PUNCTUATION = charArrayOf(
        '.', ',', ';', ':', '!', '?',
        '。', '，', '；', '：', '！', '？',
        ')', ']', '}',
    )
}
