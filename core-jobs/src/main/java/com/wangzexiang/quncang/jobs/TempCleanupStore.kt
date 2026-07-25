package com.wangzexiang.quncang.jobs

import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy

/** Validated facade used by the later app-layer cleanup worker. */
class TempCleanupStore(private val database: JobDatabase) {
    private val cleanup = database.tempCleanupDao()

    suspend fun claimTerminal(
        accountLocalId: String,
        jobId: String,
        expectedState: JobState,
        expectedCheckpointVersion: Long,
        ownerToken: String,
        now: Long,
        leaseDurationMillis: Long = JobStore.DEFAULT_LEASE_DURATION_MILLIS,
    ): Boolean {
        requireIds(accountLocalId, jobId, ownerToken)
        require(expectedState in JobTransitionPolicy.terminalStates)
        require(expectedCheckpointVersion >= 0 && leaseDurationMillis > 0)
        return cleanup.claimTerminal(
            accountLocalId, jobId, expectedState, expectedCheckpointVersion,
            ownerToken, now, safeAdd(now, leaseDurationMillis),
        ) == 1
    }

    suspend fun claimStaleNonTerminal(
        accountLocalId: String,
        jobId: String,
        expectedState: JobState,
        expectedCheckpointVersion: Long,
        orphanCutoffEpochMillis: Long,
        ownerToken: String,
        now: Long,
        leaseDurationMillis: Long = JobStore.DEFAULT_LEASE_DURATION_MILLIS,
    ): Boolean {
        requireIds(accountLocalId, jobId, ownerToken)
        require(expectedState !in JobTransitionPolicy.terminalStates)
        require(expectedCheckpointVersion >= 0 && orphanCutoffEpochMillis <= now && leaseDurationMillis > 0)
        return cleanup.claimStaleNonTerminal(
            accountLocalId, jobId, expectedState, expectedCheckpointVersion,
            orphanCutoffEpochMillis, ownerToken, now, safeAdd(now, leaseDurationMillis),
        ) == 1
    }

    suspend fun heartbeat(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
        leaseDurationMillis: Long = JobStore.DEFAULT_LEASE_DURATION_MILLIS,
    ): Boolean {
        requireIds(accountLocalId, jobId, ownerToken)
        require(leaseDurationMillis > 0)
        return cleanup.heartbeat(
            accountLocalId, jobId, ownerToken, now, safeAdd(now, leaseDurationMillis),
        ) == 1
    }

    suspend fun resetStaleDownloadEvidenceBeforeDeletion(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
    ): Int = database.withTransaction {
        requireIds(accountLocalId, jobId, ownerToken)
        val aggregate = cleanup.staleDownloadEvidenceAggregate(accountLocalId, jobId, ownerToken, now)
        val reset = cleanup.resetStaleDownloadEvidenceBeforeDeletion(accountLocalId, jobId, ownerToken, now)
        if (cleanup.subtractResetProgress(
                accountLocalId, jobId, ownerToken,
                aggregate.downloadedMilestones, aggregate.verifiedMilestones,
                aggregate.copiedMilestones, aggregate.failedMilestones,
                aggregate.copiedBytes, now,
            ) != 1
        ) throw ConcurrentJobMutationException()
        reset
    }

    suspend fun release(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
    ): Boolean {
        requireIds(accountLocalId, jobId, ownerToken)
        return cleanup.release(accountLocalId, jobId, ownerToken, now) == 1
    }

    private fun requireIds(vararg values: String) = values.forEach { require(it.isNotBlank()) }
    private fun safeAdd(left: Long, right: Long): Long =
        if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
}
