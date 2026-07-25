package com.wangzexiang.quncang.jobs

import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.db.entity.SeriesAnchorEntity
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import com.wangzexiang.quncang.storage.OutputMode

class ArchiveSeriesBusyException : IllegalStateException("This archive series already has an active batch")
class ArchiveSeriesEvidenceException : IllegalStateException("The immutable batch is not completely verified")

/** Account-scoped CAS boundary for immutable incremental batches. */
class ArchiveSeriesStore(private val database: JobDatabase) {
    private val series = database.archiveSeriesDao()

    suspend fun create(value: ArchiveSeriesEntity) = database.withTransaction {
        require(value.pendingJobId == null && value.committedHighWaterMessageId == null && value.version == 0L)
        series.insert(value)
    }

    suspend fun get(accountLocalId: String, seriesId: String): ArchiveSeriesEntity? =
        series.get(requireId(accountLocalId), requireId(seriesId))

    suspend fun anchors(accountLocalId: String, seriesId: String): List<Long> = database.withTransaction {
        val current = series.get(requireId(accountLocalId), requireId(seriesId))
            ?: return@withTransaction emptyList()
        series.anchors(current.seriesId).map(SeriesAnchorEntity::messageId)
    }

    /** Returns the post-claim version used by every later release/commit CAS. */
    suspend fun claimBatch(
        accountLocalId: String,
        seriesId: String,
        expectedVersion: Long,
        batchId: String,
        now: Long,
    ): Long = database.withTransaction {
        require(expectedVersion >= 0 && now >= 0)
        if (series.claimPending(
                requireId(accountLocalId), requireId(seriesId), expectedVersion,
                requireId(batchId), now,
            ) != 1
        ) throw ArchiveSeriesBusyException()
        Math.addExact(expectedVersion, 1L)
    }

    suspend fun releaseBatch(
        accountLocalId: String,
        seriesId: String,
        expectedClaimedVersion: Long,
        batchId: String,
        now: Long,
    ): Boolean = series.releasePending(
        requireId(accountLocalId), requireId(seriesId), expectedClaimedVersion,
        requireId(batchId), now,
    ) == 1

    /** A scan with no selected messages may advance coverage without creating an empty archive. */
    suspend fun commitNoChanges(
        accountLocalId: String,
        seriesId: String,
        expectedClaimedVersion: Long,
        batchId: String,
        candidateHighWaterMessageId: Long,
        anchors: List<Long>,
        now: Long,
    ): Boolean = database.withTransaction {
        val current = requireOwnedPending(
            accountLocalId, seriesId, expectedClaimedVersion, batchId,
        )
        require(candidateHighWaterMessageId > 0)
        requireAnchors(anchors, candidateHighWaterMessageId)
        val changed = when {
            current.committedHighWaterMessageId == candidateHighWaterMessageId ->
                series.releasePending(
                    current.accountLocalId, current.seriesId, expectedClaimedVersion, batchId, now,
                )
            current.committedHighWaterMessageId == null ||
                candidateHighWaterMessageId > current.committedHighWaterMessageId ->
                series.advanceHighWater(
                    current.accountLocalId, current.seriesId, expectedClaimedVersion, batchId,
                    candidateHighWaterMessageId, now,
                )
            else -> 0
        }
        if (changed != 1) return@withTransaction false
        replaceAnchors(current.seriesId, anchors)
        true
    }

    /**
     * Advances only after the complete job and every mandatory published artifact reconcile.
     * PARTIAL/FAILED/CANCELLED and an incomplete independent-volume set fail closed.
     */
    suspend fun commitCompleteBatch(
        accountLocalId: String,
        seriesId: String,
        expectedClaimedVersion: Long,
        jobId: String,
        candidateHighWaterMessageId: Long,
        anchors: List<Long>,
        now: Long,
    ): Boolean = database.withTransaction {
        val current = requireOwnedPending(
            accountLocalId, seriesId, expectedClaimedVersion, jobId,
        )
        require(candidateHighWaterMessageId > 0)
        requireAnchors(anchors, candidateHighWaterMessageId)
        if (current.committedHighWaterMessageId != null &&
            candidateHighWaterMessageId <= current.committedHighWaterMessageId
        ) return@withTransaction false
        val job = database.exportJobDao().getJob(jobId)
            ?: throw ArchiveSeriesEvidenceException()
        if (job.accountLocalId != current.accountLocalId || job.seriesId != current.seriesId ||
            job.jobPurpose != JobPurpose.ARCHIVE || job.state != JobState.COMPLETED ||
            job.zipPackagingPolicy != current.zipPackagingPolicy ||
            job.zipVolumeLimitBytes != current.zipVolumeLimitBytes
        ) throw ArchiveSeriesEvidenceException()

        val downloads = database.jobResultDao().getDownloadAggregateSnapshot(accountLocalId, jobId)
        if (downloads.pendingItems != 0L || downloads.failedItems != 0L ||
            downloads.missingItems != 0L || downloads.partialItems != 0L ||
            downloads.successfulItems != downloads.totalItems || downloads.unverifiedSuccessfulItems != 0L
        ) throw ArchiveSeriesEvidenceException()

        val latest = database.outputArtifactDao().latestForJob(accountLocalId, jobId)
            .associateBy { it.artifactKey }
        fun valid(key: String, kind: OutputArtifactKind): Boolean = latest[key]?.let {
            it.kind == kind && it.phase == OutputArtifactPhase.PUBLISHED &&
                it.encryptedDocumentUri != null && it.encryptedActualDisplayName != null &&
                OutputArtifactReconciler.reconcile(it).matches
        } == true
        if (!valid(HTML_INDEX_KEY, OutputArtifactKind.MESSAGES_HTML) ||
            !valid(JSON_KEY, OutputArtifactKind.MESSAGES_JSON) ||
            !valid(MANIFEST_KEY, OutputArtifactKind.MANIFEST)
        ) throw ArchiveSeriesEvidenceException()

        when {
            job.outputMode == OutputMode.FOLDER_ONLY -> Unit
            job.zipPackagingPolicy == ZipPackagingPolicy.SINGLE_ZIP ->
                if (!valid(SINGLE_ZIP_KEY, OutputArtifactKind.ZIP)) throw ArchiveSeriesEvidenceException()
            job.zipPackagingPolicy == ZipPackagingPolicy.INDEPENDENT_VOLUMES -> {
                if (!valid(ARCHIVE_SET_KEY, OutputArtifactKind.MANIFEST)) throw ArchiveSeriesEvidenceException()
                val volumes = database.archiveVolumeDao().forJob(jobId)
                val expectedCount = job.archiveVolumePlanCount ?: throw ArchiveSeriesEvidenceException()
                if (volumes.size != expectedCount || volumes.map { it.volumeIndex } != (1..expectedCount).toList() ||
                    volumes.any { it.expectedVolumeCount != expectedCount || it.state != ArchiveVolumeState.VERIFIED }
                ) throw ArchiveSeriesEvidenceException()
                volumes.forEach { volume ->
                    val artifact = latest[volume.archiveArtifactKey]
                    if (artifact == null || !valid(volume.archiveArtifactKey, OutputArtifactKind.ZIP) ||
                        artifact.targetBytes != volume.verifiedArchiveBytes ||
                        artifact.targetSha256 != volume.verifiedArchiveSha256
                    ) throw ArchiveSeriesEvidenceException()
                }
            }
            else -> throw ArchiveSeriesEvidenceException()
        }

        if (series.advanceHighWater(
                current.accountLocalId, current.seriesId, expectedClaimedVersion, jobId,
                candidateHighWaterMessageId, now,
            ) != 1
        ) return@withTransaction false
        replaceAnchors(current.seriesId, anchors)
        true
    }

    private suspend fun requireOwnedPending(
        accountLocalId: String,
        seriesId: String,
        expectedVersion: Long,
        batchId: String,
    ): ArchiveSeriesEntity {
        require(expectedVersion >= 0)
        val current = series.get(requireId(accountLocalId), requireId(seriesId))
            ?: throw ArchiveSeriesBusyException()
        if (current.version != expectedVersion || current.pendingJobId != requireId(batchId)) {
            throw ArchiveSeriesBusyException()
        }
        return current
    }

    private suspend fun replaceAnchors(seriesId: String, values: List<Long>) {
        series.deleteAnchors(seriesId)
        if (values.isNotEmpty()) series.insertAnchors(
            values.mapIndexed { position, messageId -> SeriesAnchorEntity(seriesId, position, messageId) },
        )
    }

    private fun requireAnchors(values: List<Long>, highWater: Long) {
        require(values.size <= SeriesAnchorEntity.MAX_ANCHORS)
        require(values.distinct().size == values.size)
        require(values.all { it in 1..highWater })
    }

    private fun requireId(value: String): String = value.also { require(it.isNotBlank()) }

    private companion object {
        const val HTML_INDEX_KEY = "browse:html:index"
        const val JSON_KEY = "browse:json"
        const val MANIFEST_KEY = "browse:manifest"
        const val SINGLE_ZIP_KEY = "archive:zip64"
        const val ARCHIVE_SET_KEY = "archive:set"
    }
}
