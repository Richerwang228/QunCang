package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity

@Dao
interface FailedItemRetryDao {
    @Query(
        """
        SELECT * FROM export_jobs WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND state IN ('COMPLETED','PARTIAL','FAILED','CANCELLED') LIMIT 1
        """,
    )
    suspend fun terminalParent(accountLocalId: String, jobId: String): ExportJobEntity?

    @Query(
        """
        SELECT COUNT(*) FROM message_items m JOIN download_items d
          ON d.jobId=m.jobId AND d.chatId=m.chatId AND d.messageId=m.messageId
        JOIN export_jobs j ON j.jobId=m.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND d.status IN ('FAILED','MISSING','PARTIAL')
          AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')
        """,
    )
    suspend fun failedMediaCount(accountLocalId: String, jobId: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM message_items m JOIN download_items d
          ON d.jobId=m.jobId AND d.chatId=m.chatId AND d.messageId=m.messageId
        JOIN export_jobs j ON j.jobId=m.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND d.status IN ('FAILED','MISSING','PARTIAL')
          AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')
          AND m.encryptedContentPayload IS NOT NULL
          AND m.encryptedMediaReference IS NOT NULL
        """,
    )
    suspend fun retryableSourceCount(accountLocalId: String, jobId: String): Int

    @Query(
        """
        SELECT m.* FROM message_items m JOIN download_items d
          ON d.jobId=m.jobId AND d.chatId=m.chatId AND d.messageId=m.messageId
        JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND d.status IN ('FAILED','MISSING','PARTIAL')
          AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')
          AND m.encryptedContentPayload IS NOT NULL
          AND m.encryptedMediaReference IS NOT NULL
          AND (m.sentAtEpochSeconds>:afterSentAt OR
               (m.sentAtEpochSeconds=:afterSentAt AND m.chatId>:afterChatId) OR
               (m.sentAtEpochSeconds=:afterSentAt AND m.chatId=:afterChatId
                 AND m.messageId>:afterMessageId))
        ORDER BY m.sentAtEpochSeconds, m.chatId, m.messageId LIMIT :limit
        """,
    )
    suspend fun retryableMessagesAfter(
        accountLocalId: String,
        jobId: String,
        afterSentAt: Long,
        afterChatId: Long,
        afterMessageId: Long,
        limit: Int,
    ): List<MessageItemEntity>

    @Query(
        """
        SELECT d.* FROM download_items d JOIN message_items m
          ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
        JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND d.chatId=:chatId AND d.messageId=:messageId
          AND d.status IN ('FAILED','MISSING','PARTIAL')
          AND m.messageType IN ('PHOTO','VIDEO','DOCUMENT')
          AND m.encryptedContentPayload IS NOT NULL
          AND m.encryptedMediaReference IS NOT NULL
        LIMIT 1
        """,
    )
    suspend fun retryableDownload(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
    ): DownloadItemEntity?

    @Query(
        """
        SELECT s.* FROM job_sender_selections s JOIN export_jobs j ON j.jobId=s.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND (s.senderKind>:afterKind OR
               (s.senderKind=:afterKind AND s.senderId>:afterSenderId))
        ORDER BY s.senderKind, s.senderId LIMIT :limit
        """,
    )
    suspend fun senderSelectionsAfter(
        accountLocalId: String,
        jobId: String,
        afterKind: String,
        afterSenderId: Long,
        limit: Int,
    ): List<JobSenderSelectionEntity>

    @Query(
        """
        SELECT COUNT(*) FROM export_jobs
        WHERE accountLocalId=:accountLocalId AND parentJobId=:parentJobId
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
        """,
    )
    suspend fun nonTerminalChildCount(accountLocalId: String, parentJobId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertJob(job: ExportJobEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessages(messages: List<MessageItemEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDownloads(downloads: List<DownloadItemEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSenderSelections(selections: List<JobSenderSelectionEntity>)
}
