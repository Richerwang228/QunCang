package com.wangzexiang.quncang.telegram.api

/** Sensitive Telegram identifiers are intentionally absent from string conversion. */
class ProbeTarget(
    val chatId: Long,
    val messageId: Long,
) {
    init {
        require(chatId != 0L) { "chatId must not be zero" }
        require(messageId != 0L) { "messageId must not be zero" }
    }

    override fun toString(): String = "ProbeTarget(chatId=***, messageId=***)"
}

enum class ProbeMediaKind { PHOTO, VIDEO }

/**
 * A process-local TDLib file observation. [fileId] and [localPath] are ephemeral handles tied to
 * the current TDLib database/session. Persist Telegram message identity and reacquire a fresh file
 * snapshot after logout, database recreation, restore, or process/job recovery.
 */
class TelegramFileSnapshot(
    val fileId: Int,
    val declaredSize: Long,
    val expectedSize: Long,
    val localPath: String,
    val canBeDownloaded: Boolean,
    val isDownloadingActive: Boolean,
    val isDownloadingCompleted: Boolean,
    val downloadedSize: Long,
    val downloadOffset: Long = 0,
    val downloadedPrefixSize: Long = 0,
) {
    init {
        require(fileId > 0) { "fileId must be positive" }
        require(declaredSize >= 0) { "declaredSize must not be negative" }
        require(expectedSize >= 0) { "expectedSize must not be negative" }
        require(downloadedSize >= 0) { "downloadedSize must not be negative" }
        require(downloadOffset >= 0) { "downloadOffset must not be negative" }
        require(downloadedPrefixSize >= 0) { "downloadedPrefixSize must not be negative" }
    }

    val bestKnownSize: Long get() = declaredSize.takeIf { it > 0 } ?: expectedSize

    override fun toString(): String =
        "TelegramFileSnapshot(fileId=***, localPath=***, declaredSize=$declaredSize, " +
            "expectedSize=$expectedSize, canBeDownloaded=$canBeDownloaded, " +
            "isDownloadingActive=$isDownloadingActive, " +
            "isDownloadingCompleted=$isDownloadingCompleted, downloadedSize=$downloadedSize, " +
            "downloadOffset=$downloadOffset, downloadedPrefixSize=$downloadedPrefixSize)"
}

class ProbeMedia(
    val kind: ProbeMediaKind,
    val file: TelegramFileSnapshot,
    val width: Int,
    val height: Int,
    val durationSeconds: Int?,
    val mimeType: String,
) {
    init {
        require(width >= 0 && height >= 0) { "media dimensions must not be negative" }
        require(durationSeconds == null || durationSeconds >= 0) {
            "durationSeconds must not be negative"
        }
    }

    override fun toString(): String =
        "ProbeMedia(kind=$kind, file=$file, width=$width, height=$height, " +
            "durationSeconds=$durationSeconds, mimeType=$mimeType)"
}

class ProbeMessage(
    val canBeSaved: Boolean,
    val media: ProbeMedia?,
    val mediaAlbumId: Long = 0,
) {
    override fun toString(): String =
        "ProbeMessage(canBeSaved=$canBeSaved, media=$media, mediaAlbumId=***)"
}

data class ProbeChat(val hasProtectedContent: Boolean)

sealed interface ProbeRequest : TelegramRequest {
    class ResolveMessageLink(val url: String) : ProbeRequest {
        init { require(url.isNotBlank()) { "message link must not be blank" } }
        override fun toString(): String = "ResolveMessageLink(url=***)"
    }

    class GetChat(val chatId: Long) : ProbeRequest {
        init { require(chatId != 0L) { "chatId must not be zero" } }
        override fun toString(): String = "GetProbeChat(chatId=***)"
    }

    class GetMessage(val target: ProbeTarget) : ProbeRequest {
        override fun toString(): String = "GetProbeMessage(target=$target)"
    }

    class GetMessageProperties(val target: ProbeTarget) : ProbeRequest {
        override fun toString(): String = "GetProbeMessageProperties(target=$target)"
    }

    class GetAlbumHistory(val target: ProbeTarget) : ProbeRequest {
        override fun toString(): String = "GetProbeAlbumHistory(target=$target)"
    }

    class DownloadFile(
        val fileId: Int,
        val priority: Int = 32,
    ) : ProbeRequest {
        init {
            require(fileId > 0) { "fileId must be positive" }
            require(priority in 1..32) { "priority must be between 1 and 32" }
        }

        override fun toString(): String = "DownloadProbeFile(fileId=***, priority=$priority)"
    }

    class CancelDownloadFile(val fileId: Int) : ProbeRequest {
        init { require(fileId > 0) { "fileId must be positive" } }
        override fun toString(): String = "CancelProbeDownload(fileId=***)"
    }
}

class ResolvedProbeLink(
    val target: ProbeTarget,
    val isPublic: Boolean,
    val forAlbum: Boolean,
) {
    override fun toString(): String =
        "ResolvedProbeLink(target=$target, isPublic=$isPublic, forAlbum=$forAlbum)"
}

data class ProbeMessageProperties(
    val canBeSaved: Boolean,
    val hasProtectedContentByCurrentUser: Boolean,
    val hasProtectedContentByOtherUser: Boolean,
)

class ProbeHistoryMessage(
    val target: ProbeTarget,
    val message: ProbeMessage,
) {
    override fun toString(): String = "ProbeHistoryMessage(target=$target, message=$message)"
}

class ResolvedProbeLinkResult(val link: ResolvedProbeLink) : TelegramResult
class ProbeChatResult(val chat: ProbeChat) : TelegramResult
class ProbeMessageResult(val message: ProbeMessage) : TelegramResult
class ProbeMessagePropertiesResult(val properties: ProbeMessageProperties) : TelegramResult
class ProbeMessagesResult(val messages: List<ProbeHistoryMessage>) : TelegramResult
class ProbeFileResult(val file: TelegramFileSnapshot) : TelegramResult {
    override fun toString(): String = "ProbeFileResult(file=$file)"
}

class ProbeFileChanged(val file: TelegramFileSnapshot) : TelegramUpdate {
    override fun toString(): String = "ProbeFileChanged(file=$file)"
}
