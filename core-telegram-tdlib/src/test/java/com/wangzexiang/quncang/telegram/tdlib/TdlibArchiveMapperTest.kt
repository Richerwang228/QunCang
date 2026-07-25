package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveMessagesResult
import com.wangzexiang.quncang.telegram.api.ArchiveMessageResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.TextEntityKind
import com.wangzexiang.quncang.telegram.api.TextEntityParameters
import com.wangzexiang.quncang.telegram.api.DateTimeFormatting
import com.wangzexiang.quncang.telegram.api.DateTimePartPrecision
import com.wangzexiang.quncang.telegram.api.ArchiveUserIdentityResult
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupIdentityResult
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class TdlibArchiveMapperTest {
    @Test fun messageByDateUsesTypedTdlibAnchorAndRejectsInvalidAnchor() {
        val request = ArchiveRequest.GetMessageByDate(22, 1_800_000_000)
        val function = TdlibMapper.toFunction(request) as TdApi.GetChatMessageByDate
        assertEquals(22L, function.chatId)
        assertEquals(1_800_000_000, function.date)
        val valid = TdApi.Message().apply {
            id = 9; chatId = 22; date = 1_799_999_999
            content = TdApi.MessageText(TdApi.FormattedText("x", emptyArray()), null, null)
        }
        assertTrue(TdlibMapper.toResult(request, valid).getOrThrow() is ArchiveMessageResult)
        valid.chatId = 23
        assertTrue(TdlibMapper.toResult(request, valid).isFailure)
    }
    @Test
    fun `message search maps sender and preserves opaque cursor`() {
        val request = ArchiveRequest.SearchMessages(22, SenderRef.Chat(33), 777, 99)
        val function = TdlibMapper.toFunction(request) as TdApi.SearchChatMessages
        assertEquals(22L, function.chatId)
        assertEquals(33L, (function.senderId as TdApi.MessageSenderChat).chatId)
        assertEquals(777L, function.fromMessageId)
        assertEquals(99, function.limit)

        val message = TdApi.Message().apply {
            id = 8
            chatId = 22
            senderId = TdApi.MessageSenderUser(44)
            date = 123
            content = TdApi.MessageText(
                TdApi.FormattedText(
                    "hello",
                    arrayOf(
                        TdApi.TextEntity(0, 2, TdApi.TextEntityTypeTextUrl("https://example.test/")),
                        TdApi.TextEntity(2, 3, TdApi.TextEntityTypeMentionName(1234)),
                    ),
                ),
                null,
                null,
            )
        }
        val result = TdlibMapper.toResult(
            request,
            TdApi.FoundChatMessages(1, arrayOf(message, TdApi.Message()), 555),
        ).getOrThrow() as ArchiveMessagesResult
        assertEquals(555L, result.page.nextFromMessageId)
        assertEquals(SenderRef.User(44), result.page.messages.single().sender)
        assertEquals(2, result.page.scannedMessageCount)
        val entities = (result.page.messages.single().content as ArchiveMessageContent.Text).text.entities
        assertEquals(TextEntityKind.TEXT_URL, entities[0].kind)
        assertEquals(TextEntityParameters.TextUrl("https://example.test/"), entities[0].parameters)
        assertEquals(TextEntityParameters.MentionName(1234L), entities[1].parameters)
    }

    @Test
    fun `media search uses server photo video filter`() {
        val function = TdlibMapper.toFunction(
            ArchiveRequest.SearchMessages(
                chatId = 22,
                sender = null,
                fromMessageId = 0,
                limit = 60,
                contentKinds = setOf(
                    com.wangzexiang.quncang.telegram.api.MessageContentKind.PHOTO,
                    com.wangzexiang.quncang.telegram.api.MessageContentKind.VIDEO,
                ),
            ),
        ) as TdApi.SearchChatMessages

        assertTrue(function.filter is TdApi.SearchMessagesFilterPhotoAndVideo)
        assertEquals(60, function.limit)
    }

    @Test
    fun `photo mapping keeps inline and small thumbnail separate from original`() {
        val small = file(10)
        val original = file(99)
        val photo = TdApi.Photo().apply {
            minithumbnail = TdApi.Minithumbnail(24, 18, byteArrayOf(1, 2, 3))
            sizes = arrayOf(
                TdApi.PhotoSize("s", small, 160, 120, null),
                TdApi.PhotoSize("x", original, 1600, 1200, null),
            )
        }
        val message = TdApi.Message().apply {
            id = 8
            chatId = 22
            senderId = TdApi.MessageSenderUser(44)
            date = 123
            content = TdApi.MessagePhoto().apply {
                this.photo = photo
                caption = TdApi.FormattedText("", emptyArray())
            }
        }

        val mapped = (TdlibMapper.toResult(
            ArchiveRequest.SearchMessages(22, null, 0, 60),
            TdApi.FoundChatMessages(1, arrayOf(message), 0),
        ).getOrThrow() as ArchiveMessagesResult).page.messages.single().content as ArchiveMessageContent.Photo

        assertEquals(99, mapped.original.fileId)
        assertEquals(10, mapped.thumbnail?.file?.fileId)
        assertTrue(mapped.thumbnail?.inlineJpeg?.contentEquals(byteArrayOf(1, 2, 3)) == true)
        assertTrue(mapped.thumbnail?.file?.fileId != mapped.original.fileId)
    }

    @Test
    fun `all TDLib text entity types preserve their typed parameters`() {
        val unknownConstructor = 0x13572468
        val unknown = object : TdApi.TextEntityType() {
            override fun getConstructor(): Int = unknownConstructor
        }
        val types = listOf<TdApi.TextEntityType>(
            TdApi.TextEntityTypeMention(), TdApi.TextEntityTypeHashtag(),
            TdApi.TextEntityTypeCashtag(), TdApi.TextEntityTypeBotCommand(),
            TdApi.TextEntityTypeUrl(), TdApi.TextEntityTypeEmailAddress(),
            TdApi.TextEntityTypePhoneNumber(), TdApi.TextEntityTypeBankCardNumber(),
            TdApi.TextEntityTypeBold(), TdApi.TextEntityTypeItalic(),
            TdApi.TextEntityTypeUnderline(), TdApi.TextEntityTypeStrikethrough(),
            TdApi.TextEntityTypeSpoiler(), TdApi.TextEntityTypeCode(), TdApi.TextEntityTypePre(),
            TdApi.TextEntityTypePreCode("kotlin"), TdApi.TextEntityTypeBlockQuote(),
            TdApi.TextEntityTypeExpandableBlockQuote(),
            TdApi.TextEntityTypeTextUrl("https://typed.example/secret"),
            TdApi.TextEntityTypeMentionName(4_294_967_299L),
            TdApi.TextEntityTypeCustomEmoji(9_223_372_036L),
            TdApi.TextEntityTypeMediaTimestamp(Int.MAX_VALUE),
            TdApi.TextEntityTypeDateTime(1_800_000_000, null),
            TdApi.TextEntityTypeDateTime(1_800_000_001, TdApi.DateTimeFormattingTypeRelative()),
            TdApi.TextEntityTypeDateTime(
                1_800_000_002,
                TdApi.DateTimeFormattingTypeAbsolute(
                    TdApi.DateTimePartPrecisionLong(),
                    TdApi.DateTimePartPrecisionShort(),
                    true,
                ),
            ),
            unknown,
        )
        val message = TdApi.Message().apply {
            id = 9
            chatId = 22
            senderId = TdApi.MessageSenderUser(44)
            date = 123
            content = TdApi.MessageText(
                TdApi.FormattedText(
                    "x".repeat(types.size),
                    types.mapIndexed { index, type -> TdApi.TextEntity(index, 1, type) }.toTypedArray(),
                ),
                null,
                null,
            )
        }

        val result = TdlibMapper.toResult(
            ArchiveRequest.SearchMessages(22, null, 0, 100),
            TdApi.FoundChatMessages(1, arrayOf(message), 0),
        ).getOrThrow() as ArchiveMessagesResult
        val entities = (result.page.messages.single().content as ArchiveMessageContent.Text).text.entities

        assertEquals(types.size, entities.size)
        assertTrue(entities.take(15).all { it.parameters === TextEntityParameters.None })
        assertEquals(TextEntityParameters.PreCode("kotlin"), entities[15].parameters)
        assertTrue(entities.subList(16, 18).all { it.parameters === TextEntityParameters.None })
        assertEquals(TextEntityParameters.TextUrl("https://typed.example/secret"), entities[18].parameters)
        assertEquals(TextEntityParameters.MentionName(4_294_967_299L), entities[19].parameters)
        assertEquals(TextEntityParameters.CustomEmoji(9_223_372_036L), entities[20].parameters)
        assertEquals(TextEntityParameters.MediaTimestamp(Int.MAX_VALUE), entities[21].parameters)
        assertEquals(
            TextEntityParameters.DateTime(1_800_000_000, DateTimeFormatting.Original),
            entities[22].parameters,
        )
        assertEquals(
            TextEntityParameters.DateTime(1_800_000_001, DateTimeFormatting.Relative),
            entities[23].parameters,
        )
        assertEquals(
            TextEntityParameters.DateTime(
                1_800_000_002,
                DateTimeFormatting.Absolute(DateTimePartPrecision.Long, DateTimePartPrecision.Short, true),
            ),
            entities[24].parameters,
        )
        assertEquals(TextEntityKind.OTHER, entities[25].kind)
        assertEquals(TextEntityParameters.RawUnknown(unknownConstructor), entities[25].parameters)
    }

    @Test
    fun `load chats uses explicit archive list and chat update keeps positions`() {
        val function = TdlibMapper.toFunction(ArchiveRequest.LoadChats(ChatListKind.ARCHIVE, 12))
            as TdApi.LoadChats
        assertTrue(function.chatList is TdApi.ChatListArchive)
        assertEquals(12, function.limit)

        val chat = TdApi.Chat().apply {
            id = 99
            title = "Group"
            type = TdApi.ChatTypeSupergroup(7, false)
            positions = arrayOf(TdApi.ChatPosition(TdApi.ChatListMain(), 900, false, null))
            photo = TdApi.ChatPhotoInfo(file(10), file(20), null, false, false)
        }
        val update = TdlibMapper.toUpdate(TdApi.UpdateNewChat(chat))
            as TelegramUpdate.ChatSnapshotChanged
        assertEquals(99L, update.chat.chatId)
        assertEquals(900L, update.chat.positions.single().order)
        assertEquals(7L, update.chat.telegramTypeId)
        assertEquals(10, update.chat.photo?.fileId)

        val cleared = TdlibMapper.toUpdate(
            TdApi.UpdateChatLastMessage(99, null, emptyArray()),
        ) as TelegramUpdate.ChatPositionsChanged
        assertTrue(cleared.lastMessageDateChanged)
        assertNull(cleared.lastMessageDate)
    }

    @Test
    fun `supergroup member pagination maps offset search and 406 discards diagnostic text`() {
        val function = TdlibMapper.toFunction(
            ArchiveRequest.GetSupergroupMembers(7, "alice", 200, 100),
        ) as TdApi.GetSupergroupMembers
        assertEquals(7L, function.supergroupId)
        assertEquals(200, function.offset)
        assertEquals("alice", (function.filter as TdApi.SupergroupMembersFilterSearch).query)

        val failure = TdlibMapper.toResult(
            TelegramRequest.GetOption("version"),
            TdApi.Error(406, "must never leave adapter SECRET"),
        ).exceptionOrNull() as TelegramRequestException
        assertEquals(406, failure.code)
        assertNull(failure.serverMessage)
        assertTrue(!failure.toString().contains("SECRET"))
    }

    @Test
    fun `getUser maps active deleted and inaccessible identity without phone data`() {
        val function = TdlibMapper.toFunction(ArchiveRequest.GetUser(88)) as TdApi.GetUser
        assertEquals(88L, function.userId)
        val user = TdApi.User().apply {
            id = 88
            firstName = "Alice"
            lastName = "Example"
            usernames = TdApi.Usernames(arrayOf("alice"), emptyArray(), "", emptyArray())
            phoneNumber = "+8613800000000"
            haveAccess = true
            type = TdApi.UserTypeRegular()
            profilePhoto = TdApi.ProfilePhoto(1, file(30), file(40), null, false, false)
        }
        val active = TdlibMapper.toResult(ArchiveRequest.GetUser(88), user)
            .getOrThrow() as ArchiveUserIdentityResult
        assertEquals(SenderIdentityState.ACTIVE, active.state)
        assertEquals("Alice Example", active.displayName)
        assertEquals("alice", active.username)
        assertEquals(30, active.avatar?.fileId)
        assertTrue(!active.toString().contains("Alice"))
        assertTrue(!active.toString().contains("13800000000"))

        user.type = TdApi.UserTypeDeleted()
        assertEquals(
            SenderIdentityState.DELETED,
            (TdlibMapper.toResult(ArchiveRequest.GetUser(88), user).getOrThrow()
                as ArchiveUserIdentityResult).state,
        )
        user.type = TdApi.UserTypeRegular()
        user.haveAccess = false
        assertEquals(
            SenderIdentityState.INACCESSIBLE,
            (TdlibMapper.toResult(ArchiveRequest.GetUser(88), user).getOrThrow()
                as ArchiveUserIdentityResult).state,
        )
    }

    @Test
    fun `identity mapping rejects mismatched result ids and maps supergroup metadata`() {
        val wrongUser = TdApi.User().apply { id = 89 }
        assertTrue(
            TdlibMapper.toResult(ArchiveRequest.GetUser(88), wrongUser).exceptionOrNull()
                is TdlibProtocolInvariantException,
        )

        val wrongChat = TdApi.Chat().apply { id = 100 }
        assertTrue(
            TdlibMapper.toResult(ArchiveRequest.GetChat(99), wrongChat).exceptionOrNull()
                is TdlibProtocolInvariantException,
        )

        val supergroup = TdApi.Supergroup().apply {
            id = 700
            usernames = TdApi.Usernames(arrayOf("active_name"), emptyArray(), "", emptyArray())
            isChannel = true
        }
        val identity = TdlibMapper.toResult(
            ArchiveRequest.GetSupergroupIdentity(700),
            supergroup,
        ).getOrThrow() as ArchiveSupergroupIdentityResult
        assertEquals("active_name", identity.username)
        assertTrue(identity.isChannel)
        assertTrue(
            TdlibMapper.toResult(ArchiveRequest.GetSupergroupIdentity(701), supergroup)
                .exceptionOrNull() is TdlibProtocolInvariantException,
        )
    }

    private fun file(id: Int): TdApi.File = TdApi.File().apply { this.id = id }
}
