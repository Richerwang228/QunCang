package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import kotlinx.coroutines.flow.Flow

/** Read-only projection for the account-scoped "recently saved" page. */
data class RecentSavedRow(
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
    val mediaKind: String,
    val mimeType: String?,
    val targetRelativeName: String,
    val actualBytes: Long?,
    val savedAtEpochMillis: Long,
    val jobCreatedAtEpochMillis: Long,
) {
    override fun toString(): String =
        "RecentSavedRow(identity=<redacted>, mediaKind=$mediaKind, mimeType=$mimeType, " +
            "actualBytes=$actualBytes, savedAt=<redacted>)"
}

/** Opaque keyset boundary. UI strings and logs must never render its Telegram identifiers. */
data class RecentSavedCursor(
    val savedAtEpochMillis: Long,
    val jobCreatedAtEpochMillis: Long,
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
) {
    override fun toString(): String = "RecentSavedCursor(<redacted>)"

    companion object {
        fun from(row: RecentSavedRow) = RecentSavedCursor(
            row.savedAtEpochMillis,
            row.jobCreatedAtEpochMillis,
            row.jobId,
            row.chatId,
            row.messageId,
        )
    }
}

@Dao
interface DownloadItemDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringDuplicates(items: List<DownloadItemEntity>): List<Long>

    @Query(
        """
        SELECT * FROM download_items
        WHERE jobId = :jobId AND chatId = :chatId AND messageId = :messageId
        """,
    )
    suspend fun get(jobId: String, chatId: Long, messageId: Long): DownloadItemEntity?

    /**
     * Returns only the newest successful public copy for each Telegram message identity.
     * The correlated anti-join deliberately avoids SQLite window functions, which aren't
     * consistently available on every Android 10 vendor build supported by this app.
     */
    @Query(
        """
        SELECT d.jobId AS jobId,
               d.chatId AS chatId,
               d.messageId AS messageId,
               d.mediaKind AS mediaKind,
               d.mimeType AS mimeType,
               d.targetRelativeName AS targetRelativeName,
               d.actualBytes AS actualBytes,
               d.updatedAtEpochMillis AS savedAtEpochMillis,
               j.createdAtEpochMillis AS jobCreatedAtEpochMillis
        FROM download_items d
        JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId
          AND j.jobPurpose='QUICK_SAVE'
          AND d.status='COPIED'
          AND d.encryptedTargetDocumentUri IS NOT NULL
          AND NOT EXISTS (
              SELECT 1
              FROM download_items newer
              JOIN export_jobs newerJob ON newerJob.jobId=newer.jobId
              WHERE newerJob.accountLocalId=:accountLocalId
                AND newerJob.jobPurpose='QUICK_SAVE'
                AND newer.status='COPIED'
                AND newer.encryptedTargetDocumentUri IS NOT NULL
                AND newer.chatId=d.chatId
                AND newer.messageId=d.messageId
                AND (
                    newer.updatedAtEpochMillis>d.updatedAtEpochMillis OR
                    (newer.updatedAtEpochMillis=d.updatedAtEpochMillis AND
                     newerJob.createdAtEpochMillis>j.createdAtEpochMillis) OR
                    (newer.updatedAtEpochMillis=d.updatedAtEpochMillis AND
                     newerJob.createdAtEpochMillis=j.createdAtEpochMillis AND
                     newer.jobId>d.jobId)
                )
          )
          AND (
              :beforeSavedAtEpochMillis IS NULL OR
              d.updatedAtEpochMillis<:beforeSavedAtEpochMillis OR
              (d.updatedAtEpochMillis=:beforeSavedAtEpochMillis AND
               j.createdAtEpochMillis<:beforeJobCreatedAtEpochMillis) OR
              (d.updatedAtEpochMillis=:beforeSavedAtEpochMillis AND
               j.createdAtEpochMillis=:beforeJobCreatedAtEpochMillis AND
               d.jobId<:beforeJobId) OR
              (d.updatedAtEpochMillis=:beforeSavedAtEpochMillis AND
               j.createdAtEpochMillis=:beforeJobCreatedAtEpochMillis AND
               d.jobId=:beforeJobId AND d.chatId<:beforeChatId) OR
              (d.updatedAtEpochMillis=:beforeSavedAtEpochMillis AND
               j.createdAtEpochMillis=:beforeJobCreatedAtEpochMillis AND
               d.jobId=:beforeJobId AND d.chatId=:beforeChatId AND d.messageId<:beforeMessageId)
          )
        ORDER BY d.updatedAtEpochMillis DESC, j.createdAtEpochMillis DESC,
                 d.jobId DESC, d.chatId DESC, d.messageId DESC
        LIMIT :limit
        """,
    )
    suspend fun recentSavedPage(
        accountLocalId: String,
        beforeSavedAtEpochMillis: Long?,
        beforeJobCreatedAtEpochMillis: Long?,
        beforeJobId: String?,
        beforeChatId: Long?,
        beforeMessageId: Long?,
        limit: Int,
    ): List<RecentSavedRow>

    suspend fun recentSaved(
        accountLocalId: String,
        before: RecentSavedCursor?,
        limit: Int,
    ): List<RecentSavedRow> {
        require(accountLocalId.isNotBlank())
        require(limit in 1..100)
        return recentSavedPage(
            accountLocalId,
            before?.savedAtEpochMillis,
            before?.jobCreatedAtEpochMillis,
            before?.jobId,
            before?.chatId,
            before?.messageId,
            limit,
        )
    }

    @Query("SELECT * FROM download_items WHERE jobId = :jobId ORDER BY messageId")
    fun observeForJob(jobId: String): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE jobId = :jobId ORDER BY messageId")
    suspend fun getForJob(jobId: String): List<DownloadItemEntity>

    @Query(
        """
        UPDATE download_items
        SET status = :toState,
            attemptCount = attemptCount + :attemptDelta,
            attemptGeneration = attemptGeneration + CASE WHEN :incrementGeneration THEN 1 ELSE 0 END,
            downloadedBytes = CASE WHEN :incrementGeneration THEN 0 ELSE downloadedBytes END,
            actualBytes = CASE WHEN :incrementGeneration THEN NULL ELSE actualBytes END,
            sha256 = CASE WHEN :incrementGeneration THEN NULL ELSE sha256 END,
            decodedWidth = CASE WHEN :incrementGeneration THEN NULL ELSE decodedWidth END,
            decodedHeight = CASE WHEN :incrementGeneration THEN NULL ELSE decodedHeight END,
            durationMillis = CASE WHEN :incrementGeneration THEN NULL ELSE durationMillis END,
            tailSampleTimeMillis = CASE WHEN :incrementGeneration THEN NULL ELSE tailSampleTimeMillis END,
            decodedTailFrame = CASE WHEN :incrementGeneration THEN NULL ELSE decodedTailFrame END,
            tempRelativeName = CASE WHEN :incrementGeneration THEN NULL ELSE tempRelativeName END,
            encryptedTargetDocumentUri = CASE WHEN :incrementGeneration THEN NULL ELSE encryptedTargetDocumentUri END,
            downloadedMilestone = downloadedMilestone OR :setDownloadedMilestone,
            verifiedMilestone = verifiedMilestone OR :setVerifiedMilestone,
            copiedMilestone = copiedMilestone OR :setCopiedMilestone,
            failedMilestone = failedMilestone OR :setFailedMilestone,
            retryAtEpochMillis = :retryAtEpochMillis,
            failureCode = :failureCode,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND chatId = :chatId AND messageId = :messageId
          AND status = :fromState
          AND attemptGeneration = :expectedAttemptGeneration
          AND EXISTS (
              SELECT 1 FROM export_jobs job
              WHERE job.jobId = :jobId AND job.ownerRunToken = :ownerRunToken
                AND job.ownerLeaseUntilEpochMillis >= :now
          )
        """,
    )
    suspend fun transition(
        jobId: String,
        chatId: Long,
        messageId: Long,
        fromState: DownloadItemState,
        toState: DownloadItemState,
        attemptDelta: Int,
        expectedAttemptGeneration: Long,
        incrementGeneration: Boolean,
        setDownloadedMilestone: Boolean,
        setVerifiedMilestone: Boolean,
        setCopiedMilestone: Boolean,
        setFailedMilestone: Boolean,
        ownerRunToken: String,
        retryAtEpochMillis: Long?,
        failureCode: FailureCode?,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE download_items
        SET downloadedBytes = MAX(downloadedBytes, :downloadedBytes),
            tempRelativeName = :tempRelativeName,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND chatId = :chatId AND messageId = :messageId
          AND status = 'DOWNLOADING'
          AND attemptGeneration = :attemptGeneration
          AND EXISTS (SELECT 1 FROM export_jobs job WHERE job.jobId = :jobId
              AND job.ownerRunToken = :ownerRunToken AND job.ownerLeaseUntilEpochMillis >= :now)
        """,
    )
    suspend fun updateInFlightProgress(
        jobId: String,
        chatId: Long,
        messageId: Long,
        downloadedBytes: Long,
        tempRelativeName: String?,
        attemptGeneration: Long,
        ownerRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE download_items
        SET downloadedBytes = MAX(downloadedBytes, :downloadedBytes),
            actualBytes = :actualBytes,
            tempRelativeName = :tempRelativeName,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND chatId = :chatId AND messageId = :messageId
          AND status = 'DOWNLOADED'
          AND attemptGeneration = :attemptGeneration
          AND EXISTS (SELECT 1 FROM export_jobs job WHERE job.jobId = :jobId
              AND job.ownerRunToken = :ownerRunToken AND job.ownerLeaseUntilEpochMillis >= :now)
        """,
    )
    suspend fun setDownloadedEvidence(
        jobId: String,
        chatId: Long,
        messageId: Long,
        downloadedBytes: Long,
        actualBytes: Long,
        tempRelativeName: String,
        attemptGeneration: Long,
        ownerRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE download_items
        SET actualBytes = :actualBytes,
            sha256 = :sha256,
            decodedWidth = :decodedWidth,
            decodedHeight = :decodedHeight,
            durationMillis = :durationMillis,
            tailSampleTimeMillis = :tailSampleTimeMillis,
            decodedTailFrame = :decodedTailFrame,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND chatId = :chatId AND messageId = :messageId
          AND status = 'VERIFIED'
          AND attemptGeneration = :attemptGeneration
          AND EXISTS (SELECT 1 FROM export_jobs job WHERE job.jobId = :jobId
              AND job.ownerRunToken = :ownerRunToken AND job.ownerLeaseUntilEpochMillis >= :now)
        """,
    )
    suspend fun setVerifiedEvidence(
        jobId: String,
        chatId: Long,
        messageId: Long,
        actualBytes: Long,
        sha256: String,
        decodedWidth: Int?,
        decodedHeight: Int?,
        durationMillis: Long?,
        tailSampleTimeMillis: Long?,
        decodedTailFrame: Boolean?,
        attemptGeneration: Long,
        ownerRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE download_items
        SET encryptedTargetDocumentUri = :encryptedTargetDocumentUri,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND chatId = :chatId AND messageId = :messageId
          AND status = 'COPIED'
          AND attemptGeneration = :attemptGeneration
          AND EXISTS (SELECT 1 FROM export_jobs job WHERE job.jobId = :jobId
              AND job.ownerRunToken = :ownerRunToken AND job.ownerLeaseUntilEpochMillis >= :now)
        """,
    )
    suspend fun setCopiedEvidence(
        jobId: String,
        chatId: Long,
        messageId: Long,
        encryptedTargetDocumentUri: com.wangzexiang.quncang.jobs.security.EncryptedValue,
        attemptGeneration: Long,
        ownerRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE download_items
        SET status = 'PENDING',
            downloadedBytes = 0,
            actualBytes = NULL,
            sha256 = NULL,
            decodedWidth = NULL,
            decodedHeight = NULL,
            durationMillis = NULL,
            tailSampleTimeMillis = NULL,
            decodedTailFrame = NULL,
            tempRelativeName = NULL,
            encryptedTargetDocumentUri = NULL,
            retryAtEpochMillis = NULL,
            failureCode = NULL,
            tdlibFileId = NULL,
            updatedAtEpochMillis = :now
        WHERE jobId = :jobId AND status = 'DOWNLOADING'
        """,
    )
    suspend fun resetDownloadingAfterInterruption(jobId: String, now: Long): Int

    @Query(
        """
        UPDATE download_items SET status='PENDING', downloadedBytes=0, actualBytes=NULL,
          sha256=NULL, decodedWidth=NULL, decodedHeight=NULL, durationMillis=NULL,
          tailSampleTimeMillis=NULL, decodedTailFrame=NULL, tempRelativeName=NULL,
          encryptedTargetDocumentUri=NULL, retryAtEpochMillis=NULL, failureCode=NULL,
          tdlibFileId=NULL, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND status='DOWNLOADING'
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId AND j.accountLocalId=:accountLocalId)
        """,
    )
    suspend fun resetDownloadingAfterInterruptionScoped(accountLocalId: String, jobId: String, now: Long): Int

    /**
     * A verified private source may be republished to a replacement SAF tree. Bumping the
     * attempt generation prevents an old PUBLISHED journal row from being mistaken for output in
     * the new tree. The caller subtracts copied counters and replaces the job target in the same
     * Room transaction.
     */
    @Query(
        """
        UPDATE download_items SET status='VERIFIED', attemptGeneration=attemptGeneration+1,
          encryptedTargetDocumentUri=NULL, copiedMilestone=0, retryAtEpochMillis=NULL,
          failureCode=NULL, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND chatId=:chatId AND messageId=:messageId
          AND status=:expectedState AND attemptGeneration=:expectedAttemptGeneration
          AND tempRelativeName IS NOT NULL AND actualBytes IS NOT NULL AND sha256 IS NOT NULL
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId
            AND j.executionGeneration=:executionGeneration
            AND j.checkpointVersion=:expectedCheckpointVersion
            AND j.jobPurpose='ARCHIVE'
            AND j.state IN ('READY','PAUSED_USER','PAUSED_RESOURCE','PAUSED_PERMISSION','PAUSED_AUTH','INTERRUPTED')
            AND j.requestedAction!='CANCEL'
            AND (j.ownerRunToken IS NULL OR j.ownerLeaseUntilEpochMillis<:now)
            AND (j.tempCleanupOwnerToken IS NULL OR j.tempCleanupLeaseUntilEpochMillis IS NULL
                 OR j.tempCleanupLeaseUntilEpochMillis<:now))
        """,
    )
    suspend fun requeueVerifiedForTargetReplacement(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
        expectedState: DownloadItemState,
        expectedAttemptGeneration: Long,
        executionGeneration: Long,
        expectedCheckpointVersion: Long,
        now: Long,
    ): Int

    @Query("SELECT COUNT(*) FROM download_items WHERE jobId = :jobId")
    suspend fun count(jobId: String): Long
}
