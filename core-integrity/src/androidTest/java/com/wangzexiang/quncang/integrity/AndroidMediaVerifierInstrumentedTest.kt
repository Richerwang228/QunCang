package com.wangzexiang.quncang.integrity

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidMediaVerifierInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val verifier = AndroidMediaVerifier()

    @Test
    fun image_requires_header_full_decode_and_exact_dimensions() {
        val result = verifier.verifyStructure(
            assetFile("valid.png"),
            MediaStructureKind.IMAGE,
            MediaStructureExpectation(width = 64, height = 48),
        )

        assertTrue(result.isValid)
        assertEquals(64, result.width)
        assertEquals(48, result.height)
        assertEquals(null, result.failure)
    }

    @Test
    fun image_rejects_dimension_mismatch() {
        val result = verifier.verifyStructure(
            assetFile("valid.png"),
            MediaStructureKind.IMAGE,
            MediaStructureExpectation(width = 640, height = 480),
        )

        assertFalse(result.isValid)
        assertEquals(MediaStructureFailure.DIMENSION_MISMATCH, result.failure)
    }

    @Test
    fun image_rejects_payload_with_valid_header_but_truncated_pixels() {
        val result = verifier.verifyStructure(assetFile("truncated.png"), MediaStructureKind.IMAGE)

        assertFalse(result.isValid)
        assertTrue(
            result.failure == MediaStructureFailure.IMAGE_HEADER_INVALID ||
                result.failure == MediaStructureFailure.IMAGE_DECODE_FAILED,
        )
    }

    @Test
    fun video_requires_track_duration_readable_tail_sample_and_near_tail_frame() {
        val result = verifier.verifyStructure(
            assetFile("valid.mp4"),
            MediaStructureKind.VIDEO,
            MediaStructureExpectation(width = 96, height = 64, durationMillis = 3_000),
        )

        assertTrue(result.isValid)
        assertEquals(96, result.width)
        assertEquals(64, result.height)
        assertTrue(result.durationMillis in 2_900L..3_100L)
        assertTrue(result.tailSampleTimeMillis!! >= 2_000L)
        assertTrue(result.decodedTailFrame)
    }

    @Test
    fun video_rejects_container_truncated_before_declared_tail() {
        val result = verifier.verifyStructure(assetFile("truncated.mp4"), MediaStructureKind.VIDEO)

        assertFalse(result.isValid)
        assertNotNull(result.failure)
        assertTrue(
            result.failure == MediaStructureFailure.VIDEO_CONTAINER_INVALID ||
                result.failure == MediaStructureFailure.VIDEO_TAIL_SAMPLE_UNREADABLE ||
                result.failure == MediaStructureFailure.VIDEO_TAIL_FRAME_UNREADABLE,
        )
    }

    @Test
    fun result_text_never_contains_the_input_path() {
        val file = assetFile("valid.png")
        val text = verifier.verifyStructure(file, MediaStructureKind.IMAGE).toString()

        assertFalse(text.contains(file.absolutePath))
        assertFalse(text.contains(file.name))
    }

    @Test
    fun combined_verification_includes_streamed_hash_length_and_structure() {
        val file = assetFile("valid.png")

        val result = verifier.verify(
            file = file,
            kind = MediaStructureKind.IMAGE,
            expectation = MediaStructureExpectation(width = 64, height = 48),
            expectedSize = file.length(),
        )

        assertTrue(result.lengthMatches == true)
        assertTrue(result.structural?.isValid == true)
        assertTrue(result.isCompleteMedia)
        assertEquals(64, result.structural?.width)
    }

    private fun assetFile(name: String): File {
        val destination = File(context.cacheDir, "integrity-$name")
        context.assets.open(name).use { source ->
            destination.outputStream().use(source::copyTo)
        }
        return destination
    }
}
