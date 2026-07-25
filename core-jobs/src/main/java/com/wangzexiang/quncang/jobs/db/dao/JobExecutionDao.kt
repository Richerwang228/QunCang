package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.security.EncryptedValue

data class RunnableDownloadRow(
    @Embedded val item: DownloadItemEntity,
    val messageOrdinal: Long,
)

data class LiveExecutionLease(
    val jobId: String,
    val executionGeneration: Long,
    val leaseUntilEpochMillis: Long,
)

/**
 * Every query in this DAO is account scoped. Background entry points receive untrusted Intent /
 * JobScheduler identifiers, so jobId alone is deliberately never an authorization boundary.
 */
@Dao
interface JobExecutionDao {
    @Query("SELECT * FROM export_jobs WHERE accountLocalId=:accountLocalId AND jobId=:jobId")
    suspend fun get(accountLocalId: String, jobId: String): ExportJobEntity?

    @Query(
        """
        SELECT * FROM export_jobs
        WHERE accountLocalId=:accountLocalId
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
          AND (updatedAtEpochMillis > :afterUpdatedAt OR
               (updatedAtEpochMillis = :afterUpdatedAt AND jobId > :afterJobId))
        ORDER BY updatedAtEpochMillis, jobId LIMIT :limit
        """,
    )
    suspend fun nonTerminalAfter(
        accountLocalId: String,
        afterUpdatedAt: Long,
        afterJobId: String,
        limit: Int,
    ): List<ExportJobEntity>

    @Query(
        """
        SELECT d.*, m.ordinal AS messageOrdinal FROM download_items d
        JOIN message_items m ON m.jobId=d.jobId AND m.chatId=d.chatId AND m.messageId=d.messageId
        JOIN export_jobs j ON j.jobId=d.jobId
        WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
          AND j.executionGeneration=:executionGeneration
          AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now
          AND d.status IN ('PENDING','RETRY_WAIT','DOWNLOADED','VERIFIED')
          AND (d.retryAtEpochMillis IS NULL OR d.retryAtEpochMillis<=:now)
          AND (m.ordinal > :afterOrdinal OR
               (m.ordinal=:afterOrdinal AND d.messageId>:afterMessageId))
        ORDER BY m.ordinal, d.messageId LIMIT :limit
        """,
    )
    suspend fun runnableDownloadsAfter(
        accountLocalId: String,
        jobId: String,
        executionGeneration: Long,
        ownerRunToken: String,
        now: Long,
        afterOrdinal: Long,
        afterMessageId: Long,
        limit: Int,
    ): List<RunnableDownloadRow>

    @Query(
        """SELECT m.* FROM message_items m JOIN export_jobs j ON j.jobId=m.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now
             AND m.chatId=:chatId AND m.messageId=:messageId""",
    )
    suspend fun ownedMessage(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        chatId: Long, messageId: Long, now: Long,
    ): MessageItemEntity?

    @Query(
        """SELECT m.* FROM message_items m JOIN export_jobs j ON j.jobId=m.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now AND m.ordinal>:afterOrdinal
           ORDER BY m.ordinal LIMIT :limit""",
    )
    suspend fun ownedMessagesAfter(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        now: Long, afterOrdinal: Long, limit: Int,
    ): List<MessageItemEntity>

    /** Stable public-export order, independent of TDLib search/scan page direction. */
    @Query(
        """SELECT m.* FROM message_items m JOIN export_jobs j ON j.jobId=m.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now
             AND (m.sentAtEpochSeconds>:afterSentAt OR
                  (m.sentAtEpochSeconds=:afterSentAt AND m.messageId>:afterMessageId))
           ORDER BY m.sentAtEpochSeconds, m.messageId LIMIT :limit""",
    )
    suspend fun ownedMessagesInExportOrderAfter(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        now: Long, afterSentAt: Long, afterMessageId: Long, limit: Int,
    ): List<MessageItemEntity>

    @Query(
        """SELECT d.* FROM download_items d JOIN export_jobs j ON j.jobId=d.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now
             AND d.chatId=:chatId AND d.messageId=:messageId""",
    )
    suspend fun ownedDownload(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        chatId: Long, messageId: Long, now: Long,
    ): DownloadItemEntity?

    @Query(
        """SELECT s.* FROM job_sender_selections s JOIN export_jobs j ON j.jobId=s.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now
             AND s.senderId=:senderId AND s.senderKind=:senderKind LIMIT 1""",
    )
    suspend fun ownedSenderSelection(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        senderId: Long, senderKind: com.wangzexiang.quncang.jobs.model.SenderKind, now: Long,
    ): JobSenderSelectionEntity?

    @Query(
        """SELECT COUNT(*) FROM message_items m JOIN export_jobs j ON j.jobId=m.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now AND m.messageId=:messageId""",
    )
    suspend fun ownedMessageIdCount(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        messageId: Long, now: Long,
    ): Int

    @Query(
        """UPDATE download_items SET tdlibFileId=:fileId, updatedAtEpochMillis=:now
           WHERE jobId=:jobId AND chatId=:chatId AND messageId=:messageId
             AND attemptGeneration=:attemptGeneration AND status='DOWNLOADING'
             AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
               AND j.accountLocalId=:accountLocalId AND j.executionGeneration=:generation
               AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now)""",
    )
    suspend fun refreshTdlibFileId(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String,
        chatId: Long, messageId: Long, attemptGeneration: Long, fileId: Int, now: Long,
    ): Int

    @Query(
        """SELECT MIN(COALESCE(d.retryAtEpochMillis,:now)) FROM download_items d
           JOIN export_jobs j ON j.jobId=d.jobId
           WHERE j.accountLocalId=:accountLocalId AND j.jobId=:jobId
             AND j.executionGeneration=:generation AND j.ownerRunToken=:ownerRunToken
             AND j.ownerLeaseUntilEpochMillis>=:now AND d.status='RETRY_WAIT'""",
    )
    suspend fun earliestRetry(
        accountLocalId: String, jobId: String, generation: Long, ownerRunToken: String, now: Long,
    ): Long?

    @Query(
        """
        SELECT jobId, executionGeneration,
               ownerLeaseUntilEpochMillis AS leaseUntilEpochMillis
        FROM export_jobs
        WHERE accountLocalId=:accountLocalId
          AND state IN ('DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP')
          AND ownerRunToken IS NOT NULL AND ownerRunToken!=:currentRunToken
          AND ownerLeaseUntilEpochMillis>=:now
        ORDER BY ownerLeaseUntilEpochMillis, jobId LIMIT 1
        """,
    )
    suspend fun nextLiveExecutionLease(
        accountLocalId: String,
        currentRunToken: String,
        now: Long,
    ): LiveExecutionLease?

    @Query(
        """
        UPDATE export_jobs SET
          protectedObserved = protectedObserved OR :observed,
          protectedGateStatus = CASE
            WHEN protectedObserved AND NOT :observed THEN protectedGateStatus
            WHEN protectedObserved OR :observed THEN :status
            ELSE 'NOT_REQUIRED' END,
          gateEvidenceEpochMillis = CASE WHEN :approved THEN :evidenceAt ELSE gateEvidenceEpochMillis END,
          gateEvidenceVersion = gateEvidenceVersion + 1,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND ownerRunToken=:ownerRunToken AND ownerLeaseUntilEpochMillis>=:now
        """,
    )
    suspend fun checkpointGateEvidence(
        accountLocalId: String,
        jobId: String,
        ownerRunToken: String,
        observed: Boolean,
        status: ProtectedGateStatus,
        approved: Boolean,
        evidenceAt: Long?,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state='READY', resumeFromState=NULL,
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND state='PROBING'
          AND ownerRunToken=:ownerRunToken AND ownerLeaseUntilEpochMillis>=:now
          AND gateEvidenceVersion=:expectedGateVersion
          AND (protectedObserved=0 OR
              (protectedGateStatus='APPROVED'
               AND gateEvidenceEpochMillis>=:minimumGateEvidenceAt
               AND gateEvidenceEpochMillis<=:now))
        """,
    )
    suspend fun markReadyWithGate(
        accountLocalId: String,
        jobId: String,
        ownerRunToken: String,
        expectedGateVersion: Long,
        minimumGateEvidenceAt: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state='DOWNLOADING', resumeFromState=NULL,
          ownerRunToken=:ownerRunToken, ownerLeaseUntilEpochMillis=:leaseUntil,
          executionGeneration=executionGeneration+1, executionBackend=:backend,
          requestedAction='NONE', requestedActionGeneration=executionGeneration+1,
          resourcePauseReason=NULL, lastStopReason=NULL,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND state='READY'
          AND executionGeneration=:expectedExecutionGeneration
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
          AND (protectedObserved=0 OR
              (protectedGateStatus='APPROVED'
               AND gateEvidenceEpochMillis>=:minimumGateEvidenceAt
               AND gateEvidenceEpochMillis<=:now))
        """,
    )
    suspend fun claimReadyExecution(
        accountLocalId: String,
        jobId: String,
        backend: ExecutionBackend,
        ownerRunToken: String,
        now: Long,
        leaseUntil: Long,
        minimumGateEvidenceAt: Long,
        expectedExecutionGeneration: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET ownerLeaseUntilEpochMillis=:leaseUntil,
          gateEvidenceEpochMillis = CASE
            WHEN protectedObserved=1 AND protectedGateStatus='APPROVED' THEN :now
            ELSE gateEvidenceEpochMillis END,
          gateEvidenceVersion = CASE
            WHEN protectedObserved=1 AND protectedGateStatus='APPROVED' THEN gateEvidenceVersion+1
            ELSE gateEvidenceVersion END,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation AND ownerRunToken=:ownerRunToken
          AND ownerLeaseUntilEpochMillis>=:now
          AND state IN ('DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP')
          AND (protectedObserved=0 OR
              (protectedGateStatus='APPROVED'
               AND gateEvidenceEpochMillis>=:minimumGateEvidenceAt
               AND gateEvidenceEpochMillis<=:now))
        """,
    )
    suspend fun heartbeatExecution(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        ownerRunToken: String,
        now: Long,
        leaseUntil: Long,
        minimumGateEvidenceAt: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state='PAUSED_RESOURCE', resumeFromState=state,
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL,
          resourcePauseReason='GATE_EVIDENCE_EXPIRED', lastStopReason='CONSTRAINTS',
          executionBackend='NONE', checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation AND ownerRunToken=:ownerRunToken
          AND state IN ('DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP')
          AND protectedObserved=1
          AND (protectedGateStatus!='APPROVED'
               OR gateEvidenceEpochMillis IS NULL
               OR gateEvidenceEpochMillis<:minimumGateEvidenceAt
               OR gateEvidenceEpochMillis>:now)
        """,
    )
    suspend fun pauseIfGateInvalid(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        ownerRunToken: String,
        minimumGateEvidenceAt: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET requestedAction=:action, requestedActionGeneration=:generation,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
        """,
    )
    suspend fun requestAction(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        action: RequestedAction,
        now: Long,
    ): Int

    /**
     * Cancellation is a terminal database decision, not a request that needs a live worker to
     * acknowledge it. Clearing ownership makes every in-flight item/state CAS stale immediately.
     * The caller cancels the Android backend only after this transaction succeeds.
     */
    @Query(
        """
        UPDATE export_jobs SET state='CANCELLED', resumeFromState=NULL,
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL, executionBackend='NONE',
          requestedAction='CANCEL', requestedActionGeneration=:generation,
          resourcePauseReason=NULL, lastStopReason='USER_CANCELLED',
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
        """,
    )
    suspend fun cancelExecution(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET requestedAction='NONE', updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation AND requestedAction=:action
          AND requestedActionGeneration=:generation
        """,
    )
    suspend fun acknowledgeAction(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        action: RequestedAction,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state='READY', resumeFromState=NULL, requestedAction='NONE',
          resourcePauseReason=NULL, lastStopReason=NULL,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation
          AND state IN ('PAUSED_USER','PAUSED_RESOURCE','PAUSED_PERMISSION','PAUSED_AUTH','INTERRUPTED')
          AND ((state='INTERRUPTED' AND resumeFromState IN
              ('DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP'))
            OR (state!='INTERRUPTED' AND resumeFromState IN
              ('READY','DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP')))
          AND requestedAction!='CANCEL'
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
          AND (protectedObserved=0 OR
              (protectedGateStatus='APPROVED'
               AND gateEvidenceEpochMillis>=:minimumGateEvidenceAt
               AND gateEvidenceEpochMillis<=:now))
        """,
    )
    suspend fun resumeToReady(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        minimumGateEvidenceAt: Long,
        now: Long,
    ): Int

    /**
     * Refreshes only this job's previously-approved evidence. This is deliberately separate from
     * [resumeToReady]: background recovery must never manufacture fresh user evidence.
     */
    @Query(
        """
        UPDATE export_jobs SET gateEvidenceEpochMillis=:now,
          gateEvidenceVersion=gateEvidenceVersion+1,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation AND checkpointVersion=:expectedCheckpointVersion
          AND protectedObserved=1 AND protectedGateStatus='APPROVED'
          AND gateEvidenceEpochMillis IS NOT NULL AND gateEvidenceEpochMillis<=:now
          AND state IN ('READY','PAUSED_USER','PAUSED_RESOURCE','PAUSED_PERMISSION','PAUSED_AUTH','INTERRUPTED')
          AND requestedAction!='CANCEL'
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun refreshApprovedTaskGateEvidence(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        now: Long,
    ): Int

    /** Explicit retry click: refreshes only the terminal parent row, never probe/global state. */
    @Query(
        """
        UPDATE export_jobs SET gateEvidenceEpochMillis=:now,
          gateEvidenceVersion=gateEvidenceVersion+1,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation AND checkpointVersion=:expectedCheckpointVersion
          AND protectedObserved=1 AND protectedGateStatus='APPROVED'
          AND gateEvidenceEpochMillis IS NOT NULL AND gateEvidenceEpochMillis<=:now
          AND state IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun refreshTerminalApprovedTaskGateEvidenceForRetry(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        now: Long,
    ): Int

    /**
     * Replaces a revoked SAF target and resumes the same archive job in one account-scoped CAS.
     * Download/message rows and all progress counters are intentionally untouched.
     */
    @Query(
        """
        UPDATE export_jobs SET encryptedTargetTreeUri=:encryptedTargetTreeUri,
          state='READY', resumeFromState=NULL, requestedAction='NONE',
          resourcePauseReason=NULL, lastStopReason=NULL,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND jobPurpose='ARCHIVE'
          AND executionGeneration=:generation AND checkpointVersion=:expectedCheckpointVersion
          AND state IN ('READY','PAUSED_USER','PAUSED_RESOURCE','PAUSED_PERMISSION','PAUSED_AUTH','INTERRUPTED')
          AND requestedAction!='CANCEL'
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
          AND (protectedObserved=0 OR
              (protectedGateStatus='APPROVED'
               AND gateEvidenceEpochMillis>=:minimumGateEvidenceAt
               AND gateEvidenceEpochMillis<=:now))
        """,
    )
    suspend fun replaceTargetTreeUriAndResume(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        encryptedTargetTreeUri: EncryptedValue,
        minimumGateEvidenceAt: Long,
        now: Long,
    ): Int

    /** Final CAS for a target replacement after verified media rows were requeued. */
    @Query(
        """
        UPDATE export_jobs SET encryptedTargetTreeUri=:encryptedTargetTreeUri,
          copiedItems=MAX(0,copiedItems-:copiedItemsToRequeue),
          copiedBytes=MAX(0,copiedBytes-:copiedBytesToRequeue),
          state='READY', resumeFromState=NULL, requestedAction='NONE',
          resourcePauseReason=NULL, lastStopReason=NULL,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND jobPurpose='ARCHIVE'
          AND executionGeneration=:generation AND checkpointVersion=:expectedCheckpointVersion
          AND state IN ('READY','PAUSED_USER','PAUSED_RESOURCE','PAUSED_PERMISSION','PAUSED_AUTH','INTERRUPTED')
          AND requestedAction!='CANCEL'
          AND copiedItems>=:copiedItemsToRequeue AND copiedBytes>=:copiedBytesToRequeue
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
          AND (protectedObserved=0 OR
              (protectedGateStatus='APPROVED'
               AND gateEvidenceEpochMillis>=:minimumGateEvidenceAt
               AND gateEvidenceEpochMillis<=:now))
        """,
    )
    suspend fun replaceTargetTreeUriAndResumeAfterRequeue(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        encryptedTargetTreeUri: EncryptedValue,
        copiedItemsToRequeue: Long,
        copiedBytesToRequeue: Long,
        minimumGateEvidenceAt: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state=:pausedState, resumeFromState='READY',
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL, executionBackend='NONE',
          resourcePauseReason=:reason, lastStopReason='CONSTRAINTS',
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND state='READY'
          AND executionGeneration=:generation AND requestedAction!='CANCEL'
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun pauseReadyExecution(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        pausedState: JobState,
        reason: ResourcePauseReason,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state='PAUSED_USER', resumeFromState='READY',
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL, executionBackend='NONE',
          requestedAction='NONE', resourcePauseReason=NULL, lastStopReason='USER_PAUSED',
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId AND state='READY'
          AND executionGeneration=:generation AND requestedAction!='CANCEL'
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun pauseReadyForUser(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE export_jobs SET state=:state, resumeFromState=:resumeFrom,
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL, executionBackend='NONE',
          resourcePauseReason=:resourceReason, lastStopReason=:stopReason,
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND jobId=:jobId
          AND executionGeneration=:generation AND ownerRunToken=:ownerRunToken
          AND ownerLeaseUntilEpochMillis>=:now
        """,
    )
    suspend fun stopExecution(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        ownerRunToken: String,
        state: JobState,
        resumeFrom: JobState?,
        resourceReason: ResourcePauseReason?,
        stopReason: ExecutionStopReason,
        now: Long,
    ): Int

    @Query(
        """
        SELECT * FROM export_jobs WHERE accountLocalId=:accountLocalId
          AND state IN ('DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP')
          AND (tempCleanupOwnerToken IS NULL OR tempCleanupLeaseUntilEpochMillis IS NULL
               OR tempCleanupLeaseUntilEpochMillis<:now)
        ORDER BY updatedAtEpochMillis, jobId
        """,
    )
    suspend fun activeForRecovery(accountLocalId: String, now: Long): List<ExportJobEntity>

    @Query(
        """
        UPDATE export_jobs SET requestedAction='CANCEL', requestedActionGeneration=executionGeneration,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
          AND ownerRunToken IS NOT NULL AND ownerLeaseUntilEpochMillis>=:now
        """,
    )
    suspend fun requestCancelAllOwned(accountLocalId: String, now: Long): Int

    @Query(
        """
        UPDATE export_jobs SET state='CANCELLED', resumeFromState=NULL,
          ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL, executionBackend='NONE',
          requestedAction='NONE', lastStopReason='USER_CANCELLED',
          checkpointVersion=checkpointVersion+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
          AND (ownerRunToken IS NULL OR ownerLeaseUntilEpochMillis<:now)
        """,
    )
    suspend fun cancelAllUnowned(accountLocalId: String, now: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM export_jobs WHERE accountLocalId=:accountLocalId
          AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN')
        """,
    )
    suspend fun nonTerminalCount(accountLocalId: String): Int
}
