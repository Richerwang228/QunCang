package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveFileResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.DownloadProgress
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramFileService
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Hot file cache and one native download command per file ID, shared by concurrent collectors. */
class TdlibFileDownloader(
    private val engine: TelegramEngine,
    private val scope: CoroutineScope,
    private val maxCachedFiles: Int = DEFAULT_MAX_CACHED_FILES,
) : TelegramFileService {
    private val mutableFiles = MutableStateFlow<Map<Int, TelegramFileSnapshot>>(emptyMap())
    override val files: StateFlow<Map<Int, TelegramFileSnapshot>> = mutableFiles.asStateFlow()
    private val slots = ConcurrentHashMap<Int, FileSlot>()
    private val cacheLock = Any()
    private val fileCache = LinkedHashMap<Int, TelegramFileSnapshot>(16, 0.75f, true)

    init {
        require(maxCachedFiles > 0) { "maxCachedFiles must be positive" }
    }

    init {
        scope.launch {
            engine.updates.filterIsInstance<ProbeFileChanged>().collect { update ->
                // updateFile is authoritative, including a legitimate completed -> incomplete change.
                cacheFile(update.file)
                slots[update.file.fileId]?.session?.acceptAuthoritative(update.file)
            }
        }
    }

    override fun download(fileId: Int, priority: Int): Flow<DownloadProgress> = flow {
        require(fileId > 0) { "fileId must be positive" }
        require(priority in 1..32) { "priority must be between 1 and 32" }
        val slot = retainSlot(fileId)
        val session = try {
            slot.mutex.withLock {
                slot.cancelFailure?.let { throw TdlibCancelUnconfirmedException(it) }
                (slot.session ?: DownloadSession(
                    slot = slot,
                    fileId = fileId,
                    priority = priority,
                    generation = ++slot.generation,
                ).also { slot.session = it }).also { it.collectors.incrementAndGet() }
            }
        } finally {
            releaseSlot(fileId, slot)
        }
        session.startIfNeeded()
        try {
            session.state.transformWhile { state ->
                when (state) {
                    DownloadState.Waiting -> return@transformWhile true
                    is DownloadState.Progress -> emit(DownloadProgress.Active(state.file))
                    is DownloadState.Complete -> {
                        emit(DownloadProgress.Completed(state.file))
                        return@transformWhile false
                    }
                    is DownloadState.Failed -> throw state.error
                    DownloadState.Cancelled -> throw CancellationException(
                        "Telegram file download was cancelled",
                    )
                }
                true
            }.collect { emit(it) }
        } finally {
            if (session.collectors.decrementAndGet() == 0) {
                withContext(NonCancellable) {
                    if (session.state.value.isTerminal) {
                        slot.mutex.withLock {
                            if (slot.session === session) slot.session = null
                        }
                        removeSlotIfIdle(fileId, slot)
                        trimFileCache()
                    } else {
                        runCatching { cancelSession(slot, session) }
                    }
                }
            }
        }
    }

    /** Returns only after TDLib acknowledges cancelFileDownload. */
    override suspend fun cancel(fileId: Int) {
        require(fileId > 0) { "fileId must be positive" }
        val slot = retainSlot(fileId)
        try {
            withContext(NonCancellable) {
                slot.mutex.withLock {
                    val session = slot.session
                    session?.markCancelled()
                    try {
                        engine.execute(ArchiveRequest.CancelDownloadFile(fileId))
                        slot.cancelFailure = null
                    } catch (error: Throwable) {
                        slot.cancelFailure = error
                        throw error
                    } finally {
                        if (slot.session === session) slot.session = null
                    }
                }
            }
        } finally {
            releaseSlot(fileId, slot)
            trimFileCache()
        }
    }

    private suspend fun cancelSession(slot: FileSlot, session: DownloadSession) {
        slot.mutex.withLock {
            if (slot.session !== session) return
            session.markCancelled()
            try {
                engine.execute(ArchiveRequest.CancelDownloadFile(session.fileId))
                slot.cancelFailure = null
            } catch (error: Throwable) {
                slot.cancelFailure = error
                throw error
            } finally {
                if (slot.session === session) slot.session = null
            }
        }
        removeSlotIfIdle(session.fileId, slot)
        trimFileCache()
    }

    private fun retainSlot(fileId: Int): FileSlot = slots.compute(fileId) { _, current ->
        (current ?: FileSlot()).also { it.holders += 1 }
    }!!

    private fun releaseSlot(fileId: Int, slot: FileSlot) {
        slots.computeIfPresent(fileId) { _, current ->
            if (current !== slot) return@computeIfPresent current
            current.holders -= 1
            if (current.holders == 0 && current.session == null && current.cancelFailure == null) {
                null
            } else {
                current
            }
        }
    }

    private fun removeSlotIfIdle(fileId: Int, slot: FileSlot) {
        slots.computeIfPresent(fileId) { _, current ->
            if (current === slot && current.holders == 0 && current.session == null &&
                current.cancelFailure == null
            ) null else current
        }
    }

    private fun cacheFile(file: TelegramFileSnapshot) = synchronized(cacheLock) {
        fileCache[file.fileId] = file
        trimFileCacheLocked()
        mutableFiles.value = fileCache.toMap()
    }

    private fun trimFileCache() = synchronized(cacheLock) {
        trimFileCacheLocked()
        mutableFiles.value = fileCache.toMap()
    }

    private fun trimFileCacheLocked() {
        if (fileCache.size <= maxCachedFiles) return
        val iterator = fileCache.entries.iterator()
        while (fileCache.size > maxCachedFiles && iterator.hasNext()) {
            val candidate = iterator.next().key
            if (slots[candidate]?.session == null) iterator.remove()
        }
    }

    internal fun slotCountForTesting(): Int = slots.size

    private inner class FileSlot {
        val mutex = Mutex()
        var generation = 0L
        var holders = 0
        @Volatile var session: DownloadSession? = null
        var cancelFailure: Throwable? = null
    }

    private inner class DownloadSession(
        private val slot: FileSlot,
        val fileId: Int,
        private val priority: Int,
        private val generation: Long,
    ) {
        val collectors = AtomicInteger(0)
        val state = MutableStateFlow<DownloadState>(DownloadState.Waiting)
        private val started = AtomicBoolean(false)
        private val commandIssued = AtomicBoolean(false)
        private val authoritativeVersion = AtomicLong(0)
        private val terminal = CompletableDeferred<Unit>()
        @Volatile private var job: Job? = null

        fun startIfNeeded() {
            if (!started.compareAndSet(false, true)) return
            job = scope.launch {
                try {
                    val (result, versionBeforeCommand) = slot.mutex.withLock {
                        if (slot.session !== this@DownloadSession ||
                            slot.generation != generation || state.value.isTerminal
                        ) return@launch
                        val version = authoritativeVersion.get()
                        commandIssued.set(true)
                        val response = engine.execute(ArchiveRequest.DownloadFile(fileId, priority))
                            as? ArchiveFileResult
                            ?: throw TdlibProtocolException("Unexpected download response")
                        response to version
                    }
                    acceptCommandCallback(result.file, versionBeforeCommand)
                    if (!state.value.isTerminal) terminal.await()
                } catch (cancelled: CancellationException) {
                    if (!state.value.isTerminal) state.value = DownloadState.Cancelled
                    terminal.complete(Unit)
                    throw cancelled
                } catch (error: Throwable) {
                    fail(error)
                }
            }
        }

        @Synchronized
        fun acceptAuthoritative(file: TelegramFileSnapshot) {
            authoritativeVersion.incrementAndGet()
            if (state.value.isTerminal) return
            if (isUnavailable(file) && commandIssued.get()) {
                fail(TdlibFileUnavailableException())
            } else {
                acceptProgress(file)
            }
        }

        @Synchronized
        private fun acceptCommandCallback(
            file: TelegramFileSnapshot,
            versionBeforeCommand: Long,
        ) {
            if (state.value.isTerminal || slot.session !== this || slot.generation != generation) return
            // A command result is merely a snapshot. Never let it overwrite a later updateFile.
            if (authoritativeVersion.get() != versionBeforeCommand) return
            cacheFile(file)
            if (isUnavailable(file)) fail(TdlibFileUnavailableException()) else acceptProgress(file)
        }

        private fun acceptProgress(file: TelegramFileSnapshot) {
            state.value = if (file.isDownloadingCompleted) {
                terminal.complete(Unit)
                DownloadState.Complete(file)
            } else {
                DownloadState.Progress(file)
            }
        }

        private fun fail(error: Throwable) {
            if (state.value.isTerminal) return
            state.value = DownloadState.Failed(error)
            terminal.complete(Unit)
        }

        fun markCancelled() {
            if (!state.value.isTerminal) state.value = DownloadState.Cancelled
            terminal.complete(Unit)
            job?.cancel()
        }

        private fun isUnavailable(file: TelegramFileSnapshot): Boolean =
            !file.isDownloadingCompleted && !file.canBeDownloaded && !file.isDownloadingActive
    }

    private companion object {
        const val DEFAULT_MAX_CACHED_FILES = 512
    }
}

private sealed interface DownloadState {
    data object Waiting : DownloadState
    data class Progress(val file: TelegramFileSnapshot) : DownloadState
    data class Complete(val file: TelegramFileSnapshot) : DownloadState
    data class Failed(val error: Throwable) : DownloadState
    data object Cancelled : DownloadState
}

private val DownloadState.isTerminal: Boolean
    get() = this is DownloadState.Complete || this is DownloadState.Failed || this is DownloadState.Cancelled

class TdlibFileUnavailableException :
    IllegalStateException("Telegram reported that the file can't be downloaded")

class TdlibCancelUnconfirmedException(cause: Throwable) :
    IllegalStateException("The previous Telegram download cancellation wasn't confirmed", cause)
