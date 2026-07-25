package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.ProbeFileResult
import com.wangzexiang.quncang.telegram.api.ProbeMediaKind
import com.wangzexiang.quncang.telegram.api.ProbeMessageResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLinkResult
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibProbeMapperTest {
    @Test
    fun mapsTypedProbeRequests() {
        val target = ProbeTarget(-100123, 456)
        val chat = TdlibMapper.toFunction(ProbeRequest.GetChat(target.chatId)) as TdApi.GetChat
        val message = TdlibMapper.toFunction(ProbeRequest.GetMessage(target)) as TdApi.GetMessage
        val download = TdlibMapper.toFunction(ProbeRequest.DownloadFile(77, 31)) as TdApi.DownloadFile
        val link = TdlibMapper.toFunction(ProbeRequest.ResolveMessageLink("https://t.me/c/1/2")) as
            TdApi.GetMessageLinkInfo
        val properties = TdlibMapper.toFunction(ProbeRequest.GetMessageProperties(target)) as
            TdApi.GetMessageProperties
        val history = TdlibMapper.toFunction(ProbeRequest.GetAlbumHistory(target)) as TdApi.GetChatHistory
        val cancel = TdlibMapper.toFunction(ProbeRequest.CancelDownloadFile(77)) as
            TdApi.CancelDownloadFile

        assertEquals(-100123L, chat.chatId)
        assertEquals(-100123L, message.chatId)
        assertEquals(456L, message.messageId)
        assertEquals(77, download.fileId)
        assertEquals(31, download.priority)
        assertFalse(download.synchronous)
        assertEquals("https://t.me/c/1/2", link.url)
        assertEquals(target.chatId, properties.chatId)
        assertEquals(-50, history.offset)
        assertEquals(100, history.limit)
        assertEquals(77, cancel.fileId)
        assertTrue(TdlibMapper.toFunction(com.wangzexiang.quncang.telegram.api.TelegramRequest.LogOut) is TdApi.LogOut)
    }

    @Test
    fun photoMappingSelectsLargestOriginalInsteadOfThumbnail() {
        val thumbnail = file(1, 100, "/private/thumb.jpg", completed = true)
        val original = file(2, 10_000, "/private/original.jpg", completed = false)
        val photo = TdApi.Photo().apply {
            sizes = arrayOf(
                TdApi.PhotoSize().apply {
                    type = "s"; photo = thumbnail; width = 90; height = 90
                },
                TdApi.PhotoSize().apply {
                    type = "x"; photo = original; width = 1920; height = 1080
                },
            )
        }
        val nativeMessage = TdApi.Message().apply {
            canBeSaved = false
            content = TdApi.MessagePhoto().apply { this.photo = photo }
        }

        val result = TdlibMapper.toResult(
            ProbeRequest.GetMessage(ProbeTarget(-100123, 456)),
            nativeMessage,
        ).getOrThrow() as ProbeMessageResult

        assertEquals(ProbeMediaKind.PHOTO, result.message.media?.kind)
        assertEquals(2, result.message.media?.file?.fileId)
        assertEquals(1920, result.message.media?.width)
        assertEquals("image/jpeg", result.message.media?.mimeType)
        assertFalse(result.toString().contains("/private/"))
    }

    @Test
    fun videoMappingUsesVideoFileAndUpdateFileIsRouted() {
        val original = file(7, 50_000, "/private/video.mp4", completed = false)
        val video = TdApi.Video().apply {
            this.video = original
            width = 1280
            height = 720
            duration = 12
            mimeType = "video/mp4"
        }
        val nativeMessage = TdApi.Message().apply {
            canBeSaved = true
            content = TdApi.MessageVideo().apply { this.video = video }
        }
        val result = TdlibMapper.toResult(
            ProbeRequest.GetMessage(ProbeTarget(-100123, 456)),
            nativeMessage,
        ).getOrThrow() as ProbeMessageResult
        assertEquals(7, result.message.media?.file?.fileId)
        assertEquals(12, result.message.media?.durationSeconds)
        assertEquals("video/mp4", result.message.media?.mimeType)

        val update = TdlibMapper.toUpdate(
            TdApi.UpdateFile(file(7, 50_000, "/private/video.mp4", completed = true)),
        ) as ProbeFileChanged
        assertTrue(update.file.isDownloadingCompleted)
        assertFalse(update.toString().contains("/private/"))
    }

    @Test
    fun mapsChatAndDownloadResultsWithoutLeakingIdentifiersOrPaths() {
        val chat = TdApi.Chat().apply {
            id = -100123
            hasProtectedContent = true
        }
        val chatResult = TdlibMapper.toResult(ProbeRequest.GetChat(-100123), chat)
            .getOrThrow() as ProbeChatResult
        assertTrue(chatResult.chat.hasProtectedContent)

        val fileResult = TdlibMapper.toResult(
            ProbeRequest.DownloadFile(9),
            file(9, 99, "/private/secret.bin", completed = true),
        ).getOrThrow() as ProbeFileResult
        assertEquals(99, fileResult.file.declaredSize)
        assertFalse(fileResult.toString().contains("fileId=9"))
        assertFalse(fileResult.toString().contains("/private/"))
    }

    @Test
    fun mapsLinkPropertiesAndAlbumHistoryEvidence() {
        val nativeMessage = TdApi.Message().apply {
            id = 456
            chatId = -100123
            mediaAlbumId = 42
        }
        val linkInfo = TdApi.MessageLinkInfo().apply {
            isPublic = false
            chatId = -100123
            message = nativeMessage
            forAlbum = true
        }
        val resolved = TdlibMapper.toResult(
            ProbeRequest.ResolveMessageLink("https://t.me/c/secret"),
            linkInfo,
        ).getOrThrow() as ResolvedProbeLinkResult
        assertTrue(resolved.link.forAlbum)
        assertFalse(resolved.link.toString().contains("-100123"))

        val properties = TdApi.MessageProperties().apply {
            canBeSaved = false
            hasProtectedContentByCurrentUser = true
            hasProtectedContentByOtherUser = true
        }
        val mappedProperties = TdlibMapper.toResult(
            ProbeRequest.GetMessageProperties(ProbeTarget(-100123, 456)),
            properties,
        ).getOrThrow() as ProbeMessagePropertiesResult
        assertTrue(mappedProperties.properties.hasProtectedContentByOtherUser)

        val history = TdlibMapper.toResult(
            ProbeRequest.GetAlbumHistory(ProbeTarget(-100123, 456)),
            TdApi.Messages(2, arrayOf(nativeMessage, TdApi.Message().apply {
                id = 457; chatId = -100123; mediaAlbumId = 42
            })),
        ).getOrThrow() as ProbeMessagesResult
        assertEquals(2, history.messages.size)
        assertFalse(history.messages.toString().contains("-100123"))
    }

    private fun file(id: Int, size: Long, path: String, completed: Boolean): TdApi.File =
        TdApi.File().apply {
            this.id = id
            this.size = size
            expectedSize = size
            local = TdApi.LocalFile().apply {
                this.path = path
                canBeDownloaded = !completed
                isDownloadingCompleted = completed
                downloadedSize = if (completed) size else 0
                downloadOffset = 5
                downloadedPrefixSize = if (completed) size else 25
            }
        }
}
