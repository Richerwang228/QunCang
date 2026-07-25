package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.ArchiveMessageResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.QuickSaveInvalidLinkException
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.QuickSaveMessageIdentity
import com.wangzexiang.quncang.telegram.api.QuickSavePreview
import com.wangzexiang.quncang.telegram.api.QuickSaveProtocolException
import com.wangzexiang.quncang.telegram.api.QuickSaveUnsupportedMediaException
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLink
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLinkResult
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramQuickSaveService
import java.net.URI

class TdlibQuickSaveService(
    private val engine: TelegramEngine,
) : TelegramQuickSaveService {
    override suspend fun preview(messageLink: String): QuickSavePreview {
        val canonicalLink = StrictTelegramMessageLink.parse(messageLink)
        val resolved = resolve(canonicalLink)
        val chat = engine.execute(ProbeRequest.GetChat(resolved.target.chatId)) as? ProbeChatResult
            ?: throw QuickSaveProtocolException()
        val base = exactMessage(resolved.target)
        val messages = if (resolved.forAlbum || base.mediaAlbumId != 0L) {
            albumMessages(resolved.target, base)
        } else {
            listOf(base)
        }
        val items = messages.mapNotNull { message ->
            message.toQuickSaveItem(chat.chat.hasProtectedContent)
        }
        if (items.isEmpty()) throw QuickSaveUnsupportedMediaException()
        return QuickSavePreview(
            items = items,
            requestedMessageIdentity = resolved.target.toQuickSaveIdentity(),
            isAlbum = base.mediaAlbumId != 0L,
        )
    }

    private suspend fun resolve(link: String): ResolvedProbeLink =
        (engine.execute(ProbeRequest.ResolveMessageLink(link)) as? ResolvedProbeLinkResult)?.link
            ?: throw QuickSaveProtocolException()

    private suspend fun exactMessage(target: ProbeTarget): ArchiveMessage {
        val message = (engine.execute(ArchiveRequest.GetMessage(target.chatId, target.messageId)) as?
            ArchiveMessageResult)?.message ?: throw QuickSaveProtocolException()
        if (message.chatId != target.chatId || message.messageId != target.messageId) {
            throw QuickSaveProtocolException()
        }
        return message
    }

    private suspend fun albumMessages(target: ProbeTarget, base: ArchiveMessage): List<ArchiveMessage> {
        val albumId = base.mediaAlbumId
        if (albumId == 0L) throw QuickSaveProtocolException()
        val history = engine.execute(ProbeRequest.GetAlbumHistory(target)) as? ProbeMessagesResult
            ?: throw QuickSaveProtocolException()
        return (history.messages.map { it.target } + target)
            .filter { it.chatId == target.chatId }
            .distinctBy { it.chatId to it.messageId }
            .map { exactMessage(it) }
            .filter { it.mediaAlbumId == albumId }
            .sortedBy { it.messageId }
    }

    private suspend fun ArchiveMessage.toQuickSaveItem(chatProtected: Boolean): QuickSaveMediaItem? {
        val mapped = when (val value = content) {
            is ArchiveMessageContent.Photo -> MediaMetadata(
                kind = QuickSaveMediaKind.PHOTO,
                file = value.original,
                mimeType = "image/jpeg",
                fileName = null,
                width = value.width,
                height = value.height,
                durationSeconds = null,
                caption = value.caption,
            )
            is ArchiveMessageContent.Video -> MediaMetadata(
                kind = QuickSaveMediaKind.VIDEO,
                file = value.original,
                mimeType = value.mimeType.ifBlank { "video/mp4" },
                fileName = value.fileName.takeIf { it.isNotBlank() },
                width = value.width,
                height = value.height,
                durationSeconds = value.durationSeconds,
                caption = value.caption,
            )
            is ArchiveMessageContent.Document -> MediaMetadata(
                kind = QuickSaveMediaKind.DOCUMENT,
                file = value.original,
                mimeType = value.mimeType.ifBlank { "application/octet-stream" },
                fileName = value.fileName.takeIf { it.isNotBlank() },
                width = null,
                height = null,
                durationSeconds = null,
                caption = value.caption,
            )
            is ArchiveMessageContent.Text,
            is ArchiveMessageContent.Other,
            -> return null
        }
        val target = ProbeTarget(chatId, messageId)
        val properties = (engine.execute(ProbeRequest.GetMessageProperties(target)) as?
            ProbeMessagePropertiesResult)?.properties ?: throw QuickSaveProtocolException()
        return QuickSaveMediaItem(
            messageIdentity = target.toQuickSaveIdentity(),
            mediaAlbumId = mediaAlbumId,
            kind = mapped.kind,
            file = mapped.file,
            mimeType = mapped.mimeType,
            fileName = mapped.fileName,
            width = mapped.width,
            height = mapped.height,
            durationSeconds = mapped.durationSeconds,
            caption = mapped.caption,
            hasProtectedContent = chatProtected ||
                properties.hasProtectedContentByCurrentUser ||
                properties.hasProtectedContentByOtherUser,
            canBeSaved = canBeSaved && properties.canBeSaved,
            sentAtEpochSeconds = date.toLong().takeIf { it > 0L },
        )
    }

    private fun ProbeTarget.toQuickSaveIdentity() = QuickSaveMessageIdentity(chatId, messageId)

    private data class MediaMetadata(
        val kind: QuickSaveMediaKind,
        val file: com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot,
        val mimeType: String,
        val fileName: String?,
        val width: Int?,
        val height: Int?,
        val durationSeconds: Int?,
        val caption: com.wangzexiang.quncang.telegram.api.FormattedMessageText,
    )
}

private object StrictTelegramMessageLink {
    private const val MAX_CODE_POINTS = 2_048
    private const val MAX_UTF8_BYTES = 8 * 1_024
    private val username = Regex("[A-Za-z0-9_]{5,}")

    fun parse(raw: String): String {
        if (raw.length > MAX_CODE_POINTS * 2 ||
            raw.codePointCount(0, raw.length) > MAX_CODE_POINTS ||
            raw.toByteArray(Charsets.UTF_8).size > MAX_UTF8_BYTES ||
            raw.codePoints().anyMatch(Character::isISOControl)
        ) throw QuickSaveInvalidLinkException()
        val normalized = raw.trim().let {
            if (it.startsWith("t.me/", true) || it.startsWith("telegram.me/", true)) "https://$it" else it
        }
        val uri = runCatching { URI(normalized) }.getOrElse { throw QuickSaveInvalidLinkException() }
        if (!uri.scheme.equals("https", true) ||
            !(uri.host.equals("t.me", true) || uri.host.equals("telegram.me", true)) ||
            uri.rawUserInfo != null || uri.port != -1 || uri.rawFragment != null ||
            uri.rawPath.orEmpty().contains('%')
        ) throw QuickSaveInvalidLinkException()
        val segments = uri.rawPath.orEmpty().split('/').filter(String::isNotBlank)
        val canonicalPath = if (segments.firstOrNull() == "c") {
            if (segments.size !in 3..4) throw QuickSaveInvalidLinkException()
            val channelId = positiveLong(segments[1])
            val ids = segments.drop(2).map(::positiveLong)
            buildString {
                append("c/").append(channelId)
                ids.forEach { append('/').append(it) }
            }
        } else {
            if (segments.size !in 2..3 || !username.matches(segments.firstOrNull().orEmpty())) {
                throw QuickSaveInvalidLinkException()
            }
            val ids = segments.drop(1).map(::positiveLong)
            buildString {
                append(segments.first())
                ids.forEach { append('/').append(it) }
            }
        }
        return "https://t.me/$canonicalPath"
    }

    private fun positiveLong(value: String): Long =
        value.toLongOrNull()?.takeIf { it > 0 } ?: throw QuickSaveInvalidLinkException()
}
