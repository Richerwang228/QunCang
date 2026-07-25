package com.wangzexiang.quncang.probe

import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.MediaVerification
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.integrity.StructuralMediaVerification
import java.nio.file.Files
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeSessionStoreTest {
    @Test
    fun fortyEightGateRecordsAndViewerStateSurviveFreshStoreInstance() {
        val directory = Files.createTempDirectory("gate-session-test").toFile()
        try {
            val records = List(48) { index -> record(index + 1L) }
            AtomicJsonProbeSessionStore(directory).save(
                ProbeSessionSnapshot(
                    records = records,
                    nextId = 49,
                    pendingOfflineRecordId = 47,
                    pendingRestartRecordId = 48,
                ),
            )

            // A new instance models process death / force-stop recovery.
            val restored = AtomicJsonProbeSessionStore(directory).load()
            assertEquals(48, restored.records.size)
            assertEquals(49L, restored.nextId)
            assertEquals(47L, restored.pendingOfflineRecordId)
            assertEquals(48L, restored.pendingRestartRecordId)
            assertEquals(ViewerOpenState.FIRST_LAUNCHED, restored.records[46].viewerOpenState)
            assertEquals(ViewerOpenState.SECOND_LAUNCHED, restored.records[47].viewerOpenState)
            assertEquals("canonical-48", restored.records.last().canonicalIdentity)
            assertEquals(2, restored.records.last().evidence!!.downloadTrace.size)
            assertTrue(FileNames(directory).session.exists())
            assertFalse(FileNames(directory).temporary.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun corruptOrPartialEnvelopeFailsClosedWithoutInventingRecords() {
        val directory = Files.createTempDirectory("gate-session-corrupt").toFile()
        try {
            FileNames(directory).session.writeText("{\"version\":1,\"payload\":\"truncated")
            assertTrue(AtomicJsonProbeSessionStore(directory).load().records.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun previousSnapshotSurvivesTempAndMoveFailureAndMovedSnapshotSurvivesDirectorySyncFailure() {
        listOf(FailureWindow.TEMP_WRITE, FailureWindow.MOVE, FailureWindow.DIRECTORY_SYNC).forEach { window ->
            val directory = Files.createTempDirectory("gate-session-fault-$window").toFile()
            try {
                AtomicJsonProbeSessionStore(directory).save(ProbeSessionSnapshot(listOf(record(1)), 2))
                val failing = AtomicJsonProbeSessionStore(directory, FaultInjectingOps(window))
                runCatching { failing.save(ProbeSessionSnapshot(listOf(record(2)), 3)) }
                    .onSuccess { error("expected injected $window failure") }
                val restored = AtomicJsonProbeSessionStore(directory).load()
                val expectedId = if (window == FailureWindow.DIRECTORY_SYNC) 2L else 1L
                assertEquals(expectedId, restored.records.single().id)
                assertEquals(expectedId + 1, restored.nextId)
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun failedAttemptPartialEvidenceSurvivesProcessRecreation() {
        val directory = Files.createTempDirectory("gate-session-partial").toFile()
        try {
            val base = record(1)
            val failed = ProbeRecord(
                base.id,
                base.sampleKind,
                base.stage,
                base.coldStateConfirmed,
                base.canonicalIdentity,
                base.outcome.copy(status = ProbeOutcomeStatus.FAILED),
                null,
                ViewerOpenState.NOT_REQUIRED,
                ProbePartialEvidence(
                    protectedContent = true,
                    declaredSize = 200,
                    downloadedSize = 100,
                    sourceVerification = base.evidence!!.sourceVerification,
                    telegramFileCount = 2,
                    isDownloadingCompleted = false,
                    downloadTrace = listOf(DownloadTracePoint(100, 200, false, false)),
                ),
            )
            AtomicJsonProbeSessionStore(directory).save(ProbeSessionSnapshot(listOf(failed), 2))
            val partial = AtomicJsonProbeSessionStore(directory).load().records.single().partialEvidence!!
            assertEquals(200L, partial.declaredSize)
            assertEquals(100L, partial.downloadedSize)
            assertEquals(2, partial.telegramFileCount)
            assertFalse(partial.isDownloadingCompleted!!)
            assertEquals(1, partial.downloadTrace.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    private enum class FailureWindow { TEMP_WRITE, MOVE, DIRECTORY_SYNC }

    private class FaultInjectingOps(private val window: FailureWindow) : ProbeSessionFileOps {
        override fun writeAndSync(file: File, bytes: ByteArray) {
            if (window == FailureWindow.TEMP_WRITE) {
                FileOutputStream(file).use { it.write(bytes, 0, bytes.size / 2) }
                error("injected temp write/fsync failure")
            }
            FileOutputStream(file).use { stream ->
                stream.write(bytes); stream.flush(); stream.fd.sync()
            }
        }

        override fun move(temp: File, target: File) {
            if (window == FailureWindow.MOVE) error("injected move failure")
            Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }

        override fun syncDirectory(directory: File) {
            if (window == FailureWindow.DIRECTORY_SYNC) error("injected directory fsync failure")
        }
    }

    private fun record(id: Long): ProbeRecord {
        val verification = MediaVerification(
            byteLength = id + 100,
            sha256 = id.toString(16).padStart(64, '0'),
            expectedSize = id + 100,
            structural = StructuralMediaVerification(
                kind = MediaStructureKind.VIDEO,
                isValid = true,
                width = 1920,
                height = 1080,
                durationMillis = 10_000,
                decodedTailFrame = true,
            ),
        )
        val kind = if (id <= 18) {
            ProbeSampleKind.entries[((id - 1) / 3).toInt()]
        } else ProbeSampleKind.CONTINUOUS_MEDIA
        val stage = if (id <= 18) ProbeStage.entries[((id - 1) % 3).toInt()]
        else ProbeStage.S2_PROTECTED_DOWNLOAD
        val outcome = ProbeOutcome(
            sampleKind = kind,
            stage = stage,
            status = ProbeOutcomeStatus.PASSED,
            hasProtectedContent = stage == ProbeStage.S2_PROTECTED_DOWNLOAD,
            requestAccepted = true,
            downloadCompleted = true,
            originalFileSelected = true,
            mediaParsed = true,
            offlineOpened = true.takeIf { stage == ProbeStage.S2_PROTECTED_DOWNLOAD },
            restartStable = true.takeIf { stage == ProbeStage.S2_PROTECTED_DOWNLOAD },
            verification = verification,
        )
        val evidence = ProbeEvidence(
            protectedContent = outcome.hasProtectedContent,
            canBeSaved = false,
            declaredSize = id + 100,
            downloadedSize = id + 100,
            mediaSummary = "video 1920x1080 10s",
            storedFile = StoredProbeFile("content://private/$id", "private-$id.mp4", "video/mp4", id + 100),
            sourceVerification = verification,
            verification = verification,
            sourceMatchesTarget = true,
            originalFileSelected = true,
            mediaParsed = true,
            telegramFileCount = 1,
            isDownloadingCompleted = true,
            downloadTrace = listOf(
                DownloadTracePoint(50, id + 100, true, false),
                DownloadTracePoint(id + 100, id + 100, false, true),
            ),
        )
        return ProbeRecord(
            id,
            kind,
            stage,
            false,
            "canonical-$id",
            outcome,
            evidence,
            when (id) {
                47L -> ViewerOpenState.FIRST_LAUNCHED
                48L -> ViewerOpenState.SECOND_LAUNCHED
                else -> ViewerOpenState.COMPLETE
            },
        )
    }

    private data class FileNames(val directory: java.io.File) {
        val session get() = java.io.File(directory, "gate-c-session.json")
        val temporary get() = java.io.File(directory, "gate-c-session.json.tmp")
    }
}
