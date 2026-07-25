package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Query

data class StaleDownloadEvidenceAggregate(
    val downloadedMilestones: Long,
    val verifiedMilestones: Long,
    val copiedMilestones: Long,
    val failedMilestones: Long,
    val copiedBytes: Long,
)

data class TempCleanupCandidate(
    val accountLocalId: String,
    val jobId: String,
    val state: com.wangzexiang.quncang.jobs.model.JobState,
    val checkpointVersion: Long,
    val updatedAtEpochMillis: Long,
)

/** Database half of private-temp cleanup. File deletion remains an app-layer responsibility. */
@Dao
interface TempCleanupDao {
    @Query(
        """SELECT accountLocalId,jobId,state,checkpointVersion,updatedAtEpochMillis
           FROM export_jobs
           WHERE updatedAtEpochMillis>:afterUpdatedAt OR
             (updatedAtEpochMillis=:afterUpdatedAt AND jobId>:afterJobId)
           ORDER BY updatedAtEpochMillis,jobId LIMIT :limit""",
    )
    suspend fun cleanupCandidatesAfter(
        afterUpdatedAt: Long,
        afterJobId: String,
        limit: Int,
    ): List<TempCleanupCandidate>

    @Query(
        """SELECT accountLocalId,jobId,state,checkpointVersion,updatedAtEpochMillis
           FROM export_jobs WHERE jobId=:jobId LIMIT 1""",
    )
    suspend fun cleanupCandidate(jobId: String): TempCleanupCandidate?

    @Query("SELECT COUNT(*) FROM export_jobs WHERE jobId=:jobId")
    suspend fun jobExists(jobId: String): Int

    @Query("SELECT COUNT(*) FROM export_jobs WHERE accountLocalId!=:accountLocalId")
    suspend fun otherAccountJobCount(accountLocalId: String): Int

    @Query(
        """
        UPDATE export_jobs SET tempCleanupOwnerToken=:ownerToken,
          tempCleanupLeaseUntilEpochMillis=:leaseUntil
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND state=:expectedState AND checkpointVersion=:expectedCheckpointVersion
          AND state IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis IS NULL
               OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun claimTerminal(
        accountLocalId: String,
        jobId: String,
        expectedState: com.wangzexiang.quncang.jobs.model.JobState,
        expectedCheckpointVersion: Long,
        ownerToken: String,
        now: Long,
        leaseUntil: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET tempCleanupOwnerToken=:ownerToken,
          tempCleanupLeaseUntilEpochMillis=:leaseUntil
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND state=:expectedState AND checkpointVersion=:expectedCheckpointVersion
          AND updatedAtEpochMillis<=:orphanCutoffEpochMillis
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis IS NULL
               OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun claimStaleNonTerminal(
        accountLocalId: String,
        jobId: String,
        expectedState: com.wangzexiang.quncang.jobs.model.JobState,
        expectedCheckpointVersion: Long,
        orphanCutoffEpochMillis: Long,
        ownerToken: String,
        now: Long,
        leaseUntil: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET tempCleanupLeaseUntilEpochMillis=:leaseUntil
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND tempCleanupOwnerToken=:ownerToken
          AND tempCleanupLeaseUntilEpochMillis>=:now
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis IS NULL
               OR ownerLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun heartbeat(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
        leaseUntil: Long,
    ): Int

    @Query(
        """
        SELECT COALESCE(SUM(CASE WHEN d.downloadedMilestone THEN 1 ELSE 0 END),0)
            AS downloadedMilestones,
          COALESCE(SUM(CASE WHEN d.verifiedMilestone THEN 1 ELSE 0 END),0)
            AS verifiedMilestones,
          COALESCE(SUM(CASE WHEN d.copiedMilestone THEN 1 ELSE 0 END),0)
            AS copiedMilestones,
          COALESCE(SUM(CASE WHEN d.failedMilestone THEN 1 ELSE 0 END),0)
            AS failedMilestones,
          COALESCE(SUM(CASE WHEN d.copiedMilestone THEN COALESCE(d.actualBytes,0) ELSE 0 END),0)
            AS copiedBytes
        FROM download_items d JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND j.tempCleanupOwnerToken=:ownerToken
          AND j.tempCleanupLeaseUntilEpochMillis>=:now
          AND j.state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
          AND d.status IN ('DOWNLOADING','DOWNLOADED','VERIFIED')
        """,
    )
    suspend fun staleDownloadEvidenceAggregate(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
    ): StaleDownloadEvidenceAggregate

    /**
     * Invalidates stale private-file evidence before the app deletes a job temp directory.
     * PUBLISHED SAF artifacts are deliberately untouched.
     */
    @Query(
        """
        UPDATE download_items SET status='PENDING', tdlibFileId=NULL,
          downloadedBytes=0, actualBytes=NULL, sha256=NULL, decodedWidth=NULL,
          decodedHeight=NULL, durationMillis=NULL, tailSampleTimeMillis=NULL,
          decodedTailFrame=NULL, tempRelativeName=NULL, encryptedTargetDocumentUri=NULL,
          retryAtEpochMillis=NULL, failureCode=NULL, downloadedMilestone=0,
          verifiedMilestone=0, copiedMilestone=0, failedMilestone=0,
          updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND status IN ('DOWNLOADING','DOWNLOADED','VERIFIED')
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId
            AND j.tempCleanupOwnerToken=:ownerToken
            AND j.tempCleanupLeaseUntilEpochMillis>=:now
            AND j.state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
            AND (j.ownerRunToken IS NULL OR j.ownerLeaseUntilEpochMillis IS NULL
                 OR j.ownerLeaseUntilEpochMillis<:now))
        """,
    )
    suspend fun resetStaleDownloadEvidenceBeforeDeletion(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET
          downloadedItems=MAX(0,downloadedItems-:downloadedMilestones),
          verifiedItems=MAX(0,verifiedItems-:verifiedMilestones),
          copiedItems=MAX(0,copiedItems-:copiedMilestones),
          failedItems=MAX(0,failedItems-:failedMilestones),
          copiedBytes=MAX(0,copiedBytes-:copiedBytes),
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND tempCleanupOwnerToken=:ownerToken
          AND tempCleanupLeaseUntilEpochMillis>=:now
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
        """,
    )
    suspend fun subtractResetProgress(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        downloadedMilestones: Long,
        verifiedMilestones: Long,
        copiedMilestones: Long,
        failedMilestones: Long,
        copiedBytes: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET tempCleanupOwnerToken=NULL,
          tempCleanupLeaseUntilEpochMillis=NULL
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND tempCleanupOwnerToken=:ownerToken
          AND tempCleanupLeaseUntilEpochMillis>=:now
        """,
    )
    suspend fun release(
        accountLocalId: String,
        jobId: String,
        ownerToken: String,
        now: Long,
    ): Int
}
