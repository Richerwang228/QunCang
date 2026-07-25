package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibMediaBrowserServiceTest {
    @Test fun emptyFilteredPageContinuesUntilMediaAndReturnsProgressCursor() = runTest {
        val search = FakeMessages(mutableListOf(
            MessagePage(emptyList(), 90, 2, scannedMessageCount = 60),
            MessagePage(listOf(photo(80)), 70, 2, scannedMessageCount = 20),
        ))
        val service = TdlibMediaBrowserService(ArchiveTestEngine { error("unused") }, search, FakeChats)

        val page = service.loadPage(-1001, null, MediaBrowserFilter.PHOTO, 60)

        assertEquals(listOf(80L), page.items.map { it.key.messageId })
        assertEquals(MediaBrowserCursor(70), page.next)
        assertEquals(listOf(0L, 90L), search.cursors)
    }

    @Test fun repeatedNonZeroCursorFailsInsteadOfLooping() = runTest {
        val search = FakeMessages(mutableListOf(
            MessagePage(emptyList(), 90, 0),
            MessagePage(emptyList(), 90, 0),
        ))
        val error = runCatching {
            TdlibMediaBrowserService(ArchiveTestEngine { error("unused") }, search, FakeChats)
                .loadPage(-1001, null, MediaBrowserFilter.PHOTO, 60)
        }.exceptionOrNull()
        assertTrue(error is TdlibPaginationLoopException)
    }

    @Test fun boundedEmptyScanReturnsExplicitContinuationCheckpointAndCanResume() = runTest {
        val pages = (1L..20L).map { cursor ->
            MessagePage(emptyList(), cursor, 0, scannedMessageCount = 50)
        }.toMutableList()
        val service = TdlibMediaBrowserService(
            ArchiveTestEngine { error("unused") }, FakeMessages(pages), FakeChats,
        )
        val checkpoint = service.loadPage(-1001, null, MediaBrowserFilter.PHOTO, 60)
        assertTrue(checkpoint.continuationRequired)
        assertEquals(MediaBrowserCursor(20), checkpoint.next)

        val resumed = TdlibMediaBrowserService(
            ArchiveTestEngine { error("unused") },
            FakeMessages(mutableListOf(MessagePage(listOf(photo(19)), 0, 1))), FakeChats,
        ).loadPage(-1001, checkpoint.next, MediaBrowserFilter.PHOTO, 60)
        assertEquals(listOf(19L), resumed.items.map { it.key.messageId })
        assertTrue(!resumed.continuationRequired)
    }

    @Test fun albumResolverReturnsCrossBoundaryMembersInStableOrderWithoutOriginalDownload() = runTest {
        val messages = mapOf(10L to photo(10, 44), 11L to photo(11, 44))
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetMessage -> ArchiveMessageResult(requireNotNull(messages[request.messageId]))
            is ProbeRequest.GetAlbumHistory -> ProbeMessagesResult(listOf(
                probe(9, 0), probe(11, 44), probe(10, 44), probe(12, 0),
            ))
            else -> error("unexpected $request")
        } }
        val album = TdlibMediaBrowserService(engine, FakeMessages(mutableListOf()), FakeChats)
            .resolveAlbum(MediaBrowserKey(-1001, 10))

        assertTrue(album.complete)
        assertEquals(listOf(10L, 11L), album.items.map { it.key.messageId })
        assertTrue(engine.requests.none { it is ArchiveRequest.DownloadFile || it is ProbeRequest.DownloadFile })
    }

    private class FakeMessages(private val pages: MutableList<MessagePage>) : TelegramMessageService {
        val cursors = mutableListOf<Long>()
        override suspend fun searchPage(request: MessageSearchRequest): MessagePage {
            cursors += request.fromMessageId
            return pages.removeAt(0)
        }
        override fun scan(request: MessageSearchRequest): Flow<MessagePage> = emptyFlow()
    }

    private object FakeChats : TelegramChatService {
        override val mainChats = MutableStateFlow(emptyList<ChatSummary>())
        override val archivedChats = MutableStateFlow(emptyList<ChatSummary>())
        override suspend fun loadMore(list: ChatListKind, limit: Int) = false
        override suspend fun searchCurrentMembers(chatId: Long, query: String, pageSize: Int) =
            CurrentMemberDirectory(emptyList(), MemberCoverage.COMPLETE, MemberCoverageReason.NONE, 0)
        override suspend fun resolveSender(sender: SenderRef) = error("sender not expected")
        override fun searchLoadedChats(query: String, list: ChatListKind?) = ChatSearchResult(emptyList(), canLoadMore = false)
        override fun scanHistoricalSenders(chatId: Long, pageSize: Int): Flow<SenderScanPage> = emptyFlow()
        override fun scanHistoricalSenders(request: HistoricalSenderScanRequest): Flow<SenderScanPage> = emptyFlow()
    }

    private companion object {
        fun file(id: Int) = TelegramFileSnapshot(id, 100, 100, "", true, false, false, 0)
        fun photo(id: Long, album: Long = 0) = ArchiveMessage(
            -1001, id, null, id.toInt(), 0, true, album, null,
            ArchiveMessageContent.Photo(file(id.toInt()), 100, 100, FormattedMessageText("")),
        )
        fun probe(id: Long, album: Long) = ProbeHistoryMessage(
            ProbeTarget(-1001, id), ProbeMessage(true, null, album),
        )
    }
}
