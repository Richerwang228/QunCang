package com.wangzexiang.quncang.export

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingManifestScaleTest {
    @Test
    fun productionWriterAndVerifierStreamOneHundredThousandRecordsBeyondLegacy32MiB() {
        val directory = createTempDirectory("manifest-scale-").toFile()
        val manifest = File(directory, MANIFEST_ENTRY_NAME)
        val json = ArtifactReceipt("messages.json", 2, sha256Hex("{}".toByteArray()))
        val count = 100_000L
        val longBody = "长".repeat(11_500_000) // >32 MiB as UTF-8 without constructing a JSON DOM.
        fun records() = sequence {
            for (id in 1L..count) {
                yield(
                    ManifestRecord(
                        chatId = "-100", chatTitle = "群聊", messageId = id.toString(),
                        sentAtEpochSeconds = 1_700_000_000L, senderId = "1", senderDisplayName = "用户",
                        senderKind = "user", text = if (id == 1L) longBody else "x", caption = null,
                        mediaType = null, originalFileName = null, mimeType = null, declaredBytes = null,
                        actualBytes = null, sha256 = null, artifactEntryName = null,
                        acquisitionEngine = AcquisitionEngine.TDLIB, status = ManifestItemStatus.EXPORTED,
                        failureReason = null,
                    ),
                )
            }
        }
        try {
            manifest.outputStream().buffered().use { output ->
                ManifestWriter().writeStreaming(
                    StreamingManifestSource(1, count, ArchiveResultStatus.COMPLETE, { sequenceOf(json) }, ::records),
                    output,
                )
            }
            assertTrue(manifest.length() > 32L * 1024 * 1024)
            var visited = 0L
            val summary = manifest.inputStream().buffered().use { input ->
                StreamingManifestReader().read(input, manifest.length(), File(directory, "scratch"), onRecord = { visited++ })
            }
            assertEquals(count, visited)
            assertEquals(StreamingManifestSummary(1, count, ArchiveResultStatus.COMPLETE), summary)
        } finally {
            directory.deleteRecursively()
        }
    }
}
