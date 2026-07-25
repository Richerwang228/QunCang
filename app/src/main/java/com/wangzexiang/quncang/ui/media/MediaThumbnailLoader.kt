package com.wangzexiang.quncang.ui.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.DownloadProgress
import com.wangzexiang.quncang.telegram.api.TelegramFileService
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil
import kotlin.math.sqrt

internal class MediaThumbnailLoader(
    private val files: TelegramFileService,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val permits = Semaphore(4)
    private val cache = object : LruCache<ThumbnailCacheKey, Bitmap>(24 * 1024) {
        override fun sizeOf(key: ThumbnailCacheKey, value: Bitmap): Int = value.byteCount / 1024
    }

    suspend fun load(
        thumbnail: ArchiveMessageContent.MediaThumbnail?,
        targetWidth: Int = GRID_TARGET_PX,
        targetHeight: Int = GRID_TARGET_PX,
    ): Bitmap? {
        thumbnail ?: return null
        require(targetWidth in 1..MAX_TARGET_PX && targetHeight in 1..MAX_TARGET_PX)
        thumbnail.inlineJpeg?.let { data ->
            decodeBytes(data, targetWidth, targetHeight)?.let { return it }
        }
        val file = thumbnail.file ?: return null
        cache.get(cacheKey(file.fileId, targetWidth, targetHeight))?.let { return it }
        return permits.withPermit {
            val key = cacheKey(file.fileId, targetWidth, targetHeight)
            cache.get(key) ?: run {
                var completed: com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot? = null
                files.download(file.fileId, priority = 8).collect { progress ->
                    if (progress is DownloadProgress.Completed) completed = progress.file
                }
                completed?.localPath?.takeIf(String::isNotBlank)?.let {
                    decodeFile(File(it), targetWidth, targetHeight)
                }?.also { cache.put(key, it) }
            }
        }
    }

    private suspend fun decodeBytes(data: ByteArray, width: Int, height: Int): Bitmap? =
        withContext(decodeDispatcher) {
            decode(width, height,
                bounds = { options -> BitmapFactory.decodeByteArray(data, 0, data.size, options) },
                pixels = { options -> BitmapFactory.decodeByteArray(data, 0, data.size, options) },
            )
        }

    private suspend fun decodeFile(file: File, width: Int, height: Int): Bitmap? =
        withContext(decodeDispatcher) {
            if (!file.isFile || !file.canRead()) return@withContext null
            decode(width, height,
                bounds = { options -> BitmapFactory.decodeFile(file.absolutePath, options) },
                pixels = { options -> BitmapFactory.decodeFile(file.absolutePath, options) },
            )
        }

    private fun decode(
        targetWidth: Int,
        targetHeight: Int,
        bounds: (BitmapFactory.Options) -> Bitmap?,
        pixels: (BitmapFactory.Options) -> Bitmap?,
    ): Bitmap? {
        val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        bounds(probe)
        val sourceWidth = probe.outWidth
        val sourceHeight = probe.outHeight
        if (sourceWidth <= 0 || sourceHeight <= 0) return null
        val maximumPixels = minOf(
            MAX_DECODED_PIXELS,
            targetWidth.toLong() * targetHeight.toLong() * OVERSCAN_FACTOR,
        )
        var sample = 1
        while (ceil(sourceWidth.toDouble() / sample).toLong() *
            ceil(sourceHeight.toDouble() / sample).toLong() > maximumPixels ||
            sourceWidth / sample > targetWidth * 2 || sourceHeight / sample > targetHeight * 2
        ) {
            if (sample >= MAX_SAMPLE_SIZE) return null
            sample *= 2
        }
        val decoded = pixels(BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        val scale = minOf(
            1.0,
            targetWidth.toDouble() / decoded.width,
            targetHeight.toDouble() / decoded.height,
            sqrt(MAX_DECODED_PIXELS.toDouble() / (decoded.width.toLong() * decoded.height.toLong())),
        )
        val result = if (scale < 1.0) {
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
                true,
            ).also { if (it !== decoded) decoded.recycle() }
        } else decoded
        if (result.byteCount > MAX_DECODED_BYTES) {
            result.recycle()
            return null
        }
        return result
    }

    private fun cacheKey(fileId: Int, width: Int, height: Int) =
        ThumbnailCacheKey(fileId, width, height)

    private data class ThumbnailCacheKey(val fileId: Int, val width: Int, val height: Int)

    private companion object {
        const val GRID_TARGET_PX = 384
        const val MAX_TARGET_PX = 1_536
        const val OVERSCAN_FACTOR = 4L
        const val MAX_DECODED_PIXELS = 4_194_304L
        const val MAX_DECODED_BYTES = 16 * 1024 * 1024
        const val MAX_SAMPLE_SIZE = 1 shl 29
    }
}
