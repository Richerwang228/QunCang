package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState

data class DownloadRecoveryKey(val chatId: Long, val messageId: Long)

data class JobRecoveryPlan(
    val shouldRecover: Boolean,
    val interruptedFrom: JobState? = null,
    val resetDownloads: List<DownloadRecoveryKey> = emptyList(),
)

object JobRecoveryPlanner {
    /**
     * Only states entered after READY publication belong to the OS-driven export runtime.
     * SCANNING/PROBING are setup-owned and must be reopened by the setup flow instead of being
     * promoted to READY with a potentially incomplete message index.
     */
    val autoRecoverableExecutionStates: Set<JobState> = setOf(
        JobState.DOWNLOADING,
        JobState.VERIFYING,
        JobState.WRITING_OUTPUT,
        JobState.ZIPPING,
        JobState.VERIFYING_ZIP,
    )

    fun plan(
        job: ExportJobEntity,
        downloads: List<DownloadItemEntity>,
        currentRunToken: String,
        now: Long,
    ): JobRecoveryPlan {
        val leaseExpired = job.ownerLeaseUntilEpochMillis == null || job.ownerLeaseUntilEpochMillis < now
        if (job.state !in autoRecoverableExecutionStates ||
            job.ownerRunToken == currentRunToken || !leaseExpired
        ) {
            return JobRecoveryPlan(shouldRecover = false)
        }
        return JobRecoveryPlan(
            shouldRecover = true,
            interruptedFrom = job.state,
            resetDownloads = downloads
                .asSequence()
                .filter { it.status == DownloadItemState.DOWNLOADING }
                .map { DownloadRecoveryKey(it.chatId, it.messageId) }
                .toList(),
        )
    }
}
