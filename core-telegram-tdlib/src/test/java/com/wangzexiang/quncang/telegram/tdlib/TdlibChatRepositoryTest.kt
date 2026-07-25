package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveBasicGroupMembersResult
import com.wangzexiang.quncang.telegram.api.ArchiveMembersResult
import com.wangzexiang.quncang.telegram.api.ArchiveMessagesResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupCapabilitiesResult
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupIdentityResult
import com.wangzexiang.quncang.telegram.api.ArchiveUserIdentityResult
import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatPosition
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.ChatSearchScope
import com.wangzexiang.quncang.telegram.api.CurrentMember
import com.wangzexiang.quncang.telegram.api.MemberCoverage
import com.wangzexiang.quncang.telegram.api.MemberCoverageReason
import com.wangzexiang.quncang.telegram.api.MemberStatus
import com.wangzexiang.quncang.telegram.api.HistoricalSenderScanRequest
import com.wangzexiang.quncang.telegram.api.SenderIdentityKind
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.MessagePage
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TdlibChatRepositoryTest {
    @Test
    fun `chat updates maintain both lists sorted by order then id`() = runTest {
        val engine = ArchiveTestEngine { TelegramResult.Ok }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(TelegramUpdate.ChatSnapshotChanged(chat(1, 10, 5)))
        engine.emit(TelegramUpdate.ChatSnapshotChanged(chat(2, 10, 6)))
        runCurrent()

        assertEquals(listOf(2L, 1L), repository.mainChats.value.map { it.chatId })
        assertEquals(listOf(2L, 1L), repository.archivedChats.value.map { it.chatId })

        engine.emit(
            TelegramUpdate.ChatPositionsChanged(
                chatId = 2,
                positions = listOf(ChatPosition(ChatListKind.MAIN, 0)),
                replaceAll = false,
            ),
        )
        runCurrent()
        assertEquals(listOf(1L), repository.mainChats.value.map { it.chatId })
        assertEquals(listOf(2L, 1L), repository.archivedChats.value.map { it.chatId })
    }

    @Test
    fun `only 404 exhausts a chat list and avoids later native calls`() = runTest {
        val engine = ArchiveTestEngine { throw TelegramRequestException(404, "Not Found") }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()

        assertFalse(repository.loadMore(ChatListKind.MAIN))
        assertFalse(repository.loadMore(ChatListKind.MAIN))
        assertEquals(1, engine.requests.size)

        engine.responder = { throw TelegramRequestException(500, "internal details") }
        var propagated = false
        try {
            repository.loadMore(ChatListKind.ARCHIVE)
        } catch (_: TelegramRequestException) {
            propagated = true
        }
        assertTrue(propagated)
    }

    @Test
    fun `supergroup members paginate to complete coverage and history keeps chat senders`() = runTest {
        val members = listOf(
            CurrentMember(SenderRef.User(1), "", 0, MemberStatus.MEMBER),
            CurrentMember(SenderRef.Chat(2), "anon", 0, MemberStatus.LEFT),
        )
        val pages = ArrayDeque(
            listOf(
                ArchiveMessagesResult(MessagePage(listOf(message(3, SenderRef.User(1))), 2, -1)),
                ArchiveMessagesResult(
                    MessagePage(
                        listOf(message(2, SenderRef.User(1)), message(1, SenderRef.Chat(2))),
                        0,
                        -1,
                    ),
                ),
            ),
        )
        val engine = ArchiveTestEngine { request ->
            when (request) {
                is ArchiveRequest.GetSupergroupCapabilities ->
                    ArchiveSupergroupCapabilitiesResult(true, false, 2)
                is ArchiveRequest.GetSupergroupMembers -> ArchiveMembersResult(
                    listOf(members[request.offset]),
                    2,
                )
                is ArchiveRequest.SearchMessages -> pages.removeFirst()
                else -> error("unexpected request $request")
            }
        }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(
            TelegramUpdate.ChatSnapshotChanged(
                chat(9, 1, 0).copy(telegramTypeId = 900),
            ),
        )
        runCurrent()

        val directory = repository.searchCurrentMembers(9, pageSize = 1)
        assertEquals(members, directory.members)
        assertEquals(MemberCoverage.COMPLETE, directory.coverage)
        assertEquals(listOf(0, 1), engine.requests.filterIsInstance<ArchiveRequest.GetSupergroupMembers>().map { it.offset })
        val scans = repository.scanHistoricalSenders(9).toList()
        assertEquals(listOf(SenderRef.User(1)), scans[0].senders)
        assertEquals(listOf(SenderRef.Chat(2)), scans[1].senders)
    }

    @Test
    fun `hidden supergroup and inaccessible channel expose honest coverage`() = runTest {
        var capabilities = ArchiveSupergroupCapabilitiesResult(true, true, 10)
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetSupergroupCapabilities -> capabilities
            is ArchiveRequest.GetSupergroupMembers -> ArchiveMembersResult(emptyList(), 2)
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(TelegramUpdate.ChatSnapshotChanged(chat(20, 1, 0).copy(telegramTypeId = 2000)))
        runCurrent()
        val hidden = repository.searchCurrentMembers(20)
        assertEquals(MemberCoverage.VISIBLE_SUBSET, hidden.coverage)
        assertEquals(MemberCoverageReason.HIDDEN_MEMBERS, hidden.reason)

        capabilities = ArchiveSupergroupCapabilitiesResult(false, false, 1000)
        engine.emit(
            TelegramUpdate.ChatSnapshotChanged(
                chat(21, 1, 0).copy(kind = ChatKind.CHANNEL, telegramTypeId = 2100),
            ),
        )
        runCurrent()
        val channel = repository.searchCurrentMembers(21)
        assertEquals(MemberCoverage.UNAVAILABLE, channel.coverage)
        assertEquals(MemberCoverageReason.CHANNEL_PERMISSION_REQUIRED, channel.reason)
    }

    @Test
    fun `basic group full info covers the 200 member boundary without truncation`() = runTest {
        val members = (1L..200L).map {
            CurrentMember(SenderRef.User(it), "", 0, MemberStatus.MEMBER)
        }
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetBasicGroupMembers -> ArchiveBasicGroupMembersResult(members)
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(
            TelegramUpdate.ChatSnapshotChanged(
                chat(30, 1, 0).copy(kind = ChatKind.BASIC_GROUP, telegramTypeId = 3000),
            ),
        )
        runCurrent()
        val directory = repository.searchCurrentMembers(30)
        assertEquals(200, directory.members.size)
        assertEquals(MemberCoverage.COMPLETE, directory.coverage)
    }

    @Test
    fun `explicit null last message clears cached date`() = runTest {
        val engine = ArchiveTestEngine { TelegramResult.Ok }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(
            TelegramUpdate.ChatSnapshotChanged(chat(40, 1, 0).copy(lastMessageDate = 123)),
        )
        engine.emit(
            TelegramUpdate.ChatPositionsChanged(
                chatId = 40,
                positions = listOf(ChatPosition(ChatListKind.MAIN, 1)),
                lastMessageDate = null,
                lastMessageDateChanged = true,
            ),
        )
        runCurrent()
        assertEquals(null, repository.mainChats.value.single().lastMessageDate)
    }

    @Test
    fun `full info permission and inaccessible group become unavailable coverage`() = runTest {
        val engine = ArchiveTestEngine { throw TelegramRequestException(400, "CHAT_ADMIN_REQUIRED") }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(
            TelegramUpdate.ChatSnapshotChanged(
                chat(50, 1, 0).copy(kind = ChatKind.CHANNEL, telegramTypeId = 5000),
            ),
        )
        runCurrent()
        val channel = repository.searchCurrentMembers(50)
        assertEquals(MemberCoverage.UNAVAILABLE, channel.coverage)
        assertEquals(MemberCoverageReason.CHANNEL_PERMISSION_REQUIRED, channel.reason)

        engine.emit(
            TelegramUpdate.ChatSnapshotChanged(
                chat(51, 1, 0).copy(kind = ChatKind.BASIC_GROUP, telegramTypeId = 5100),
            ),
        )
        runCurrent()
        val basic = repository.searchCurrentMembers(51)
        assertEquals(MemberCoverage.UNAVAILABLE, basic.coverage)
        assertEquals(MemberCoverageReason.MEMBERS_NOT_ACCESSIBLE, basic.reason)
    }

    @Test
    fun `sender resolution preserves chat identity and 404 becomes inaccessible`() = runTest {
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetUser -> if (request.userId == 60L) {
                ArchiveUserIdentityResult(
                    SenderRef.User(request.userId),
                    SenderIdentityState.ACTIVE,
                    "Alice",
                    "alice",
                    null,
                )
            } else {
                throw TelegramRequestException(404, "not found")
            }
            is ArchiveRequest.GetChat -> if (request.chatId == 70L) {
                com.wangzexiang.quncang.telegram.api.ArchiveChatResult(
                    chat(70, 0, 0).copy(
                        kind = ChatKind.CHANNEL,
                        title = "News",
                        telegramTypeId = 7000,
                    ),
                )
            } else {
                throw TelegramRequestException(404, "not found")
            }
            is ArchiveRequest.GetSupergroupIdentity ->
                ArchiveSupergroupIdentityResult(request.supergroupId, "news", true)
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()

        val user = repository.resolveSender(SenderRef.User(60))
        assertEquals(SenderIdentityKind.USER, user.kind)
        assertEquals("Alice", user.displayName)
        val anonymousChannel = repository.resolveSender(SenderRef.Chat(70))
        assertEquals(SenderIdentityKind.CHAT_IDENTITY, anonymousChannel.kind)
        assertEquals(true, anonymousChannel.isChannel)
        assertEquals("News", anonymousChannel.displayName)
        assertEquals("news", anonymousChannel.username)
        assertEquals(1, engine.requests.filterIsInstance<ArchiveRequest.GetUser>().size)

        val inaccessibleUser = repository.resolveSender(SenderRef.User(61))
        assertEquals(SenderIdentityKind.USER, inaccessibleUser.kind)
        assertEquals(SenderIdentityState.INACCESSIBLE, inaccessibleUser.state)

        val inaccessible = repository.resolveSender(SenderRef.Chat(71))
        assertEquals(SenderIdentityKind.CHAT_IDENTITY, inaccessible.kind)
        assertEquals(SenderIdentityState.INACCESSIBLE, inaccessible.state)
        assertEquals("", inaccessible.displayName)
        assertNull(inaccessible.isChannel)
    }

    @Test
    fun `identity lookup accepts only explicit unavailable 400 errors`() = runTest {
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetUser -> when (request.userId) {
                101L -> throw TelegramRequestException(400, "USER_ID_INVALID")
                else -> throw TelegramRequestException(400, "SOME_OTHER_ERROR")
            }
            is ArchiveRequest.GetChat -> throw TelegramRequestException(400, "CHAT_NOT_FOUND")
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)

        assertEquals(
            SenderIdentityState.INACCESSIBLE,
            repository.resolveSender(SenderRef.User(101)).state,
        )
        val chat = repository.resolveSender(SenderRef.Chat(201))
        assertEquals(SenderIdentityState.INACCESSIBLE, chat.state)
        assertNull(chat.isChannel)

        var arbitrary400Propagated = false
        try {
            repository.resolveSender(SenderRef.User(102))
        } catch (_: TelegramRequestException) {
            arbitrary400Propagated = true
        }
        assertTrue(arbitrary400Propagated)
    }

    @Test
    fun `repository rejects mismatched identity results from an engine`() = runTest {
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetUser -> ArchiveUserIdentityResult(
                SenderRef.User(request.userId + 1),
                SenderIdentityState.ACTIVE,
                "Wrong User",
                null,
                null,
            )
            is ArchiveRequest.GetChat -> com.wangzexiang.quncang.telegram.api.ArchiveChatResult(
                chat(request.chatId + 1, 0, 0),
            )
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)

        var userRejected = false
        try {
            repository.resolveSender(SenderRef.User(301))
        } catch (_: TdlibProtocolInvariantException) {
            userRejected = true
        }
        assertTrue(userRejected)

        var chatRejected = false
        try {
            repository.resolveSender(SenderRef.Chat(401))
        } catch (_: TdlibProtocolInvariantException) {
            chatRejected = true
        }
        assertTrue(chatRejected)
    }

    @Test
    fun `successfully loaded unknown chat keeps channel type unknown`() = runTest {
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.GetChat -> com.wangzexiang.quncang.telegram.api.ArchiveChatResult(
                chat(request.chatId, 0, 0).copy(kind = ChatKind.UNKNOWN, title = "Unknown"),
            )
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)

        val identity = repository.resolveSender(SenderRef.Chat(501))

        assertEquals(SenderIdentityState.ACTIVE, identity.state)
        assertEquals(SenderIdentityKind.CHAT_IDENTITY, identity.kind)
        assertNull(identity.isChannel)
    }

    @Test
    fun `historical sender scan resumes from opaque cursor and reports checkpoint`() = runTest {
        val page = ArchiveMessagesResult(
            MessagePage(listOf(message(90, SenderRef.User(8))), 0, 1),
        )
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.SearchMessages -> page
            else -> error("unexpected request $request")
        } }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        val result = repository.scanHistoricalSenders(
            HistoricalSenderScanRequest(chatId = 9, fromMessageId = 777, pageSize = 17),
        ).toList().single()
        val request = engine.requests.single() as ArchiveRequest.SearchMessages
        assertEquals(777L, request.fromMessageId)
        assertEquals(17, request.limit)
        assertEquals(1, result.scannedMessageCount)
        assertEquals(0L, result.nextFromMessageId)
    }

    @Test
    fun `historical sender scan honors persisted senders and reports raw page count`() = runTest {
        val page = ArchiveMessagesResult(
            MessagePage(
                messages = listOf(
                    message(92, SenderRef.User(8)),
                    message(91, SenderRef.User(9)),
                ),
                nextFromMessageId = 0,
                approximateTotalCount = 2,
                scannedMessageCount = 2,
            ),
        )
        val engine = ArchiveTestEngine { page }
        val repository = TdlibChatRepository(engine, backgroundScope)

        val result = repository.scanHistoricalSenders(
            HistoricalSenderScanRequest(
                chatId = 9,
                existingSenders = setOf(SenderRef.User(8)),
            ),
        ).toList().single()

        assertEquals(listOf(SenderRef.User(9)), result.senders)
        assertEquals(2, result.scannedMessageCount)
    }

    @Test
    fun `chat title search is loaded only and exposes load more capability`() = runTest {
        val engine = ArchiveTestEngine { throw TelegramRequestException(404) }
        val repository = TdlibChatRepository(engine, backgroundScope)
        runCurrent()
        engine.emit(TelegramUpdate.ChatSnapshotChanged(chat(80, 10, 0).copy(title = "Alpha Group")))
        engine.emit(TelegramUpdate.ChatSnapshotChanged(chat(81, 9, 0).copy(title = "Beta Group")))
        runCurrent()

        val before = repository.searchLoadedChats("alpha", ChatListKind.MAIN)
        assertEquals(listOf(80L), before.chats.map { it.chatId })
        assertEquals(ChatSearchScope.LOADED_ONLY, before.scope)
        assertTrue(before.canLoadMore)
        assertFalse(repository.loadMore(ChatListKind.MAIN))
        assertFalse(repository.searchLoadedChats("", ChatListKind.MAIN).canLoadMore)
        assertTrue(repository.searchLoadedChats("", null).canLoadMore)
    }

    private fun chat(id: Long, mainOrder: Long, archiveOrder: Long) = ChatSummary(
        id, "chat$id", ChatKind.SUPERGROUP, false, null, null,
        listOf(
            ChatPosition(ChatListKind.MAIN, mainOrder),
            ChatPosition(ChatListKind.ARCHIVE, archiveOrder),
        ),
    )

    private fun message(id: Long, sender: SenderRef) = com.wangzexiang.quncang.telegram.api.ArchiveMessage(
        9, id, sender, 1, 0, true, 0, null,
        com.wangzexiang.quncang.telegram.api.ArchiveMessageContent.Text(
            com.wangzexiang.quncang.telegram.api.FormattedMessageText("x"),
        ),
    )
}
