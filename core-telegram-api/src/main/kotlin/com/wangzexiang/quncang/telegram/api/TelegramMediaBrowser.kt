package com.wangzexiang.quncang.telegram.api

enum class MediaBrowserFilter { PHOTO_AND_VIDEO, PHOTO, VIDEO }

class MediaBrowserKey(val chatId: Long, val messageId: Long) {
    init { require(chatId != 0L && messageId != 0L) }
    override fun equals(other: Any?): Boolean =
        other is MediaBrowserKey && chatId == other.chatId && messageId == other.messageId
    override fun hashCode(): Int = 31 * chatId.hashCode() + messageId.hashCode()
    override fun toString(): String = "MediaBrowserKey(ids=***)"
}

class MediaBrowserCursor(val fromMessageId: Long) {
    init { require(fromMessageId >= 0L) }
    override fun equals(other: Any?): Boolean = other is MediaBrowserCursor && fromMessageId == other.fromMessageId
    override fun hashCode(): Int = fromMessageId.hashCode()
    override fun toString(): String = "MediaBrowserCursor(***)"
}

data class MediaBrowserItem(
    val key: MediaBrowserKey,
    val kind: QuickSaveMediaKind,
    val sentAtEpochSeconds: Long,
    val senderName: String,
    val mediaAlbumId: Long,
    val albumItemCountInPage: Int,
    /** True only after the album resolver proved both history boundaries are present. */
    val albumComplete: Boolean = false,
    val thumbnail: ArchiveMessageContent.MediaThumbnail?,
) {
    init {
        require(kind != QuickSaveMediaKind.DOCUMENT)
        require(sentAtEpochSeconds >= 0L)
        require(albumItemCountInPage >= 1)
    }
}

data class MediaBrowserPage(
    val items: List<MediaBrowserItem>,
    val next: MediaBrowserCursor?,
    val approximateTotalCount: Int,
    /** The bounded empty-page scan stopped; [next] is a durable checkpoint for explicit continuation. */
    val continuationRequired: Boolean = false,
)

data class MediaBrowserResolution(
    val available: List<QuickSaveMediaItem>,
    val unavailable: List<MediaBrowserKey>,
)

data class MediaBrowserAlbum(
    val items: List<MediaBrowserItem>,
    val complete: Boolean,
)

interface TelegramMediaBrowserService {
    suspend fun loadPage(
        chatId: Long,
        cursor: MediaBrowserCursor? = null,
        filter: MediaBrowserFilter = MediaBrowserFilter.PHOTO_AND_VIDEO,
        limit: Int = 60,
    ): MediaBrowserPage

    /** Anchors at TDLib's last message not later than [epochSeconds], then scans backwards for media. */
    suspend fun loadAroundDate(
        chatId: Long,
        epochSeconds: Int,
        filter: MediaBrowserFilter = MediaBrowserFilter.PHOTO_AND_VIDEO,
        limit: Int = 60,
    ): MediaBrowserPage

    /** Re-resolves current originals and protection properties immediately before durable enqueue. */
    suspend fun resolveForSave(keys: List<MediaBrowserKey>): MediaBrowserResolution

    /** Resolves the complete current album around a stable message key without downloading originals. */
    suspend fun resolveAlbum(key: MediaBrowserKey): MediaBrowserAlbum
}
