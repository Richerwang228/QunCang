package com.wangzexiang.quncang.export

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** Strict reader for the stable messages.json schema produced by [JsonWriter]. */
class ExportJsonReader(
    private val maximumBytes: Int = 64 * 1024 * 1024,
    private val maximumDepth: Int = MAX_EXPORT_JSON_DEPTH,
) {
    init { require(maximumBytes > 0 && maximumDepth > 0) }

    fun read(bytes: ByteArray): List<ExportMessage> {
        require(bytes.size <= maximumBytes) { "Export JSON exceeds the configured size limit" }
        val source = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        requireNoDuplicateJsonKeys(source, maximumDepth)
        val root = Json.parseToJsonElement(source).jsonObject
        root.exact(ROOT_KEYS)
        require(root.string("schema_version") == EXPORT_SCHEMA_V1)
        require(root.string("timezone") == "UTC")
        val ids = mutableSetOf<String>()
        var previous: ExportMessage? = null
        return root.array("messages").map { parseMessage(it.jsonObject) }.onEach { message ->
            require(ids.add(message.messageId)) { "Duplicate message ID" }
            previous?.let { require(EXPORT_MESSAGE_COMPARATOR.compare(it, message) <= 0) { "Messages are not in stable order" } }
            previous = message
        }
    }

    private fun parseMessage(item: JsonObject): ExportMessage {
        item.exact(MESSAGE_KEYS)
        val timestamp = item.string("sent_at")
        val instant = Instant.parse(timestamp)
        require(TIMESTAMP.format(Instant.ofEpochSecond(instant.epochSecond)) == timestamp) {
            "Message timestamp must be canonical UTC whole-second ISO-8601"
        }
        return ExportMessage(
            messageId = item.string("message_id"),
            chatId = item.string("chat_id"),
            chatTitle = item.string("chat_title"),
            senderId = item.string("sender_id"),
            senderDisplayName = item.string("sender_display_name"),
            senderKind = item.string("sender_kind"),
            sentAtEpochSeconds = instant.epochSecond,
            text = item.nullableObject("text")?.let(::parseFormattedText),
            caption = item.nullableObject("caption")?.let(::parseFormattedText),
            albumId = item.nullableString("album_id"),
            reply = item.nullableObject("reply")?.let(::parseReply),
            media = item.array("media").map { parseMedia(it.jsonObject) },
        )
    }

    private fun parseFormattedText(item: JsonObject): ExportFormattedText {
        item.exact(FORMATTED_TEXT_KEYS)
        return ExportFormattedText(
            text = item.string("text"),
            entities = item.array("entities").map { parseEntity(it.jsonObject) },
        )
    }

    private fun parseEntity(item: JsonObject): ExportTextEntity {
        item.exact(ENTITY_KEYS)
        val type = item.string("type").wireEnum<ExportTextEntityType>()
        return ExportTextEntity(
            offset = item.int("offset"),
            length = item.int("length"),
            type = type,
            parameters = parseParameters(type, item.objectValue("parameters")),
        )
    }

    private fun parseParameters(type: ExportTextEntityType, item: JsonObject): TextEntityParameters = when (type) {
        ExportTextEntityType.PRE_CODE -> {
            item.exact(setOf("language")); TextEntityParameters.PreCode(item.string("language"))
        }
        ExportTextEntityType.TEXT_URL -> {
            item.exact(setOf("url")); TextEntityParameters.TextUrl(item.string("url"))
        }
        ExportTextEntityType.MENTION_NAME -> {
            item.exact(setOf("user_id")); TextEntityParameters.MentionName(item.string("user_id"))
        }
        ExportTextEntityType.CUSTOM_EMOJI -> {
            item.exact(setOf("custom_emoji_id")); TextEntityParameters.CustomEmoji(item.string("custom_emoji_id"))
        }
        ExportTextEntityType.MEDIA_TIMESTAMP -> {
            item.exact(setOf("seconds")); TextEntityParameters.MediaTimestamp(item.int("seconds"))
        }
        ExportTextEntityType.DATE_TIME -> {
            item.exact(setOf("unix_time", "format"))
            TextEntityParameters.DateTime(item.int("unix_time"), parseDateTimeFormat(item.objectValue("format")))
        }
        else -> {
            item.exact(emptySet()); TextEntityParameters.None
        }
    }

    private fun parseDateTimeFormat(item: JsonObject): DateTimeFormat {
        item.exact(DATE_TIME_FORMAT_KEYS)
        return DateTimeFormat(
            kind = item.string("kind").wireEnum(),
            timePrecision = item.nullableString("time_precision")?.wireEnum<DateTimePartPrecision>(),
            datePrecision = item.nullableString("date_precision")?.wireEnum<DateTimePartPrecision>(),
            showDayOfWeek = item.nullableBoolean("show_day_of_week"),
        )
    }

    private fun parseReply(item: JsonObject): ReplyReference {
        item.exact(REPLY_KEYS)
        return ReplyReference(item.string("message_id"), item.string("availability").wireEnum())
    }

    private fun parseMedia(item: JsonObject): ExportMedia {
        item.exact(MEDIA_KEYS)
        return ExportMedia(
            artifactEntryName = item.string("entry_name"),
            kind = item.string("kind"),
            mimeType = item.string("mime_type"),
            originalFileName = item.nullableString("original_file_name"),
            declaredBytes = item.nullableLong("declared_bytes"),
            actualBytes = item.long("actual_bytes"),
            sha256 = item.string("sha256"),
        )
    }

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
        val ROOT_KEYS = setOf("schema_version", "timezone", "messages")
        val MESSAGE_KEYS = setOf(
            "message_id", "chat_id", "chat_title", "sender_id", "sender_display_name", "sender_kind",
            "sent_at", "text", "caption", "album_id", "reply", "media",
        )
        val FORMATTED_TEXT_KEYS = setOf("text", "entities")
        val ENTITY_KEYS = setOf("offset", "length", "type", "parameters")
        val DATE_TIME_FORMAT_KEYS = setOf("kind", "time_precision", "date_precision", "show_day_of_week")
        val REPLY_KEYS = setOf("message_id", "availability")
        val MEDIA_KEYS = setOf(
            "entry_name", "kind", "mime_type", "original_file_name", "declared_bytes", "actual_bytes", "sha256",
        )
    }
}

private fun JsonObject.exact(expected: Set<String>) =
    require(keys == expected) { "Export JSON contains missing or unknown fields" }

private fun JsonObject.string(name: String): String {
    val value = (get(name) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?: throw IllegalArgumentException("Export JSON field is not a string")
    return requireWellFormedUtf16(value, "Export JSON string")
}

private fun JsonObject.int(name: String): Int =
    (get(name) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
        ?: throw IllegalArgumentException("Export JSON field is not an integer")

private fun JsonObject.long(name: String): Long =
    (get(name) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
        ?: throw IllegalArgumentException("Export JSON field is not an integer")

private fun JsonObject.array(name: String): JsonArray =
    get(name) as? JsonArray ?: throw IllegalArgumentException("Export JSON field is not an array")

private fun JsonObject.objectValue(name: String): JsonObject =
    get(name) as? JsonObject ?: throw IllegalArgumentException("Export JSON field is not an object")

private fun JsonObject.nullableObject(name: String): JsonObject? = when (val value: JsonElement? = get(name)) {
    JsonNull -> null
    is JsonObject -> value
    else -> throw IllegalArgumentException("Export JSON field is not a nullable object")
}

private fun JsonObject.nullableString(name: String): String? = when (val value: JsonElement? = get(name)) {
    JsonNull -> null
    is JsonPrimitive -> value.takeIf(JsonPrimitive::isString)?.content?.let {
        requireWellFormedUtf16(it, "Export JSON string")
    } ?: throw IllegalArgumentException("Export JSON field is not a nullable string")
    else -> throw IllegalArgumentException("Export JSON field is not a nullable string")
}

private fun JsonObject.nullableLong(name: String): Long? = when (val value: JsonElement? = get(name)) {
    JsonNull -> null
    is JsonPrimitive -> value.takeUnless(JsonPrimitive::isString)?.longOrNull
        ?: throw IllegalArgumentException("Export JSON field is not a nullable integer")
    else -> throw IllegalArgumentException("Export JSON field is not a nullable integer")
}

private fun JsonObject.nullableBoolean(name: String): Boolean? = when (val value: JsonElement? = get(name)) {
    JsonNull -> null
    is JsonPrimitive -> value.takeUnless(JsonPrimitive::isString)?.booleanOrNull
        ?: throw IllegalArgumentException("Export JSON field is not a nullable boolean")
    else -> throw IllegalArgumentException("Export JSON field is not a nullable boolean")
}

private inline fun <reified T : Enum<T>> String.wireEnum(): T =
    enumValues<T>().singleOrNull { it.name.lowercase(Locale.ROOT) == this }
        ?: throw IllegalArgumentException("Unsupported export JSON enum value")
