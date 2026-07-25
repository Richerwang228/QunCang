package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import kotlinx.coroutines.flow.Flow

data class JobResultSummary(
    val jobId: String,
    val parentJobId: String?,
    val encryptedChatTitle: EncryptedValue?,
    val state: JobState,
    val jobPurpose: JobPurpose = JobPurpose.ARCHIVE,
    val scannedItems: Long,
    val copiedItems: Long,
    val failedItems: Long,
    val expectedBytes: Long,
    val copiedBytes: Long,
    val retryableFailedItems: Long,
    val publishedArtifactCount: Long,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
)

data class DownloadResultAggregate(
    val totalItems: Long,
    val pendingItems: Long,
    val successfulItems: Long,
    val failedItems: Long,
    val missingItems: Long,
    val partialItems: Long,
    val downloadedBytes: Long,
    val actualBytes: Long,
    /** Successful downloads whose exact stable MEDIA key/current attempt lacks usable evidence. */
    val unverifiedSuccessfulItems: Long,
    val networkFailureItems: Long = 0,
    val rateLimitedFailureItems: Long = 0,
    val storageFullFailureItems: Long = 0,
    val storagePermissionFailureItems: Long = 0,
    val sourceMissingFailureItems: Long = 0,
    val downloadIncompleteFailureItems: Long = 0,
    val integrityFailureItems: Long = 0,
    val outputFailureItems: Long = 0,
    val internalFailureItems: Long = 0,
    val unknownFailureItems: Long = 0,
)

data class JobResultDetail(
    @Embedded val job: ExportJobEntity,
    val downloadTotalItems: Long,
    val retryableFailedItems: Long,
    val publishedArtifactCount: Long,
    val retryChildCount: Long,
)

@Dao
interface JobResultDao {
    @Query(
        """
        SELECT j.jobId, j.parentJobId, j.encryptedChatTitle, j.state, j.jobPurpose, j.scannedItems, j.copiedItems,
          j.failedItems, j.expectedBytes, j.copiedBytes,
          (SELECT COUNT(*) FROM download_items d JOIN message_items m
             ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
             WHERE d.jobId=j.jobId
             AND d.status IN ('FAILED','MISSING','PARTIAL')
             AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')) AS retryableFailedItems,
          (SELECT COUNT(*) FROM output_artifacts a WHERE a.jobId=j.jobId
             AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration) FROM output_artifacts latest
               WHERE latest.jobId=a.jobId AND latest.artifactKey=a.artifactKey)
             AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
             AND a.encryptedActualDisplayName IS NOT NULL
             AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
             AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
             AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
             AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*') AS publishedArtifactCount,
          j.createdAtEpochMillis, j.updatedAtEpochMillis
        FROM export_jobs j WHERE j.accountLocalId=:accountLocalId
        ORDER BY j.createdAtEpochMillis DESC, j.jobId DESC LIMIT :limit
        """,
    )
    fun observeRecent(accountLocalId: String, limit: Int): Flow<List<JobResultSummary>>

    @Query(
        """
        SELECT j.jobId, j.parentJobId, j.encryptedChatTitle, j.state, j.jobPurpose, j.scannedItems, j.copiedItems,
          j.failedItems, j.expectedBytes, j.copiedBytes,
          (SELECT COUNT(*) FROM download_items d JOIN message_items m
             ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
             WHERE d.jobId=j.jobId
             AND d.status IN ('FAILED','MISSING','PARTIAL')
             AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')) AS retryableFailedItems,
          (SELECT COUNT(*) FROM output_artifacts a WHERE a.jobId=j.jobId
             AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration) FROM output_artifacts latest
               WHERE latest.jobId=a.jobId AND latest.artifactKey=a.artifactKey)
             AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
             AND a.encryptedActualDisplayName IS NOT NULL
             AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
             AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
             AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
             AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*') AS publishedArtifactCount,
          j.createdAtEpochMillis, j.updatedAtEpochMillis
        FROM export_jobs j WHERE j.accountLocalId=:accountLocalId
        ORDER BY j.createdAtEpochMillis DESC, j.jobId DESC LIMIT :limit
        """,
    )
    fun observeHistory(accountLocalId: String, limit: Int): Flow<List<JobResultSummary>>

    @Query(
        """
        SELECT j.jobId, j.parentJobId, j.encryptedChatTitle, j.state, j.jobPurpose, j.scannedItems, j.copiedItems,
          j.failedItems, j.expectedBytes, j.copiedBytes,
          (SELECT COUNT(*) FROM download_items d JOIN message_items m
             ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
             WHERE d.jobId=j.jobId
             AND d.status IN ('FAILED','MISSING','PARTIAL')
             AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')) AS retryableFailedItems,
          (SELECT COUNT(*) FROM output_artifacts a WHERE a.jobId=j.jobId
             AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration) FROM output_artifacts latest
               WHERE latest.jobId=a.jobId AND latest.artifactKey=a.artifactKey)
             AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
             AND a.encryptedActualDisplayName IS NOT NULL
             AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
             AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
             AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
             AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*') AS publishedArtifactCount,
          j.createdAtEpochMillis, j.updatedAtEpochMillis
        FROM export_jobs j WHERE j.accountLocalId=:accountLocalId
          AND (j.createdAtEpochMillis<:beforeCreatedAtEpochMillis OR
               (j.createdAtEpochMillis=:beforeCreatedAtEpochMillis AND j.jobId<:beforeJobId))
        ORDER BY j.createdAtEpochMillis DESC, j.jobId DESC LIMIT :limit
        """,
    )
    fun observeHistoryAfter(
        accountLocalId: String,
        beforeCreatedAtEpochMillis: Long,
        beforeJobId: String,
        limit: Int,
    ): Flow<List<JobResultSummary>>

    @Query(
        """
        SELECT j.*,
          (SELECT COUNT(*) FROM download_items d WHERE d.jobId=j.jobId) AS downloadTotalItems,
          (SELECT COUNT(*) FROM download_items d JOIN message_items m
             ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
             WHERE d.jobId=j.jobId
             AND d.status IN ('FAILED','MISSING','PARTIAL')
             AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')) AS retryableFailedItems,
          (SELECT COUNT(*) FROM output_artifacts a WHERE a.jobId=j.jobId
             AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration) FROM output_artifacts latest
               WHERE latest.jobId=a.jobId AND latest.artifactKey=a.artifactKey)
             AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
             AND a.encryptedActualDisplayName IS NOT NULL
             AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
             AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
             AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
             AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*') AS publishedArtifactCount,
          (SELECT COUNT(*) FROM export_jobs c WHERE c.accountLocalId=:accountLocalId
             AND c.parentJobId=j.jobId) AS retryChildCount
        FROM export_jobs j
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId LIMIT 1
        """,
    )
    fun observeDetail(accountLocalId: String, jobId: String): Flow<JobResultDetail?>

    @Query(
        """
        SELECT COUNT(*) AS totalItems,
          COALESCE(SUM(CASE WHEN d.status IN ('PENDING','DOWNLOADING','DOWNLOADED','VERIFIED','RETRY_WAIT') THEN 1 ELSE 0 END),0) AS pendingItems,
          COALESCE(SUM(CASE WHEN d.status IN ('COPIED','PACKED') THEN 1 ELSE 0 END),0) AS successfulItems,
          COALESCE(SUM(CASE WHEN d.status='FAILED' THEN 1 ELSE 0 END),0) AS failedItems,
          COALESCE(SUM(CASE WHEN d.status='MISSING' THEN 1 ELSE 0 END),0) AS missingItems,
          COALESCE(SUM(CASE WHEN d.status='PARTIAL' THEN 1 ELSE 0 END),0) AS partialItems,
          COALESCE(SUM(d.downloadedBytes),0) AS downloadedBytes,
          COALESCE(SUM(COALESCE(d.actualBytes,0)),0) AS actualBytes
          ,COALESCE(SUM(CASE WHEN d.status IN ('COPIED','PACKED') AND NOT EXISTS (
            SELECT 1 FROM output_artifacts a
            WHERE a.jobId=d.jobId
              AND a.artifactKey=('media:' || d.chatId || ':' || d.messageId)
              AND a.attemptGeneration=d.attemptGeneration
              AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration)
                FROM output_artifacts latest WHERE latest.jobId=a.jobId
                  AND latest.artifactKey=a.artifactKey)
              AND a.kind='MEDIA' AND a.phase='PUBLISHED'
              AND a.encryptedDocumentUri IS NOT NULL
              AND a.encryptedActualDisplayName IS NOT NULL
              AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
              AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
              AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
              AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*'
          ) THEN 1 ELSE 0 END),0) AS unverifiedSuccessfulItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='NETWORK' THEN 1 ELSE 0 END),0) AS networkFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='RATE_LIMITED' THEN 1 ELSE 0 END),0) AS rateLimitedFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='STORAGE_FULL' THEN 1 ELSE 0 END),0) AS storageFullFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='STORAGE_PERMISSION' THEN 1 ELSE 0 END),0) AS storagePermissionFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='SOURCE_MISSING' THEN 1 ELSE 0 END),0) AS sourceMissingFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='DOWNLOAD_INCOMPLETE' THEN 1 ELSE 0 END),0) AS downloadIncompleteFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='INTEGRITY_FAILED' THEN 1 ELSE 0 END),0) AS integrityFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='OUTPUT_FAILED' THEN 1 ELSE 0 END),0) AS outputFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='INTERNAL' THEN 1 ELSE 0 END),0) AS internalFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND (d.failureCode IS NULL OR d.failureCode NOT IN
            ('NETWORK','RATE_LIMITED','STORAGE_FULL','STORAGE_PERMISSION','SOURCE_MISSING',
             'DOWNLOAD_INCOMPLETE','INTEGRITY_FAILED','OUTPUT_FAILED','INTERNAL')) THEN 1 ELSE 0 END),0)
            AS unknownFailureItems
        FROM download_items d JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
        """,
    )
    fun observeDownloadAggregate(accountLocalId: String, jobId: String): Flow<DownloadResultAggregate>

    /** Latest *valid published ZIP*, never merely the most recently touched artifact. */
    @Query(
        """
        SELECT a.* FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND a.kind='ZIP' AND a.phase='PUBLISHED'
          AND a.artifactKey='archive:zip64'
          AND a.encryptedDocumentUri IS NOT NULL
          AND a.encryptedActualDisplayName IS NOT NULL
          AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
          AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
          AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
          AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*'
          AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration)
            FROM output_artifacts latest WHERE latest.jobId=a.jobId
              AND latest.artifactKey=a.artifactKey)
        LIMIT 1
        """,
    )
    fun observeLatestPublishedZip(accountLocalId: String, jobId: String): Flow<OutputArtifactEntity?>

    @Query(
        """
        SELECT a.* FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
          AND a.encryptedActualDisplayName IS NOT NULL
          AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
          AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
          AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
          AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*'
          AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration)
            FROM output_artifacts latest WHERE latest.jobId=a.jobId
              AND latest.artifactKey=a.artifactKey)
        ORDER BY a.kind, a.artifactKey, a.attemptGeneration DESC
        """,
    )
    fun observeBrowseArtifacts(accountLocalId: String, jobId: String): Flow<List<OutputArtifactEntity>>

    @Query(
        """
        SELECT j.jobId, j.parentJobId, j.encryptedChatTitle, j.state, j.jobPurpose, j.scannedItems, j.copiedItems,
          j.failedItems, j.expectedBytes, j.copiedBytes,
          (SELECT COUNT(*) FROM download_items d JOIN message_items m
             ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
             WHERE d.jobId=j.jobId
             AND d.status IN ('FAILED','MISSING','PARTIAL')
             AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')) AS retryableFailedItems,
          (SELECT COUNT(*) FROM output_artifacts a WHERE a.jobId=j.jobId
             AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration) FROM output_artifacts latest
               WHERE latest.jobId=a.jobId AND latest.artifactKey=a.artifactKey)
             AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
             AND a.encryptedActualDisplayName IS NOT NULL
             AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
             AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
             AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
             AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*') AS publishedArtifactCount,
          j.createdAtEpochMillis, j.updatedAtEpochMillis
        FROM export_jobs j
        WHERE j.accountLocalId=:accountLocalId AND j.parentJobId=:parentJobId
        ORDER BY j.createdAtEpochMillis DESC, j.jobId DESC
        """,
    )
    fun observeRetryChildren(accountLocalId: String, parentJobId: String): Flow<List<JobResultSummary>>

    /** One-shot components used inside a caller-owned Room transaction before opening a result. */
    @Query(
        """
        SELECT j.*,
          (SELECT COUNT(*) FROM download_items d WHERE d.jobId=j.jobId) AS downloadTotalItems,
          (SELECT COUNT(*) FROM download_items d JOIN message_items m
             ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
             WHERE d.jobId=j.jobId AND d.status IN ('FAILED','MISSING','PARTIAL')
             AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')) AS retryableFailedItems,
          (SELECT COUNT(*) FROM output_artifacts a WHERE a.jobId=j.jobId
             AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration) FROM output_artifacts latest
               WHERE latest.jobId=a.jobId AND latest.artifactKey=a.artifactKey)
             AND a.phase='PUBLISHED' AND a.encryptedDocumentUri IS NOT NULL
             AND a.encryptedActualDisplayName IS NOT NULL
             AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
             AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
             AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
             AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*') AS publishedArtifactCount,
          (SELECT COUNT(*) FROM export_jobs c WHERE c.accountLocalId=:accountLocalId
             AND c.parentJobId=j.jobId) AS retryChildCount
        FROM export_jobs j
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId LIMIT 1
        """,
    )
    suspend fun getDetailSnapshot(accountLocalId: String, jobId: String): JobResultDetail?

    @Query(
        """
        SELECT COUNT(*) AS totalItems,
          COALESCE(SUM(CASE WHEN d.status IN ('PENDING','DOWNLOADING','DOWNLOADED','VERIFIED','RETRY_WAIT') THEN 1 ELSE 0 END),0) AS pendingItems,
          COALESCE(SUM(CASE WHEN d.status IN ('COPIED','PACKED') THEN 1 ELSE 0 END),0) AS successfulItems,
          COALESCE(SUM(CASE WHEN d.status='FAILED' THEN 1 ELSE 0 END),0) AS failedItems,
          COALESCE(SUM(CASE WHEN d.status='MISSING' THEN 1 ELSE 0 END),0) AS missingItems,
          COALESCE(SUM(CASE WHEN d.status='PARTIAL' THEN 1 ELSE 0 END),0) AS partialItems,
          COALESCE(SUM(d.downloadedBytes),0) AS downloadedBytes,
          COALESCE(SUM(COALESCE(d.actualBytes,0)),0) AS actualBytes,
          COALESCE(SUM(CASE WHEN d.status IN ('COPIED','PACKED') AND NOT EXISTS (
            SELECT 1 FROM output_artifacts a WHERE a.jobId=d.jobId
              AND a.artifactKey=('media:' || d.chatId || ':' || d.messageId)
              AND a.attemptGeneration=d.attemptGeneration
              AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration)
                FROM output_artifacts latest WHERE latest.jobId=a.jobId
                  AND latest.artifactKey=a.artifactKey)
              AND a.kind='MEDIA' AND a.phase='PUBLISHED'
              AND a.encryptedDocumentUri IS NOT NULL
              AND a.encryptedActualDisplayName IS NOT NULL
              AND a.targetBytes IS NOT NULL AND a.targetSha256 IS NOT NULL
              AND a.targetBytes=a.sourceBytes AND a.targetSha256=a.sourceSha256
              AND length(a.sourceSha256)=64 AND a.sourceSha256 NOT GLOB '*[^0-9a-f]*'
              AND length(a.targetSha256)=64 AND a.targetSha256 NOT GLOB '*[^0-9a-f]*'
          ) THEN 1 ELSE 0 END),0) AS unverifiedSuccessfulItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='NETWORK' THEN 1 ELSE 0 END),0) AS networkFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='RATE_LIMITED' THEN 1 ELSE 0 END),0) AS rateLimitedFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='STORAGE_FULL' THEN 1 ELSE 0 END),0) AS storageFullFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='STORAGE_PERMISSION' THEN 1 ELSE 0 END),0) AS storagePermissionFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='SOURCE_MISSING' THEN 1 ELSE 0 END),0) AS sourceMissingFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='DOWNLOAD_INCOMPLETE' THEN 1 ELSE 0 END),0) AS downloadIncompleteFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='INTEGRITY_FAILED' THEN 1 ELSE 0 END),0) AS integrityFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='OUTPUT_FAILED' THEN 1 ELSE 0 END),0) AS outputFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND d.failureCode='INTERNAL' THEN 1 ELSE 0 END),0) AS internalFailureItems,
          COALESCE(SUM(CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL') AND (d.failureCode IS NULL OR d.failureCode NOT IN
            ('NETWORK','RATE_LIMITED','STORAGE_FULL','STORAGE_PERMISSION','SOURCE_MISSING',
             'DOWNLOAD_INCOMPLETE','INTEGRITY_FAILED','OUTPUT_FAILED','INTERNAL')) THEN 1 ELSE 0 END),0)
            AS unknownFailureItems
        FROM download_items d JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
        """,
    )
    suspend fun getDownloadAggregateSnapshot(accountLocalId: String, jobId: String): DownloadResultAggregate
}
