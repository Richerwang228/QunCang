package com.wangzexiang.quncang.ui.media

import android.graphics.Bitmap
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.DownloadProgress
import com.wangzexiang.quncang.telegram.api.TelegramFileService
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaThumbnailLoaderTest {
    @Test fun disposedThumbnailCancelsDownloadAndNeverRequestsOriginalFile() = runBlocking {
        val files = RecordingFiles()
        val thumbnail = ArchiveMessageContent.MediaThumbnail(null, file(7), 100, 100)
        val job = launch { MediaThumbnailLoader(files).load(thumbnail) }
        kotlinx.coroutines.yield()
        job.cancelAndJoin()

        assertEquals(listOf(7), files.requested)
        assertTrue(files.cancelled)
        assertTrue(99 !in files.requested) // 99 represents the original; it was never placed in thumbnail state.
    }

    @Test fun largeInlineThumbnailDecodesOffCallerAndIsDownsampledToMemoryBoundary() = runBlocking {
        val source = Bitmap.createBitmap(2_048, 2_048, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream().use { output ->
            assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 90, output))
            output.toByteArray()
        }
        source.recycle()
        val dispatched = AtomicBoolean(false)
        val recording = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatched.set(true)
                Dispatchers.Default.dispatch(context, block)
            }
        }

        val decoded = MediaThumbnailLoader(RecordingFiles(), recording).load(
            ArchiveMessageContent.MediaThumbnail(encoded, null, 2_048, 2_048),
            targetWidth = 384,
            targetHeight = 384,
        )

        assertTrue(dispatched.get())
        assertTrue(decoded != null)
        assertTrue(decoded!!.width <= 384 && decoded.height <= 384)
        assertTrue(decoded.byteCount <= 16 * 1024 * 1024)
        decoded.recycle()
    }

    private class RecordingFiles : TelegramFileService {
        override val files = MutableStateFlow(emptyMap<Int, TelegramFileSnapshot>())
        val requested = mutableListOf<Int>()
        var cancelled = false
        override fun download(fileId: Int, priority: Int): Flow<DownloadProgress> = flow {
            requested += fileId
            try { awaitCancellation() } finally { cancelled = true }
        }
        override suspend fun cancel(fileId: Int) = Unit
    }

    private fun file(id: Int) = TelegramFileSnapshot(id, 100, 100, "", true, false, false, 0)
}
