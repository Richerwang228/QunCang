package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobState
import kotlinx.coroutines.flow.Flow

@Dao
interface ExportJobDao {
    @Query("UPDATE export_jobs SET seriesId=:seriesId, zipPackagingPolicy=:policy, zipVolumeLimitBytes=:volumeLimit, updatedAtEpochMillis=:now WHERE jobId=:jobId AND seriesId IS NULL AND state='CREATED'")
    suspend fun attachArchiveSeries(
        jobId: String,
        seriesId: String,
        policy: com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy,
        volumeLimit: Long?,
        now: Long,
    ): Int

    @Query("""
        UPDATE export_jobs SET archiveVolumePlanCount=:expectedCount, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND accountLocalId=:accountLocalId
          AND ownerRunToken=:ownerRunToken AND zipPackagingPolicy='INDEPENDENT_VOLUMES'
          AND (archiveVolumePlanCount IS NULL OR archiveVolumePlanCount=:expectedCount)
    """)
    suspend fun recordArchiveVolumePlan(
        accountLocalId: String,
        jobId: String,
        ownerRunToken: String,
        expectedCount: Int,
        now: Long,
    ): Int
    @Upsert
    suspend fun upsertAccount(account: AccountEntity)

    @Query("SELECT * FROM accounts WHERE accountLocalId = :accountLocalId")
    suspend fun getAccount(accountLocalId: String): AccountEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertJob(job: ExportJobEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSenderSelections(selections: List<JobSenderSelectionEntity>)

    @Query("SELECT * FROM export_jobs WHERE jobId = :jobId")
    suspend fun getJob(jobId: String): ExportJobEntity?

    @Query("SELECT * FROM export_jobs WHERE jobId = :jobId")
    fun observeJob(jobId: String): Flow<ExportJobEntity?>

    @Query("SELECT * FROM export_jobs WHERE state IN (:states) ORDER BY updatedAtEpochMillis")
    suspend fun getJobsInStates(states: Set<JobState>): List<ExportJobEntity>

    @Query("SELECT * FROM export_jobs WHERE accountLocalId = :accountLocalId ORDER BY updatedAtEpochMillis DESC")
    suspend fun getJobsForAccount(accountLocalId: String): List<ExportJobEntity>

    @Query(
        """
        UPDATE export_jobs
        SET state = :toState,
            resumeFromState = :resumeFromState,
            ownerRunToken = :ownerRunToken,
            ownerLeaseUntilEpochMillis = :ownerLeaseUntilEpochMillis,
            lastFailureCode = :failureCode,
            checkpointVersion = checkpointVersion + 1,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND state = :fromState
          AND ownerRunToken = :expectedOwnerRunToken
          AND ownerLeaseUntilEpochMillis >= :now
        """,
    )
    suspend fun transitionState(
        jobId: String,
        fromState: JobState,
        toState: JobState,
        resumeFromState: JobState?,
        ownerRunToken: String?,
        ownerLeaseUntilEpochMillis: Long?,
        expectedOwnerRunToken: String,
        failureCode: FailureCode?,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs
        SET ownerRunToken = :ownerRunToken,
            ownerLeaseUntilEpochMillis = :leaseUntil,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND state = :expectedState
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis < :now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis < :now)
        """,
    )
    suspend fun claim(
        jobId: String,
        expectedState: JobState,
        ownerRunToken: String,
        leaseUntil: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs
        SET ownerLeaseUntilEpochMillis = :leaseUntil, updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND ownerRunToken = :ownerRunToken
          AND ownerLeaseUntilEpochMillis >= :now
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
        """,
    )
    suspend fun heartbeat(
        jobId: String,
        ownerRunToken: String,
        now: Long,
        leaseUntil: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs
        SET scanNextFromMessageId = :nextCursor,
            expectedItems = :expectedItems,
            scannedItems = :scannedItems,
            scanVisitedItems = :scanVisitedItems,
            textItems = :textItems,
            photoItems = :photoItems,
            videoItems = :videoItems,
            documentItems = :documentItems,
            otherItems = :otherItems,
            unknownSizeItems = :unknownSizeItems,
            sizeKnowledge = :sizeKnowledge,
            expectedBytes = :expectedBytes,
            checkpointVersion = checkpointVersion + 1,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND state = 'SCANNING'
          AND scanNextFromMessageId IS :expectedCursor
          AND checkpointVersion = :expectedCheckpointVersion
          AND ownerRunToken = :ownerRunToken
          AND ownerLeaseUntilEpochMillis >= :now
        """,
    )
    suspend fun checkpointScannedPage(
        jobId: String,
        nextCursor: Long?,
        expectedCursor: Long?,
        expectedCheckpointVersion: Long,
        ownerRunToken: String,
        expectedItems: Long,
        scannedItems: Long,
        scanVisitedItems: Long,
        textItems: Long,
        photoItems: Long,
        videoItems: Long,
        documentItems: Long,
        otherItems: Long,
        unknownSizeItems: Long,
        sizeKnowledge: com.wangzexiang.quncang.storage.SizeKnowledge,
        expectedBytes: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs
        SET downloadedItems = downloadedItems + :downloadedDelta,
            verifiedItems = verifiedItems + :verifiedDelta,
            copiedItems = copiedItems + :copiedDelta,
            failedItems = failedItems + :failedDelta,
            copiedBytes = copiedBytes + :copiedBytesDelta,
            checkpointVersion = checkpointVersion + 1,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND ownerRunToken = :ownerRunToken
          AND ownerLeaseUntilEpochMillis >= :now
        """,
    )
    suspend fun bumpProgress(
        jobId: String,
        downloadedDelta: Long,
        verifiedDelta: Long,
        copiedDelta: Long,
        failedDelta: Long,
        copiedBytesDelta: Long,
        ownerRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs
        SET state = 'INTERRUPTED',
            resumeFromState = :interruptedState,
            ownerRunToken = NULL,
            ownerLeaseUntilEpochMillis = NULL,
            checkpointVersion = checkpointVersion + 1,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId
          AND state = :interruptedState
          AND (ownerRunToken IS NULL OR ownerRunToken != :currentRunToken)
          AND (ownerLeaseUntilEpochMillis IS NULL OR ownerLeaseUntilEpochMillis < :now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis < :now)
        """,
    )
    suspend fun markInterrupted(
        jobId: String,
        interruptedState: JobState,
        currentRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state='INTERRUPTED', resumeFromState=:interruptedState,
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL, executionBackend='NONE',
          lastStopReason='PROCESS_STOPPED', checkpointVersion=checkpointVersion+1,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND state=:interruptedState
          AND state IN ('DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP')
          AND (ownerRunToken IS NULL OR ownerRunToken != :currentRunToken)
          AND (ownerLeaseUntilEpochMillis IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun markInterruptedScoped(
        accountLocalId: String,
        jobId: String,
        interruptedState: JobState,
        currentRunToken: String,
        now: Long,
    ): Int

    @Query("DELETE FROM export_jobs WHERE jobId = :jobId AND ownerRunToken = :ownerRunToken AND ownerLeaseUntilEpochMillis >= :now")
    suspend fun deleteJob(jobId: String, ownerRunToken: String, now: Long): Int
}
