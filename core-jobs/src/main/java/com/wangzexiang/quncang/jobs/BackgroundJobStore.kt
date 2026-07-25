package com.wangzexiang.quncang.jobs

import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.dao.RunnableDownloadRow
import com.wangzexiang.quncang.jobs.db.dao.LiveExecutionLease
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import kotlinx.coroutines.delay

data class OwnedExecution(
    val accountLocalId: String,
    val jobId: String,
    val generation: Long,
    val ownerRunToken: String,
) {
    init { require(accountLocalId.isNotBlank() && jobId.isNotBlank() && ownerRunToken.isNotBlank()) }
    override fun toString(): String = "OwnedExecution(ids=<redacted>, generation=$generation)"
}

data class JobPageCursor(val updatedAtEpochMillis: Long = Long.MIN_VALUE, val jobId: String = "")
data class DownloadPageCursor(val ordinal: Long = Long.MIN_VALUE, val messageId: Long = Long.MIN_VALUE)
data class ExportMessagePageCursor(
    val sentAtEpochSeconds: Long = Long.MIN_VALUE,
    val messageId: Long = Long.MIN_VALUE,
)

/** Account-bound facade for all OS-driven execution and recovery operations. */
class BackgroundJobStore(
    private val database: JobDatabase,
    private val gateEvidenceMaxAgeMillis: Long = DEFAULT_GATE_EVIDENCE_MAX_AGE_MILLIS,
) {
    init { require(gateEvidenceMaxAgeMillis > 0) }
    private val execution = database.jobExecutionDao()
    private val jobs = database.exportJobDao()
    private val downloads = database.downloadItemDao()

    suspend fun get(accountLocalId: String, jobId: String): ExportJobEntity? =
        execution.get(requireId(accountLocalId), requireId(jobId))

    suspend fun checkpointGateEvidence(
        accountLocalId: String,
        jobId: String,
        ownerRunToken: String,
        protectedObserved: Boolean,
        approved: Boolean,
        evidenceAtEpochMillis: Long?,
        now: Long,
    ) {
        require(!approved || protectedObserved)
        require(
            !approved || evidenceAtEpochMillis != null &&
                evidenceAtEpochMillis in minimumGateEvidenceAt(now)..now,
        )
        val status = when {
            approved -> ProtectedGateStatus.APPROVED
            protectedObserved -> ProtectedGateStatus.REVOKED
            else -> ProtectedGateStatus.NOT_REQUIRED
        }
        if (execution.checkpointGateEvidence(
                requireId(accountLocalId), requireId(jobId), requireId(ownerRunToken),
                protectedObserved, status, approved, evidenceAtEpochMillis, now,
            ) != 1
        ) throw ConcurrentJobMutationException()
    }

    /** READY publication and gate verification are one SQL CAS; no worker can see an unapproved READY job. */
    suspend fun markReady(
        accountLocalId: String,
        jobId: String,
        ownerRunToken: String,
        expectedGateEvidenceVersion: Long,
        now: Long,
    ) {
        if (execution.markReadyWithGate(
                requireId(accountLocalId), requireId(jobId), requireId(ownerRunToken),
                expectedGateEvidenceVersion, minimumGateEvidenceAt(now), now,
            ) != 1
        ) throw ConcurrentJobMutationException()
    }

    suspend fun claimReady(
        accountLocalId: String,
        jobId: String,
        backend: ExecutionBackend,
        ownerRunToken: String,
        now: Long,
        expectedExecutionGeneration: Long,
        leaseDurationMillis: Long = JobStore.DEFAULT_LEASE_DURATION_MILLIS,
    ): OwnedExecution? {
        require(backend == ExecutionBackend.USER_INITIATED_JOB ||
            backend == ExecutionBackend.DATA_SYNC_FOREGROUND_SERVICE)
        require(leaseDurationMillis > 0)
        val account = requireId(accountLocalId)
        val id = requireId(jobId)
        val token = requireId(ownerRunToken)
        val changed = execution.claimReadyExecution(
            account, id, backend, token, now, safeAdd(now, leaseDurationMillis), minimumGateEvidenceAt(now),
            expectedExecutionGeneration,
        )
        if (changed != 1) return null
        val job = execution.get(account, id) ?: throw ConcurrentJobMutationException()
        if (job.ownerRunToken != token || job.executionBackend != backend) throw ConcurrentJobMutationException()
        return OwnedExecution(account, id, job.executionGeneration, token)
    }

    suspend fun heartbeat(
        owned: OwnedExecution,
        now: Long,
        leaseDurationMillis: Long = JobStore.DEFAULT_LEASE_DURATION_MILLIS,
    ): Boolean {
        require(leaseDurationMillis > 0)
        if (execution.heartbeatExecution(
                owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
                now, safeAdd(now, leaseDurationMillis), minimumGateEvidenceAt(now),
            ) == 1
        ) return true
        // If the only failed invariant was protected-content evidence, atomically downshift.
        execution.pauseIfGateInvalid(
            owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
            minimumGateEvidenceAt(now), now,
        )
        return false
    }

    suspend fun requestAction(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        action: RequestedAction,
        now: Long,
    ): Boolean {
        require(action == RequestedAction.PAUSE || action == RequestedAction.RESUME || action == RequestedAction.CANCEL)
        if (action == RequestedAction.CANCEL) return cancel(accountLocalId, jobId, generation, now)
        return execution.requestAction(requireId(accountLocalId), requireId(jobId), generation, action, now) == 1
    }

    suspend fun cancel(accountLocalId: String, jobId: String, generation: Long, now: Long): Boolean =
        execution.cancelExecution(requireId(accountLocalId), requireId(jobId), generation, now) == 1

    suspend fun acknowledgeAction(owned: OwnedExecution, action: RequestedAction, now: Long): Boolean =
        execution.acknowledgeAction(
            owned.accountLocalId, owned.jobId, owned.generation, action, now,
        ) == 1

    suspend fun resumeToReady(accountLocalId: String, jobId: String, generation: Long, now: Long): Boolean =
        execution.resumeToReady(
            requireId(accountLocalId), requireId(jobId), generation, minimumGateEvidenceAt(now), now,
        ) == 1

    /** User-facing recovery only: renews evidence on this exact, already-approved job. */
    suspend fun refreshApprovedTaskGateEvidence(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        now: Long,
    ): Boolean = execution.refreshApprovedTaskGateEvidence(
        requireId(accountLocalId), requireId(jobId), generation, expectedCheckpointVersion, now,
    ) == 1

    suspend fun refreshTerminalApprovedTaskGateEvidenceForRetry(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        now: Long,
    ): Boolean = execution.refreshTerminalApprovedTaskGateEvidenceForRetry(
        requireId(accountLocalId), requireId(jobId), generation, expectedCheckpointVersion, now,
    ) == 1

    fun minimumFreshGateEvidenceAt(now: Long): Long = minimumGateEvidenceAt(now)

    suspend fun replaceTargetTreeUriAndResume(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        expectedCheckpointVersion: Long,
        encryptedTargetTreeUri: com.wangzexiang.quncang.jobs.security.EncryptedValue,
        now: Long,
    ): Boolean {
        require(encryptedTargetTreeUri.isNotEmpty())
        return execution.replaceTargetTreeUriAndResume(
            requireId(accountLocalId), requireId(jobId), generation, expectedCheckpointVersion,
            encryptedTargetTreeUri, minimumGateEvidenceAt(now), now,
        ) == 1
    }

    suspend fun pauseReady(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        state: JobState,
        reason: ResourcePauseReason,
        now: Long,
    ): Boolean {
        require(state == JobState.PAUSED_AUTH || state == JobState.PAUSED_PERMISSION || state == JobState.PAUSED_RESOURCE)
        return execution.pauseReadyExecution(
            requireId(accountLocalId), requireId(jobId), generation, state, reason, now,
        ) == 1
    }

    /** Atomically pauses an unowned READY job; no transient request marker is involved. */
    suspend fun pauseReadyForUser(
        accountLocalId: String,
        jobId: String,
        generation: Long,
        now: Long,
    ): Boolean = execution.pauseReadyForUser(
        requireId(accountLocalId), requireId(jobId), generation, now,
    ) == 1

    suspend fun runnableDownloads(
        owned: OwnedExecution,
        cursor: DownloadPageCursor,
        now: Long,
        limit: Int = 32,
    ): List<RunnableDownloadRow> {
        require(limit in 1..100)
        return execution.runnableDownloadsAfter(
            owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken, now,
            cursor.ordinal, cursor.messageId, limit,
        )
    }

    suspend fun ownedMessage(
        owned: OwnedExecution, chatId: Long, messageId: Long, now: Long,
    ): MessageItemEntity? = execution.ownedMessage(
        owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
        chatId, messageId, now,
    )

    suspend fun ownedMessagesAfter(
        owned: OwnedExecution, afterOrdinal: Long, now: Long, limit: Int = 128,
    ): List<MessageItemEntity> {
        require(limit in 1..500)
        return execution.ownedMessagesAfter(
            owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
            now, afterOrdinal, limit,
        )
    }

    suspend fun ownedMessagesInExportOrder(
        owned: OwnedExecution,
        cursor: ExportMessagePageCursor,
        now: Long,
        limit: Int = 128,
    ): List<MessageItemEntity> {
        require(limit in 1..500)
        return execution.ownedMessagesInExportOrderAfter(
            owned.accountLocalId,
            owned.jobId,
            owned.generation,
            owned.ownerRunToken,
            now,
            cursor.sentAtEpochSeconds,
            cursor.messageId,
            limit,
        )
    }

    suspend fun ownedDownload(
        owned: OwnedExecution, chatId: Long, messageId: Long, now: Long,
    ): DownloadItemEntity? = execution.ownedDownload(
        owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
        chatId, messageId, now,
    )

    suspend fun ownedSenderSelection(
        owned: OwnedExecution, senderId: Long, senderKind: SenderKind, now: Long,
    ): JobSenderSelectionEntity? = execution.ownedSenderSelection(
        owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
        senderId, senderKind, now,
    )

    suspend fun containsOwnedMessageId(owned: OwnedExecution, messageId: Long, now: Long): Boolean =
        execution.ownedMessageIdCount(
            owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
            messageId, now,
        ) == 1

    suspend fun refreshTdlibFileId(
        owned: OwnedExecution,
        chatId: Long,
        messageId: Long,
        attemptGeneration: Long,
        fileId: Int,
        now: Long,
    ): Boolean {
        require(fileId > 0)
        return execution.refreshTdlibFileId(
            owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
            chatId, messageId, attemptGeneration, fileId, now,
        ) == 1
    }

    /**
     * Returns every RETRY_WAIT deadline, including one that became due after a keyset cursor
     * passed it. Callers must restart their keyset walk when the returned deadline is due.
     */
    suspend fun earliestRetry(owned: OwnedExecution, now: Long): Long? =
        execution.earliestRetry(
            owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken, now,
        )

    suspend fun nextLiveExecutionLease(
        accountLocalId: String,
        currentRunToken: String,
        now: Long,
    ): LiveExecutionLease? = execution.nextLiveExecutionLease(
        requireId(accountLocalId), requireId(currentRunToken), now,
    )

    suspend fun stop(
        owned: OwnedExecution,
        state: JobState,
        resumeFrom: JobState?,
        resourceReason: ResourcePauseReason?,
        stopReason: ExecutionStopReason,
        now: Long,
    ): Boolean = execution.stopExecution(
        owned.accountLocalId, owned.jobId, owned.generation, owned.ownerRunToken,
        state, resumeFrom, resourceReason, stopReason, now,
    ) == 1

    suspend fun pageNonTerminal(
        accountLocalId: String,
        cursor: JobPageCursor,
        limit: Int = 50,
    ): List<ExportJobEntity> {
        require(limit in 1..200)
        return execution.nonTerminalAfter(requireId(accountLocalId), cursor.updatedAtEpochMillis, cursor.jobId, limit)
    }

    suspend fun recoverInterruptedJobs(
        accountLocalId: String,
        currentRunToken: String,
        now: Long,
    ): List<RecoveredJob> {
        val account = requireId(accountLocalId)
        val token = requireId(currentRunToken)
        return execution.activeForRecovery(account, now).mapNotNull { candidate ->
            database.withTransaction {
                val current = execution.get(account, candidate.jobId) ?: return@withTransaction null
                val plan = JobRecoveryPlanner.plan(current, downloads.getForJob(current.jobId), token, now)
                val interruptedFrom = plan.interruptedFrom
                if (!plan.shouldRecover || interruptedFrom == null ||
                    jobs.markInterruptedScoped(account, current.jobId, interruptedFrom, token, now) != 1
                ) return@withTransaction null
                val reset = downloads.resetDownloadingAfterInterruptionScoped(account, current.jobId, now)
                RecoveredJob(current.jobId, interruptedFrom, reset)
            }
        }
    }

    suspend fun cancelAllForAccount(
        accountLocalId: String,
        timeoutMillis: Long = 15_000,
        clock: () -> Long = System::currentTimeMillis,
    ): Boolean {
        require(timeoutMillis >= 0)
        val account = requireId(accountLocalId)
        val deadline = safeAdd(clock(), timeoutMillis)
        while (true) {
            val now = clock()
            execution.requestCancelAllOwned(account, now)
            execution.cancelAllUnowned(account, now)
            if (execution.nonTerminalCount(account) == 0) return true
            if (now >= deadline) return false
            delay(minOf(250L, (deadline - now).coerceAtLeast(1L)))
        }
    }

    private fun minimumGateEvidenceAt(now: Long): Long =
        if (now <= Long.MIN_VALUE + gateEvidenceMaxAgeMillis) Long.MIN_VALUE else now - gateEvidenceMaxAgeMillis
    private fun safeAdd(left: Long, right: Long): Long = if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
    private fun requireId(value: String): String = value.also { require(it.isNotBlank()) }

    companion object { const val DEFAULT_GATE_EVIDENCE_MAX_AGE_MILLIS = 24 * 60 * 60 * 1_000L }
}
