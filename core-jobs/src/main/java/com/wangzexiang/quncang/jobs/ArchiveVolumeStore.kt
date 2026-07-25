package com.wangzexiang.quncang.jobs

import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.security.EncryptedValue

class ArchiveVolumePlanConflictException :
    IllegalStateException("The persisted ZIP volume plan differs from the requested plan")

/** Durable, idempotent boundary around an immutable independent-volume plan. */
class ArchiveVolumeStore(private val database: JobDatabase) {
    private val volumes = database.archiveVolumeDao()

    suspend fun ensurePlan(accountLocalId: String, jobId: String, plan: List<ArchiveVolumeEntity>) =
        database.withTransaction {
            require(accountLocalId.isNotBlank() && jobId.isNotBlank() && plan.isNotEmpty())
            val job = database.exportJobDao().getJob(jobId)
                ?.takeIf { it.accountLocalId == accountLocalId }
                ?: throw ArchiveVolumePlanConflictException()
            requirePlan(jobId, plan)
            val persisted = volumes.forJob(jobId)
            when {
                persisted.isEmpty() -> volumes.insertAll(plan)
                !sameImmutablePlan(persisted, plan) -> throw ArchiveVolumePlanConflictException()
            }
        }

    suspend fun forJob(accountLocalId: String, jobId: String): List<ArchiveVolumeEntity> =
        database.withTransaction {
            val job = database.exportJobDao().getJob(jobId)
            if (job?.accountLocalId != accountLocalId) emptyList() else volumes.forJob(jobId)
        }

    suspend fun markWriting(
        accountLocalId: String, jobId: String, volumeIndex: Int, ownerRunToken: String, now: Long,
    ) = transition(accountLocalId, jobId, volumeIndex, ArchiveVolumeState.PLANNED, ArchiveVolumeState.WRITING, ownerRunToken, now)

    suspend fun restartFailed(
        accountLocalId: String, jobId: String, volumeIndex: Int, ownerRunToken: String, now: Long,
    ) = transition(accountLocalId, jobId, volumeIndex, ArchiveVolumeState.FAILED, ArchiveVolumeState.WRITING, ownerRunToken, now)

    suspend fun markPublished(
        accountLocalId: String, jobId: String, volumeIndex: Int, ownerRunToken: String, now: Long,
    ) = transition(accountLocalId, jobId, volumeIndex, ArchiveVolumeState.WRITING, ArchiveVolumeState.PUBLISHED, ownerRunToken, now)

    suspend fun markFailed(
        accountLocalId: String,
        jobId: String,
        volumeIndex: Int,
        from: ArchiveVolumeState,
        ownerRunToken: String,
        now: Long,
    ) = transition(accountLocalId, jobId, volumeIndex, from, ArchiveVolumeState.FAILED, ownerRunToken, now)

    suspend fun recordVerified(
        accountLocalId: String,
        jobId: String,
        volumeIndex: Int,
        encryptedDocumentUri: EncryptedValue,
        verifiedBytes: Long,
        verifiedSha256: String,
        ownerRunToken: String,
        now: Long,
    ): Boolean {
        require(verifiedBytes > 0 && verifiedSha256.matches(SHA256) && now >= 0)
        return volumes.recordVerifiedOwned(
            accountLocalId, jobId, volumeIndex, encryptedDocumentUri, verifiedBytes,
            verifiedSha256, ownerRunToken, now,
        ) == 1
    }

    private suspend fun transition(
        accountLocalId: String,
        jobId: String,
        volumeIndex: Int,
        from: ArchiveVolumeState,
        to: ArchiveVolumeState,
        ownerRunToken: String,
        now: Long,
    ): Boolean {
        require(accountLocalId.isNotBlank() && jobId.isNotBlank() && volumeIndex > 0)
        require(ownerRunToken.isNotBlank() && now >= 0)
        return volumes.transitionOwned(
            accountLocalId, jobId, volumeIndex, from, to, ownerRunToken, now,
        ) == 1
    }

    private fun requirePlan(jobId: String, plan: List<ArchiveVolumeEntity>) {
        val count = plan.size
        require(plan.map { it.volumeIndex } == (1..count).toList())
        require(plan.all {
            it.jobId == jobId && it.expectedVolumeCount == count &&
                it.state == ArchiveVolumeState.PLANNED && it.encryptedDocumentUri == null &&
                it.verifiedArchiveBytes == null && it.verifiedArchiveSha256 == null
        })
        require(plan.map { it.planSha256 }.distinct().size == 1)
        require(plan.map { it.archiveArtifactKey }.distinct().size == count)
    }

    private fun sameImmutablePlan(
        persisted: List<ArchiveVolumeEntity>,
        requested: List<ArchiveVolumeEntity>,
    ): Boolean = persisted.size == requested.size && persisted.zip(requested).all { (left, right) ->
        left.jobId == right.jobId && left.volumeIndex == right.volumeIndex &&
            left.expectedVolumeCount == right.expectedVolumeCount &&
            left.archiveArtifactKey == right.archiveArtifactKey && left.planSha256 == right.planSha256 &&
            left.payloadBytes == right.payloadBytes &&
            left.estimatedArchiveBytes == right.estimatedArchiveBytes && left.entryCount == right.entryCount
    }

    private companion object { val SHA256 = Regex("[0-9a-f]{64}") }
}
