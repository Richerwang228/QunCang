package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.ProbeFileResult
import com.wangzexiang.quncang.telegram.api.ProbeMedia
import com.wangzexiang.quncang.telegram.api.ProbeMessage
import com.wangzexiang.quncang.telegram.api.ProbeMessageResult
import com.wangzexiang.quncang.telegram.api.ProbeMessageProperties
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLink
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLinkResult
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

class TdlibProbeService(
    private val engine: TelegramEngine,
    private val downloadTimeoutMillis: Long = DEFAULT_DOWNLOAD_TIMEOUT_MILLIS,
) {
    init {
        require(downloadTimeoutMillis > 0) { "downloadTimeoutMillis must be positive" }
    }

    suspend fun probe(target: ProbeTarget): ProbeAcquisition {
        val chat = engine.execute(ProbeRequest.GetChat(target.chatId)) as? ProbeChatResult
            ?: throw ProbeProtocolException("Unexpected chat response")
        val message = engine.execute(ProbeRequest.GetMessage(target)) as? ProbeMessageResult
            ?: throw ProbeProtocolException("Unexpected message response")
        return acquire(target, chat.chat.hasProtectedContent, message.message)
    }

    suspend fun resolveMessageLink(url: String): ResolvedProbeLink =
        (engine.execute(ProbeRequest.ResolveMessageLink(url)) as? ResolvedProbeLinkResult)
            ?.link ?: throw ProbeProtocolException("Unexpected message link response")

    suspend fun probeMessageLink(url: String): ProbeBatchAcquisition {
        val resolved = resolveMessageLink(url)
        val chat = engine.execute(ProbeRequest.GetChat(resolved.target.chatId)) as? ProbeChatResult
            ?: throw ProbeProtocolException("Unexpected chat response")
        val base = engine.execute(ProbeRequest.GetMessage(resolved.target)) as? ProbeMessageResult
            ?: throw ProbeProtocolException("Unexpected message response")
        val messages = if (resolved.forAlbum || base.message.mediaAlbumId != 0L) {
            albumMembers(resolved.target, base.message)
        } else {
            listOf(resolved.target to base.message)
        }
        return ProbeBatchAcquisition(
            messages.map { (target, message) ->
                acquire(target, chat.chat.hasProtectedContent, message)
            },
        )
    }

    private suspend fun albumMembers(
        baseTarget: ProbeTarget,
        baseMessage: ProbeMessage,
    ): List<Pair<ProbeTarget, ProbeMessage>> {
        val albumId = baseMessage.mediaAlbumId
        if (albumId == 0L) return listOf(baseTarget to baseMessage)
        val history = engine.execute(ProbeRequest.GetAlbumHistory(baseTarget)) as? ProbeMessagesResult
            ?: throw ProbeProtocolException("Unexpected album history response")
        return (history.messages.map { it.target to it.message } + (baseTarget to baseMessage))
            .filter { it.second.mediaAlbumId == albumId && it.second.media != null }
            .distinctBy { it.first.chatId to it.first.messageId }
            .sortedBy { it.first.messageId }
    }

    private suspend fun acquire(
        target: ProbeTarget,
        hasProtectedContent: Boolean,
        message: ProbeMessage,
    ): ProbeAcquisition {
        val properties = engine.execute(ProbeRequest.GetMessageProperties(target)) as?
            ProbeMessagePropertiesResult
            ?: throw ProbeProtocolException("Unexpected message properties response")
        val media = message.media ?: throw ProbeUnsupportedMediaException()
        val completedFile = download(media.file)
        return ProbeAcquisition(
            hasProtectedContent = hasProtectedContent,
            canBeSaved = message.canBeSaved,
            properties = properties.properties,
            media = media,
            downloadedFile = completedFile,
        )
    }

    private suspend fun download(initialFile: TelegramFileSnapshot): TelegramFileSnapshot =
        coroutineScope {
            // UNDISPATCHED starts collecting the non-replayed update stream before downloadFile.
            val updateWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                engine.updates
                    .filterIsInstance<ProbeFileChanged>()
                    .filter { it.file.fileId == initialFile.fileId }
                    .first { it.file.isDownloadingCompleted }
                    .file
            }

            val immediate = try {
                (engine.execute(ProbeRequest.DownloadFile(initialFile.fileId)) as? ProbeFileResult)
                    ?.file ?: throw ProbeProtocolException("Unexpected download response")
            } catch (error: Throwable) {
                updateWaiter.cancel()
                throw error
            }

            if (immediate.isDownloadingCompleted) {
                updateWaiter.cancel()
                immediate
            } else {
                try {
                    withTimeout(downloadTimeoutMillis) { updateWaiter.await() }
                } catch (_: TimeoutCancellationException) {
                    updateWaiter.cancel()
                    cancelDownload(initialFile.fileId)
                    throw ProbeDownloadTimeoutException()
                } catch (cancelled: CancellationException) {
                    updateWaiter.cancel()
                    cancelDownload(initialFile.fileId)
                    throw cancelled
                }
            }
        }

    private suspend fun cancelDownload(fileId: Int) {
        withContext(NonCancellable) {
            runCatching { engine.execute(ProbeRequest.CancelDownloadFile(fileId)) }
        }
    }

    private companion object {
        const val DEFAULT_DOWNLOAD_TIMEOUT_MILLIS = 30 * 60 * 1_000L
    }
}

class ProbeAcquisition(
    val hasProtectedContent: Boolean,
    val canBeSaved: Boolean,
    val properties: ProbeMessageProperties,
    val media: ProbeMedia,
    val downloadedFile: TelegramFileSnapshot,
) {
    override fun toString(): String =
        "ProbeAcquisition(hasProtectedContent=$hasProtectedContent, canBeSaved=$canBeSaved, " +
            "properties=$properties, media=$media, downloadedFile=$downloadedFile)"
}

class ProbeBatchAcquisition(val items: List<ProbeAcquisition>) {
    init { require(items.isNotEmpty()) { "probe batch must not be empty" } }
    override fun toString(): String = "ProbeBatchAcquisition(items=$items)"
}

class ProbeUnsupportedMediaException : IllegalArgumentException("Message has no supported original media")
class ProbeProtocolException(message: String) : IllegalStateException(message)
class ProbeDownloadTimeoutException : IllegalStateException("Media download timed out and was cancelled")
