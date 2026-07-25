package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.ArchiveMessagesResult
import com.wangzexiang.quncang.telegram.api.ArchiveMessageResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessagePage
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

class TdlibMessageSearch(private val engine: TelegramEngine) : TelegramMessageService {
    override suspend fun getMessage(chatId: Long, messageId: Long): ArchiveMessage? {
        val result = engine.execute(ArchiveRequest.GetMessage(chatId, messageId))
        return (result as? ArchiveMessageResult)?.message
            ?: throw TdlibProtocolException("Unexpected exact message response")
    }
    override suspend fun getMessageByDate(chatId: Long, date: Int): ArchiveMessage? {
        val result = try {
            engine.execute(ArchiveRequest.GetMessageByDate(chatId, date))
        } catch (error: com.wangzexiang.quncang.telegram.api.TelegramRequestException) {
            if (error.code == 404) return null
            throw error
        }
        return (result as? ArchiveMessageResult)?.message
            ?: throw TdlibProtocolException("Unexpected message-by-date response")
    }
    override suspend fun searchPage(request: MessageSearchRequest): MessagePage {
        val result = engine.execute(
            ArchiveRequest.SearchMessages(
                chatId = request.chatId,
                sender = request.sender,
                fromMessageId = request.fromMessageId,
                limit = request.limit,
                contentKinds = request.contentKinds,
            ),
        ) as? ArchiveMessagesResult ?: throw TdlibProtocolException("Unexpected search response")

        return result.page.copy(
            messages = result.page.messages
                .distinctBy { it.chatId to it.messageId }
                .filter { it.matches(request) },
        )
    }

    override fun scan(request: MessageSearchRequest): Flow<MessagePage> = flow {
        val seenCursors = hashSetOf(request.fromMessageId)
        val seenMessages = hashSetOf<Pair<Long, Long>>()
        var cursor = request.fromMessageId
        while (true) {
            val page = searchPage(request.copy(fromMessageId = cursor))
            val uniquePage = page.copy(
                messages = page.messages.filter { seenMessages.add(it.chatId to it.messageId) },
            )
            // Empty and short pages are meaningful checkpoints and must not end pagination.
            emit(uniquePage)
            val next = page.nextFromMessageId
            if (next == 0L) break
            if (!seenCursors.add(next)) throw TdlibPaginationLoopException()
            cursor = next
        }
    }

    private fun ArchiveMessage.matches(request: MessageSearchRequest): Boolean {
        request.sender?.let { if (sender != it) return false }
        request.minDateInclusive?.let { if (date < it) return false }
        request.maxDateInclusive?.let { if (date > it) return false }
        val kind = when (content) {
            is ArchiveMessageContent.Text -> MessageContentKind.TEXT
            is ArchiveMessageContent.Photo -> MessageContentKind.PHOTO
            is ArchiveMessageContent.Video -> MessageContentKind.VIDEO
            is ArchiveMessageContent.Document -> MessageContentKind.DOCUMENT
            is ArchiveMessageContent.Other -> MessageContentKind.OTHER
        }
        return kind in request.contentKinds
    }
}

class TdlibPaginationLoopException :
    IllegalStateException("TDLib returned a repeated non-terminal message cursor")

class TdlibProtocolException(message: String) : IllegalStateException(message)
