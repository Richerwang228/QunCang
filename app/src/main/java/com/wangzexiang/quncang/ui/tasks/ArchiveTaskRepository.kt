package com.wangzexiang.quncang.ui.tasks

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.withTransaction
import com.wangzexiang.quncang.background.AndroidResourceSnapshotProvider
import com.wangzexiang.quncang.background.ExportScheduler
import com.wangzexiang.quncang.background.ExportResourcePolicy
import com.wangzexiang.quncang.background.PrivateArchiveJobLocks
import com.wangzexiang.quncang.background.PrivateArchiveTempStore
import com.wangzexiang.quncang.background.ResourceSnapshotProvider
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.FailedItemRetryCreator
import com.wangzexiang.quncang.jobs.JobResultIntegrityReducer
import com.wangzexiang.quncang.jobs.JobResultVerdict
import com.wangzexiang.quncang.jobs.NoRetryableFailedItemsException
import com.wangzexiang.quncang.jobs.RetryAlreadyRunningException
import com.wangzexiang.quncang.jobs.RetryGateEvidenceUnavailableException
import com.wangzexiang.quncang.jobs.RetryParentUnavailableException
import com.wangzexiang.quncang.jobs.RetrySourceDataUnavailableException
import com.wangzexiang.quncang.jobs.OutputArtifactReconciler
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate
import com.wangzexiang.quncang.jobs.db.dao.JobResultDetail
import com.wangzexiang.quncang.jobs.db.dao.JobResultSummary
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.integrity.HashVerifier
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal const val UNAVAILABLE_CHAT_TITLE = "聊天名称不可用"

internal data class ArchiveTaskSummaryData(
    val summary: JobResultSummary,
    val chatTitle: String,
    val seriesId: String? = null,
) {
    val jobId: String get() = summary.jobId
}

internal data class ArchiveHistoryCursor(
    val createdAtEpochMillis: Long,
    val jobId: String,
)

internal data class ArchiveHistoryPage(
    val rows: List<ArchiveTaskSummaryData>,
    val nextCursor: ArchiveHistoryCursor?,
    val canLoadMore: Boolean,
)

internal data class ArchiveTaskDetailData(
    val detail: JobResultDetail,
    val downloads: DownloadResultAggregate,
    val artifacts: List<OutputArtifactEntity>,
    val retryChildren: List<JobResultSummary>,
    val volumes: List<ArchiveVolumeEntity> = emptyList(),
    val verdict: JobResultVerdict,
    val chatTitle: String,
    val needsStorageReauthorization: Boolean = false,
)

internal sealed interface ArchiveTaskActionResult {
    data class Updated(val job: ExportJobEntity) : ArchiveTaskActionResult
    data class RetryCreated(val job: ExportJobEntity, val scheduled: Boolean) : ArchiveTaskActionResult
    data object NotFound : ArchiveTaskActionResult
    data object Stale : ArchiveTaskActionResult
    data object AuthenticationRequired : ArchiveTaskActionResult
    data object StoragePermissionRequired : ArchiveTaskActionResult
    data object GateApprovalRequired : ArchiveTaskActionResult
    data object RetryAlreadyRunning : ArchiveTaskActionResult
    data object NothingToRetry : ArchiveTaskActionResult
    data class RetrySourceUnavailable(val count: Int) : ArchiveTaskActionResult
    data object SchedulingDeferred : ArchiveTaskActionResult
    data object TargetChangeRequiresNewTask : ArchiveTaskActionResult
    data class ResourceBlocked(val reason: ResourcePauseReason) : ArchiveTaskActionResult
    data object LocalDataUnavailable : ArchiveTaskActionResult
}

internal interface ArchiveTaskRepository {
    fun observeRecent(limit: Int = 3): Flow<List<ArchiveTaskSummaryData>>
    suspend fun loadHistoryPage(after: ArchiveHistoryCursor?, limit: Int): ArchiveHistoryPage
    fun observeDetail(jobId: String): Flow<ArchiveTaskDetailData?>
    suspend fun get(jobId: String): ExportJobEntity?
    suspend fun pause(jobId: String): ArchiveTaskActionResult
    suspend fun resume(jobId: String): ArchiveTaskActionResult
    suspend fun reschedule(jobId: String): ArchiveTaskActionResult
    suspend fun cancel(jobId: String): ArchiveTaskActionResult
    suspend fun retryFailed(jobId: String): ArchiveTaskActionResult
    suspend fun reauthorizeStorage(jobId: String, targetTreeUri: Uri): ArchiveTaskActionResult
}

internal class AndroidArchiveTaskRepository(
    context: Context,
    private val accountLocalId: String,
    private val database: JobDatabase,
    private val codec: SensitiveValueCodec = AndroidKeystoreSensitiveValueCodec(),
    private val authenticated: () -> Boolean = { true },
    private val resources: ResourceSnapshotProvider = AndroidResourceSnapshotProvider(context.applicationContext),
    private val storagePermissionOverride: ((ExportJobEntity) -> Boolean)? = null,
    private val replacementStoragePermissionOverride: ((Uri) -> Boolean)? = null,
    private val schedule: (Context, ExportJobEntity) -> Boolean = ExportScheduler::schedule,
    private val now: () -> Long = System::currentTimeMillis,
) : ArchiveTaskRepository {
    private val applicationContext = context.applicationContext
    private val results = database.jobResultDao()
    private val jobs = BackgroundJobStore(database)

    init { require(accountLocalId.isNotBlank()) }

    override fun observeRecent(limit: Int): Flow<List<ArchiveTaskSummaryData>> {
        require(limit in 1..20)
        return results.observeRecent(accountLocalId, limit).map { rows ->
            rows.map { summary -> summaryData(summary) }
        }
    }

    override suspend fun loadHistoryPage(after: ArchiveHistoryCursor?, limit: Int): ArchiveHistoryPage {
        require(limit in 1..100)
        val requested = limit + 1
        val raw = if (after == null) {
            results.observeHistory(accountLocalId, requested).first()
        } else {
            results.observeHistoryAfter(
                accountLocalId,
                after.createdAtEpochMillis,
                after.jobId,
                requested,
            ).first()
        }
        val page = raw.take(limit)
        return ArchiveHistoryPage(
            rows = page.map { summaryData(it) },
            nextCursor = page.lastOrNull()?.let {
                ArchiveHistoryCursor(it.createdAtEpochMillis, it.jobId)
            },
            canLoadMore = raw.size > limit,
        )
    }

    override fun observeDetail(jobId: String): Flow<ArchiveTaskDetailData?> {
        requireJobId(jobId)
        return combine(
            results.observeDetail(accountLocalId, jobId),
            results.observeDownloadAggregate(accountLocalId, jobId),
            results.observeBrowseArtifacts(accountLocalId, jobId),
            results.observeRetryChildren(accountLocalId, jobId),
            database.archiveVolumeDao().observeForJob(accountLocalId, jobId),
        ) { detail, downloads, artifacts, children, volumes ->
            detail?.let {
                ArchiveTaskDetailData(
                    detail = it,
                    downloads = downloads,
                    artifacts = artifacts,
                    retryChildren = children,
                    volumes = volumes,
                    verdict = JobResultIntegrityReducer.reduce(
                        it.job.jobPurpose, it.job.state, it.job.outputMode, downloads, artifacts,
                        it.job.archiveVolumePlanCount, volumes,
                    ),
                    chatTitle = decodeChatTitle(
                        it.job.jobId,
                        it.job.encryptedChatTitle,
                        it.job.jobPurpose,
                    ),
                    needsStorageReauthorization = needsStorageReauthorization(it.job),
                )
            }
        }
    }

    override suspend fun get(jobId: String): ExportJobEntity? =
        jobs.get(accountLocalId, requireJobId(jobId))

    override suspend fun pause(jobId: String): ArchiveTaskActionResult = mutate(jobId) { current, timestamp ->
        val changed = when (current.state) {
            JobState.READY -> jobs.pauseReadyForUser(
                accountLocalId, current.jobId, current.executionGeneration, timestamp,
            )
            in ACTIVE_STATES -> jobs.requestAction(
                accountLocalId, current.jobId, current.executionGeneration,
                RequestedAction.PAUSE, timestamp,
            )
            else -> false
        }
        if (!changed) ArchiveTaskActionResult.Stale else refreshed(current.jobId)
    }

    override suspend fun resume(jobId: String): ArchiveTaskActionResult = mutate(jobId) { current, timestamp ->
        if (current.state !in RESUMABLE_STATES) return@mutate ArchiveTaskActionResult.Stale
        // SCANNING/PROBING checkpoints still belong to the setup coordinator. Publishing either
        // one as READY would skip message discovery or capacity probing.
        if (current.resumeFromState in setOf(JobState.SCANNING, JobState.PROBING)) {
            return@mutate ArchiveTaskActionResult.Stale
        }
        preflight(current, timestamp, allowExpiredApprovedTaskEvidence = true)?.let { return@mutate it }
        val readyToResume = refreshApprovedTaskEvidenceIfNeeded(current, timestamp)
            ?: return@mutate ArchiveTaskActionResult.Stale
        if (!jobs.resumeToReady(
                accountLocalId, readyToResume.jobId, readyToResume.executionGeneration, timestamp,
            )
        ) return@mutate ArchiveTaskActionResult.Stale
        val refreshed = jobs.get(accountLocalId, readyToResume.jobId) ?: return@mutate ArchiveTaskActionResult.NotFound
        if (!schedule(applicationContext, refreshed)) {
            ArchiveTaskActionResult.SchedulingDeferred
        } else {
            ArchiveTaskActionResult.Updated(refreshed)
        }
    }

    override suspend fun reschedule(jobId: String): ArchiveTaskActionResult = mutate(jobId) { current, timestamp ->
        if (current.state != JobState.READY) return@mutate ArchiveTaskActionResult.Stale
        preflight(current, timestamp, allowExpiredApprovedTaskEvidence = true)?.let { return@mutate it }
        val readyToSchedule = refreshApprovedTaskEvidenceIfNeeded(current, timestamp)
            ?: return@mutate ArchiveTaskActionResult.Stale
        if (schedule(applicationContext, readyToSchedule)) {
            ArchiveTaskActionResult.Updated(readyToSchedule)
        } else {
            ArchiveTaskActionResult.SchedulingDeferred
        }
    }

    override suspend fun cancel(jobId: String): ArchiveTaskActionResult = mutate(jobId) { current, timestamp ->
        if (!jobs.cancel(accountLocalId, current.jobId, current.executionGeneration, timestamp)) {
            return@mutate ArchiveTaskActionResult.Stale
        }
        ExportScheduler.cancel(applicationContext, current.jobId)
        refreshed(current.jobId)
    }

    override suspend fun retryFailed(jobId: String): ArchiveTaskActionResult = mutate(jobId) { current, timestamp ->
        preflight(current, timestamp, allowExpiredApprovedTaskEvidence = true)?.let { return@mutate it }
        val retryParent = if (current.protectedObserved) {
            if (!jobs.refreshTerminalApprovedTaskGateEvidenceForRetry(
                    accountLocalId,
                    current.jobId,
                    current.executionGeneration,
                    current.checkpointVersion,
                    timestamp,
                )
            ) return@mutate ArchiveTaskActionResult.Stale
            jobs.get(accountLocalId, current.jobId) ?: return@mutate ArchiveTaskActionResult.NotFound
        } else {
            current
        }
        try {
            val childId = FailedItemRetryCreator(database, codec).create(
                accountLocalId, retryParent.jobId, timestamp,
            )
            val child = jobs.get(accountLocalId, childId) ?: return@mutate ArchiveTaskActionResult.NotFound
            ArchiveTaskActionResult.RetryCreated(child, schedule(applicationContext, child))
        } catch (_: RetryParentUnavailableException) {
            ArchiveTaskActionResult.NotFound
        } catch (_: RetryAlreadyRunningException) {
            ArchiveTaskActionResult.RetryAlreadyRunning
        } catch (_: NoRetryableFailedItemsException) {
            ArchiveTaskActionResult.NothingToRetry
        } catch (error: RetrySourceDataUnavailableException) {
            ArchiveTaskActionResult.RetrySourceUnavailable(error.unavailableItems)
        } catch (_: RetryGateEvidenceUnavailableException) {
            ArchiveTaskActionResult.GateApprovalRequired
        } catch (_: SecurityException) {
            ArchiveTaskActionResult.StoragePermissionRequired
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            ArchiveTaskActionResult.LocalDataUnavailable
        }
    }

    override suspend fun reauthorizeStorage(
        jobId: String,
        targetTreeUri: Uri,
    ): ArchiveTaskActionResult = mutate(jobId) { current, timestamp ->
        if (!needsStorageReauthorization(current)) return@mutate ArchiveTaskActionResult.Stale
        if (!isUsablePersistedTree(targetTreeUri)) {
            return@mutate ArchiveTaskActionResult.StoragePermissionRequired
        }
        preflight(
            current,
            timestamp,
            storagePermissionAvailable = true,
            allowExpiredApprovedTaskEvidence = true,
            checkResources = false,
        )?.let { return@mutate it }
        val plaintext = targetTreeUri.toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            codec.encrypt(
                plaintext,
                SensitiveFieldAad.forRecord(current.jobId, "target-tree-uri", current.jobId),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return@mutate ArchiveTaskActionResult.LocalDataUnavailable
        } finally {
            plaintext.fill(0)
        }
        val recoverable = refreshApprovedTaskEvidenceIfNeeded(current, timestamp)
            ?: return@mutate ArchiveTaskActionResult.Stale
        when (replaceTargetAndRequeuePublishedMedia(recoverable, encrypted, timestamp)) {
            TargetReplacementResult.STALE -> return@mutate ArchiveTaskActionResult.Stale
            TargetReplacementResult.UNSAFE ->
                return@mutate ArchiveTaskActionResult.TargetChangeRequiresNewTask
            TargetReplacementResult.UPDATED -> Unit
        }
        val refreshed = jobs.get(accountLocalId, recoverable.jobId)
            ?: return@mutate ArchiveTaskActionResult.NotFound
        if (!schedule(applicationContext, refreshed)) {
            ArchiveTaskActionResult.SchedulingDeferred
        } else {
            ArchiveTaskActionResult.Updated(refreshed)
        }
    }

    /**
     * Changing a SAF tree after media was published must not make the old journal look like output
     * in the new tree. We only reuse the task when every published item still has its verified
     * private source; item generations and copied counters are then rewound atomically.
     */
    private suspend fun replaceTargetAndRequeuePublishedMedia(
        expectedJob: ExportJobEntity,
        encryptedTargetTreeUri: com.wangzexiang.quncang.jobs.security.EncryptedValue,
        timestamp: Long,
    ): TargetReplacementResult = PrivateArchiveJobLocks.withJob(expectedJob.jobId) {
        val current = jobs.get(accountLocalId, expectedJob.jobId)
            ?: return@withJob TargetReplacementResult.STALE
        if (current.executionGeneration != expectedJob.executionGeneration ||
            current.checkpointVersion != expectedJob.checkpointVersion
        ) return@withJob TargetReplacementResult.STALE

        val downloads = database.downloadItemDao().getForJob(current.jobId)
        val latestArtifacts = database.outputArtifactDao().latestForJob(accountLocalId, current.jobId)
        val mediaArtifacts = latestArtifacts
            .filter { it.kind == OutputArtifactKind.MEDIA && it.phase == OutputArtifactPhase.PUBLISHED }
            .associateBy(OutputArtifactEntity::artifactKey)
        val candidates = downloads.filter { item ->
            item.status == DownloadItemState.COPIED ||
                mediaArtifacts.containsKey(mediaArtifactKey(item))
        }
        if (!candidates.all { item -> isSafRepublishable(item, mediaArtifacts[mediaArtifactKey(item)]) }) {
            return@withJob TargetReplacementResult.UNSAFE
        }

        val copied = candidates.filter(DownloadItemEntity::copiedMilestone)
        val copiedBytes = copied.sumOf { requireNotNull(it.actualBytes) }
        if (current.copiedItems != copied.size.toLong() || current.copiedBytes != copiedBytes) {
            return@withJob TargetReplacementResult.UNSAFE
        }
        val updated = try {
            database.withTransaction {
                candidates.forEach { item ->
                    check(database.downloadItemDao().requeueVerifiedForTargetReplacement(
                        accountLocalId = accountLocalId,
                        jobId = current.jobId,
                        chatId = item.chatId,
                        messageId = item.messageId,
                        expectedState = item.status,
                        expectedAttemptGeneration = item.attemptGeneration,
                        executionGeneration = current.executionGeneration,
                        expectedCheckpointVersion = current.checkpointVersion,
                        now = timestamp,
                    ) == 1)
                }
                check(database.jobExecutionDao().replaceTargetTreeUriAndResumeAfterRequeue(
                    accountLocalId = accountLocalId,
                    jobId = current.jobId,
                    generation = current.executionGeneration,
                    expectedCheckpointVersion = current.checkpointVersion,
                    encryptedTargetTreeUri = encryptedTargetTreeUri,
                    copiedItemsToRequeue = copied.size.toLong(),
                    copiedBytesToRequeue = copiedBytes,
                    minimumGateEvidenceAt = jobs.minimumFreshGateEvidenceAt(timestamp),
                    now = timestamp,
                ) == 1)
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
        if (updated) TargetReplacementResult.UPDATED else TargetReplacementResult.STALE
    }

    private suspend fun isSafRepublishable(
        item: DownloadItemEntity,
        artifact: OutputArtifactEntity?,
    ): Boolean {
        if (item.status !in setOf(DownloadItemState.VERIFIED, DownloadItemState.COPIED)) return false
        if (artifact == null || artifact.attemptGeneration != item.attemptGeneration ||
            !OutputArtifactReconciler.reconcile(artifact).matches
        ) return false
        val actualBytes = item.actualBytes ?: return false
        val sha256 = item.sha256 ?: return false
        if (artifact.sourceBytes != actualBytes || artifact.sourceSha256 != sha256 ||
            artifact.targetBytes != actualBytes || artifact.targetSha256 != sha256
        ) return false
        val relative = item.tempRelativeName ?: return false
        if (relative.isBlank() || File(relative).name != relative) return false
        val jobDirectory = try {
            PrivateArchiveTempStore(applicationContext).jobDirectory(item.jobId)
        } catch (_: Throwable) {
            return false
        }
        val source = File(jobDirectory, relative)
        if (source.parentFile != jobDirectory || !source.isFile || !source.canRead() ||
            source.length() != actualBytes
        ) return false
        return try {
            withContext(Dispatchers.IO) {
                val evidence = HashVerifier().source(source::inputStream, actualBytes)
                evidence.declaredLengthMatches == true && evidence.hash.sha256 == sha256
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    private fun mediaArtifactKey(item: DownloadItemEntity): String =
        "media:${item.chatId}:${item.messageId}"

    private enum class TargetReplacementResult { UPDATED, STALE, UNSAFE }

    private suspend fun mutate(
        jobId: String,
        block: suspend (ExportJobEntity, Long) -> ArchiveTaskActionResult,
    ): ArchiveTaskActionResult {
        val current = get(jobId) ?: return ArchiveTaskActionResult.NotFound
        return block(current, now())
    }

    private suspend fun refreshed(jobId: String): ArchiveTaskActionResult =
        jobs.get(accountLocalId, jobId)?.let(ArchiveTaskActionResult::Updated)
            ?: ArchiveTaskActionResult.NotFound

    private fun preflight(
        job: ExportJobEntity,
        timestamp: Long,
        storagePermissionAvailable: Boolean =
            storagePermissionOverride?.invoke(job) ?: hasStoragePermission(job),
        allowExpiredApprovedTaskEvidence: Boolean = false,
        checkResources: Boolean = true,
    ): ArchiveTaskActionResult? {
        if (!authenticated()) return ArchiveTaskActionResult.AuthenticationRequired
        when (job.jobPurpose) {
            JobPurpose.ARCHIVE -> {
                if (!storagePermissionAvailable) {
                    return ArchiveTaskActionResult.StoragePermissionRequired
                }
            }
            JobPurpose.QUICK_SAVE -> Unit
            JobPurpose.UNKNOWN -> return ArchiveTaskActionResult.LocalDataUnavailable
        }
        if (job.protectedObserved) {
            val evidence = job.gateEvidenceEpochMillis
            val approvedAndNotFuture = job.protectedGateStatus == ProtectedGateStatus.APPROVED &&
                evidence != null && evidence <= timestamp
            if (!approvedAndNotFuture || (!allowExpiredApprovedTaskEvidence && !hasFreshGate(job, timestamp))) {
                return ArchiveTaskActionResult.GateApprovalRequired
            }
        }
        if (checkResources) {
            val resource = try {
                ExportResourcePolicy.blockingReason(job, resources.snapshot())
            } catch (_: Throwable) {
                return ArchiveTaskActionResult.LocalDataUnavailable
            }
            if (resource != null) return ArchiveTaskActionResult.ResourceBlocked(resource)
        }
        return null
    }

    private suspend fun refreshApprovedTaskEvidenceIfNeeded(
        job: ExportJobEntity,
        timestamp: Long,
    ): ExportJobEntity? {
        if (!job.protectedObserved || hasFreshGate(job, timestamp)) return job
        val evidence = job.gateEvidenceEpochMillis
        if (job.protectedGateStatus != ProtectedGateStatus.APPROVED ||
            evidence == null || evidence > timestamp
        ) return null
        if (!jobs.refreshApprovedTaskGateEvidence(
                accountLocalId,
                job.jobId,
                job.executionGeneration,
                job.checkpointVersion,
                timestamp,
            )
        ) return null
        return jobs.get(accountLocalId, job.jobId)
    }

    private suspend fun summaryData(summary: JobResultSummary) = ArchiveTaskSummaryData(
        summary = summary,
        chatTitle = decodeChatTitle(summary.jobId, summary.encryptedChatTitle, summary.jobPurpose),
        seriesId = jobs.get(accountLocalId, summary.jobId)?.seriesId,
    )

    private fun decodeChatTitle(
        jobId: String,
        encrypted: com.wangzexiang.quncang.jobs.security.EncryptedValue?,
        purpose: JobPurpose = JobPurpose.ARCHIVE,
    ): String {
        if (encrypted == null) {
            return if (purpose == JobPurpose.QUICK_SAVE) "Telegram 快速保存" else UNAVAILABLE_CHAT_TITLE
        }
        return runCatching {
            val plaintext = codec.decrypt(
                encrypted,
                SensitiveFieldAad.forRecord(jobId, "chat-title", jobId),
            )
            try {
                plaintext.toString(Charsets.UTF_8)
                    .replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
                    .trim()
                    .take(120)
                    .takeIf(String::isNotBlank)
                    ?: UNAVAILABLE_CHAT_TITLE
            } finally {
                plaintext.fill(0)
            }
        }.getOrDefault(UNAVAILABLE_CHAT_TITLE)
    }

    private fun hasStoragePermission(job: ExportJobEntity): Boolean = runCatching {
        val plaintext = codec.decrypt(
            job.encryptedTargetTreeUri,
            SensitiveFieldAad.forRecord(job.jobId, "target-tree-uri", job.jobId),
        )
        try {
            val target = android.net.Uri.parse(plaintext.toString(Charsets.UTF_8))
            applicationContext.contentResolver.persistedUriPermissions.any {
                it.uri == target && it.isReadPermission && it.isWritePermission
            }
        } finally {
            plaintext.fill(0)
        }
    }.getOrDefault(false)

    private fun needsStorageReauthorization(job: ExportJobEntity): Boolean =
        job.jobPurpose == JobPurpose.ARCHIVE && job.state in REAUTHORIZE_STATES &&
            (job.state == JobState.PAUSED_PERMISSION ||
                job.resourcePauseReason == ResourcePauseReason.PERMISSION_REQUIRED ||
                !(storagePermissionOverride?.invoke(job) ?: hasStoragePermission(job)))

    private fun isUsablePersistedTree(target: Uri): Boolean {
        if (target.scheme != "content" || !runCatching { DocumentsContract.isTreeUri(target) }.getOrDefault(false)) {
            return false
        }
        return replacementStoragePermissionOverride?.invoke(target) ?: hasStoragePermission(target)
    }

    private fun hasStoragePermission(target: Uri): Boolean =
        applicationContext.contentResolver.persistedUriPermissions.any {
            it.uri == target && it.isReadPermission && it.isWritePermission
        }

    private fun hasFreshGate(job: ExportJobEntity, timestamp: Long): Boolean {
        val evidence = job.gateEvidenceEpochMillis ?: return false
        return job.protectedGateStatus == ProtectedGateStatus.APPROVED &&
            evidence <= timestamp && timestamp - evidence <= GATE_MAX_AGE_MILLIS
    }

    private fun requireJobId(value: String): String = value.also { require(it.isNotBlank()) }

    private companion object {
        val ACTIVE_STATES = setOf(
            JobState.SCANNING, JobState.PROBING, JobState.DOWNLOADING, JobState.VERIFYING,
            JobState.WRITING_OUTPUT, JobState.ZIPPING, JobState.VERIFYING_ZIP,
        )
        val RESUMABLE_STATES = setOf(
            JobState.PAUSED_USER, JobState.PAUSED_AUTH, JobState.PAUSED_PERMISSION,
            JobState.PAUSED_RESOURCE, JobState.INTERRUPTED,
        )
        val REAUTHORIZE_STATES = RESUMABLE_STATES + JobState.READY
        val GATE_MAX_AGE_MILLIS = TimeUnit.HOURS.toMillis(24)
    }
}
