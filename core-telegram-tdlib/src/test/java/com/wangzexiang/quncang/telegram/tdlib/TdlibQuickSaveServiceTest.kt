package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.ArchiveMessageResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.ProbeChat
import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeHistoryMessage
import com.wangzexiang.quncang.telegram.api.ProbeMessage
import com.wangzexiang.quncang.telegram.api.ProbeMessageProperties
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.QuickSaveInvalidLinkException
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.QuickSaveProtocolException
import com.wangzexiang.quncang.telegram.api.QuickSaveUnsupportedMediaException
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLink
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLinkResult
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibQuickSaveServiceTest {
    @Test
    fun previewsSinglePhotoWithoutDownloading() = runTest {
        val message = archiveMessage(
            messageId = 101,
            content = ArchiveMessageContent.Photo(file(11), 1920, 1080, FormattedMessageText("说明")),
        )
        val engine = ScriptedEngine(base = message)

        val preview = TdlibQuickSaveService(engine).preview("t.me/example_name/101")

        assertFalse(preview.isAlbum)
        assertEquals(1, preview.items.size)
        val item = preview.items.single()
        assertEquals(QuickSaveMediaKind.PHOTO, item.kind)
        assertEquals(11, item.file.fileId)
        assertEquals("image/jpeg", item.mimeType)
        assertEquals(1920, item.width)
        assertEquals(1080, item.height)
        assertEquals("说明", item.caption.text)
        assertEquals(-100123L, item.messageIdentity.chatId)
        assertEquals(101L, item.messageIdentity.messageId)
        assertTrue(item.hasProtectedContent)
        assertFalse(item.canBeSaved)
        assertTrue(engine.requests.none { it is ProbeRequest.DownloadFile || it is ArchiveRequest.DownloadFile })
        assertEquals("https://t.me/example_name/101", engine.resolvedUrl)
        assertFalse(preview.toString().contains("说明"))
        assertFalse(preview.toString().contains("-100123"))
    }

    @Test
    fun expandsAlbumAndReturnsEverySupportedMemberInStableOrder() = runTest {
        val first = archiveMessage(
            messageId = 100,
            albumId = 77,
            content = ArchiveMessageContent.Photo(file(20), 800, 600, FormattedMessageText("图")),
        )
        val second = archiveMessage(
            messageId = 101,
            albumId = 77,
            content = ArchiveMessageContent.Video(
                file(21), 1280, 720, 15, "clip.mp4", "video/mp4", FormattedMessageText("视频"),
            ),
        )
        val otherAlbum = archiveMessage(
            messageId = 102,
            albumId = 88,
            content = ArchiveMessageContent.Photo(file(22), 1, 1, FormattedMessageText("其他")),
        )
        val engine = ScriptedEngine(
            base = second,
            albumTargets = listOf(102L, 101L, 100L, 100L),
            messages = mapOf(100L to first, 101L to second, 102L to otherAlbum),
            forAlbum = true,
        )

        val preview = TdlibQuickSaveService(engine).preview("https://t.me/c/123/101?single")

        assertTrue(preview.isAlbum)
        assertEquals(listOf(100L, 101L), preview.items.map { it.messageIdentity.messageId })
        assertEquals(listOf(QuickSaveMediaKind.PHOTO, QuickSaveMediaKind.VIDEO), preview.items.map { it.kind })
        assertEquals(15, preview.items.last().durationSeconds)
        assertTrue(engine.requests.none { it is ProbeRequest.DownloadFile || it is ArchiveRequest.DownloadFile })
    }

    @Test
    fun previewsDocumentWithOriginalFileAndCaption() = runTest {
        val message = archiveMessage(
            messageId = 103,
            content = ArchiveMessageContent.Document(
                file(30), "report.pdf", "application/pdf", FormattedMessageText("报告"),
            ),
        )

        val item = TdlibQuickSaveService(ScriptedEngine(base = message))
            .preview("https://telegram.me/example_name/103").items.single()

        assertEquals(QuickSaveMediaKind.DOCUMENT, item.kind)
        assertEquals("report.pdf", item.fileName)
        assertEquals("application/pdf", item.mimeType)
        assertEquals(null, item.width)
        assertEquals(null, item.durationSeconds)
        assertEquals("报告", item.caption.text)
    }

    @Test
    fun rejectsNonMessageLinksBeforeCallingTelegram() = runTest {
        val engine = ScriptedEngine(base = archiveMessage(101, content = text()))

        val error = runCatching {
            TdlibQuickSaveService(engine).preview("https://evil.example/t.me/example_name/101")
        }.exceptionOrNull()

        assertTrue(error is QuickSaveInvalidLinkException)
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun reportsUnsupportedMessageAndProtocolMismatchWithoutDownloading() = runTest {
        val unsupportedEngine = ScriptedEngine(base = archiveMessage(101, content = text()))
        val unsupported = runCatching {
            TdlibQuickSaveService(unsupportedEngine).preview("https://t.me/example_name/101")
        }.exceptionOrNull()
        assertTrue(unsupported is QuickSaveUnsupportedMediaException)

        val protocolEngine = ScriptedEngine(
            base = archiveMessage(101, content = text()),
            wrongResolveResult = true,
        )
        val protocol = runCatching {
            TdlibQuickSaveService(protocolEngine).preview("https://t.me/example_name/101")
        }.exceptionOrNull()
        assertTrue(protocol is QuickSaveProtocolException)
        assertTrue(protocolEngine.requests.none { it is ProbeRequest.DownloadFile || it is ArchiveRequest.DownloadFile })
    }

    private class ScriptedEngine(
        private val base: ArchiveMessage,
        private val albumTargets: List<Long> = emptyList(),
        private val messages: Map<Long, ArchiveMessage> = mapOf(base.messageId to base),
        private val forAlbum: Boolean = false,
        private val wrongResolveResult: Boolean = false,
    ) : TelegramEngine {
        override val engineName = "quick-save-test"
        override val lifecycleState: StateFlow<EngineLifecycleState> =
            MutableStateFlow(EngineLifecycleState.Running)
        override val authorizationState: StateFlow<AuthState> = MutableStateFlow(AuthState.Ready)
        override val updates: SharedFlow<TelegramUpdate> = MutableSharedFlow()
        val requests = mutableListOf<TelegramRequest>()
        var resolvedUrl: String? = null

        override suspend fun start() = Unit
        override suspend fun close() = Unit

        override suspend fun execute(request: TelegramRequest): TelegramResult {
            requests += request
            return when (request) {
                is ProbeRequest.ResolveMessageLink -> {
                    resolvedUrl = request.url
                    if (wrongResolveResult) TelegramResult.Ok else ResolvedProbeLinkResult(
                        ResolvedProbeLink(
                            ProbeTarget(base.chatId, base.messageId),
                            isPublic = true,
                            forAlbum = forAlbum,
                        ),
                    )
                }
                is ProbeRequest.GetChat -> ProbeChatResult(ProbeChat(hasProtectedContent = true))
                is ProbeRequest.GetAlbumHistory -> ProbeMessagesResult(
                    albumTargets.map { id ->
                        ProbeHistoryMessage(ProbeTarget(base.chatId, id), ProbeMessage(false, null, messages[id]?.mediaAlbumId ?: 0))
                    },
                )
                is ProbeRequest.GetMessageProperties -> ProbeMessagePropertiesResult(
                    ProbeMessageProperties(
                        canBeSaved = false,
                        hasProtectedContentByCurrentUser = false,
                        hasProtectedContentByOtherUser = true,
                    ),
                )
                is ArchiveRequest.GetMessage -> ArchiveMessageResult(
                    requireNotNull(messages[request.messageId]),
                )
                else -> error("Unexpected request $request")
            }
        }
    }

    private companion object {
        fun file(id: Int) = TelegramFileSnapshot(
            fileId = id,
            declaredSize = 100,
            expectedSize = 100,
            localPath = "",
            canBeDownloaded = true,
            isDownloadingActive = false,
            isDownloadingCompleted = false,
            downloadedSize = 0,
        )

        fun text() = ArchiveMessageContent.Text(FormattedMessageText("plain text"))

        fun archiveMessage(
            messageId: Long,
            albumId: Long = 0,
            content: ArchiveMessageContent,
        ) = ArchiveMessage(
            chatId = -100123,
            messageId = messageId,
            sender = null,
            date = 1_700_000_000,
            editDate = 0,
            canBeSaved = false,
            mediaAlbumId = albumId,
            replyToMessageId = null,
            content = content,
        )
    }
}
