package com.wangzexiang.quncang.jobs

import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobEventEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadTransitionPolicy
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobEventType
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import com.wangzexiang.quncang.storage.SizeKnowledge
import com.wangzexiang.quncang.storage.saturatingAdd
import kotlinx.coroutines.flow.Flow

class RoomJobStore(
    private val database: JobDatabase,
    private val maxEventsPerJob: Int = DEFAULT_MAX_EVENTS,
) : JobStore {
    init {
        require(maxEventsPerJob > 0)
    }

    private val jobs = database.exportJobDao()
    private val messages = database.messageItemDao()
    private val downloads = database.downloadItemDao()
    private val events = database.jobEventDao()

    override suspend fun createJob(
        account: AccountEntity,
        job: ExportJobEntity,
        selections: List<JobSenderSelectionEntity>,
    ) = database.withTransaction {
        require(job.state == JobState.CREATED)
        require(job.encryptedTargetTreeUri.isNotEmpty())
        require(account.accountLocalId == job.accountLocalId)
        require(selections.all { it.jobId == job.jobId })
        jobs.upsertAccount(account)
        jobs.insertJob(job.copy(ownerRunToken = null, ownerLeaseUntilEpochMillis = null))
        if (selections.isNotEmpty()) jobs.insertSenderSelections(selections)
        recordEvent(job.jobId, JobEventType.CREATED, now = job.createdAtEpochMillis)
    }

    override fun observeJob(jobId: String): Flow<ExportJobEntity?> = jobs.observeJob(jobId)
    override suspend fun getJob(jobId: String): ExportJobEntity? = jobs.getJob(jobId)

    override suspend fun insertScannedPage(
        jobId: String,
        page: ScannedMessagePage,
        expectedCursor: Long?,
        expectedCheckpointVersion: Long,
        ownerRunToken: String,
        now: Long,
    ): Int = database.withTransaction {
        require(page.visitedItems >= 0)
        require(page.visitedItems >= page.messages.size)
        require(page.messages.all { it.jobId == jobId })
        require(page.messages.map { Triple(it.jobId, it.chatId, it.messageId) }.distinct().size == page.messages.size)
        require(page.downloads.map { Triple(it.jobId, it.chatId, it.messageId) }.distinct().size == page.downloads.size)
        require(page.downloads.all { download ->
            download.jobId == jobId && page.messages.any {
                it.chatId == download.chatId && it.messageId == download.messageId
            } && (download.expectedBytes == null || download.expectedBytes >= 0) &&
                isSafeRelativeName(download.targetRelativeName)
        })
        val current = jobs.getJob(jobId) ?: throw ConcurrentJobMutationException()
        val messageResults = messages.insertIgnoringDuplicates(page.messages)
        val downloadResults = downloads.insertIgnoringDuplicates(page.downloads)
        val insertedMessageEntities = page.messages.zip(messageResults)
            .filter { (_, result) -> result != INSERT_IGNORED }
            .map { (message, _) -> message }
        val insertedMessages = insertedMessageEntities.size.toLong()
        val insertedBytes = page.downloads.zip(downloadResults)
            .filter { (_, result) -> result != INSERT_IGNORED }
            .fold(0L) { total, (item, _) -> saturatingAdd(total, item.expectedBytes ?: 0L) }
        val insertedUnknownSizes = page.downloads.zip(downloadResults).count { (item, result) ->
            result != INSERT_IGNORED && item.expectedBytes == null
        }.toLong()
        fun insertedType(type: ArchiveMessageType): Long =
            insertedMessageEntities.count { it.messageType == type }.toLong()
        val unknownSizeItems = saturatingAdd(current.unknownSizeItems, insertedUnknownSizes)
        if (jobs.checkpointScannedPage(
                jobId = jobId,
                nextCursor = page.nextFromMessageId,
                expectedCursor = expectedCursor,
                expectedCheckpointVersion = expectedCheckpointVersion,
                ownerRunToken = ownerRunToken,
                expectedItems = saturatingAdd(current.expectedItems, insertedMessages),
                scannedItems = saturatingAdd(current.scannedItems, insertedMessages),
                scanVisitedItems = saturatingAdd(current.scanVisitedItems, page.visitedItems),
                textItems = saturatingAdd(current.textItems, insertedType(ArchiveMessageType.TEXT)),
                photoItems = saturatingAdd(current.photoItems, insertedType(ArchiveMessageType.PHOTO)),
                videoItems = saturatingAdd(current.videoItems, insertedType(ArchiveMessageType.VIDEO)),
                documentItems = saturatingAdd(current.documentItems, insertedType(ArchiveMessageType.DOCUMENT)),
                otherItems = saturatingAdd(current.otherItems, insertedType(ArchiveMessageType.OTHER)),
                unknownSizeItems = unknownSizeItems,
                sizeKnowledge = when {
                    current.sizeKnowledge == SizeKnowledge.UNKNOWN -> SizeKnowledge.UNKNOWN
                    unknownSizeItems > 0 -> SizeKnowledge.UNVERIFIED
                    else -> SizeKnowledge.VERIFIED
                },
                expectedBytes = saturatingAdd(current.expectedBytes, insertedBytes),
                now = now,
            ) != 1
        ) {
            throw ConcurrentJobMutationException()
        }
        recordEvent(jobId, JobEventType.PAGE_CHECKPOINTED, now = now)
        insertedMessages.toInt()
    }

    override suspend fun transitionJob(
        jobId: String,
        toState: JobState,
        ownerRunToken: String,
        failureCode: FailureCode?,
        now: Long,
    ) = database.withTransaction {
        val current = jobs.getJob(jobId) ?: throw ConcurrentJobMutationException()
        JobTransitionPolicy.requireTransition(
            current.jobPurpose,
            current.state,
            toState,
            current.resumeFromState,
        )
        val pausing = toState in JobTransitionPolicy.pausedStates
        val resuming = current.state in JobTransitionPolicy.pausedStates
        val resumeFrom = if (pausing) current.state else null
        if (current.ownerRunToken != ownerRunToken) throw ConcurrentJobMutationException()
        val releasesOwnership = pausing || toState == JobState.READY ||
            toState in JobTransitionPolicy.terminalStates
        val owner = if (releasesOwnership) {
            null
        } else {
            current.ownerRunToken
        }
        if (jobs.transitionState(
                jobId = jobId,
                fromState = current.state,
                toState = toState,
                resumeFromState = if (resuming) null else resumeFrom,
                ownerRunToken = owner,
                ownerLeaseUntilEpochMillis = if (releasesOwnership) null else current.ownerLeaseUntilEpochMillis,
                expectedOwnerRunToken = ownerRunToken,
                failureCode = failureCode,
                now = now,
            ) != 1
        ) {
            throw ConcurrentJobMutationException()
        }
        recordEvent(jobId, JobEventType.STATE_CHANGED, failureCode, now = now)
    }

    override suspend fun claimJob(
        jobId: String,
        expectedState: JobState,
        runToken: String,
        now: Long,
        leaseDurationMillis: Long,
    ): Boolean {
        require(runToken.isNotBlank())
        require(leaseDurationMillis > 0)
        return jobs.claim(jobId, expectedState, runToken, leaseUntil(now, leaseDurationMillis), now) == 1
    }

    override suspend fun heartbeat(
        jobId: String,
        ownerRunToken: String,
        now: Long,
        leaseDurationMillis: Long,
    ): Boolean {
        require(ownerRunToken.isNotBlank())
        require(leaseDurationMillis > 0)
        return jobs.heartbeat(jobId, ownerRunToken, now, leaseUntil(now, leaseDurationMillis)) == 1
    }

    override suspend fun checkpointDownload(
        jobId: String,
        chatId: Long,
        messageId: Long,
        fromState: DownloadItemState,
        toState: DownloadItemState,
        ownerRunToken: String,
        expectedAttemptGeneration: Long,
        evidence: DownloadCheckpointEvidence,
        attemptDelta: Int,
        retryAtEpochMillis: Long?,
        failureCode: FailureCode?,
        itemOrdinal: Long?,
        now: Long,
    ): Long = database.withTransaction {
        require(attemptDelta >= 0)
        DownloadTransitionPolicy.requireTransition(fromState, toState)
        validateEvidence(toState, evidence)
        val before = downloads.get(jobId, chatId, messageId) ?: throw ConcurrentJobMutationException()
        if (before.status != fromState || before.attemptGeneration != expectedAttemptGeneration) {
            throw ConcurrentJobMutationException()
        }
        val incrementGeneration = toState == DownloadItemState.DOWNLOADING
        val setDownloadedMilestone = toState == DownloadItemState.DOWNLOADED
        val setVerifiedMilestone = toState == DownloadItemState.VERIFIED
        val setCopiedMilestone = toState == DownloadItemState.COPIED
        val setFailedMilestone = toState in setOf(
            DownloadItemState.FAILED,
            DownloadItemState.MISSING,
            DownloadItemState.PARTIAL,
        )
        if (downloads.transition(
                jobId = jobId,
                chatId = chatId,
                messageId = messageId,
                fromState = fromState,
                toState = toState,
                attemptDelta = attemptDelta,
                expectedAttemptGeneration = expectedAttemptGeneration,
                incrementGeneration = incrementGeneration,
                setDownloadedMilestone = setDownloadedMilestone,
                setVerifiedMilestone = setVerifiedMilestone,
                setCopiedMilestone = setCopiedMilestone,
                setFailedMilestone = setFailedMilestone,
                ownerRunToken = ownerRunToken,
                retryAtEpochMillis = retryAtEpochMillis,
                failureCode = failureCode,
                now = now,
            ) != 1
        ) {
            throw ConcurrentJobMutationException()
        }
        val effectiveGeneration = expectedAttemptGeneration + incrementGeneration.asLong()

        when (evidence) {
            DownloadCheckpointEvidence.None -> Unit
            is DownloadCheckpointEvidence.Downloaded -> requireSingleMutation(
                downloads.setDownloadedEvidence(
                    jobId,
                    chatId,
                    messageId,
                    evidence.downloadedBytes,
                        evidence.actualBytes,
                        evidence.tempRelativeName,
                        effectiveGeneration,
                        ownerRunToken,
                        now,
                ),
            )
            is DownloadCheckpointEvidence.Verified -> with(evidence.structure) {
                requireSingleMutation(
                    downloads.setVerifiedEvidence(
                        jobId,
                        chatId,
                        messageId,
                        actualBytes,
                        sha256,
                        decodedWidth,
                        decodedHeight,
                        durationMillis,
                        tailSampleTimeMillis,
                        decodedTailFrame,
                        effectiveGeneration,
                        ownerRunToken,
                        now,
                    ),
                )
            }
            is DownloadCheckpointEvidence.Copied -> requireSingleMutation(
                downloads.setCopiedEvidence(
                    jobId,
                    chatId,
                    messageId,
                    evidence.encryptedTargetDocumentUri,
                    effectiveGeneration,
                    ownerRunToken,
                    now,
                ),
            )
        }

        val downloadedDelta = (setDownloadedMilestone && !before.downloadedMilestone).asLong()
        val verifiedDelta = (setVerifiedMilestone && !before.verifiedMilestone).asLong()
        val copiedDelta = (setCopiedMilestone && !before.copiedMilestone).asLong()
        val failedDelta = (setFailedMilestone && !before.failedMilestone).asLong()
        val copiedBytes = if (copiedDelta == 1L) before.actualBytes ?: 0 else 0
        requireSingleMutation(
            jobs.bumpProgress(
                jobId = jobId,
                downloadedDelta = downloadedDelta,
                verifiedDelta = verifiedDelta,
                copiedDelta = copiedDelta,
                failedDelta = failedDelta,
                copiedBytesDelta = copiedBytes,
                ownerRunToken = ownerRunToken,
                now = now,
            ),
        )
        recordEvent(jobId, JobEventType.ITEM_CHECKPOINTED, failureCode, itemOrdinal, now)
        effectiveGeneration
    }

    override suspend fun recordInFlightProgress(
        jobId: String,
        chatId: Long,
        messageId: Long,
        downloadedBytes: Long,
        tempRelativeName: String?,
        ownerRunToken: String,
        attemptGeneration: Long,
        now: Long,
    ): Boolean {
        require(downloadedBytes >= 0)
        require(tempRelativeName == null || isSafeRelativeName(tempRelativeName))
        return downloads.updateInFlightProgress(
            jobId,
            chatId,
            messageId,
            downloadedBytes,
            tempRelativeName,
            attemptGeneration,
            ownerRunToken,
            now,
        ) == 1
    }

    override suspend fun recoverInterruptedJobs(
        accountLocalId: String,
        currentRunToken: String,
        now: Long,
    ): List<RecoveredJob> {
        require(accountLocalId.isNotBlank())
        require(currentRunToken.isNotBlank())
        val candidates = jobs.getJobsForAccount(accountLocalId).filter { it.state in JobTransitionPolicy.activeStates }
        return candidates.mapNotNull { job ->
            database.withTransaction {
                val jobDownloads = downloads.getForJob(job.jobId)
                val plan = JobRecoveryPlanner.plan(job, jobDownloads, currentRunToken, now)
                val interruptedFrom = plan.interruptedFrom
                if (!plan.shouldRecover || interruptedFrom == null ||
                    jobs.markInterruptedScoped(accountLocalId, job.jobId, interruptedFrom, currentRunToken, now) != 1
                ) {
                    return@withTransaction null
                }
                val reset = downloads.resetDownloadingAfterInterruptionScoped(accountLocalId, job.jobId, now)
                recordEvent(job.jobId, JobEventType.RECOVERED_AFTER_INTERRUPTION, now = now)
                RecoveredJob(job.jobId, interruptedFrom, reset)
            }
        }
    }

    private suspend fun recordEvent(
        jobId: String,
        type: JobEventType,
        failureCode: FailureCode? = null,
        itemOrdinal: Long? = null,
        now: Long,
    ) {
        events.insert(JobEventEntity(
            jobId = jobId,
            eventType = type,
            failureCode = failureCode,
            itemOrdinal = itemOrdinal,
            occurredAtEpochMillis = now,
        ))
        events.trim(jobId, maxEventsPerJob)
    }

    private fun validateEvidence(
        toState: DownloadItemState,
        evidence: DownloadCheckpointEvidence,
    ) {
        val valid = when (toState) {
            DownloadItemState.DOWNLOADED -> evidence is DownloadCheckpointEvidence.Downloaded &&
                evidence.downloadedBytes >= 0 && evidence.actualBytes >= 0 &&
                evidence.downloadedBytes == evidence.actualBytes &&
                isSafeRelativeName(evidence.tempRelativeName)
            DownloadItemState.VERIFIED -> evidence is DownloadCheckpointEvidence.Verified
            DownloadItemState.COPIED -> evidence is DownloadCheckpointEvidence.Copied &&
                evidence.encryptedTargetDocumentUri.isNotEmpty()
            else -> evidence === DownloadCheckpointEvidence.None
        }
        if (!valid) throw InvalidCheckpointEvidenceException()
    }

    private fun requireSingleMutation(count: Int) {
        if (count != 1) throw ConcurrentJobMutationException()
    }

    private fun Boolean.asLong(): Long = if (this) 1 else 0

    private fun leaseUntil(now: Long, durationMillis: Long): Long =
        if (Long.MAX_VALUE - now < durationMillis) Long.MAX_VALUE else now + durationMillis

    private fun isSafeRelativeName(value: String): Boolean =
        value.isNotBlank() &&
            !value.startsWith('/') &&
            !value.startsWith('\\') &&
            value.split('/', '\\').none { it == ".." }

    private companion object {
        const val INSERT_IGNORED = -1L
        const val DEFAULT_MAX_EVENTS = 500
    }
}
