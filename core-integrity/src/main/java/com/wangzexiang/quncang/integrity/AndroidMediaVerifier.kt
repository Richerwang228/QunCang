package com.wangzexiang.quncang.integrity

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import kotlin.math.max

enum class MediaStructureKind { IMAGE, VIDEO }

enum class MediaStructureFailure {
    FILE_UNREADABLE,
    IMAGE_HEADER_INVALID,
    IMAGE_DECODE_FAILED,
    DIMENSION_MISMATCH,
    DURATION_MISMATCH,
    VIDEO_CONTAINER_INVALID,
    VIDEO_TRACK_MISSING,
    VIDEO_DURATION_INVALID,
    VIDEO_TAIL_SAMPLE_UNREADABLE,
    VIDEO_TAIL_FRAME_UNREADABLE,
}

data class MediaStructureExpectation(
    val width: Int? = null,
    val height: Int? = null,
    val durationMillis: Long? = null,
) {
    init {
        require(width == null || width > 0)
        require(height == null || height > 0)
        require(durationMillis == null || durationMillis >= 0)
    }
}

/** Safe structural evidence: it deliberately contains no file path or decoder error text. */
data class StructuralMediaVerification(
    val kind: MediaStructureKind,
    val isValid: Boolean,
    val width: Int? = null,
    val height: Int? = null,
    val durationMillis: Long? = null,
    val tailSampleTimeMillis: Long? = null,
    val decodedTailFrame: Boolean = false,
    val failure: MediaStructureFailure? = null,
)

/**
 * Android-backed media validation. Hash/length validation remains in [MediaVerifier]; this class
 * proves that the payload is an actually decodable image or a readable video through its tail.
 */
class AndroidMediaVerifier(
    private val byteVerifier: MediaVerifier = MediaVerifier(),
) {
    /**
     * Performs a bounded-memory byte pass followed by Android structural validation.
     * [expectedSize] should be Telegram's declared original-file size; leaving it null intentionally
     * makes [MediaVerification.lengthMatches] inconclusive rather than silently green.
     */
    fun verify(
        file: File,
        kind: MediaStructureKind,
        expectation: MediaStructureExpectation = MediaStructureExpectation(),
        expectedSize: Long? = null,
        cancellationProbe: () -> Unit = {},
    ): MediaVerification {
        val bytes = byteVerifier.verify(
            openStream = file::inputStream,
            expectedSize = expectedSize,
            cancellationProbe = cancellationProbe,
        )
        cancellationProbe()
        return bytes.copy(structural = verifyStructure(file, kind, expectation, cancellationProbe))
    }

    fun verifyStructure(
        file: File,
        kind: MediaStructureKind,
        expectation: MediaStructureExpectation = MediaStructureExpectation(),
        cancellationProbe: () -> Unit = {},
    ): StructuralMediaVerification {
        cancellationProbe()
        if (!file.isFile || !file.canRead() || file.length() <= 0L) {
            return failure(kind, MediaStructureFailure.FILE_UNREADABLE)
        }
        return when (kind) {
            MediaStructureKind.IMAGE -> verifyImage(file, expectation, cancellationProbe)
            MediaStructureKind.VIDEO -> verifyVideo(file, expectation, cancellationProbe)
        }
    }

    private fun verifyImage(
        file: File,
        expectation: MediaStructureExpectation,
        cancellationProbe: () -> Unit,
    ): StructuralMediaVerification {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return failure(MediaStructureKind.IMAGE, MediaStructureFailure.IMAGE_HEADER_INVALID)
        }
        if (!dimensionsMatch(bounds.outWidth, bounds.outHeight, expectation)) {
            return StructuralMediaVerification(
                kind = MediaStructureKind.IMAGE,
                isValid = false,
                width = bounds.outWidth,
                height = bounds.outHeight,
                failure = MediaStructureFailure.DIMENSION_MISMATCH,
            )
        }
        cancellationProbe()

        val decoded = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setOnPartialImageListener { false }
                val sample = sampleSize(info.size.width, info.size.height)
                if (sample > 1) decoder.setTargetSampleSize(sample)
            }
        } catch (_: ImageDecoder.DecodeException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: return failure(MediaStructureKind.IMAGE, MediaStructureFailure.IMAGE_DECODE_FAILED)
        decoded.recycle()
        return StructuralMediaVerification(
            kind = MediaStructureKind.IMAGE,
            isValid = true,
            width = bounds.outWidth,
            height = bounds.outHeight,
        )
    }

    private fun verifyVideo(
        file: File,
        expectation: MediaStructureExpectation,
        cancellationProbe: () -> Unit,
    ): StructuralMediaVerification {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return failure(MediaStructureKind.VIDEO, MediaStructureFailure.VIDEO_TRACK_MISSING)
            val format = extractor.getTrackFormat(videoTrack)
            val width = format.intOrNull(MediaFormat.KEY_WIDTH)
            val height = format.intOrNull(MediaFormat.KEY_HEIGHT)
            val durationUs = format.longOrNull(MediaFormat.KEY_DURATION)
                ?: return failure(MediaStructureKind.VIDEO, MediaStructureFailure.VIDEO_DURATION_INVALID)
            if (durationUs <= 0L) {
                return failure(MediaStructureKind.VIDEO, MediaStructureFailure.VIDEO_DURATION_INVALID)
            }
            val durationMillis = durationUs / 1_000L
            if (!dimensionsMatch(width, height, expectation)) {
                return StructuralMediaVerification(
                    kind = MediaStructureKind.VIDEO,
                    isValid = false,
                    width = width,
                    height = height,
                    durationMillis = durationMillis,
                    failure = MediaStructureFailure.DIMENSION_MISMATCH,
                )
            }
            if (!durationMatches(durationMillis, expectation.durationMillis)) {
                return StructuralMediaVerification(
                    kind = MediaStructureKind.VIDEO,
                    isValid = false,
                    width = width,
                    height = height,
                    durationMillis = durationMillis,
                    failure = MediaStructureFailure.DURATION_MISMATCH,
                )
            }

            extractor.selectTrack(videoTrack)
            val tailTargetUs = max(0L, durationUs - TAIL_WINDOW_US)
            extractor.seekTo(tailTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val capacity = max(MIN_SAMPLE_BUFFER, format.intOrNull(MediaFormat.KEY_MAX_INPUT_SIZE) ?: 0)
            val buffer = ByteBuffer.allocate(capacity.coerceAtMost(MAX_SAMPLE_BUFFER))
            var lastReadableSampleUs = -1L
            while (true) {
                cancellationProbe()
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                if (extractor.sampleTrackIndex == videoTrack && size > 0) {
                    lastReadableSampleUs = extractor.sampleTime
                }
                if (!extractor.advance()) break
            }
            if (lastReadableSampleUs < tailTargetUs) {
                return StructuralMediaVerification(
                    kind = MediaStructureKind.VIDEO,
                    isValid = false,
                    width = width,
                    height = height,
                    durationMillis = durationMillis,
                    tailSampleTimeMillis = lastReadableSampleUs.takeIf { it >= 0 }?.div(1_000L),
                    failure = MediaStructureFailure.VIDEO_TAIL_SAMPLE_UNREADABLE,
                )
            }

            cancellationProbe()
            if (!decodeNearTailFrame(file, durationUs)) {
                return StructuralMediaVerification(
                    kind = MediaStructureKind.VIDEO,
                    isValid = false,
                    width = width,
                    height = height,
                    durationMillis = durationMillis,
                    tailSampleTimeMillis = lastReadableSampleUs / 1_000L,
                    failure = MediaStructureFailure.VIDEO_TAIL_FRAME_UNREADABLE,
                )
            }
            return StructuralMediaVerification(
                kind = MediaStructureKind.VIDEO,
                isValid = true,
                width = width,
                height = height,
                durationMillis = durationMillis,
                tailSampleTimeMillis = lastReadableSampleUs / 1_000L,
                decodedTailFrame = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return failure(MediaStructureKind.VIDEO, MediaStructureFailure.VIDEO_CONTAINER_INVALID)
        } catch (_: java.io.IOException) {
            return failure(MediaStructureKind.VIDEO, MediaStructureFailure.VIDEO_CONTAINER_INVALID)
        } finally {
            extractor.release()
        }
    }

    private fun decodeNearTailFrame(file: File, durationUs: Long): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val targetUs = max(0L, durationUs - FRAME_FROM_END_US)
            val frame = retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
            frame?.recycle()
            frame != null
        } catch (_: RuntimeException) {
            false
        } finally {
            try {
                retriever.release()
            } catch (_: RuntimeException) {
                // The safe result above already captures the only evidence callers need.
            }
        }
    }

    private fun dimensionsMatch(width: Int?, height: Int?, expectation: MediaStructureExpectation): Boolean =
        (expectation.width == null || expectation.width == width) &&
            (expectation.height == null || expectation.height == height)

    private fun durationMatches(actualMillis: Long, expectedMillis: Long?): Boolean =
        expectedMillis == null || kotlin.math.abs(actualMillis - expectedMillis) <= DURATION_TOLERANCE_MS

    private fun sampleSize(width: Int, height: Int): Int {
        var result = 1
        while (width / result > MAX_DECODE_DIMENSION || height / result > MAX_DECODE_DIMENSION) result *= 2
        return result
    }

    private fun MediaFormat.intOrNull(key: String): Int? =
        if (containsKey(key)) getInteger(key) else null

    private fun MediaFormat.longOrNull(key: String): Long? =
        if (containsKey(key)) getLong(key) else null

    private fun failure(kind: MediaStructureKind, reason: MediaStructureFailure) =
        StructuralMediaVerification(kind = kind, isValid = false, failure = reason)

    private companion object {
        const val MAX_DECODE_DIMENSION = 2048
        const val TAIL_WINDOW_US = 1_000_000L
        const val FRAME_FROM_END_US = 500_000L
        const val DURATION_TOLERANCE_MS = 1_000L
        const val MIN_SAMPLE_BUFFER = 256 * 1024
        const val MAX_SAMPLE_BUFFER = 8 * 1024 * 1024
    }
}
