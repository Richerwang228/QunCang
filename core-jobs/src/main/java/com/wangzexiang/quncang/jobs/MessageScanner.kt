package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.MessageItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.ByteCount
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.SizedBytes
import com.wangzexiang.quncang.storage.SpaceEstimate
import com.wangzexiang.quncang.storage.SpaceEstimateInput
import com.wangzexiang.quncang.storage.SpaceEstimator
import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

data class MessageScanFilter(
    val chatId: Long,
    val sender: SenderRef? = null,
    val minDateInclusive: Int? = null,
    val maxDateInclusive: Int? = null,
    val minimumMessageIdExclusive: Long? = null,
    val committedMessageAnchors: List<Long> = emptyList(),
    val contentKinds: Set<MessageContentKind> = MessageContentKind.entries.toSet(),
    val pageSize: Int = 100,
) {
    init {
        require(chatId != 0L)
        require(pageSize in 1..100)
        require(minDateInclusive == null || minDateInclusive >= 0)
        require(maxDateInclusive == null || maxDateInclusive >= 0)
        require(minDateInclusive == null || maxDateInclusive == null || minDateInclusive <= maxDateInclusive)
        require(minimumMessageIdExclusive == null || minimumMessageIdExclusive > 0)
        require(committedMessageAnchors.size <= 32 && committedMessageAnchors.distinct().size == committedMessageAnchors.size)
        require(committedMessageAnchors.all { anchor ->
            anchor > 0 && (minimumMessageIdExclusive == null || anchor <= minimumMessageIdExclusive)
        })
    }

    override fun toString(): String =
        "MessageScanFilter(chatId=<redacted>, sender=${if (sender == null) "none" else "present"}, " +
            "dateBounds=${if (minDateInclusive == null && maxDateInclusive == null) "none" else "present"}, " +
            "contentKinds=$contentKinds, pageSize=$pageSize)"
}

data class MappedScannedMessage(
    val message: MessageItemEntity,
    val download: DownloadItemEntity?,
) {
    override fun toString(): String =
        "MappedScannedMessage(message=<redacted>, download=${if (download == null) "none" else "present"})"
}

fun interface ScannedMessageMapper {
    fun map(jobId: String, ordinal: Long, message: ArchiveMessage, now: Long): MappedScannedMessage
}

data class MessageScanSummary(
    val visitedItems: Long,
    val matchedItems: Long,
    val textItems: Long,
    val photoItems: Long,
    val videoItems: Long,
    val documentItems: Long,
    val otherItems: Long,
    val mediaBytes: SizedBytes,
    val spaceEstimate: SpaceEstimate,
    val recommendedMode: OutputMode = OutputMode.FOLDER_ONLY,
)

class MessageScanner(
    private val messages: TelegramMessageService,
    private val checkpoints: MessageScanCheckpointStore,
    private val mapper: ScannedMessageMapper,
    private val clock: () -> Long = System::currentTimeMillis,
    private val estimator: SpaceEstimator = SpaceEstimator(),
) {
    suspend fun scan(jobId: String, filter: MessageScanFilter, ownerRunToken: String): MessageScanSummary {
        require(jobId.isNotBlank() && ownerRunToken.isNotBlank())
        var job = requireNotNull(checkpoints.getJob(jobId)) { "Unknown scan job" }
        require(job.chatId == filter.chatId) { "A scanner can only scan its job's single chat" }
        require(job.state == JobState.SCANNING) { "A scanner requires a SCANNING job" }
        if (job.scanNextFromMessageId != 0L) {
            val incrementalBoundary = filter.minimumMessageIdExclusive?.let {
                IncrementalScanBoundary(it, filter.committedMessageAnchors)
            }
            var cursor = job.scanNextFromMessageId ?: 0L
            val seenNonTerminalCursors = mutableSetOf<Long>()
            if (cursor != 0L) seenNonTerminalCursors += cursor
            while (true) {
                val page = messages.searchPage(
                    MessageSearchRequest(
                        chatId = filter.chatId,
                        sender = null,
                        fromMessageId = cursor,
                        limit = filter.pageSize,
                    ),
                )
                require(page.scannedMessageCount >= page.messages.size) {
                    "Raw scan count cannot be smaller than the returned raw page"
                }
                requireRepresentableOrdinalRange(job.scanVisitedItems, page.scannedMessageCount.toLong())
                val now = clock()
                val mapped = page.messages.mapIndexedNotNull { index, message ->
                    if (!message.matches(filter)) return@mapIndexedNotNull null
                    mapper.map(
                        jobId,
                        Math.addExact(job.scanVisitedItems, index.toLong()),
                        message,
                        now,
                    )
                }.distinctBy { it.message.chatId to it.message.messageId }
                val boundaryDecision = incrementalBoundary?.acceptPage(
                    page.messages.map { it.messageId },
                    terminal = page.nextFromMessageId == 0L,
                )
                val next = page.nextFromMessageId.takeIf { boundaryDecision?.shouldContinue != false } ?: 0L
                if (next != 0L && !seenNonTerminalCursors.add(next)) {
                    throw RepeatedScanCursorException()
                }
                checkpoints.insertScannedPage(
                    jobId = jobId,
                    page = ScannedMessagePage(
                        messages = mapped.map(MappedScannedMessage::message),
                        downloads = mapped.mapNotNull(MappedScannedMessage::download),
                        nextFromMessageId = next,
                        visitedItems = page.scannedMessageCount.toLong(),
                    ),
                    expectedCursor = job.scanNextFromMessageId,
                    expectedCheckpointVersion = job.checkpointVersion,
                    ownerRunToken = ownerRunToken,
                    now = now,
                )
                job = requireNotNull(checkpoints.getJob(jobId))
                if (next == 0L) break
                cursor = next
            }
        }
        return job.toScanSummary(estimator)
    }
}

class RepeatedScanCursorException :
    ScanProtocolInvariantException("Telegram returned a repeated non-terminal scan cursor")

open class ScanProtocolInvariantException(message: String) : IllegalStateException(message) {
    override fun toString(): String = "ScanProtocolInvariantException(message=<redacted>)"
}

private fun requireRepresentableOrdinalRange(visitedItems: Long, rawPageItems: Long) {
    if (visitedItems < 0L || rawPageItems < 0L || rawPageItems > Long.MAX_VALUE - visitedItems) {
        throw ScanProtocolInvariantException("Scan ordinal range is not representable")
    }
}

private fun ArchiveMessage.matches(filter: MessageScanFilter): Boolean =
    chatId == filter.chatId &&
        (filter.sender == null || sender == filter.sender) &&
        (filter.minDateInclusive == null || date >= filter.minDateInclusive) &&
        (filter.maxDateInclusive == null || date <= filter.maxDateInclusive) &&
        (filter.minimumMessageIdExclusive == null || messageId > filter.minimumMessageIdExclusive) &&
        content.kind in filter.contentKinds

private val ArchiveMessageContent.kind: MessageContentKind
    get() = when (this) {
        is ArchiveMessageContent.Text -> MessageContentKind.TEXT
        is ArchiveMessageContent.Photo -> MessageContentKind.PHOTO
        is ArchiveMessageContent.Video -> MessageContentKind.VIDEO
        is ArchiveMessageContent.Document -> MessageContentKind.DOCUMENT
        is ArchiveMessageContent.Other -> MessageContentKind.OTHER
    }

private fun com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity.toScanSummary(
    estimator: SpaceEstimator,
): MessageScanSummary {
    val media = SizedBytes(ByteCount(expectedBytes), unknownSizeItems)
    return MessageScanSummary(
        visitedItems = scanVisitedItems,
        matchedItems = scannedItems,
        textItems = textItems,
        photoItems = photoItems,
        videoItems = videoItems,
        documentItems = documentItems,
        otherItems = otherItems,
        mediaBytes = media,
        spaceEstimate = estimator.estimate(SpaceEstimateInput(media, scannedItems)),
    )
}

class EncryptedScannedMessageMapper(
    private val codec: SensitiveValueCodec,
) : ScannedMessageMapper {
    override fun map(jobId: String, ordinal: Long, message: ArchiveMessage, now: Long): MappedScannedMessage {
        val type = message.content.archiveType
        val recordKey = "${message.chatId}:${message.messageId}"
        val content = codec.encrypt(
            ScannedMessageContentPayloadCodec.encode(message.content),
            SensitiveFieldAad.forRecord(jobId, "message-content", recordKey),
        )
        val media = message.content.media
        val mediaReference = media?.let {
            codec.encrypt(
                it.encodeReference(),
                SensitiveFieldAad.forRecord(jobId, "media-reference", recordKey),
            )
        }
        val entity = MessageItemEntity(
            jobId = jobId,
            chatId = message.chatId,
            messageId = message.messageId,
            ordinal = ordinal,
            senderId = message.sender?.stableId ?: 0L,
            senderKind = when (message.sender) {
                is SenderRef.User -> SenderKind.USER
                is SenderRef.Chat -> SenderKind.CHAT
                null -> SenderKind.UNKNOWN
            },
            sentAtEpochSeconds = message.date.toLong(),
            editDateEpochSeconds = message.editDate.toLong(),
            replyToMessageId = message.replyToMessageId,
            messageType = type,
            albumId = message.mediaAlbumId.takeIf { it != 0L },
            encryptedContentPayload = content,
            encryptedMediaReference = mediaReference,
            status = MessageItemState.INDEXED,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now,
        )
        val download = media?.let {
            DownloadItemEntity(
                jobId = jobId,
                chatId = message.chatId,
                messageId = message.messageId,
                tdlibFileId = it.file.fileId,
                mediaKind = type.wireCode.lowercase(),
                mimeType = it.mimeType,
                expectedBytes = it.file.bestKnownSize.takeIf { size -> size > 0 },
                targetRelativeName = "media-${ordinal.toString().padStart(8, '0')}.${it.extension}",
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            )
        }
        return MappedScannedMessage(entity, download)
    }
}

private data class MediaDescriptor(
    val file: TelegramFileSnapshot,
    val mimeType: String?,
    val extension: String,
)

private val ArchiveMessageContent.media: MediaDescriptor?
    get() = when (this) {
        is ArchiveMessageContent.Photo -> MediaDescriptor(original, "image/jpeg", "jpg")
        is ArchiveMessageContent.Video -> MediaDescriptor(original, mimeType, extension(fileName, mimeType, "mp4"))
        is ArchiveMessageContent.Document -> MediaDescriptor(original, mimeType, extension(fileName, mimeType, "bin"))
        else -> null
    }

private val ArchiveMessageContent.archiveType: ArchiveMessageType
    get() = when (this) {
        is ArchiveMessageContent.Text -> ArchiveMessageType.TEXT
        is ArchiveMessageContent.Photo -> ArchiveMessageType.PHOTO
        is ArchiveMessageContent.Video -> ArchiveMessageType.VIDEO
        is ArchiveMessageContent.Document -> ArchiveMessageType.DOCUMENT
        is ArchiveMessageContent.Other -> ArchiveMessageType.OTHER
    }

private fun MediaDescriptor.encodeReference(): ByteArray = ByteArrayOutputStream().use { bytes ->
    DataOutputStream(bytes).use { output ->
        output.writeInt(file.fileId)
        output.writeLong(file.declaredSize)
        output.writeLong(file.expectedSize)
        output.writeUTF(mimeType.orEmpty())
    }
    bytes.toByteArray()
}

private fun extension(fileName: String, mimeType: String, fallback: String): String {
    val candidate = fileName.substringAfterLast('.', "").lowercase()
    if (candidate.matches(Regex("[a-z0-9]{1,8}"))) return candidate
    return when (mimeType.lowercase()) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "video/mp4" -> "mp4"
        else -> fallback
    }
}
