package com.wangzexiang.quncang.export

import java.io.ByteArrayInputStream
import java.io.InputStream
import com.wangzexiang.quncang.telegram.api.PinnedTdlibEntityContract
import java.security.MessageDigest

const val EXPORT_SCHEMA_V1 = "telegram-local-archive/v1"

enum class ReplyAvailability { NONE, EXPORTED, NOT_EXPORTED }

/** Every TDLib textEntityType supported by TDLib 1.8.66. Offsets are UTF-16 code units. */
enum class ExportTextEntityType {
    MENTION,
    HASHTAG,
    CASHTAG,
    BOT_COMMAND,
    URL,
    EMAIL_ADDRESS,
    PHONE_NUMBER,
    BANK_CARD_NUMBER,
    BOLD,
    ITALIC,
    UNDERLINE,
    STRIKETHROUGH,
    SPOILER,
    CODE,
    PRE,
    PRE_CODE,
    BLOCK_QUOTE,
    EXPANDABLE_BLOCK_QUOTE,
    TEXT_URL,
    MENTION_NAME,
    CUSTOM_EMOJI,
    MEDIA_TIMESTAMP,
    DATE_TIME,
}

enum class DateTimeFormatKind { ORIGINAL, RELATIVE, ABSOLUTE }
enum class DateTimePartPrecision { NONE, SHORT, LONG }

data class DateTimeFormat(
    val kind: DateTimeFormatKind,
    val timePrecision: DateTimePartPrecision? = null,
    val datePrecision: DateTimePartPrecision? = null,
    val showDayOfWeek: Boolean? = null,
) {
    init {
        if (kind == DateTimeFormatKind.ABSOLUTE) {
            require(timePrecision != null && datePrecision != null && showDayOfWeek != null)
        } else {
            require(timePrecision == null && datePrecision == null && showDayOfWeek == null)
        }
    }
}

sealed interface TextEntityParameters {
    data object None : TextEntityParameters
    data class PreCode(val language: String) : TextEntityParameters {
        init {
            requireTdlibCleanInputString(language, "PreCode language")
        }
        override fun toString(): String = "PreCode(language=<redacted>)"
    }
    data class TextUrl(val url: String) : TextEntityParameters {
        init {
            requireTdlibCleanInputString(url, "Text URL")
            requireTdlibCanonicalLink(url)
        }
        override fun toString(): String = "TextUrl(url=<redacted>)"
    }
    data class MentionName(val userId: String) : TextEntityParameters {
        init {
            val id = requireCanonicalLong(userId, "Mention user ID")
            // td/telegram/UserId.h at the pinned TDLib 1.8.66 commit.
            require(id in 1..TDLIB_MAX_USER_ID) { "Mention user ID is outside TDLib's valid range" }
        }
        override fun toString(): String = "MentionName(userId=<redacted>)"
    }
    data class CustomEmoji(val customEmojiId: String) : TextEntityParameters {
        init {
            require(requireCanonicalLong(customEmojiId, "Custom emoji ID") != 0L) {
                "Custom emoji ID must be non-zero"
            }
        }
        override fun toString(): String = "CustomEmoji(customEmojiId=<redacted>)"
    }
    data class MediaTimestamp(val seconds: Int) : TextEntityParameters {
        init { require(seconds >= 0) }
    }
    data class DateTime(val unixTime: Int, val format: DateTimeFormat) : TextEntityParameters {
        init { require(unixTime > 0) { "Date/time Unix time must be positive" } }
        override fun toString(): String = "DateTime(value=<redacted>)"
    }
}

data class ExportTextEntity(
    val offset: Int,
    val length: Int,
    val type: ExportTextEntityType,
    val parameters: TextEntityParameters = TextEntityParameters.None,
) {
    init {
        require(offset >= 0 && length > 0)
        Math.addExact(offset, length)
        val validParameters = when (type) {
            ExportTextEntityType.PRE_CODE -> parameters is TextEntityParameters.PreCode
            ExportTextEntityType.TEXT_URL -> parameters is TextEntityParameters.TextUrl
            ExportTextEntityType.MENTION_NAME -> parameters is TextEntityParameters.MentionName
            ExportTextEntityType.CUSTOM_EMOJI -> parameters is TextEntityParameters.CustomEmoji
            ExportTextEntityType.MEDIA_TIMESTAMP -> parameters is TextEntityParameters.MediaTimestamp
            ExportTextEntityType.DATE_TIME -> parameters is TextEntityParameters.DateTime
            else -> parameters === TextEntityParameters.None
        }
        require(validParameters) { "Text entity parameters do not match its type" }
    }

    override fun toString(): String =
        "ExportTextEntity(offset=$offset, length=$length, type=$type, parameters=<redacted>)"
}

class ExportFormattedText(
    val text: String,
    entities: List<ExportTextEntity> = emptyList(),
) {
    val entities: List<ExportTextEntity> = immutableSnapshot(entities)

    init {
        require(isWellFormedUtf16(text)) { "Formatted text contains malformed UTF-16" }
        require(entities.size <= 100_000) { "Formatted text has too many entities" }
        val ordered = this.entities.sortedWith(TEXT_ENTITY_COMPARATOR)
        require(this.entities == ordered) { "Text entities must use canonical TDLib order" }
        require(this.entities.distinct().size == this.entities.size) { "Duplicate text entity" }
        this.entities.forEach { entity ->
            val end = Math.addExact(entity.offset, entity.length)
            require(end <= text.length) { "Text entity is outside formatted text" }
            require(isUtf16Boundary(text, entity.offset) && isUtf16Boundary(text, end)) {
                "Text entity splits a UTF-16 surrogate pair"
            }
        }
        val active = java.util.ArrayDeque<ExportTextEntity>()
        // This is a direct transcription of are_entities_valid() from the pinned TDLib 1.8.66
        // MessageEntity.cpp. Category and type counters keep the state machine O(n).
        val activeTypes = IntArray(ExportTextEntityType.entries.size)
        val splittableEnd = IntArray(SPLITTABLE_ENTITY_TYPES.size) { -1 }
        var activePre = 0
        var activeContinuous = 0
        var activeQuote = 0
        var activeSplittable = 0
        this.entities.forEach { entity ->
            while (true) {
                val previous = active.peekLast() ?: break
                if (entity.offset < previous.offset + previous.length) break
                val removed = active.removeLast()
                activeTypes[removed.type.ordinal]--
                if (removed.type in PRE_ENTITY_TYPES) activePre--
                if (removed.type in CONTINUOUS_ENTITY_TYPES) activeContinuous--
                if (removed.type in BLOCK_QUOTE_ENTITY_TYPES) activeQuote--
                if (removed.type in SPLITTABLE_ENTITY_TYPES) activeSplittable--
            }
            val parent = active.peekLast()
            parent?.let {
                require(entity.offset + entity.length <= parent.offset + parent.length) {
                    "Text entities cross instead of nesting"
                }
                require(activeTypes[entity.type.ordinal] == 0) {
                    "Text entities of the same type can't be nested"
                }
                require(activePre == 0) { "Pre/Code/DateTime entities can't contain entities" }
                require(entity.type !in PRE_ENTITY_TYPES || active.size == activeQuote) {
                    "Pre/Code/DateTime entities can only be nested in block quotes"
                }
                require(
                    !((entity.type in CONTINUOUS_ENTITY_TYPES || entity.type in BLOCK_QUOTE_ENTITY_TYPES) &&
                        activeContinuous > 0),
                ) { "Continuous/block-quote entities can't be nested in a continuous entity" }
                require(entity.type !in BLOCK_QUOTE_ENTITY_TYPES || activeQuote == 0) {
                    "Block quotes can't be nested"
                }
                require(activeSplittable == 0) {
                    "Splittable style entities must be split or merged before nesting"
                }
            }
            if (entity.type in SPLITTABLE_ENTITY_TYPES) {
                val index = SPLITTABLE_ENTITY_TYPES.indexOf(entity.type)
                require(splittableEnd[index] < entity.offset) {
                    "Adjacent or overlapping style entities of the same type must be merged"
                }
                splittableEnd[index] = entity.offset + entity.length
            }
            active.addLast(entity)
            activeTypes[entity.type.ordinal]++
            if (entity.type in PRE_ENTITY_TYPES) activePre++
            if (entity.type in CONTINUOUS_ENTITY_TYPES) activeContinuous++
            if (entity.type in BLOCK_QUOTE_ENTITY_TYPES) activeQuote++
            if (entity.type in SPLITTABLE_ENTITY_TYPES) activeSplittable++
        }
    }

    override fun equals(other: Any?): Boolean =
        other is ExportFormattedText && text == other.text && entities == other.entities

    override fun hashCode(): Int = 31 * text.hashCode() + entities.hashCode()

    override fun toString(): String = "ExportFormattedText(content=<redacted>, entities=${entities.size})"
}

data class ReplyReference(
    val messageId: String,
    val availability: ReplyAvailability,
) {
    init {
        requireCanonicalLong(messageId, "Reply message ID")
        require(availability != ReplyAvailability.NONE)
    }

    override fun toString(): String = "ReplyReference(messageId=<redacted>, availability=$availability)"
}

data class ExportMedia(
    val artifactEntryName: String,
    val kind: String,
    val mimeType: String,
    val originalFileName: String?,
    val declaredBytes: Long?,
    val actualBytes: Long,
    val sha256: String,
) {
    init {
        ZipEntryName.validate(artifactEntryName)
        requireWellFormedUtf16(kind, "Media kind")
        requireWellFormedUtf16(mimeType, "Media MIME type")
        originalFileName?.let { requireWellFormedUtf16(it, "Original file name") }
        require(kind.isNotBlank() && mimeType.isNotBlank())
        require(declaredBytes == null || declaredBytes >= 0)
        require(actualBytes >= 0 && sha256.matches(SHA256))
    }

    override fun toString(): String = "ExportMedia(identity=<redacted>, kind=$kind, bytes=$actualBytes, sha256=<redacted>)"
}

/**
 * Stable, acquisition-engine-neutral message representation written to export artifacts.
 *
 * [chatId] and [senderId] are opaque wire identifiers. Consumers must compare or preserve them
 * verbatim and must not infer TDLib numeric domains, signs, or Telegram peer kinds from their
 * spelling. The production acquisition adapter owns the mapping from engine-specific identities
 * (for example TDLib `Long` chat/user identifiers) into these stable wire strings.
 */
class ExportMessage(
    val messageId: String,
    val chatId: String,
    val chatTitle: String,
    val senderId: String,
    val senderDisplayName: String,
    val senderKind: String,
    val sentAtEpochSeconds: Long,
    val text: ExportFormattedText? = null,
    val caption: ExportFormattedText? = null,
    val albumId: String? = null,
    val reply: ReplyReference? = null,
    media: List<ExportMedia> = emptyList(),
) {
    val media: List<ExportMedia> = immutableSnapshot(media)

    init {
        requireCanonicalLong(messageId, "Message ID")
        requireWellFormedUtf16(chatId, "Chat ID")
        requireWellFormedUtf16(chatTitle, "Chat title")
        requireWellFormedUtf16(senderId, "Sender ID")
        requireWellFormedUtf16(senderDisplayName, "Sender display name")
        requireWellFormedUtf16(senderKind, "Sender kind")
        albumId?.let { requireWellFormedUtf16(it, "Album ID") }
        require(chatId.isNotBlank() && senderId.isNotBlank())
        require(senderKind.isNotBlank())
        require(albumId == null || albumId.isNotBlank())
        require(sentAtEpochSeconds in 0..MAX_EXPORT_EPOCH_SECONDS) { "Message timestamp is outside the supported UTC range" }
    }

    internal val numericMessageId: Long get() = messageId.toLong()

    fun copy(
        messageId: String = this.messageId,
        chatId: String = this.chatId,
        chatTitle: String = this.chatTitle,
        senderId: String = this.senderId,
        senderDisplayName: String = this.senderDisplayName,
        senderKind: String = this.senderKind,
        sentAtEpochSeconds: Long = this.sentAtEpochSeconds,
        text: ExportFormattedText? = this.text,
        caption: ExportFormattedText? = this.caption,
        albumId: String? = this.albumId,
        reply: ReplyReference? = this.reply,
        media: List<ExportMedia> = this.media,
    ) = ExportMessage(
        messageId, chatId, chatTitle, senderId, senderDisplayName, senderKind,
        sentAtEpochSeconds, text, caption, albumId, reply, media,
    )

    override fun equals(other: Any?): Boolean = other is ExportMessage &&
        messageId == other.messageId && chatId == other.chatId && chatTitle == other.chatTitle &&
        senderId == other.senderId && senderDisplayName == other.senderDisplayName && senderKind == other.senderKind &&
        sentAtEpochSeconds == other.sentAtEpochSeconds && text == other.text && caption == other.caption &&
        albumId == other.albumId && reply == other.reply && media == other.media

    override fun hashCode(): Int {
        var result = messageId.hashCode()
        result = 31 * result + chatId.hashCode(); result = 31 * result + chatTitle.hashCode()
        result = 31 * result + senderId.hashCode(); result = 31 * result + senderDisplayName.hashCode()
        result = 31 * result + senderKind.hashCode(); result = 31 * result + sentAtEpochSeconds.hashCode()
        result = 31 * result + (text?.hashCode() ?: 0); result = 31 * result + (caption?.hashCode() ?: 0)
        result = 31 * result + (albumId?.hashCode() ?: 0); result = 31 * result + (reply?.hashCode() ?: 0)
        return 31 * result + media.hashCode()
    }

    override fun toString(): String =
        "ExportMessage(ids=<redacted>, sender=<redacted>, sentAt=$sentAtEpochSeconds, content=<redacted>, media=${media.size})"
}

data class VersionedExportPayload(
    val schemaVersion: String = EXPORT_SCHEMA_V1,
    val messages: Sequence<ExportMessage>,
) {
    init {
        requireWellFormedUtf16(schemaVersion, "Export schema version")
        require(schemaVersion.isNotBlank())
    }
}

private const val MAX_EXPORT_EPOCH_SECONDS = 253_402_300_799L

internal val EXPORT_MESSAGE_COMPARATOR: Comparator<ExportMessage> =
    compareBy<ExportMessage> { it.sentAtEpochSeconds }.thenBy { it.numericMessageId }

private val TEXT_ENTITY_COMPARATOR: Comparator<ExportTextEntity> =
    compareBy<ExportTextEntity> { it.offset }
        .thenByDescending { it.length }
        .thenBy { TDLIB_ENTITY_TYPE_PRIORITY.getValue(it.type) }

private val PRE_ENTITY_TYPES = setOf(
    ExportTextEntityType.CODE,
    ExportTextEntityType.PRE,
    ExportTextEntityType.PRE_CODE,
    ExportTextEntityType.DATE_TIME,
)

private val SPLITTABLE_ENTITY_TYPES = listOf(
    ExportTextEntityType.BOLD,
    ExportTextEntityType.ITALIC,
    ExportTextEntityType.UNDERLINE,
    ExportTextEntityType.STRIKETHROUGH,
    ExportTextEntityType.SPOILER,
)

private val BLOCK_QUOTE_ENTITY_TYPES = setOf(
    ExportTextEntityType.BLOCK_QUOTE,
    ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE,
)

private val CONTINUOUS_ENTITY_TYPES = setOf(
    ExportTextEntityType.MENTION,
    ExportTextEntityType.HASHTAG,
    ExportTextEntityType.BOT_COMMAND,
    ExportTextEntityType.URL,
    ExportTextEntityType.EMAIL_ADDRESS,
    ExportTextEntityType.TEXT_URL,
    ExportTextEntityType.MENTION_NAME,
    ExportTextEntityType.CASHTAG,
    ExportTextEntityType.PHONE_NUMBER,
    ExportTextEntityType.BANK_CARD_NUMBER,
    ExportTextEntityType.MEDIA_TIMESTAMP,
    ExportTextEntityType.CUSTOM_EMOJI,
)

/** MessageEntity::get_type_priority from pinned TDLib 1.8.66; intentionally independent of enum order. */
private val TDLIB_ENTITY_TYPE_PRIORITY = mapOf(
    ExportTextEntityType.MENTION to 50,
    ExportTextEntityType.HASHTAG to 50,
    ExportTextEntityType.BOT_COMMAND to 50,
    ExportTextEntityType.URL to 50,
    ExportTextEntityType.EMAIL_ADDRESS to 50,
    ExportTextEntityType.BOLD to 90,
    ExportTextEntityType.ITALIC to 91,
    ExportTextEntityType.CODE to 20,
    ExportTextEntityType.PRE to 11,
    ExportTextEntityType.PRE_CODE to 10,
    ExportTextEntityType.TEXT_URL to 49,
    ExportTextEntityType.MENTION_NAME to 49,
    ExportTextEntityType.CASHTAG to 50,
    ExportTextEntityType.PHONE_NUMBER to 50,
    ExportTextEntityType.UNDERLINE to 92,
    ExportTextEntityType.STRIKETHROUGH to 93,
    ExportTextEntityType.BLOCK_QUOTE to 0,
    ExportTextEntityType.BANK_CARD_NUMBER to 50,
    ExportTextEntityType.MEDIA_TIMESTAMP to 50,
    ExportTextEntityType.SPOILER to 94,
    ExportTextEntityType.CUSTOM_EMOJI to 99,
    ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE to 0,
    ExportTextEntityType.DATE_TIME to 30,
).also { check(it.size == ExportTextEntityType.entries.size) }

private const val TDLIB_MAX_USER_ID = (1L shl 40) - 1
private const val TDLIB_CLEAN_INPUT_MAX_UTF8_BYTES = 34_996

/**
 * Requires a value which can already be the output of TDLib clean_input_string(). TDLib mutates
 * caller input; values read back through td_api have already been cleaned. This rejects only bytes
 * that the pinned cleaner would remove/replace (and its exact output ceiling), rather than imposing
 * an invented programming-language grammar or the former 128-character cap.
 */
private fun requireTdlibCleanInputString(value: String, label: String) {
    require(isWellFormedUtf16(value)) { "$label must be valid UTF-8/UTF-16" }
    require(value.toByteArray(Charsets.UTF_8).size <= TDLIB_CLEAN_INPUT_MAX_UTF8_BYTES) {
        "$label exceeds TDLib's clean input limit"
    }
    val points = value.codePoints().toArray()
    points.forEach { codePoint ->
        require(codePoint == '\n'.code || codePoint == ' '.code || codePoint !in 0..31) {
            "$label isn't in TDLib-clean canonical form"
        }
        require(codePoint !in 0x2028..0x202e && codePoint !in TDLIB_REMOVED_CODE_POINTS) {
            "$label isn't in TDLib-clean canonical form"
        }
    }
    for (index in 0 until points.lastIndex) {
        require(!(points[index] in 0x200e..0x200f && points[index + 1] in 0x200e..0x200f)) {
            "$label isn't in TDLib-clean canonical form"
        }
    }
}

private val TDLIB_REMOVED_CODE_POINTS = setOf(0x0333, 0x033f, 0x030a)

/** LinkManager::check_link output schemes at the pinned commit. */
private fun requireTdlibCanonicalLink(value: String) {
    PinnedTdlibEntityContract.requireCanonicalLink(value)
}

internal fun requireCanonicalLong(value: String, label: String): Long {
    val parsed = value.toLongOrNull()
    require(parsed != null && parsed.toString() == value) { "$label must be a canonical signed 64-bit integer string" }
    return parsed
}

private fun isUtf16Boundary(value: String, offset: Int): Boolean =
    offset == 0 || offset == value.length ||
        !(Character.isHighSurrogate(value[offset - 1]) && Character.isLowSurrogate(value[offset]))

internal fun isWellFormedUtf16(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        val character = value[index]
        when {
            Character.isHighSurrogate(character) -> {
                if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return false
                index += 2
            }
            Character.isLowSurrogate(character) -> return false
            else -> index++
        }
    }
    return true
}

internal fun requireWellFormedUtf16(value: String, label: String = "String"): String {
    require(isWellFormedUtf16(value)) { "$label contains malformed UTF-16" }
    return value
}

internal fun <T> immutableSnapshot(values: Collection<T>): List<T> =
    java.util.Collections.unmodifiableList(ArrayList(values))

interface ExportPayloadDecoder {
    val schemaVersion: String
    fun decode(artifact: VerifiedArtifact): VersionedExportPayload
}

class ExportPayloadDecoderRegistry(decoders: Collection<ExportPayloadDecoder>) {
    private val bySchemaVersion = decoders.associateBy { it.schemaVersion }

    init {
        require(bySchemaVersion.size == decoders.size) { "Duplicate export payload decoder schema version" }
        require(bySchemaVersion.keys.all { it.isNotBlank() && isWellFormedUtf16(it) }) {
            "Decoder schema version must be non-blank well-formed UTF-16"
        }
    }

    fun decode(schemaVersion: String, artifact: VerifiedArtifact): VersionedExportPayload {
        val decoder = requireNotNull(bySchemaVersion[schemaVersion]) {
            "Unsupported export payload schema version"
        }
        return decoder.decode(artifact).also {
            require(it.schemaVersion == schemaVersion) { "Decoder returned a mismatched schema version" }
        }
    }
}

interface VerifiedArtifact {
    val entryName: String
    val contentType: String
    val byteLength: Long
    val sha256: String
    fun openStream(): InputStream
}

class InMemoryVerifiedArtifact(
    override val entryName: String,
    override val contentType: String,
    bytes: ByteArray,
) : VerifiedArtifact {
    private val content = bytes.copyOf()
    override val byteLength: Long = content.size.toLong()
    override val sha256: String = sha256Hex(content)

    init {
        ZipEntryName.validate(entryName)
        requireWellFormedUtf16(contentType, "Artifact content type")
        require(contentType.isNotBlank())
    }

    override fun openStream(): InputStream = ByteArrayInputStream(content)
    override fun toString(): String = "InMemoryVerifiedArtifact(entry=<redacted>, type=$contentType, bytes=$byteLength)"
}

data class ArtifactReceipt(
    val entryName: String,
    val byteLength: Long,
    val sha256: String,
) {
    init {
        ZipEntryName.validate(entryName)
        require(byteLength >= 0 && sha256.matches(SHA256))
    }

    override fun toString(): String = "ArtifactReceipt(entry=<redacted>, bytes=$byteLength, sha256=<redacted>)"
}

internal val SHA256 = Regex("[0-9a-f]{64}")

fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }
