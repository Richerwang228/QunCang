package com.wangzexiang.quncang.probe

import com.wangzexiang.quncang.integrity.GateDecision
import com.wangzexiang.quncang.integrity.GateReason
import com.wangzexiang.quncang.integrity.GateReport
import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.MediaVerification
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.integrity.StructuralMediaVerification
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeReportPrivacyTest {
    @Test
    fun reportContainsOnlyAnonymousSampleAndFileReferences() = runTest {
        val store = CapturingStore()
        val verification = MediaVerification(
            byteLength = 123,
            sha256 = "b".repeat(64),
            expectedSize = 123,
            structural = StructuralMediaVerification(MediaStructureKind.VIDEO, true),
        )
        val outcome = ProbeOutcome(
            sampleKind = ProbeSampleKind.LARGE_VIDEO,
            stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
            status = ProbeOutcomeStatus.PASSED,
            hasProtectedContent = true,
            verification = verification,
        )
        val evidence = ProbeEvidence(
            protectedContent = true,
            canBeSaved = false,
            declaredSize = 123,
            downloadedSize = 123,
            mediaSummary = "video 1920x1080 10s",
            storedFile = StoredProbeFile("content://secret", "/private/path", "video/mp4", 123),
            sourceVerification = verification,
            verification = verification,
            sourceMatchesTarget = true,
            originalFileSelected = true,
            mediaParsed = true,
            telegramFileCount = 1,
            isDownloadingCompleted = true,
            downloadTrace = listOf(
                DownloadTracePoint(64, 123, true, false),
                DownloadTracePoint(123, 123, false, true),
            ),
        )
        val record = ProbeRecord(
            id = 1,
            sampleKind = ProbeSampleKind.LARGE_VIDEO,
            stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
            coldStateConfirmed = false,
            canonicalIdentity = "must-never-be-exported",
            outcome = outcome,
            evidence = evidence,
            viewerOpenState = ViewerOpenState.COMPLETE,
        )
        val failedAttempt = ProbeRecord(
            id = 2,
            sampleKind = ProbeSampleKind.LARGE_VIDEO,
            stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
            coldStateConfirmed = false,
            canonicalIdentity = "must-never-be-exported",
            outcome = outcome.copy(
                status = ProbeOutcomeStatus.FAILED,
                failureReason = com.wangzexiang.quncang.integrity.ProbeFailureReason.TIMEOUT,
                verification = null,
            ),
            evidence = null,
            viewerOpenState = ViewerOpenState.NOT_REQUIRED,
            partialEvidence = ProbePartialEvidence(
                protectedContent = true,
                declaredSize = 456,
                downloadedSize = 123,
                mediaSummary = "video partial",
                sourceVerification = verification,
                telegramFileCount = 2,
                isDownloadingCompleted = false,
                downloadTrace = listOf(DownloadTracePoint(123, 456, false, false)),
            ),
        )
        MediaStoreProbeReportExporter(store).export(
            GateReport(
                decision = GateDecision.A_PENDING_EXTENSION,
                reason = GateReason.REQUIRED_PASSED_EXTENSION_PENDING,
                requiredSampleCount = 6,
                stableExtensionCount = 0,
                outcomes = listOf(outcome),
            ),
            listOf(failedAttempt, record),
        )

        val json = store.bytes.toString(Charsets.UTF_8.name())
        assertTrue(json.contains("\"sample_ref\":\"S001\""))
        assertTrue(json.contains("\"sample_ref\":\"S002\""))
        assertTrue(json.contains("\"attempt_index\":1"))
        assertTrue(json.contains("\"attempt_index\":2"))
        assertTrue(json.contains("\"file_ref\":\"F001\""))
        assertTrue(json.contains("\"source_structure_valid\":true"))
        assertTrue(json.contains("\"target_structure_valid\":true"))
        assertTrue(json.contains("\"source_sha256\""))
        assertTrue(json.contains("\"target_sha256\""))
        assertTrue(json.contains("\"download_trace\""))
        assertTrue(json.contains("\"telegram_declared_size\":456"))
        assertTrue(json.contains("\"telegram_file_count\":2"))
        assertTrue(json.contains("\"media_summary\":\"video partial\""))
        assertTrue(json.contains("\"download_completed\":false"))
        listOf(
            "message_link",
            "chat_id",
            "message_id",
            "file_id",
            "album_id",
            "remote_id",
            "content://",
            "local_path",
            "group_name",
            "message_text",
            "must-never-be-exported",
            "/private/path",
        ).forEach { forbidden -> assertFalse("report leaked $forbidden", json.contains(forbidden)) }

        val message = TelegramMessageReference(
            "https://t.me/c/998877/665544",
            "-100998877",
            665544,
        )
        val request = ProbeRequest(message, ProbeSampleKind.LARGE_VIDEO, ProbeStage.S2_PROTECTED_DOWNLOAD, false)
        val state = ProbeUiState(messageLink = message.originalLink, records = listOf(record))
        listOf(message.toString(), request.toString(), record.toString(), state.toString()).forEach { rendered ->
            assertFalse(rendered.contains("998877"))
            assertFalse(rendered.contains("665544"))
            assertFalse(rendered.contains("must-never-be-exported"))
            assertFalse(rendered.contains("content://secret"))
            assertFalse(rendered.contains("/private/path"))
        }
    }

    private class CapturingStore : ProbeTargetStore {
        val bytes = ByteArrayOutputStream()

        override suspend fun write(
            displayName: String,
            mimeType: String,
            block: suspend (OutputStream) -> Unit,
        ): StoredProbeFile {
            block(bytes)
            return StoredProbeFile("content://not-serialized", displayName, mimeType, bytes.size().toLong())
        }

        override suspend fun open(file: StoredProbeFile): InputStream = ByteArrayInputStream(bytes.toByteArray())
        override suspend fun delete(file: StoredProbeFile) = Unit
    }
}
