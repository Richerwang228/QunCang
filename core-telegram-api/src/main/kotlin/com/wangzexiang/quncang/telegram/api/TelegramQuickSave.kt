package com.wangzexiang.quncang.telegram.api

/** Durable Telegram identity. Re-resolve [QuickSaveMediaItem.file] after session recreation. */
class QuickSaveMessageIdentity(
    val chatId: Long,
    val messageId: Long,
) {
    init {
        require(chatId != 0L) { "chatId must not be zero" }
        require(messageId != 0L) { "messageId must not be zero" }
    }

    override fun equals(other: Any?): Boolean =
        other is QuickSaveMessageIdentity && chatId == other.chatId && messageId == other.messageId

    override fun hashCode(): Int = 31 * chatId.hashCode() + messageId.hashCode()

    override fun toString(): String = "QuickSaveMessageIdentity(chatId=***, messageId=***)"
}

enum class QuickSaveMediaKind { PHOTO, VIDEO, DOCUMENT }

/**
 * Download-free metadata for one Telegram original. [file] is the original process-local TDLib
 * handle, not a thumbnail. Downloading remains the responsibility of [TelegramFileService].
 */
class QuickSaveMediaItem(
    val messageIdentity: QuickSaveMessageIdentity,
    val mediaAlbumId: Long,
    val kind: QuickSaveMediaKind,
    val file: TelegramFileSnapshot,
    val mimeType: String,
    val fileName: String?,
    val width: Int?,
    val height: Int?,
    val durationSeconds: Int?,
    val caption: FormattedMessageText,
    val hasProtectedContent: Boolean,
    val canBeSaved: Boolean,
    val sentAtEpochSeconds: Long? = null,
) {
    init {
        require(mimeType.isNotBlank()) { "mimeType must not be blank" }
        require(width == null || width >= 0) { "width must not be negative" }
        require(height == null || height >= 0) { "height must not be negative" }
        require((width == null) == (height == null)) { "media dimensions must be both present or absent" }
        require(durationSeconds == null || durationSeconds >= 0) { "duration must not be negative" }
        require(kind != QuickSaveMediaKind.PHOTO || durationSeconds == null) {
            "photo duration must be absent"
        }
        require(kind != QuickSaveMediaKind.DOCUMENT || (width == null && durationSeconds == null)) {
            "document dimensions and duration must be absent"
        }
        require(sentAtEpochSeconds == null || sentAtEpochSeconds in 1..Long.MAX_VALUE / 1_000L) {
            "message date must be a safe positive epoch second"
        }
    }

    override fun toString(): String =
        "QuickSaveMediaItem(messageIdentity=$messageIdentity, mediaAlbumId=***, kind=$kind, " +
            "file=$file, mimeType=$mimeType, fileName=***, dimensions=***, duration=***, " +
            "caption=***, hasProtectedContent=$hasProtectedContent, canBeSaved=$canBeSaved, date=***)"
}

class QuickSavePreview(
    items: Collection<QuickSaveMediaItem>,
    val requestedMessageIdentity: QuickSaveMessageIdentity,
    val isAlbum: Boolean,
) {
    val items: List<QuickSaveMediaItem> = items.toList()

    init {
        require(this.items.isNotEmpty()) { "quick-save preview must contain media" }
        require(this.items.distinctBy { it.messageIdentity }.size == this.items.size) {
            "quick-save preview must not contain duplicate messages"
        }
    }

    override fun toString(): String =
        "QuickSavePreview(items=***, requestedMessageIdentity=$requestedMessageIdentity, isAlbum=$isAlbum)"
}

interface TelegramQuickSaveService {
    /** Resolves and previews originals without initiating any Telegram file download. */
    suspend fun preview(messageLink: String): QuickSavePreview
}

sealed class QuickSaveException(message: String) : RuntimeException(message)
class QuickSaveInvalidLinkException : QuickSaveException("Invalid Telegram message link")
class QuickSaveUnsupportedMediaException : QuickSaveException("Message has no supported quick-save media")
class QuickSaveProtocolException : QuickSaveException("Telegram returned an unexpected quick-save response")
