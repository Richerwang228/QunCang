package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.ArchiveMessagesResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.MessagePage
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.SenderRef
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginationTest {
    @Test
    fun `short and empty pages continue using opaque cursor and duplicates are removed`() = runTest {
        val pages = ArrayDeque(
            listOf(
                page(listOf(message(100, 1)), 50),
                page(emptyList(), 40),
                page(listOf(message(100, 1), message(70, 2)), 0),
            ),
        )
        val engine = ArchiveTestEngine { pages.removeFirst() }
        val results = TdlibMessageSearch(engine).scan(MessageSearchRequest(chatId = 9)).toList()

        assertEquals(listOf(1, 0, 1), results.map { it.messages.size })
        assertEquals(listOf(0L, 50L, 40L), engine.requests.map {
            (it as ArchiveRequest.SearchMessages).fromMessageId
        })
        assertEquals(listOf(100L, 70L), results.flatMap { it.messages }.map { it.messageId })
    }

    @Test
    fun `date and content filters are local and never terminate server pagination`() = runTest {
        val pages = ArrayDeque(
            listOf(
                page(listOf(message(3, 1, date = 10)), 2),
                page(listOf(message(2, 1, date = 200)), 0),
            ),
        )
        val engine = ArchiveTestEngine { pages.removeFirst() }
        val results = TdlibMessageSearch(engine).scan(
            MessageSearchRequest(chatId = 9, minDateInclusive = 100),
        ).toList()

        assertEquals(2, results.size)
        assertEquals(emptyList<ArchiveMessage>(), results.first().messages)
        assertEquals(listOf(2L), results.last().messages.map { it.messageId })
    }

    @Test
    fun `repeated nonzero cursor fails instead of looping forever`() = runTest {
        val sensitiveCursor = 987654321L
        val pages = ArrayDeque(
            listOf(page(emptyList(), sensitiveCursor), page(emptyList(), sensitiveCursor)),
        )
        val engine = ArchiveTestEngine { pages.removeFirst() }

        var failedSafely = false
        try {
            TdlibMessageSearch(engine).scan(MessageSearchRequest(chatId = 9)).toList()
        } catch (error: TdlibPaginationLoopException) {
            failedSafely = true
            assertTrue(!error.message.orEmpty().contains(sensitiveCursor.toString()))
            assertTrue(!error.toString().contains(sensitiveCursor.toString()))
        }
        assertTrue(failedSafely)
        assertEquals(2, engine.requests.size)
    }

    private fun page(messages: List<ArchiveMessage>, next: Long) =
        ArchiveMessagesResult(MessagePage(messages, next, -1))

    private fun message(id: Long, sender: Long, date: Int = 100) = ArchiveMessage(
        chatId = 9,
        messageId = id,
        sender = SenderRef.User(sender),
        date = date,
        editDate = 0,
        canBeSaved = true,
        mediaAlbumId = 0,
        replyToMessageId = null,
        content = ArchiveMessageContent.Text(FormattedMessageText("hello")),
    )
}
