package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.OutputMode
import org.junit.Assert.assertEquals
import org.junit.Test

class JobResultIntegrityReducerTest {
    @Test fun quickSaveUsesCopiedTerminalRowsWithoutSafArtifacts() {
        assertEquals(
            JobResultVerdict.COMPLETE,
            JobResultIntegrityReducer.reduce(
                JobPurpose.QUICK_SAVE, JobState.COMPLETED, OutputMode.FOLDER_ONLY,
                downloads(successful = 2, unverifiedSuccessful = 2), emptyList(),
            ),
        )
        assertEquals(
            JobResultVerdict.PARTIAL,
            JobResultIntegrityReducer.reduce(
                JobPurpose.QUICK_SAVE, JobState.PARTIAL, OutputMode.FOLDER_ONLY,
                downloads(successful = 1, failed = 1, unverifiedSuccessful = 1), emptyList(),
            ),
        )
        assertEquals(
            JobResultVerdict.INCONSISTENT,
            JobResultIntegrityReducer.reduce(
                JobPurpose.QUICK_SAVE, JobState.COMPLETED, OutputMode.FOLDER_ONLY,
                downloads(successful = 1, pending = 1), emptyList(),
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobPurpose.QUICK_SAVE, JobState.PARTIAL, OutputMode.FOLDER_ONLY,
                downloads(failed = 2), emptyList(),
            ),
        )
    }

    @Test fun unknownPurposeFailsClosed() {
        assertEquals(
            JobResultVerdict.LOCAL_DATA_UNAVAILABLE,
            JobResultIntegrityReducer.reduce(
                JobPurpose.UNKNOWN, JobState.COMPLETED, OutputMode.FOLDER_ONLY,
                downloads(successful = 1), folderArtifacts(),
            ),
        )
    }

    @Test fun completeRequiresSettledDownloadsAndEveryMandatoryStableArtifact() {
        assertEquals(
            JobResultVerdict.COMPLETE,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_ONLY, downloads(successful = 2),
                folderArtifacts(),
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_AND_ZIP, downloads(successful = 2),
                folderArtifacts(),
            ),
        )
        assertEquals(
            JobResultVerdict.INCONSISTENT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_ONLY, downloads(successful = 1, failed = 1),
                folderArtifacts(),
            ),
        )
        assertEquals(
            JobResultVerdict.INCONSISTENT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_ONLY,
                downloads(successful = 2, unverifiedSuccessful = 1), folderArtifacts(),
            ),
        )
    }

    @Test fun partialRequiresSettledDownloadsAndVerifiedMandatoryOutputs() {
        assertEquals(
            JobResultVerdict.PARTIAL,
            JobResultIntegrityReducer.reduce(
                JobState.PARTIAL, OutputMode.FOLDER_AND_ZIP,
                downloads(successful = 1, failed = 1),
                folderArtifacts() + artifact(
                    JobResultIntegrityReducer.ZIP_ARTIFACT_KEY, OutputArtifactKind.ZIP,
                ),
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.PARTIAL, OutputMode.FOLDER_ONLY, downloads(failed = 1),
                folderArtifacts().dropLast(1),
            ),
        )
    }

    @Test fun independentVolumesUseArchiveSetInsteadOfLegacySingleZip() {
        assertEquals(
            JobResultVerdict.COMPLETE,
            JobResultIntegrityReducer.reduce(
                JobPurpose.ARCHIVE, JobState.COMPLETED, OutputMode.FOLDER_AND_ZIP,
                downloads(successful = 1),
                folderArtifacts() +
                    artifact(JobResultIntegrityReducer.ARCHIVE_SET_ARTIFACT_KEY, OutputArtifactKind.MANIFEST) +
                    artifact("archive:zip64:000001", OutputArtifactKind.ZIP),
                expectedArchiveVolumeCount = 1,
                archiveVolumes = listOf(volume(1, 1)),
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobPurpose.ARCHIVE, JobState.COMPLETED, OutputMode.FOLDER_AND_ZIP,
                downloads(successful = 1),
                folderArtifacts() +
                    artifact(JobResultIntegrityReducer.ARCHIVE_SET_ARTIFACT_KEY, OutputArtifactKind.MANIFEST) +
                    artifact("archive:zip64:000001", OutputArtifactKind.ZIP),
                expectedArchiveVolumeCount = 2,
                archiveVolumes = listOf(volume(1, 2)),
            ),
        )
        assertEquals(
            JobResultVerdict.COMPLETE,
            JobResultIntegrityReducer.reduce(
                JobPurpose.ARCHIVE, JobState.COMPLETED, OutputMode.FOLDER_AND_ZIP,
                downloads(successful = 1),
                folderArtifacts() +
                    artifact(JobResultIntegrityReducer.ARCHIVE_SET_ARTIFACT_KEY, OutputArtifactKind.MANIFEST),
                expectedArchiveVolumeCount = 0,
                archiveVolumes = emptyList(),
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobPurpose.ARCHIVE, JobState.COMPLETED, OutputMode.FOLDER_AND_ZIP,
                downloads(successful = 1),
                folderArtifacts() +
                    artifact(JobResultIntegrityReducer.ARCHIVE_SET_ARTIFACT_KEY, OutputArtifactKind.MANIFEST),
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_AND_ZIP, downloads(successful = 1),
                folderArtifacts() + artifact("archive:zip64:000001", OutputArtifactKind.ZIP),
            ),
        )
    }

    @Test fun reducerFailsClosedForWrongKeyKindOrLatestGeneration() {
        val wrongKindLatest = folderArtifacts() + artifact(
            JobResultIntegrityReducer.MANIFEST_ARTIFACT_KEY,
            OutputArtifactKind.MESSAGES_JSON,
            generation = 2,
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_ONLY, downloads(successful = 1),
                wrongKindLatest,
            ),
        )
        val invalidNewer = artifact(
            JobResultIntegrityReducer.MANIFEST_ARTIFACT_KEY,
            OutputArtifactKind.MANIFEST,
            generation = 3,
        ).copy(targetSha256 = "b".repeat(64))
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_ONLY, downloads(successful = 1),
                folderArtifacts() + invalidNewer,
            ),
        )
        val missingActualName = folderArtifacts().map {
            if (it.artifactKey == JobResultIntegrityReducer.JSON_ARTIFACT_KEY) {
                it.copy(encryptedActualDisplayName = null)
            } else it
        }
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.COMPLETED, OutputMode.FOLDER_ONLY, downloads(successful = 1),
                missingActualName,
            ),
        )
        assertEquals(
            JobResultVerdict.NO_VERIFIED_RESULT,
            JobResultIntegrityReducer.reduce(
                JobState.FAILED, OutputMode.FOLDER_ONLY, downloads(failed = 1), folderArtifacts(),
            ),
        )
        assertEquals(
            JobResultVerdict.IN_PROGRESS,
            JobResultIntegrityReducer.reduce(
                JobState.DOWNLOADING, OutputMode.FOLDER_ONLY, downloads(), emptyList(),
            ),
        )
        assertEquals(
            JobResultVerdict.LOCAL_DATA_UNAVAILABLE,
            JobResultIntegrityReducer.reduce(
                JobState.UNKNOWN, OutputMode.FOLDER_ONLY, downloads(), emptyList(),
            ),
        )
    }

    private fun folderArtifacts() = listOf(
        artifact(JobResultIntegrityReducer.HTML_INDEX_ARTIFACT_KEY, OutputArtifactKind.MESSAGES_HTML),
        artifact(JobResultIntegrityReducer.JSON_ARTIFACT_KEY, OutputArtifactKind.MESSAGES_JSON),
        artifact(JobResultIntegrityReducer.MANIFEST_ARTIFACT_KEY, OutputArtifactKind.MANIFEST),
    )

    private fun artifact(
        key: String,
        kind: OutputArtifactKind,
        generation: Long = 1,
    ): OutputArtifactEntity {
        val encrypted = EncryptedValue.fromCiphertext(byteArrayOf(1))
        return OutputArtifactEntity(
            jobId = "job",
            artifactKey = key,
            attemptGeneration = generation,
            kind = kind,
            encryptedRequestedDisplayName = encrypted,
            encryptedActualDisplayName = encrypted,
            encryptedStagingDocumentUri = encrypted,
            encryptedDocumentUri = encrypted,
            sourceBytes = 1,
            sourceSha256 = "a".repeat(64),
            targetBytes = 1,
            targetSha256 = "a".repeat(64),
            phase = OutputArtifactPhase.PUBLISHED,
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = generation,
        )
    }

    private fun volume(index: Int, count: Int): ArchiveVolumeEntity {
        val encrypted = EncryptedValue.fromCiphertext(byteArrayOf(1))
        return ArchiveVolumeEntity(
            jobId = "job",
            volumeIndex = index,
            expectedVolumeCount = count,
            archiveArtifactKey = "archive:zip64:${index.toString().padStart(6, '0')}",
            planSha256 = "b".repeat(64),
            payloadBytes = 1,
            estimatedArchiveBytes = 1,
            entryCount = 1,
            state = ArchiveVolumeState.VERIFIED,
            encryptedDocumentUri = encrypted,
            verifiedArchiveBytes = 1,
            verifiedArchiveSha256 = "a".repeat(64),
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        )
    }

    private fun downloads(
        successful: Long = 0,
        failed: Long = 0,
        missing: Long = 0,
        partial: Long = 0,
        pending: Long = 0,
        unverifiedSuccessful: Long = 0,
    ) = DownloadResultAggregate(
        totalItems = successful + failed + missing + partial + pending,
        pendingItems = pending,
        successfulItems = successful,
        failedItems = failed,
        missingItems = missing,
        partialItems = partial,
        downloadedBytes = 0,
        actualBytes = 0,
        unverifiedSuccessfulItems = unverifiedSuccessful,
    )
}
