package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.ProbeChat
import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.ProbeFileResult
import com.wangzexiang.quncang.telegram.api.ProbeHistoryMessage
import com.wangzexiang.quncang.telegram.api.ProbeMedia
import com.wangzexiang.quncang.telegram.api.ProbeMediaKind
import com.wangzexiang.quncang.telegram.api.ProbeMessage
import com.wangzexiang.quncang.telegram.api.ProbeMessageProperties
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessageResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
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

class TdlibProbeServiceTest {
    @Test
    fun registersFileWaiterBeforeStartingDownload() = runTest {
        val engine = ProbeEngine()
        val acquisition = TdlibProbeService(engine, downloadTimeoutMillis = 1_000)
            .probe(ProbeTarget(-100123, 456))

        assertTrue(engine.waiterWasRegisteredBeforeDownload)
        assertTrue(acquisition.downloadedFile.isDownloadingCompleted)
        assertEquals("/private/original.jpg", acquisition.downloadedFile.localPath)
        assertFalse(acquisition.toString().contains("/private/"))
        assertFalse(acquisition.toString().contains("-100123"))
        assertFalse(acquisition.toString().contains("456"))
    }

    @Test
    fun messageLinkExpandsAndDownloadsEveryOriginalAlbumMember() = runTest {
        val engine = AlbumEngine()
        val batch = TdlibProbeService(engine, downloadTimeoutMillis = 1_000)
            .probeMessageLink("https://t.me/c/private/album")

        assertEquals(2, batch.items.size)
        assertEquals(listOf(1, 2), engine.downloadedFileIds.sorted())
        assertEquals(2, engine.propertiesRequests)
        assertFalse(batch.toString().contains("https://"))
        assertFalse(batch.toString().contains("-100123"))
    }

    @Test
    fun timeoutCancelsNativeDownloadBeforeReturningSafeFailure() = runTest {
        val engine = TimeoutEngine()
        val error = runCatching {
            TdlibProbeService(engine, downloadTimeoutMillis = 100)
                .probe(ProbeTarget(-100123, 456))
        }.exceptionOrNull()

        assertTrue(error is ProbeDownloadTimeoutException)
        assertTrue(engine.cancelled)
        assertFalse(error.toString().contains("77"))
    }

    private class ProbeEngine : TelegramEngine {
        private val lifecycle = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        private val authorization = MutableStateFlow<AuthState>(AuthState.Ready)
        private val mutableUpdates = MutableSharedFlow<TelegramUpdate>(extraBufferCapacity = 1)
        override val engineName: String = "probe-test"
        override val lifecycleState: StateFlow<EngineLifecycleState> = lifecycle
        override val authorizationState: StateFlow<AuthState> = authorization
        override val updates: SharedFlow<TelegramUpdate> = mutableUpdates
        var waiterWasRegisteredBeforeDownload = false

        override suspend fun start() = Unit
        override suspend fun close() = Unit

        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            is ProbeRequest.GetChat -> ProbeChatResult(ProbeChat(hasProtectedContent = true))
            is ProbeRequest.GetMessage -> ProbeMessageResult(
                ProbeMessage(
                    canBeSaved = false,
                    media = ProbeMedia(
                        ProbeMediaKind.PHOTO,
                        snapshot(completed = false),
                        1920,
                        1080,
                        null,
                        "image/jpeg",
                    ),
                ),
            )
            is ProbeRequest.GetMessageProperties -> ProbeMessagePropertiesResult(
                ProbeMessageProperties(false, false, true),
            )
            is ProbeRequest.DownloadFile -> {
                waiterWasRegisteredBeforeDownload = mutableUpdates.subscriptionCount.value > 0
                mutableUpdates.emit(ProbeFileChanged(snapshot(completed = true)))
                ProbeFileResult(snapshot(completed = false))
            }
            else -> error("Unexpected request type")
        }

        private fun snapshot(completed: Boolean) = TelegramFileSnapshot(
            fileId = 77,
            declaredSize = 100,
            expectedSize = 100,
            localPath = if (completed) "/private/original.jpg" else "",
            canBeDownloaded = !completed,
            isDownloadingActive = !completed,
            isDownloadingCompleted = completed,
            downloadedSize = if (completed) 100 else 0,
        )
    }

    private class AlbumEngine : BaseProbeEngine() {
        val downloadedFileIds = mutableListOf<Int>()
        var propertiesRequests = 0

        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            is ProbeRequest.ResolveMessageLink -> ResolvedProbeLinkResult(
                ResolvedProbeLink(ProbeTarget(-100123, 101), isPublic = false, forAlbum = true),
            )
            is ProbeRequest.GetChat -> ProbeChatResult(ProbeChat(true))
            is ProbeRequest.GetMessage -> ProbeMessageResult(albumMessage(1, 99))
            is ProbeRequest.GetAlbumHistory -> ProbeMessagesResult(
                listOf(
                    ProbeHistoryMessage(ProbeTarget(-100123, 100), albumMessage(2, 99)),
                    ProbeHistoryMessage(ProbeTarget(-100123, 101), albumMessage(1, 99)),
                    ProbeHistoryMessage(ProbeTarget(-100123, 102), albumMessage(3, 100)),
                ),
            )
            is ProbeRequest.GetMessageProperties -> {
                propertiesRequests += 1
                ProbeMessagePropertiesResult(ProbeMessageProperties(false, false, true))
            }
            is ProbeRequest.DownloadFile -> {
                downloadedFileIds += request.fileId
                ProbeFileResult(snapshot(request.fileId, completed = true))
            }
            else -> error("Unexpected request type")
        }

        private fun albumMessage(fileId: Int, albumId: Long) = ProbeMessage(
            canBeSaved = false,
            media = ProbeMedia(
                ProbeMediaKind.PHOTO,
                snapshot(fileId, completed = false),
                1920,
                1080,
                null,
                "image/jpeg",
            ),
            mediaAlbumId = albumId,
        )
    }

    private class TimeoutEngine : BaseProbeEngine() {
        var cancelled = false

        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            is ProbeRequest.GetChat -> ProbeChatResult(ProbeChat(true))
            is ProbeRequest.GetMessage -> ProbeMessageResult(
                ProbeMessage(
                    false,
                    ProbeMedia(
                        ProbeMediaKind.PHOTO,
                        snapshot(77, completed = false),
                        1920,
                        1080,
                        null,
                        "image/jpeg",
                    ),
                ),
            )
            is ProbeRequest.GetMessageProperties -> ProbeMessagePropertiesResult(
                ProbeMessageProperties(false, false, true),
            )
            is ProbeRequest.DownloadFile -> ProbeFileResult(snapshot(77, completed = false))
            is ProbeRequest.CancelDownloadFile -> {
                cancelled = true
                TelegramResult.Ok
            }
            else -> error("Unexpected request type")
        }
    }

    private abstract class BaseProbeEngine : TelegramEngine {
        private val lifecycle = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        private val authorization = MutableStateFlow<AuthState>(AuthState.Ready)
        protected val mutableUpdates = MutableSharedFlow<TelegramUpdate>(extraBufferCapacity = 1)
        override val engineName: String = "probe-test"
        override val lifecycleState: StateFlow<EngineLifecycleState> = lifecycle
        override val authorizationState: StateFlow<AuthState> = authorization
        override val updates: SharedFlow<TelegramUpdate> = mutableUpdates
        override suspend fun start() = Unit
        override suspend fun close() = Unit

        protected fun snapshot(fileId: Int, completed: Boolean) = TelegramFileSnapshot(
            fileId = fileId,
            declaredSize = 100,
            expectedSize = 100,
            localPath = if (completed) "/private/original-$fileId" else "",
            canBeDownloaded = !completed,
            isDownloadingActive = !completed,
            isDownloadingCompleted = completed,
            downloadedSize = if (completed) 100 else 0,
        )
    }
}
