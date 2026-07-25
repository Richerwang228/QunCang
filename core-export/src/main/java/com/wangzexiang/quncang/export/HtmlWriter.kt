package com.wangzexiang.quncang.export

import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

fun interface HtmlPageSinkFactory {
    fun open(entryName: String): OutputStream
}

class HtmlWriter(
    private val messagesPerPage: Int = 500,
    private val maximumAlbumMessages: Int = 100,
    private val maximumPages: Int = 10_000,
    private val entryNameTransform: (String) -> String = { it },
) {
    init { require(messagesPerPage > 0 && maximumAlbumMessages > 0 && maximumPages > 0) }

    fun write(
        messages: Sequence<ExportMessage>,
        scratchDirectory: File? = null,
        checkpoint: () -> Unit = {},
        sinks: HtmlPageSinkFactory,
    ): List<ArtifactReceipt> {
        val ownedScratch = scratchDirectory == null
        var scratch: File? = null
        val indexes = mutableListOf<DiskStringIndex>()
        return try {
            val workingScratch = scratchDirectory
                ?: java.nio.file.Files.createTempDirectory("telegram-html-").toFile()
            scratch = workingScratch
            require(workingScratch.mkdirs() || workingScratch.isDirectory)
            require(!java.nio.file.Files.isSymbolicLink(workingScratch.toPath()))
            val seenAlbums = DiskStringIndex(workingScratch, "albums").also(indexes::add)
            val seenMessages = DiskStringIndex(workingScratch, "messages").also(indexes::add)
            val locations = DiskStringIndex(workingScratch, "locations").also(indexes::add)
            writeBounded(messages, sinks, seenAlbums, seenMessages, locations, checkpoint)
        } finally {
            indexes.asReversed().forEach { runCatching { it.close() } }
            if (ownedScratch) scratch?.deleteRecursively()
        }
    }

    private fun writeBounded(
        messages: Sequence<ExportMessage>,
        sinks: HtmlPageSinkFactory,
        seenAlbumIds: DiskStringIndex,
        seenMessageIds: DiskStringIndex,
        messageLocations: DiskStringIndex,
        checkpoint: () -> Unit,
    ): List<ArtifactReceipt> {
        val receipts = mutableListOf<ArtifactReceipt>()
        val pageEntryNames = mutableListOf<String>()
        val page = mutableListOf<ExportMessage>()
        var pageNumber = 1
        var previousMessage: ExportMessage? = null

        fun flushPage(hasNext: Boolean) {
            if (page.isEmpty()) return
            require(pageEntryNames.size < maximumPages) { "HTML exceeds the configured page limit" }
            val entryName = entryNameTransform("messages-%04d.html".format(pageNumber++))
                .also(ZipEntryName::validate)
            val nextPage = if (hasNext) entryNameTransform("messages-%04d.html".format(pageNumber))
                .also(ZipEntryName::validate) else null
            page.forEach { message -> messageLocations.putUnique(message.messageId, entryName) }
            receipts += writePage(
                entryName, page, pageEntryNames.lastOrNull(), nextPage, messageLocations, sinks.open(entryName),
            )
            pageEntryNames += entryName
            page.clear()
        }

        val iterator = messages.iterator()
        var pending: ExportMessage? = if (iterator.hasNext()) iterator.next() else null
        while (pending != null) {
            checkpoint()
            val first = pending
            val group = mutableListOf(first)
            pending = null
            if (first.albumId != null) {
                seenAlbumIds.putUnique(first.albumId, "1")
                while (iterator.hasNext()) {
                    val next = iterator.next()
                    if (next.albumId == first.albumId) {
                        require(group.size < maximumAlbumMessages) { "Album exceeds the configured message limit" }
                        group += next
                    } else {
                        pending = next
                        break
                    }
                }
            } else if (iterator.hasNext()) pending = iterator.next()

            group.forEach { message ->
                checkpoint()
                previousMessage?.let { require(EXPORT_MESSAGE_COMPARATOR.compare(it, message) <= 0) }
                seenMessageIds.putUnique(message.messageId, "1")
                previousMessage = message
            }
            if (page.isNotEmpty() && page.size + group.size > messagesPerPage) flushPage(hasNext = true)
            page += group
            if (page.size >= messagesPerPage) flushPage(hasNext = pending != null)
        }
        flushPage(hasNext = false)
        val indexEntryName = entryNameTransform(INDEX_ENTRY_NAME).also(ZipEntryName::validate)
        receipts += writeIndex(indexEntryName, pageEntryNames, sinks.open(indexEntryName))
        return receipts
    }

    private fun writePage(
        entryName: String,
        messages: List<ExportMessage>,
        previousPage: String?,
        nextPage: String?,
        messageLocations: DiskStringIndex,
        output: OutputStream,
    ): ArtifactReceipt = output.use {
        val sink = DigestSink(entryName, it)
        val writer = BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8))
        writer.write(documentHead("群藏")); writer.write("<body><nav><a href=\"")
        writer.write(entryNameTransform(INDEX_ENTRY_NAME)); writer.write("\">目录</a>")
        previousPage?.let { name -> writer.write(" · <a href=\""); writer.write(name); writer.write("\">上一页</a>") }
        nextPage?.let { name -> writer.write(" · <a href=\""); writer.write(name); writer.write("\">下一页</a>") }
        writer.write("</nav><main>")
        messages.forEach { message ->
                writer.write("<article class=\"message\" id=\"")
                writer.write(messageAnchor(message.messageId)); writer.write("\"><div class=\"meta\">")
                writer.write(htmlText(message.senderDisplayName)); writer.write(" · ")
                writer.write(htmlText(TIMESTAMP.format(Instant.ofEpochSecond(message.sentAtEpochSeconds))))
                writer.write("</div>")
                message.text?.let { text -> writer.write("<div class=\"content\">"); writer.write(htmlText(text.text)); writer.write("</div>") }
                message.caption?.let { caption -> writer.write("<div class=\"content\">"); writer.write(htmlText(caption.text)); writer.write("</div>") }
                message.reply?.let { reply ->
                    val label = if (reply.availability == ReplyAvailability.EXPORTED) "回复已导出消息" else "回复未导出消息"
                    writer.write("<div class=\"meta\">"); writer.write(label); writer.write(": ")
                    if (reply.availability == ReplyAvailability.EXPORTED) {
                        val targetPage = requireNotNull(messageLocations[reply.messageId]) {
                            "An exported reply target must precede or share the current HTML page"
                        }
                        val href = if (targetPage == entryName) "#${messageAnchor(reply.messageId)}" else {
                            "$targetPage#${messageAnchor(reply.messageId)}"
                        }
                        writer.write("<a href=\""); writer.write(href); writer.write("\">")
                        writer.write(htmlText(reply.messageId)); writer.write("</a>")
                    } else writer.write(htmlText(reply.messageId))
                    writer.write("</div>")
                }
                message.media.forEach { media ->
                    writer.write("<div><a rel=\"noopener noreferrer\" href=\"")
                    writer.write(percentEncodedRelativePath(media.artifactEntryName))
                    writer.write("\">"); writer.write(htmlText(media.originalFileName ?: media.kind)); writer.write("</a></div>")
                }
                writer.write("</article>")
            }
        writer.write("</main></body></html>")
        writer.flush()
        sink.finish()
    }

    private fun writeIndex(entryName: String, pages: List<String>, output: OutputStream): ArtifactReceipt = output.use {
        val sink = DigestSink(entryName, it)
        val writer = BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8))
        writer.write(documentHead("归档目录")); writer.write("<body><main><h1>归档目录</h1><ol>")
        pages.forEachIndexed { index, name ->
            writer.write("<li><a href=\""); writer.write(name); writer.write("\">第 ${index + 1} 页</a></li>")
        }
        writer.write("</ol></main></body></html>"); writer.flush()
        sink.finish()
    }

    private companion object {
        const val INDEX_ENTRY_NAME = "index.html"
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
        fun messageAnchor(messageId: String): String =
            "message-" + sha256Hex(messageId.toByteArray(Charsets.UTF_8)).take(24)
        fun documentHead(title: String): String = "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>$title</title>" +
            "<style>body{font-family:sans-serif;max-width:880px;margin:auto;padding:16px}.message{border-bottom:1px solid #ddd;padding:12px 0}.meta{color:#555;font-size:.9em}.content{white-space:pre-wrap;overflow-wrap:anywhere}</style></head>"
    }
}

/** Fixed-bucket, one-file-at-a-time disk index: bounded heap and bounded file descriptors. */
private class DiskStringIndex(
    private val scratch: File,
    prefix: String,
    private val bucketCount: Int = 4_096,
) : AutoCloseable {
    private val directory = run {
        require(bucketCount > 0)
        val created = java.nio.file.Files.createTempDirectory(scratch.toPath(), "$prefix-").toFile()
        try {
            require(created.canonicalFile.parentFile == scratch.canonicalFile)
            created
        } catch (failure: Throwable) {
            created.deleteRecursively()
            throw failure
        }
    }

    operator fun get(key: String): String? {
        val file = bucket(key)
        if (!file.isFile) return null
        val encodedKey = encode(key)
        file.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val separator = line.indexOf('\t')
                if (separator > 0 && line.substring(0, separator) == encodedKey) {
                    return decode(line.substring(separator + 1))
                }
            }
        }
        return null
    }

    fun putUnique(key: String, value: String) {
        require(get(key) == null) { "Duplicate HTML index key" }
        bucket(key).appendText("${encode(key)}\t${encode(value)}\n", Charsets.UTF_8)
    }

    private fun bucket(key: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val number = (((digest[0].toInt() and 0xff) shl 8) or (digest[1].toInt() and 0xff)) % bucketCount
        return File(directory, "%04x.idx".format(number))
    }

    override fun close() { directory.deleteRecursively() }

    private companion object {
        fun encode(value: String): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
        fun decode(value: String): String = Base64.getUrlDecoder().decode(value).toString(Charsets.UTF_8)
    }
}
