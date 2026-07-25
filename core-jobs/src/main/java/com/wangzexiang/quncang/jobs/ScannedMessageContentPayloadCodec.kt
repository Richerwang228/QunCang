package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.DateTimeFormatting
import com.wangzexiang.quncang.telegram.api.DateTimePartPrecision
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.MessageTextEntity
import com.wangzexiang.quncang.telegram.api.PinnedTdlibEntityContract
import com.wangzexiang.quncang.telegram.api.TextEntityKind
import com.wangzexiang.quncang.telegram.api.TextEntityParameters
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.charset.StandardCharsets

/** Decrypted, media-reference-independent content stored in a message row. */
sealed interface ScannedMessageContentPayload {
    val archiveType: ArchiveMessageType

    data class Text(val text: FormattedMessageText) : ScannedMessageContentPayload {
        override val archiveType = ArchiveMessageType.TEXT
        override fun toString(): String = "Text(text=<redacted>)"
    }

    data class Photo(
        val width: Int,
        val height: Int,
        val caption: FormattedMessageText,
    ) : ScannedMessageContentPayload {
        override val archiveType = ArchiveMessageType.PHOTO
        override fun toString(): String = "Photo(dimensions=<redacted>, caption=<redacted>)"
    }

    data class Video(
        val width: Int,
        val height: Int,
        val durationSeconds: Int,
        val fileName: String,
        val mimeType: String,
        val caption: FormattedMessageText,
    ) : ScannedMessageContentPayload {
        override val archiveType = ArchiveMessageType.VIDEO
        override fun toString(): String = "Video(metadata=<redacted>, caption=<redacted>)"
    }

    data class Document(
        val fileName: String,
        val mimeType: String,
        val caption: FormattedMessageText,
    ) : ScannedMessageContentPayload {
        override val archiveType = ArchiveMessageType.DOCUMENT
        override fun toString(): String = "Document(metadata=<redacted>, caption=<redacted>)"
    }

    data class Other(val constructor: String) : ScannedMessageContentPayload {
        override val archiveType = ArchiveMessageType.OTHER
        override fun toString(): String = "Other(constructor=<redacted>)"
    }
}

class InvalidScannedMessagePayloadException(cause: Throwable? = null) :
    IOException("Stored message content is invalid or unsupported", cause) {
    override fun toString(): String = "InvalidScannedMessagePayloadException(message=<redacted>)"
}

/**
 * Stable binary codec for the plaintext that is encrypted into MessageItemEntity.
 *
 * V2 begins with a magic/version header and typed entity arguments. Payloads written before V2
 * have no header and remain readable. Decoding is deliberately bounded and rejects trailing data.
 */
object ScannedMessageContentPayloadCodec {
    private const val MAGIC = 0x54415043 // "TAPC"
    private const val VERSION = 2
    private const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    private const val MAX_METADATA_BYTES = 256 * 1024
    private const val MAX_PARAMETER_BYTES = 256 * 1024
    private const val MAX_ENTITIES = 100_000

    fun encode(content: ArchiveMessageContent): ByteArray = encode(content.toPayload())

    fun encode(content: ScannedMessageContentPayload): ByteArray = try {
        BoundedByteArrayOutputStream(MAX_PAYLOAD_BYTES).use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeBoundedString(content.archiveType.wireCode, MAX_METADATA_BYTES)
                when (content) {
                    is ScannedMessageContentPayload.Text -> output.writeFormattedV2(content.text)
                    is ScannedMessageContentPayload.Photo -> {
                        output.writeInt(content.width)
                        output.writeInt(content.height)
                        output.writeFormattedV2(content.caption)
                    }
                    is ScannedMessageContentPayload.Video -> {
                        output.writeInt(content.width)
                        output.writeInt(content.height)
                        output.writeInt(content.durationSeconds)
                        output.writeBoundedString(content.fileName, MAX_METADATA_BYTES)
                        output.writeBoundedString(content.mimeType, MAX_METADATA_BYTES)
                        output.writeFormattedV2(content.caption)
                    }
                    is ScannedMessageContentPayload.Document -> {
                        output.writeBoundedString(content.fileName, MAX_METADATA_BYTES)
                        output.writeBoundedString(content.mimeType, MAX_METADATA_BYTES)
                        output.writeFormattedV2(content.caption)
                    }
                    is ScannedMessageContentPayload.Other ->
                        output.writeBoundedString(content.constructor, MAX_METADATA_BYTES)
                }
            }
            bytes.toByteArray()
        }
    } catch (failure: IllegalArgumentException) {
        throw InvalidScannedMessagePayloadException(failure)
    }

    fun decode(payload: ByteArray): ScannedMessageContentPayload {
        if (payload.isEmpty() || payload.size > MAX_PAYLOAD_BYTES) {
            throw InvalidScannedMessagePayloadException()
        }
        return try {
            ByteArrayInputStream(payload).use { bytes ->
                bytes.mark(payload.size)
                val input = DataInputStream(bytes)
                val decoded = if (payload.size >= Int.SIZE_BYTES && input.readInt() == MAGIC) {
                    decodeV2(input)
                } else {
                    bytes.reset()
                    decodeLegacy(DataInputStream(bytes))
                }
                if (bytes.available() != 0) throw InvalidScannedMessagePayloadException()
                decoded
            }
        } catch (failure: InvalidScannedMessagePayloadException) {
            throw failure
        } catch (failure: EOFException) {
            throw InvalidScannedMessagePayloadException(failure)
        } catch (failure: IOException) {
            throw InvalidScannedMessagePayloadException(failure)
        } catch (failure: IllegalArgumentException) {
            throw InvalidScannedMessagePayloadException(failure)
        }
    }

    private fun decodeV2(input: DataInputStream): ScannedMessageContentPayload {
        if (input.readInt() != VERSION) throw InvalidScannedMessagePayloadException()
        return input.readContent(input.readBoundedString(MAX_METADATA_BYTES), legacy = false)
    }

    private fun decodeLegacy(input: DataInputStream): ScannedMessageContentPayload =
        input.readContent(input.readUTF(), legacy = true)

    private fun DataInputStream.readContent(
        typeCode: String,
        legacy: Boolean,
    ): ScannedMessageContentPayload = when (ArchiveMessageType.fromWire(typeCode)) {
        ArchiveMessageType.TEXT -> ScannedMessageContentPayload.Text(readFormatted(legacy))
        ArchiveMessageType.PHOTO -> ScannedMessageContentPayload.Photo(
            width = readInt(),
            height = readInt(),
            caption = readFormatted(legacy),
        )
        ArchiveMessageType.VIDEO -> ScannedMessageContentPayload.Video(
            width = readInt(),
            height = readInt(),
            durationSeconds = readInt(),
            fileName = readPayloadString(legacy, MAX_METADATA_BYTES),
            mimeType = readPayloadString(legacy, MAX_METADATA_BYTES),
            caption = readFormatted(legacy),
        )
        ArchiveMessageType.DOCUMENT -> ScannedMessageContentPayload.Document(
            fileName = readPayloadString(legacy, MAX_METADATA_BYTES),
            mimeType = readPayloadString(legacy, MAX_METADATA_BYTES),
            caption = readFormatted(legacy),
        )
        ArchiveMessageType.OTHER -> ScannedMessageContentPayload.Other(
            readPayloadString(legacy, MAX_METADATA_BYTES),
        )
        ArchiveMessageType.UNKNOWN -> throw InvalidScannedMessagePayloadException()
    }

    private fun DataOutputStream.writeFormattedV2(value: FormattedMessageText) {
        writeBoundedString(value.text, MAX_TEXT_BYTES)
        require(value.entities.size <= MAX_ENTITIES)
        writeInt(value.entities.size)
        value.entities.forEach { entity ->
            validateEntityRange(value.text, entity)
            writeInt(entity.offset)
            writeInt(entity.length)
            writeBoundedString(entity.kind.name, MAX_METADATA_BYTES)
            writeParameters(entity.parameters)
        }
    }

    private fun DataInputStream.readFormatted(legacy: Boolean): FormattedMessageText {
        val text = readPayloadString(legacy, MAX_TEXT_BYTES)
        val count = readInt()
        if (count !in 0..MAX_ENTITIES) throw InvalidScannedMessagePayloadException()
        val entities = ArrayList<MessageTextEntity>(count)
        repeat(count) {
            val offset = readInt()
            val length = readInt()
            val kindCode = readPayloadString(legacy, MAX_METADATA_BYTES)
            val kind = runCatching { TextEntityKind.valueOf(kindCode) }.getOrNull()
            val entity = if (legacy) {
                readLegacyEntity(offset, length, kind)
            } else {
                val parameters = readParameters()
                MessageTextEntity(
                    offset = offset,
                    length = length,
                    kind = kind ?: throw InvalidScannedMessagePayloadException(),
                    parameters = parameters,
                )
            }
            validateEntityRange(text, entity)
            entities += entity
        }
        return FormattedMessageText(text, entities)
    }

    private fun DataOutputStream.writeParameters(value: TextEntityParameters) = when (value) {
        TextEntityParameters.None -> writeByte(0)
        is TextEntityParameters.PreCode -> {
            writeByte(1); writeBoundedString(value.language, MAX_PARAMETER_BYTES)
        }
        is TextEntityParameters.TextUrl -> {
            writeByte(2); writeBoundedString(value.url, MAX_PARAMETER_BYTES)
        }
        is TextEntityParameters.MentionName -> {
            writeByte(3); writeLong(value.userId)
        }
        is TextEntityParameters.CustomEmoji -> {
            writeByte(4); writeLong(value.customEmojiId)
        }
        is TextEntityParameters.MediaTimestamp -> {
            writeByte(5); writeInt(value.seconds)
        }
        is TextEntityParameters.DateTime -> {
            writeByte(6); writeInt(value.unixTime); writeDateTimeFormatting(value.formatting)
        }
        is TextEntityParameters.RawUnknown -> {
            writeByte(7); writeNullableInt(value.constructor)
        }
    }

    private fun DataInputStream.readParameters(): TextEntityParameters = when (readUnsignedByte()) {
        0 -> TextEntityParameters.None
        1 -> TextEntityParameters.PreCode(readBoundedString(MAX_PARAMETER_BYTES))
        2 -> TextEntityParameters.TextUrl(readBoundedString(MAX_PARAMETER_BYTES))
        3 -> TextEntityParameters.MentionName(readLong())
        4 -> TextEntityParameters.CustomEmoji(readLong())
        5 -> TextEntityParameters.MediaTimestamp(readInt())
        6 -> TextEntityParameters.DateTime(readInt(), readDateTimeFormatting())
        7 -> TextEntityParameters.RawUnknown(readNullableInt())
        else -> throw InvalidScannedMessagePayloadException()
    }

    private fun DataOutputStream.writeDateTimeFormatting(value: DateTimeFormatting) = when (value) {
        DateTimeFormatting.Original -> writeByte(0)
        DateTimeFormatting.Relative -> writeByte(1)
        is DateTimeFormatting.Absolute -> {
            writeByte(2)
            writePartPrecision(value.timePrecision)
            writePartPrecision(value.datePrecision)
            writeBoolean(value.showDayOfWeek)
        }
        is DateTimeFormatting.RawUnknown -> {
            writeByte(3); writeInt(value.constructor)
        }
    }

    private fun DataInputStream.readDateTimeFormatting(): DateTimeFormatting = when (readUnsignedByte()) {
        0 -> DateTimeFormatting.Original
        1 -> DateTimeFormatting.Relative
        2 -> DateTimeFormatting.Absolute(readPartPrecision(), readPartPrecision(), readBoolean())
        3 -> DateTimeFormatting.RawUnknown(readInt())
        else -> throw InvalidScannedMessagePayloadException()
    }

    private fun DataOutputStream.writePartPrecision(value: DateTimePartPrecision) = when (value) {
        DateTimePartPrecision.None -> writeByte(0)
        DateTimePartPrecision.Short -> writeByte(1)
        DateTimePartPrecision.Long -> writeByte(2)
        is DateTimePartPrecision.RawUnknown -> {
            writeByte(3); writeNullableInt(value.constructor)
        }
    }

    private fun DataInputStream.readPartPrecision(): DateTimePartPrecision = when (readUnsignedByte()) {
        0 -> DateTimePartPrecision.None
        1 -> DateTimePartPrecision.Short
        2 -> DateTimePartPrecision.Long
        3 -> DateTimePartPrecision.RawUnknown(readNullableInt())
        else -> throw InvalidScannedMessagePayloadException()
    }

    private fun DataInputStream.readLegacyEntity(
        offset: Int,
        length: Int,
        kind: TextEntityKind?,
    ): MessageTextEntity {
        val textArgument = readNullableLegacyUtf()
        val numericArgument = if (readBoolean()) readLong() else null
        val rawConstructor = if (readBoolean()) readInt() else null
        val resolvedKind = kind ?: TextEntityKind.OTHER
        val expectedConstructor = PinnedTdlibEntityContract.constructorFor(resolvedKind)
        if (resolvedKind == TextEntityKind.OTHER) {
            // The legacy writer always persisted getConstructor(). A missing value can't prove
            // which future TDLib type was scanned, and a pinned known constructor contradicts
            // the serialized OTHER/future kind. Both cases must fail closed.
            if (rawConstructor == null ||
                PinnedTdlibEntityContract.kindForConstructor(rawConstructor) != null
            ) throw InvalidScannedMessagePayloadException()
        } else if (rawConstructor == null || rawConstructor != expectedConstructor) {
            // Never trust the separately serialized enum name when it contradicts pinned td_api.
            throw InvalidScannedMessagePayloadException()
        }
        val parameters = when (resolvedKind) {
            TextEntityKind.PRE_CODE -> TextEntityParameters.PreCode(
                textArgument.requireOnlyTextArgument(numericArgument),
            )
            TextEntityKind.TEXT_URL -> TextEntityParameters.TextUrl(
                textArgument.requireOnlyTextArgument(numericArgument),
            )
            TextEntityKind.MENTION_NAME -> TextEntityParameters.MentionName(
                numericArgument.requireOnlyNumericArgument(textArgument),
            )
            TextEntityKind.CUSTOM_EMOJI -> TextEntityParameters.CustomEmoji(
                numericArgument.requireOnlyNumericArgument(textArgument),
            )
            TextEntityKind.MEDIA_TIMESTAMP -> TextEntityParameters.MediaTimestamp(
                numericArgument.requireOnlyNumericArgument(textArgument).toIntExact(),
            )
            TextEntityKind.DATE_TIME -> TextEntityParameters.DateTime(
                numericArgument.requireOnlyNumericArgument(textArgument).toIntExact(),
                DateTimeFormatting.Original,
            )
            TextEntityKind.OTHER -> {
                if (textArgument != null || numericArgument != null) throw InvalidScannedMessagePayloadException()
                TextEntityParameters.RawUnknown(rawConstructor)
            }
            else -> {
                if (textArgument != null || numericArgument != null) throw InvalidScannedMessagePayloadException()
                TextEntityParameters.None
            }
        }
        return MessageTextEntity(offset, length, resolvedKind, parameters)
    }

    private fun String?.requireOnlyTextArgument(numeric: Long?): String {
        if (this == null || numeric != null) throw InvalidScannedMessagePayloadException()
        return this
    }

    private fun Long?.requireOnlyNumericArgument(text: String?): Long {
        if (this == null || text != null) throw InvalidScannedMessagePayloadException()
        return this
    }

    private fun Long.toIntExact(): Int {
        if (this !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw InvalidScannedMessagePayloadException()
        }
        return toInt()
    }

    private fun DataOutputStream.writeBoundedString(value: String, maxBytes: Int) {
        val encoded = value.toByteArray(StandardCharsets.UTF_8)
        require(encoded.size <= maxBytes)
        writeInt(encoded.size)
        write(encoded)
    }

    private fun DataInputStream.readBoundedString(maxBytes: Int): String {
        val length = readInt()
        if (length !in 0..maxBytes) throw InvalidScannedMessagePayloadException()
        val bytes = ByteArray(length)
        readFully(bytes)
        val decoded = StandardCharsets.UTF_8.newDecoder().runCatching { decode(java.nio.ByteBuffer.wrap(bytes)) }
            .getOrElse { throw InvalidScannedMessagePayloadException(it) }
            .toString()
        if (!decoded.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) {
            throw InvalidScannedMessagePayloadException()
        }
        return decoded
    }

    private fun DataInputStream.readPayloadString(legacy: Boolean, maxBytes: Int): String =
        if (legacy) readUTF().also {
            if (it.toByteArray(StandardCharsets.UTF_8).size > maxBytes) {
                throw InvalidScannedMessagePayloadException()
            }
        } else readBoundedString(maxBytes)

    private fun DataInputStream.readNullableLegacyUtf(): String? = if (readBoolean()) readUTF() else null

    private fun DataOutputStream.writeNullableInt(value: Int?) {
        writeBoolean(value != null)
        if (value != null) writeInt(value)
    }

    private fun DataInputStream.readNullableInt(): Int? = if (readBoolean()) readInt() else null

    private fun validateEntityRange(text: String, entity: MessageTextEntity) {
        if (entity.offset > text.length || entity.length > text.length - entity.offset) {
            throw InvalidScannedMessagePayloadException()
        }
    }

    private fun ArchiveMessageContent.toPayload(): ScannedMessageContentPayload = when (this) {
        is ArchiveMessageContent.Text -> ScannedMessageContentPayload.Text(text)
        is ArchiveMessageContent.Photo -> ScannedMessageContentPayload.Photo(width, height, caption)
        is ArchiveMessageContent.Video -> ScannedMessageContentPayload.Video(
            width, height, durationSeconds, fileName, mimeType, caption,
        )
        is ArchiveMessageContent.Document -> ScannedMessageContentPayload.Document(fileName, mimeType, caption)
        is ArchiveMessageContent.Other -> ScannedMessageContentPayload.Other(constructor)
    }

    private class BoundedByteArrayOutputStream(
        private val maximumBytes: Int,
    ) : ByteArrayOutputStream() {
        override fun write(value: Int) {
            ensureCapacityFor(1)
            super.write(value)
        }

        override fun write(value: ByteArray, offset: Int, length: Int) {
            if (offset < 0 || length < 0 || offset > value.size - length) {
                throw IndexOutOfBoundsException()
            }
            ensureCapacityFor(length)
            super.write(value, offset, length)
        }

        private fun ensureCapacityFor(additionalBytes: Int) {
            if (additionalBytes > maximumBytes - size()) {
                throw InvalidScannedMessagePayloadException()
            }
        }
    }
}
