package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.storage.OutputMode

enum class JobResultVerdict {
    IN_PROGRESS,
    COMPLETE,
    PARTIAL,
    NO_VERIFIED_RESULT,
    INCONSISTENT,
    LOCAL_DATA_UNAVAILABLE,
}

/**
 * Pure, fail-closed result reducer. A terminal state alone never proves that a usable archive was
 * published; every mandatory stable artifact key and the current download aggregate must agree.
 */
object JobResultIntegrityReducer {
    const val HTML_INDEX_ARTIFACT_KEY = "browse:html:index"
    const val JSON_ARTIFACT_KEY = "browse:json"
    const val MANIFEST_ARTIFACT_KEY = "browse:manifest"
    const val ZIP_ARTIFACT_KEY = "archive:zip64"
    const val ARCHIVE_SET_ARTIFACT_KEY = "archive:set"

    /** Shared fail-closed evidence gate for the reducer and the archive-volume UI. */
    fun hasValidIndependentVolumeSet(
        expectedArchiveVolumeCount: Int?,
        archiveVolumes: List<ArchiveVolumeEntity>,
        artifacts: List<OutputArtifactEntity>,
    ): Boolean {
        val latest = latestArtifacts(artifacts)
        val valid = validArtifacts(latest)
        if (valid[ARCHIVE_SET_ARTIFACT_KEY]?.kind != OutputArtifactKind.MANIFEST) return false
        val count = expectedArchiveVolumeCount ?: return false
        if (count < 0 || archiveVolumes.size != count) return false
        if (archiveVolumes.map { it.volumeIndex } != (1..count).toList()) return false
        return archiveVolumes.all { volume ->
            volume.expectedVolumeCount == count && volume.state == ArchiveVolumeState.VERIFIED &&
                volume.verifiedArchiveBytes != null && volume.verifiedArchiveSha256 != null &&
                valid[volume.archiveArtifactKey]?.let { artifact ->
                    artifact.kind == OutputArtifactKind.ZIP &&
                        artifact.targetBytes == volume.verifiedArchiveBytes &&
                        artifact.targetSha256 == volume.verifiedArchiveSha256
                } == true
        }
    }

    fun reduce(
        state: JobState,
        outputMode: OutputMode,
        downloads: DownloadResultAggregate,
        artifacts: List<OutputArtifactEntity>,
    ): JobResultVerdict = reduce(
        JobPurpose.ARCHIVE, state, outputMode, downloads, artifacts,
    )

    fun reduce(
        jobPurpose: JobPurpose,
        state: JobState,
        outputMode: OutputMode,
        downloads: DownloadResultAggregate,
        artifacts: List<OutputArtifactEntity>,
        expectedArchiveVolumeCount: Int? = null,
        archiveVolumes: List<ArchiveVolumeEntity> = emptyList(),
    ): JobResultVerdict {
        if (jobPurpose == JobPurpose.UNKNOWN) return JobResultVerdict.LOCAL_DATA_UNAVAILABLE
        if (state == JobState.UNKNOWN) return JobResultVerdict.LOCAL_DATA_UNAVAILABLE
        if (state !in JobTransitionPolicy.terminalStates) return JobResultVerdict.IN_PROGRESS
        if (state == JobState.FAILED || state == JobState.CANCELLED) {
            return JobResultVerdict.NO_VERIFIED_RESULT
        }
        if (!downloads.isTerminallySettled()) {
            return JobResultVerdict.INCONSISTENT
        }
        when (jobPurpose) {
            JobPurpose.ARCHIVE -> {
                if (downloads.unverifiedSuccessfulItems != 0L) return JobResultVerdict.INCONSISTENT
                if (!hasMandatoryArtifacts(
                        outputMode, artifacts, expectedArchiveVolumeCount, archiveVolumes,
                    )
                ) {
                    return JobResultVerdict.NO_VERIFIED_RESULT
                }
            }
            JobPurpose.QUICK_SAVE -> {
                // A quick-save job has no job-level SAF artifact. At least one COPIED/PACKED row
                // is therefore the minimum durable evidence that the user received a result.
                if (downloads.successfulItems == 0L) return JobResultVerdict.NO_VERIFIED_RESULT
            }
            JobPurpose.UNKNOWN -> return JobResultVerdict.LOCAL_DATA_UNAVAILABLE
        }
        return when (state) {
            JobState.COMPLETED -> if (downloads.hasIncompleteItems()) {
                JobResultVerdict.INCONSISTENT
            } else {
                JobResultVerdict.COMPLETE
            }
            JobState.PARTIAL -> JobResultVerdict.PARTIAL
            else -> JobResultVerdict.INCONSISTENT
        }
    }

    private fun hasMandatoryArtifacts(
        outputMode: OutputMode,
        artifacts: List<OutputArtifactEntity>,
        expectedArchiveVolumeCount: Int?,
        archiveVolumes: List<ArchiveVolumeEntity>,
    ): Boolean {
        // Select the absolute latest attempt first. A corrupt/failed newer attempt must invalidate
        // the stable key instead of silently resurrecting an older published generation.
        val latest = latestArtifacts(artifacts)
        val valid = validArtifacts(latest)
        val required = mapOf(
            HTML_INDEX_ARTIFACT_KEY to OutputArtifactKind.MESSAGES_HTML,
            JSON_ARTIFACT_KEY to OutputArtifactKind.MESSAGES_JSON,
            MANIFEST_ARTIFACT_KEY to OutputArtifactKind.MANIFEST,
        ) + if (outputMode == OutputMode.FOLDER_AND_ZIP) {
            if (latest.containsKey(ARCHIVE_SET_ARTIFACT_KEY)) {
                mapOf(ARCHIVE_SET_ARTIFACT_KEY to OutputArtifactKind.MANIFEST)
            } else mapOf(ZIP_ARTIFACT_KEY to OutputArtifactKind.ZIP)
        } else {
            emptyMap()
        }
        if (!required.all { (key, kind) -> valid[key]?.kind == kind }) return false
        if (outputMode != OutputMode.FOLDER_AND_ZIP || !latest.containsKey(ARCHIVE_SET_ARTIFACT_KEY)) {
            return true
        }
        return hasValidIndependentVolumeSet(expectedArchiveVolumeCount, archiveVolumes, artifacts)
    }

    private fun latestArtifacts(artifacts: List<OutputArtifactEntity>) =
        artifacts.groupBy(OutputArtifactEntity::artifactKey)
            .mapValues { (_, candidates) -> candidates.maxBy(OutputArtifactEntity::attemptGeneration) }

    private fun validArtifacts(latest: Map<String, OutputArtifactEntity>) = latest.filterValues { artifact ->
        artifact.phase == OutputArtifactPhase.PUBLISHED &&
            artifact.encryptedDocumentUri != null &&
            artifact.encryptedActualDisplayName != null &&
            OutputArtifactReconciler.reconcile(artifact).matches
    }

    private fun DownloadResultAggregate.isTerminallySettled(): Boolean =
        pendingItems == 0L && successfulItems + failedItems + missingItems + partialItems == totalItems

    private fun DownloadResultAggregate.hasIncompleteItems(): Boolean =
        failedItems != 0L || missingItems != 0L || partialItems != 0L || successfulItems != totalItems
}
