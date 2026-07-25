package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import kotlinx.coroutines.flow.Flow

data class ScannedMessagePage(
    val messages: List<MessageItemEntity>,
    val downloads: List<DownloadItemEntity>,
    val nextFromMessageId: Long?,
    val visitedItems: Long = messages.size.toLong(),
) {
    override fun toString(): String =
        "ScannedMessagePage(messages=${messages.size}, downloads=${downloads.size}, " +
            "terminal=${nextFromMessageId == 0L}, visitedItems=$visitedItems)"
}

data class MediaStructureCheckpoint(
    val actualBytes: Long,
    val sha256: String,
    val decodedWidth: Int? = null,
    val decodedHeight: Int? = null,
    val durationMillis: Long? = null,
    val tailSampleTimeMillis: Long? = null,
    val decodedTailFrame: Boolean? = null,
) {
    init {
        require(actualBytes >= 0)
        require(sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

sealed interface DownloadCheckpointEvidence {
    data object None : DownloadCheckpointEvidence
    data class Downloaded(
        val downloadedBytes: Long,
        val actualBytes: Long,
        val tempRelativeName: String,
    ) : DownloadCheckpointEvidence

    data class Verified(val structure: MediaStructureCheckpoint) : DownloadCheckpointEvidence
    data class Copied(val encryptedTargetDocumentUri: EncryptedValue) : DownloadCheckpointEvidence
}

data class RecoveredJob(
    val jobId: String,
    val resumeFrom: JobState,
    val resetDownloadCount: Int,
)

interface MessageScanCheckpointStore {
    suspend fun getJob(jobId: String): ExportJobEntity?
    suspend fun insertScannedPage(
        jobId: String,
        page: ScannedMessagePage,
        expectedCursor: Long?,
        expectedCheckpointVersion: Long,
        ownerRunToken: String,
        now: Long,
    ): Int
}

interface JobStore : MessageScanCheckpointStore {
    suspend fun createJob(account: AccountEntity, job: ExportJobEntity, selections: List<JobSenderSelectionEntity>)
    fun observeJob(jobId: String): Flow<ExportJobEntity?>
    suspend fun transitionJob(
        jobId: String,
        toState: JobState,
        ownerRunToken: String,
        failureCode: FailureCode? = null,
        now: Long,
    )

    suspend fun claimJob(
        jobId: String,
        expectedState: JobState,
        runToken: String,
        now: Long,
        leaseDurationMillis: Long = DEFAULT_LEASE_DURATION_MILLIS,
    ): Boolean

    suspend fun heartbeat(
        jobId: String,
        ownerRunToken: String,
        now: Long,
        leaseDurationMillis: Long = DEFAULT_LEASE_DURATION_MILLIS,
    ): Boolean

    suspend fun checkpointDownload(
        jobId: String,
        chatId: Long,
        messageId: Long,
        fromState: DownloadItemState,
        toState: DownloadItemState,
        ownerRunToken: String,
        expectedAttemptGeneration: Long,
        evidence: DownloadCheckpointEvidence = DownloadCheckpointEvidence.None,
        attemptDelta: Int = 0,
        retryAtEpochMillis: Long? = null,
        failureCode: FailureCode? = null,
        itemOrdinal: Long? = null,
        now: Long,
    ): Long

    suspend fun recordInFlightProgress(
        jobId: String,
        chatId: Long,
        messageId: Long,
        downloadedBytes: Long,
        tempRelativeName: String?,
        ownerRunToken: String,
        attemptGeneration: Long,
        now: Long,
    ): Boolean

    suspend fun recoverInterruptedJobs(
        accountLocalId: String,
        currentRunToken: String,
        now: Long,
    ): List<RecoveredJob>

    companion object {
        const val DEFAULT_LEASE_DURATION_MILLIS = 30_000L
    }
}

class ConcurrentJobMutationException : IllegalStateException("The task changed concurrently")
class InvalidCheckpointEvidenceException : IllegalArgumentException("Checkpoint evidence does not match state")
