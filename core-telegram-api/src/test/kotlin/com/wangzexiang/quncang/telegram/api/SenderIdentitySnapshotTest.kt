package com.wangzexiang.quncang.telegram.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderIdentitySnapshotTest {
    @Test
    fun `identity and sender string conversion redact sensitive fields`() {
        val sender = SenderRef.User(123456789)
        val snapshot = SenderIdentitySnapshot(
            sender = sender,
            kind = SenderIdentityKind.USER,
            state = SenderIdentityState.ACTIVE,
            displayName = "Sensitive Name",
            username = "private_username",
            avatar = null,
            isChannel = false,
        )
        assertFalse(sender.toString().contains("123456789"))
        assertFalse(snapshot.toString().contains("123456789"))
        assertFalse(snapshot.toString().contains("Sensitive Name"))
        assertFalse(snapshot.toString().contains("private_username"))
    }

    @Test
    fun `archive request result checkpoint search chat and message strings are privacy safe`() {
        val secret = "top_secret"
        val sensitiveId = 987654321L
        val sender = SenderRef.User(sensitiveId)
        val file = TelegramFileSnapshot(
            fileId = sensitiveId.toInt(),
            declaredSize = 1,
            expectedSize = 1,
            localPath = "/private/$secret",
            canBeDownloaded = false,
            isDownloadingActive = false,
            isDownloadingCompleted = true,
            downloadedSize = 1,
        )
        val chat = ChatSummary(
            chatId = sensitiveId,
            title = secret,
            kind = ChatKind.SUPERGROUP,
            hasProtectedContent = false,
            photo = file,
            lastMessageDate = 1,
            positions = emptyList(),
            telegramTypeId = sensitiveId,
        )
        val text = FormattedMessageText(
            secret,
            listOf(
                MessageTextEntity(
                    0,
                    1,
                    TextEntityKind.TEXT_URL,
                    TextEntityParameters.TextUrl("https://$secret.example/path"),
                ),
            ),
        )
        val message = ArchiveMessage(
            chatId = sensitiveId,
            messageId = sensitiveId,
            sender = sender,
            date = 1,
            editDate = 1,
            canBeSaved = true,
            mediaAlbumId = sensitiveId,
            replyToMessageId = sensitiveId,
            content = ArchiveMessageContent.Document(file, secret, secret, text),
        )
        val objects = listOf(
            sender,
            SenderRef.Chat(sensitiveId),
            chat,
            CurrentMember(sender, secret, 1, MemberStatus.MEMBER),
            CurrentMemberDirectory(emptyList(), MemberCoverage.COMPLETE, MemberCoverageReason.NONE, 0),
            text,
            text.entities.single(),
            message.content,
            message,
            MessageSearchRequest(sensitiveId, sender, sensitiveId),
            MessagePage(listOf(message), sensitiveId, 1),
            SenderScanPage(listOf(sender), 1, sensitiveId),
            HistoricalSenderScanRequest(sensitiveId, sensitiveId, existingSenders = setOf(sender)),
            ChatSearchResult(listOf(chat), canLoadMore = true),
            ArchiveRequest.GetChat(sensitiveId),
            ArchiveRequest.GetUser(sensitiveId),
            ArchiveRequest.GetSupergroupIdentity(sensitiveId),
            ArchiveRequest.SearchMembers(sensitiveId, secret),
            ArchiveRequest.GetBasicGroupMembers(sensitiveId),
            ArchiveRequest.GetSupergroupCapabilities(sensitiveId),
            ArchiveRequest.GetSupergroupMembers(sensitiveId, secret, 0, 10),
            ArchiveRequest.SearchMessages(sensitiveId, sender, sensitiveId, 10),
            ArchiveRequest.DownloadFile(sensitiveId.toInt()),
            ArchiveRequest.CancelDownloadFile(sensitiveId.toInt()),
            ArchiveChatResult(chat),
            ArchiveUserIdentityResult(sender, SenderIdentityState.ACTIVE, secret, secret, file),
            ArchiveMembersResult(listOf(CurrentMember(sender, secret, 1, MemberStatus.MEMBER)), 1),
            ArchiveBasicGroupMembersResult(listOf(CurrentMember(sender, secret, 1, MemberStatus.MEMBER))),
            ArchiveSupergroupIdentityResult(sensitiveId, secret, true),
            ArchiveMessagesResult(MessagePage(listOf(message), sensitiveId, 1)),
            ArchiveFileResult(file),
            TelegramUpdate.ChatSnapshotChanged(chat),
            TelegramUpdate.ChatTitleChanged(sensitiveId, secret),
            TelegramUpdate.ChatPhotoChanged(sensitiveId, file),
            TelegramUpdate.ChatProtectedContentChanged(sensitiveId, true),
            TelegramUpdate.ChatPositionsChanged(sensitiveId, emptyList()),
        )

        objects.forEach { value ->
            val rendered = value.toString()
            assertFalse("${value.javaClass.simpleName} leaked text", rendered.contains(secret))
            assertFalse("${value.javaClass.simpleName} leaked id", rendered.contains(sensitiveId.toString()))
        }
        assertTrue(objects.isNotEmpty())
    }
}
