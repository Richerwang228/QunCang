package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveFileResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.DownloadProgress
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TdlibFileDownloaderTest {
    @Test
    fun `concurrent collectors share one native download and both complete`() = runTest {
        val engine = ArchiveTestEngine { request ->
            when (request) {
                is ArchiveRequest.DownloadFile -> ArchiveFileResult(file(request.fileId, 5, false))
                else -> com.wangzexiang.quncang.telegram.api.TelegramResult.Ok
            }
        }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        val first = async { downloader.download(7).toList() }
        val second = async { downloader.download(7).toList() }
        runCurrent()

        assertEquals(1, engine.requests.filterIsInstance<ArchiveRequest.DownloadFile>().size)
        engine.emit(ProbeFileChanged(file(7, 10, true)))
        runCurrent()

        assertTrue(first.await().last() is DownloadProgress.Completed)
        assertTrue(second.await().last() is DownloadProgress.Completed)
        assertEquals(10, downloader.files.value.getValue(7).downloadedSize)
        assertEquals(0, engine.requests.filterIsInstance<ArchiveRequest.CancelDownloadFile>().size)
        assertEquals(0, downloader.slotCountForTesting())
    }

    @Test
    fun `last collector cancellation cancels native download once`() = runTest {
        val engine = ArchiveTestEngine { request ->
            when (request) {
                is ArchiveRequest.DownloadFile -> ArchiveFileResult(file(request.fileId, 1, false))
                else -> com.wangzexiang.quncang.telegram.api.TelegramResult.Ok
            }
        }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        val collector = launch { downloader.download(8).collect() }
        runCurrent()
        collector.cancelAndJoin()
        runCurrent()

        assertEquals(1, engine.requests.filterIsInstance<ArchiveRequest.DownloadFile>().size)
        assertEquals(1, engine.requests.filterIsInstance<ArchiveRequest.CancelDownloadFile>().size)
    }

    @Test
    fun `updateFile populates hot store without an active download`() = runTest {
        val engine = ArchiveTestEngine { com.wangzexiang.quncang.telegram.api.TelegramResult.Ok }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        engine.emit(ProbeFileChanged(file(9, 4, false)))
        runCurrent()
        assertEquals(4, downloader.files.value.getValue(9).downloadedSize)
    }

    @Test
    fun `authoritative updateFile may regress a completed cache entry`() = runTest {
        val engine = ArchiveTestEngine { com.wangzexiang.quncang.telegram.api.TelegramResult.Ok }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        engine.emit(ProbeFileChanged(file(12, 10, true)))
        runCurrent()
        engine.emit(ProbeFileChanged(file(12, 0, false)))
        runCurrent()
        assertTrue(!downloader.files.value.getValue(12).isDownloadingCompleted)
    }

    @Test
    fun `completed update cannot regress to stale active callback`() = runTest {
        lateinit var engine: ArchiveTestEngine
        engine = ArchiveTestEngine { request ->
            engine.emit(ProbeFileChanged(file((request as ArchiveRequest.DownloadFile).fileId, 10, true)))
            yield()
            ArchiveFileResult(file(request.fileId, 5, false))
        }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        val result = async { downloader.download(10).toList() }
        runCurrent()

        assertTrue(result.await().last() is DownloadProgress.Completed)
        assertTrue(downloader.files.value.getValue(10).isDownloadingCompleted)
    }

    @Test
    fun `unavailable immediate file fails instead of waiting forever`() = runTest {
        val unavailable = TelegramFileSnapshot(11, 10, 10, "", false, false, false, 0)
        val engine = ArchiveTestEngine { ArchiveFileResult(unavailable) }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        var failed = false
        try {
            downloader.download(11).toList()
        } catch (_: TdlibFileUnavailableException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun `later unavailable update terminates active download`() = runTest {
        val engine = ArchiveTestEngine { request ->
            ArchiveFileResult(file((request as ArchiveRequest.DownloadFile).fileId, 1, false))
        }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        val result = async {
            try {
                downloader.download(13).toList()
                false
            } catch (_: TdlibFileUnavailableException) {
                true
            }
        }
        runCurrent()
        engine.emit(
            ProbeFileChanged(
                TelegramFileSnapshot(13, 10, 10, "", false, false, false, 1),
            ),
        )
        runCurrent()
        assertTrue(result.await())
    }

    @Test
    fun `restart waits for native cancel acknowledgement and uses a new generation`() = runTest {
        val cancelEntered = CompletableDeferred<Unit>()
        val allowCancel = CompletableDeferred<Unit>()
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.DownloadFile -> ArchiveFileResult(file(request.fileId, 1, false))
            is ArchiveRequest.CancelDownloadFile -> {
                cancelEntered.complete(Unit)
                allowCancel.await()
                com.wangzexiang.quncang.telegram.api.TelegramResult.Ok
            }
            else -> error("unexpected request $request")
        } }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        runCurrent()
        val first = launch {
            try {
                downloader.download(14).collect()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Expected explicit cancellation.
            }
        }
        runCurrent()
        val cancelling = async { downloader.cancel(14) }
        cancelEntered.await()
        val restarted = async { downloader.download(14).toList() }
        runCurrent()
        assertEquals(1, engine.requests.filterIsInstance<ArchiveRequest.DownloadFile>().size)
        assertTrue(!cancelling.isCompleted)

        allowCancel.complete(Unit)
        runCurrent()
        assertEquals(2, engine.requests.filterIsInstance<ArchiveRequest.DownloadFile>().size)
        engine.emit(ProbeFileChanged(file(14, 10, true)))
        runCurrent()
        cancelling.await()
        assertTrue(restarted.await().last() is DownloadProgress.Completed)
        first.join()
    }

    @Test
    fun `cancel in create to start window prevents download command deterministically`() = runTest {
        val engine = ArchiveTestEngine { com.wangzexiang.quncang.telegram.api.TelegramResult.Ok }
        val downloader = TdlibFileDownloader(engine, backgroundScope)
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                downloader.download(15).collect()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Expected.
            }
        }

        // Intentionally don't run the scheduler: the session exists, but its command job hasn't run.
        downloader.cancel(15)
        runCurrent()

        assertEquals(0, engine.requests.filterIsInstance<ArchiveRequest.DownloadFile>().size)
        assertEquals(1, engine.requests.filterIsInstance<ArchiveRequest.CancelDownloadFile>().size)
        assertEquals(0, downloader.slotCountForTesting())
        collector.cancelAndJoin()
    }

    @Test
    fun `bounded cache never evicts an active file update`() = runTest {
        val engine = ArchiveTestEngine { request -> when (request) {
            is ArchiveRequest.DownloadFile -> ArchiveFileResult(file(request.fileId, 1, false))
            else -> com.wangzexiang.quncang.telegram.api.TelegramResult.Ok
        } }
        val downloader = TdlibFileDownloader(engine, backgroundScope, maxCachedFiles = 2)
        runCurrent()
        val active = launch { downloader.download(21).collect() }
        runCurrent()
        engine.emit(ProbeFileChanged(file(22, 1, false)))
        engine.emit(ProbeFileChanged(file(23, 1, false)))
        runCurrent()
        assertEquals(setOf(21, 23), downloader.files.value.keys)

        active.cancelAndJoin()
        runCurrent()
        engine.emit(ProbeFileChanged(file(24, 1, false)))
        runCurrent()
        assertEquals(2, downloader.files.value.size)
        assertTrue(21 !in downloader.files.value)
    }

    private fun file(id: Int, downloaded: Long, complete: Boolean) = TelegramFileSnapshot(
        fileId = id,
        declaredSize = 10,
        expectedSize = 10,
        localPath = if (complete) "/private/file" else "",
        canBeDownloaded = true,
        isDownloadingActive = !complete,
        isDownloadingCompleted = complete,
        downloadedSize = downloaded,
    )
}
