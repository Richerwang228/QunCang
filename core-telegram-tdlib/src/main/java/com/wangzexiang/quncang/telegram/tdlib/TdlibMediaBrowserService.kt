package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveChatResult
import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.ArchiveMessageResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.MediaBrowserCursor
import com.wangzexiang.quncang.telegram.api.MediaBrowserFilter
import com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum
import com.wangzexiang.quncang.telegram.api.MediaBrowserItem
import com.wangzexiang.quncang.telegram.api.MediaBrowserKey
import com.wangzexiang.quncang.telegram.api.MediaBrowserPage
import com.wangzexiang.quncang.telegram.api.MediaBrowserResolution
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.QuickSaveMessageIdentity
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramChatService
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramMediaBrowserService
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TdlibMediaBrowserService(
    private val engine: TelegramEngine,
    private val messages: TelegramMessageService,
    private val chats: TelegramChatService,
) : TelegramMediaBrowserService {
    private val senderMutex = Mutex()
    private val senderNames = LinkedHashMap<SenderRef, String>(64, .75f, true)

    override suspend fun loadPage(
        chatId: Long,
        cursor: MediaBrowserCursor?,
        filter: MediaBrowserFilter,
        limit: Int,
    ): MediaBrowserPage {
        require(chatId != 0L)
        require(limit in 1..60)
        val seenCursors = hashSetOf(cursor?.fromMessageId ?: 0L)
        var requestCursor = cursor?.fromMessageId ?: 0L
        var visited = 0
        var visitedPages = 0
        var page: com.wangzexiang.quncang.telegram.api.MessagePage
        var media: List<BrowserSeed>
        var scanLimitReached = false
        while (true) {
            page = messages.searchPage(MessageSearchRequest(
                chatId = chatId,
                fromMessageId = requestCursor,
                limit = limit,
                contentKinds = filter.contentKinds,
            ))
            visitedPages++
            visited += page.scannedMessageCount.coerceAtLeast(page.messages.size)
            media = page.messages.mapNotNull { it.toBrowserSeed() }
                .distinctBy { it.message.chatId to it.message.messageId }
                .sortedWith(compareByDescending<BrowserSeed> { it.message.date }.thenByDescending { it.message.messageId })
            val next = page.nextFromMessageId
            if (media.isNotEmpty() || next == 0L) break
            if (visited >= MAX_EMPTY_SCAN || visitedPages >= MAX_EMPTY_PAGES) {
                scanLimitReached = true
                break
            }
            if (!seenCursors.add(next)) throw TdlibPaginationLoopException()
            requestCursor = next
        }
        if (page.nextFromMessageId != 0L && page.nextFromMessageId in seenCursors) {
            throw TdlibPaginationLoopException()
        }
        val counts = media.filter { it.message.mediaAlbumId != 0L }.groupingBy { it.message.mediaAlbumId }.eachCount()
        val uniqueSenders = media.mapNotNull { it.message.sender }.distinct()
        uniqueSenders.forEach { sender -> senderName(sender) }
        return MediaBrowserPage(
            items = media.map { seed ->
                MediaBrowserItem(
                    key = MediaBrowserKey(seed.message.chatId, seed.message.messageId),
                    kind = seed.kind,
                    sentAtEpochSeconds = seed.message.date.toLong(),
                    senderName = seed.message.sender?.let { senderName(it) }.orEmpty().ifBlank { "未知发送者" },
                    mediaAlbumId = seed.message.mediaAlbumId,
                    albumItemCountInPage = counts[seed.message.mediaAlbumId] ?: 1,
                    thumbnail = seed.thumbnail,
                )
            },
            next = page.nextFromMessageId.takeIf { it != 0L && (media.isNotEmpty() || scanLimitReached) }
                ?.let(::MediaBrowserCursor),
            approximateTotalCount = page.approximateTotalCount,
            continuationRequired = scanLimitReached,
        )
    }

    override suspend fun loadAroundDate(
        chatId: Long,
        epochSeconds: Int,
        filter: MediaBrowserFilter,
        limit: Int,
    ): MediaBrowserPage {
        val anchor = messages.getMessageByDate(chatId, epochSeconds)
            ?: return MediaBrowserPage(emptyList(), null, 0)
        return loadPage(chatId, MediaBrowserCursor(anchor.messageId), filter, limit)
    }

    override suspend fun resolveAlbum(key: MediaBrowserKey): MediaBrowserAlbum {
        val base = runCatching {
            (engine.execute(ArchiveRequest.GetMessage(key.chatId, key.messageId)) as? ArchiveMessageResult)?.message
        }.getOrNull() ?: return MediaBrowserAlbum(emptyList(), false)
        if (base.mediaAlbumId == 0L) {
            val seed = base.toBrowserSeed() ?: return MediaBrowserAlbum(emptyList(), false)
            return MediaBrowserAlbum(listOf(seed.toItem()), true)
        }
        val history = engine.execute(ProbeRequest.GetAlbumHistory(ProbeTarget(key.chatId, key.messageId))) as? ProbeMessagesResult
            ?: return MediaBrowserAlbum(emptyList(), false)
        val orderedHistory = history.messages.filter { it.target.chatId == key.chatId }
            .distinctBy { it.target.messageId }.sortedBy { it.target.messageId }
        val members = (orderedHistory.map { it.target.messageId } + key.messageId).distinct().mapNotNull { id ->
            runCatching { (engine.execute(ArchiveRequest.GetMessage(key.chatId, id)) as? ArchiveMessageResult)?.message }
                .getOrNull()?.takeIf { it.mediaAlbumId == base.mediaAlbumId }?.toBrowserSeed()
        }.sortedBy { it.message.messageId }
        val touchesLowerBoundary = orderedHistory.firstOrNull()?.message?.mediaAlbumId == base.mediaAlbumId
        val touchesUpperBoundary = orderedHistory.lastOrNull()?.message?.mediaAlbumId == base.mediaAlbumId
        val complete = orderedHistory.size < ALBUM_HISTORY_LIMIT || (!touchesLowerBoundary && !touchesUpperBoundary)
        return MediaBrowserAlbum(members.map { it.toItem(albumCount = members.size, albumComplete = complete) }, complete)
    }

    override suspend fun resolveForSave(keys: List<MediaBrowserKey>): MediaBrowserResolution {
        val distinct = keys.distinct()
        require(distinct.size <= 100)
        val available = mutableListOf<QuickSaveMediaItem>()
        val unavailable = mutableListOf<MediaBrowserKey>()
        val protectedChats = mutableMapOf<Long, Boolean?>()
        for (key in distinct) {
            val message = runCatching {
                (engine.execute(ArchiveRequest.GetMessage(key.chatId, key.messageId)) as? ArchiveMessageResult)?.message
            }.getOrNull()
            val chatProtected = if (protectedChats.containsKey(key.chatId)) {
                protectedChats[key.chatId]
            } else {
                runCatching {
                    (engine.execute(ArchiveRequest.GetChat(key.chatId)) as? ArchiveChatResult)
                        ?.chat?.hasProtectedContent
                }.getOrNull().also { protectedChats[key.chatId] = it }
            }
            val properties = runCatching {
                (engine.execute(ProbeRequest.GetMessageProperties(ProbeTarget(key.chatId, key.messageId)))
                    as? ProbeMessagePropertiesResult)?.properties
            }.getOrNull()
            val item = message?.toQuickSaveItem(
                chatProtected = chatProtected == true,
                currentCanSave = properties?.canBeSaved == true,
                currentProtected = properties?.hasProtectedContentByCurrentUser == true ||
                    properties?.hasProtectedContentByOtherUser == true,
            )
            if (item == null || !item.canBeSaved) unavailable += key else available += item
        }
        return MediaBrowserResolution(available, unavailable)
    }

    private suspend fun senderName(sender: SenderRef): String {
        senderMutex.withLock { senderNames[sender]?.let { return it } }
        val resolved = runCatching { chats.resolveSender(sender).displayName }.getOrDefault("").ifBlank { "未知发送者" }
        senderMutex.withLock {
            senderNames[sender] = resolved
            while (senderNames.size > 256) senderNames.remove(senderNames.entries.first().key)
        }
        return resolved
    }

    private data class BrowserSeed(
        val message: ArchiveMessage,
        val kind: QuickSaveMediaKind,
        val thumbnail: ArchiveMessageContent.MediaThumbnail?,
    )

    private suspend fun BrowserSeed.toItem(albumCount: Int = 1, albumComplete: Boolean = false): MediaBrowserItem =
        MediaBrowserItem(
            key = MediaBrowserKey(message.chatId, message.messageId), kind = kind,
            sentAtEpochSeconds = message.date.toLong(),
            senderName = message.sender?.let { senderName(it) }.orEmpty().ifBlank { "未知发送者" },
            mediaAlbumId = message.mediaAlbumId, albumItemCountInPage = albumCount,
            albumComplete = albumComplete, thumbnail = thumbnail,
        )

    private fun ArchiveMessage.toBrowserSeed(): BrowserSeed? = when (val media = content) {
        is ArchiveMessageContent.Photo -> BrowserSeed(this, QuickSaveMediaKind.PHOTO, media.thumbnail)
        is ArchiveMessageContent.Video -> BrowserSeed(this, QuickSaveMediaKind.VIDEO, media.thumbnail)
        else -> null
    }

    private fun ArchiveMessage.toQuickSaveItem(
        chatProtected: Boolean,
        currentCanSave: Boolean,
        currentProtected: Boolean,
    ): QuickSaveMediaItem? {
        val metadata = when (val media = content) {
            is ArchiveMessageContent.Photo -> SaveMetadata(
                QuickSaveMediaKind.PHOTO, media.original, "image/jpeg", null,
                media.width, media.height, null, media.caption,
            )
            is ArchiveMessageContent.Video -> SaveMetadata(
                QuickSaveMediaKind.VIDEO, media.original, media.mimeType.ifBlank { "video/mp4" },
                media.fileName.takeIf(String::isNotBlank), media.width, media.height,
                media.durationSeconds, media.caption,
            )
            else -> return null
        }
        return QuickSaveMediaItem(
            QuickSaveMessageIdentity(chatId, messageId), mediaAlbumId, metadata.kind, metadata.file,
            metadata.mimeType, metadata.fileName, metadata.width, metadata.height,
            metadata.durationSeconds, metadata.caption,
            chatProtected || currentProtected, canBeSaved && currentCanSave, date.toLong().takeIf { it > 0 },
        )
    }

    private data class SaveMetadata(
        val kind: QuickSaveMediaKind,
        val file: com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot,
        val mimeType: String,
        val fileName: String?,
        val width: Int,
        val height: Int,
        val durationSeconds: Int?,
        val caption: FormattedMessageText,
    )

    private val MediaBrowserFilter.contentKinds: Set<MessageContentKind>
        get() = when (this) {
            MediaBrowserFilter.PHOTO_AND_VIDEO -> setOf(MessageContentKind.PHOTO, MessageContentKind.VIDEO)
            MediaBrowserFilter.PHOTO -> setOf(MessageContentKind.PHOTO)
            MediaBrowserFilter.VIDEO -> setOf(MessageContentKind.VIDEO)
        }

    private companion object {
        const val MAX_EMPTY_SCAN = 1_000
        const val MAX_EMPTY_PAGES = 20
        const val ALBUM_HISTORY_LIMIT = 100
    }
}
