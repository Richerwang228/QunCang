package com.wangzexiang.quncang.export

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

class JsonWriter {
    fun write(
        messages: Sequence<ExportMessage>,
        output: OutputStream,
        entryName: String = "messages.json",
        trustedUniqueIds: Boolean = false,
        checkpoint: () -> Unit = {},
    ): ArtifactReceipt {
        val sink = DigestSink(entryName, output)
        val writer = BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8), BUFFER_CHARS)
        writer.write("{\"schema_version\":")
        writer.jsonString(EXPORT_SCHEMA_V1)
        writer.write(",\"timezone\":\"UTC\",\"messages\":[")
        var first = true
        var previousMessage: ExportMessage? = null
        val messageIds = if (trustedUniqueIds) null else mutableSetOf<String>()
        messages.forEach { message ->
            checkpoint()
            previousMessage?.let { require(EXPORT_MESSAGE_COMPARATOR.compare(it, message) <= 0) { "Messages must use stable ascending order" } }
            require(messageIds?.add(message.messageId) != false) { "Duplicate message ID" }
            previousMessage = message
            if (!first) writer.write(','.code) else first = false
            writer.message(message)
        }
        writer.write("]}")
        writer.flush()
        return sink.finish()
    }

    private fun BufferedWriter.message(value: ExportMessage) {
        write("{\"message_id\":"); jsonString(value.messageId)
        write(",\"chat_id\":"); jsonString(value.chatId)
        write(",\"chat_title\":"); jsonString(value.chatTitle)
        write(",\"sender_id\":"); jsonString(value.senderId)
        write(",\"sender_display_name\":"); jsonString(value.senderDisplayName)
        write(",\"sender_kind\":"); jsonString(value.senderKind)
        write(",\"sent_at\":"); jsonString(TIMESTAMP.format(Instant.ofEpochSecond(value.sentAtEpochSeconds)))
        write(",\"text\":"); formattedText(value.text)
        write(",\"caption\":"); formattedText(value.caption)
        write(",\"album_id\":"); jsonString(value.albumId)
        write(",\"reply\":")
        val reply = value.reply
        if (reply == null) write("null") else {
            write("{\"message_id\":"); jsonString(reply.messageId)
            write(",\"availability\":"); jsonString(reply.availability.name.lowercase(Locale.ROOT))
            write('}'.code)
        }
        write(",\"media\":[")
        value.media.forEachIndexed { index, media ->
            if (index > 0) write(','.code)
            write("{\"entry_name\":"); jsonString(media.artifactEntryName)
            write(",\"kind\":"); jsonString(media.kind)
            write(",\"mime_type\":"); jsonString(media.mimeType)
            write(",\"original_file_name\":"); jsonString(media.originalFileName)
            write(",\"declared_bytes\":"); write(media.declaredBytes?.toString() ?: "null")
            write(",\"actual_bytes\":"); write(media.actualBytes.toString())
            write(",\"sha256\":"); jsonString(media.sha256)
            write('}'.code)
        }
        write("]}")
    }

    private fun BufferedWriter.formattedText(value: ExportFormattedText?) {
        if (value == null) {
            write("null")
            return
        }
        write("{\"text\":"); jsonString(value.text)
        write(",\"entities\":[")
        value.entities.forEachIndexed { index, entity ->
            if (index > 0) write(','.code)
            write("{\"offset\":${entity.offset},\"length\":${entity.length},\"type\":")
            jsonString(entity.type.name.lowercase(Locale.ROOT))
            write(",\"parameters\":")
            entityParameters(entity.parameters)
            write('}'.code)
        }
        write("]}")
    }

    private fun BufferedWriter.entityParameters(value: TextEntityParameters) {
        when (value) {
            TextEntityParameters.None -> write("{}")
            is TextEntityParameters.PreCode -> { write("{\"language\":"); jsonString(value.language); write('}'.code) }
            is TextEntityParameters.TextUrl -> { write("{\"url\":"); jsonString(value.url); write('}'.code) }
            is TextEntityParameters.MentionName -> { write("{\"user_id\":"); jsonString(value.userId); write('}'.code) }
            is TextEntityParameters.CustomEmoji -> { write("{\"custom_emoji_id\":"); jsonString(value.customEmojiId); write('}'.code) }
            is TextEntityParameters.MediaTimestamp -> write("{\"seconds\":${value.seconds}}")
            is TextEntityParameters.DateTime -> {
                write("{\"unix_time\":${value.unixTime},\"format\":")
                dateTimeFormat(value.format)
                write('}'.code)
            }
        }
    }

    private fun BufferedWriter.dateTimeFormat(value: DateTimeFormat) {
        write("{\"kind\":"); jsonString(value.kind.name.lowercase(Locale.ROOT))
        write(",\"time_precision\":"); jsonString(value.timePrecision?.name?.lowercase(Locale.ROOT))
        write(",\"date_precision\":"); jsonString(value.datePrecision?.name?.lowercase(Locale.ROOT))
        write(",\"show_day_of_week\":"); write(value.showDayOfWeek?.toString() ?: "null")
        write('}'.code)
    }

    private companion object {
        const val BUFFER_CHARS = 16 * 1024
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
    }
}
