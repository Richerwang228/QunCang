package com.wangzexiang.quncang.ui.archive

import android.content.Context
import android.net.Uri
import com.wangzexiang.quncang.jobs.EncryptedScannedMessageMapper
import com.wangzexiang.quncang.jobs.JobStore
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.JobPageCursor
import com.wangzexiang.quncang.jobs.MessageScanFilter
import com.wangzexiang.quncang.jobs.MessageScanSummary
import com.wangzexiang.quncang.jobs.MessageScanner
import com.wangzexiang.quncang.jobs.RoomJobStore
import com.wangzexiang.quncang.jobs.ArchiveSeriesStore
import com.wangzexiang.quncang.jobs.ArchiveSeriesBusyException
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.storage.AppSpaceProbe
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.SafCapacityProbe
import com.wangzexiang.quncang.storage.SpaceReadiness
import com.wangzexiang.quncang.storage.SpaceReadinessEvaluator
import com.wangzexiang.quncang.storage.ByteCount
import com.wangzexiang.quncang.storage.SizedBytes
import com.wangzexiang.quncang.storage.SpaceEstimateInput
import com.wangzexiang.quncang.storage.SpaceEstimator
import com.wangzexiang.quncang.background.ExportScheduler
import com.wangzexiang.quncang.background.ExportRecoveryWorker
import com.wangzexiang.quncang.background.AppJobDatabaseRuntime
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.selects.select

internal data class ArchiveScanRequest(
    val accountLocalId: String,
    val chatId: Long,
    val chatTitle: String,
    val sender: SenderRef,
    val senderDisplayName: String?,
    val minDateInclusive: Int?,
    val maxDateInclusive: Int?,
    val contentKinds: Set<MessageContentKind>,
    val outputMode: OutputMode,
    val targetTreeUri: Uri,
    val protectedContent: Boolean = false,
    val networkPolicy: NetworkPolicy = NetworkPolicy.UNMETERED,
    val requiresCharging: Boolean = true,
    val keepSavingNewContent: Boolean = false,
)

internal data class ArchiveScanResult(
    val jobId: String,
    val chatId: Long,
    val runToken: String,
    val summary: MessageScanSummary,
    val readiness: SpaceReadiness,
    val protectedContent: Boolean = false,
    val incremental: Boolean = false,
    val noNewContent: Boolean = false,
    val lastSuccessEpochMillis: Long? = null,
)

internal data class RestoredArchiveSetup(
    val task: RestoredArchiveTask,
    val result: ArchiveScanResult,
    val outputMode: OutputMode,
    val contentKinds: Set<MessageContentKind>,
    val targetTreeUri: Uri,
)

internal data class IncrementalArchivePreset(
    val seriesId: String,
    val chatId: Long,
    val chatTitle: String,
    val sender: SenderRef,
    val minDateInclusive: Long?,
    val maxDateInclusive: Long?,
    val contentKinds: Set<MessageContentKind>,
    val outputMode: OutputMode,
    val targetTreeUri: Uri?,
    val targetPermissionValid: Boolean,
    val networkPolicy: NetworkPolicy,
    val requiresCharging: Boolean,
)

internal data class RestoredArchiveTask(
    val jobId: String,
    val state: JobState,
    val resumeFromState: JobState?,
    val scannedItems: Long,
    val visitedItems: Long,
    val runToken: String? = null,
) {
    override fun toString(): String =
        "RestoredArchiveTask(jobId=***, state=$state, resumeFromState=$resumeFromState, " +
            "scannedItems=$scannedItems, visitedItems=$visitedItems)"
}

internal class ScanLeaseLostException : IllegalStateException("The scan task lease was lost")

internal fun ArchiveSeriesEntity.matchesBaselineRange(start: Int?, end: Int?): Boolean =
    baselineRangeStartEpochSeconds == start?.toLong() &&
        baselineRangeEndEpochSeconds == end?.toLong()

/** Setup owns only pre-READY rows. Export-runtime and READY rows belong to task history. */
internal fun isSetupManagedJob(job: ExportJobEntity): Boolean = when (job.state) {
    JobState.CREATED, JobState.SCANNING, JobState.PROBING -> true
    JobState.PAUSED_USER, JobState.INTERRUPTED ->
        job.resumeFromState == JobState.SCANNING || job.resumeFromState == JobState.PROBING
    else -> false
}

/** App-layer wiring for the Task 8 scanner. Core modules remain independently testable. */
internal class ArchiveScanCoordinator private constructor(
    private val context: Context,
    private val database: JobDatabase,
    private val store: JobStore,
    private val backgroundStore: BackgroundJobStore,
    private val scanner: MessageScanner,
    private val currentChatProtected: (Long) -> Boolean?,
    private val heartbeatIntervalMillis: Long = 10_000L,
) {
    suspend fun scan(
        request: ArchiveScanRequest,
        onTaskCreated: (RestoredArchiveTask) -> Unit = {},
    ): ArchiveScanResult {
        require(request.contentKinds.isNotEmpty())
        val protectedAtStart = request.protectedContent || currentChatProtected(request.chatId) == true
        var protectedObserved = protectedAtStart
        val now = System.currentTimeMillis()
        val jobId = UUID.randomUUID().toString()
        val runToken = UUID.randomUUID().toString()
        val codec = AndroidKeystoreSensitiveValueCodec()
        fun encrypted(field: String, value: String) = codec.encrypt(
            value.toByteArray(Charsets.UTF_8),
            SensitiveFieldAad.forRecord(jobId, field, jobId),
        )
        val account = AccountEntity(
            accountLocalId = request.accountLocalId,
            lastAuthenticatedAtEpochMillis = now,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now,
        )
        val job = ExportJobEntity(
            jobId = jobId,
            accountLocalId = request.accountLocalId,
            chatId = request.chatId,
            encryptedChatTitle = encrypted("chat-title", request.chatTitle),
            rangeStartEpochSeconds = request.minDateInclusive?.toLong(),
            rangeEndEpochSeconds = request.maxDateInclusive?.toLong(),
            includedTypeFlags = request.contentKinds.fold(0L) { bits, kind -> bits or (1L shl kind.ordinal) },
            encryptedTargetTreeUri = encrypted("target-tree-uri", request.targetTreeUri.toString()),
            outputMode = request.outputMode,
            networkPolicy = request.networkPolicy,
            requiresCharging = request.requiresCharging,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now,
        )
        val senderKind = when (request.sender) {
            is SenderRef.User -> SenderKind.USER
            is SenderRef.Chat -> SenderKind.CHAT
        }
        val senderSelection = JobSenderSelectionEntity(
            jobId = jobId,
            senderId = request.sender.stableId,
            senderKind = senderKind,
            encryptedDisplayName = request.senderDisplayName?.takeIf(String::isNotBlank)?.let {
                encrypted("sender-display-name", it)
            },
        )
        store.createJob(account, job, listOf(senderSelection))
        var incrementalHighWater: Long? = null
        var incrementalAnchors: List<Long> = emptyList()
        var activeSeriesId: String? = null
        var lastSeriesSuccessAt: Long? = null
        if (request.keepSavingNewContent) {
            val flags = job.includedTypeFlags
            val policy = if (request.outputMode == OutputMode.FOLDER_AND_ZIP) {
                ZipPackagingPolicy.INDEPENDENT_VOLUMES
            } else ZipPackagingPolicy.SINGLE_ZIP
            val volumeLimit = DEFAULT_VOLUME_BYTES.takeIf { policy == ZipPackagingPolicy.INDEPENDENT_VOLUMES }
            val seriesStore = ArchiveSeriesStore(database)
            val compatible = database.archiveSeriesDao().forChat(request.accountLocalId, request.chatId)
                .firstOrNull { candidate ->
                    candidate.senderId == request.sender.stableId && candidate.senderKind == senderKind &&
                        candidate.includedTypeFlags == flags && candidate.outputMode == request.outputMode &&
                        candidate.matchesBaselineRange(request.minDateInclusive, request.maxDateInclusive) &&
                        candidate.zipPackagingPolicy == policy && candidate.zipVolumeLimitBytes == volumeLimit &&
                        candidate.networkPolicy == request.networkPolicy &&
                        candidate.requiresCharging == request.requiresCharging &&
                        runCatching {
                            codec.decrypt(
                                candidate.encryptedTargetTreeUri,
                                SensitiveFieldAad.forRecord(candidate.seriesId, "target-tree-uri", candidate.seriesId),
                            ).toString(Charsets.UTF_8) == request.targetTreeUri.toString()
                        }.getOrDefault(false)
                }
            val seriesId = compatible?.seriesId ?: UUID.randomUUID().toString()
            activeSeriesId = seriesId
            lastSeriesSuccessAt = compatible?.updatedAtEpochMillis
            if (compatible == null) seriesStore.create(ArchiveSeriesEntity(
                seriesId = seriesId,
                accountLocalId = request.accountLocalId,
                chatId = request.chatId,
                encryptedChatTitle = codec.encrypt(
                    request.chatTitle.toByteArray(),
                    SensitiveFieldAad.forRecord(seriesId, "chat-title", seriesId),
                ),
                senderId = request.sender.stableId,
                senderKind = senderKind,
                includedTypeFlags = flags,
                baselineRangeStartEpochSeconds = request.minDateInclusive?.toLong(),
                baselineRangeEndEpochSeconds = request.maxDateInclusive?.toLong(),
                encryptedTargetTreeUri = codec.encrypt(
                    request.targetTreeUri.toString().toByteArray(),
                    SensitiveFieldAad.forRecord(seriesId, "target-tree-uri", seriesId),
                ),
                outputMode = request.outputMode,
                zipPackagingPolicy = policy,
                zipVolumeLimitBytes = volumeLimit,
                networkPolicy = request.networkPolicy,
                requiresCharging = request.requiresCharging,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            ))
            val currentSeries = requireNotNull(seriesStore.get(request.accountLocalId, seriesId))
            seriesStore.claimBatch(request.accountLocalId, seriesId, currentSeries.version, jobId, now)
            try {
                require(database.exportJobDao().attachArchiveSeries(jobId, seriesId, policy, volumeLimit, now) == 1)
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    releasePendingSeries(request.accountLocalId, seriesId, jobId)
                }
                throw error
            }
            incrementalHighWater = currentSeries.committedHighWaterMessageId
            incrementalAnchors = seriesStore.anchors(request.accountLocalId, seriesId)
        }
        try {
            onTaskCreated(RestoredArchiveTask(jobId, JobState.CREATED, null, 0, 0, runToken))
            check(store.claimJob(jobId, JobState.CREATED, runToken, now)) { "Unable to claim new scan task" }
            store.transitionJob(jobId, JobState.SCANNING, runToken, now = now)
            backgroundStore.checkpointGateEvidence(
                request.accountLocalId, jobId, runToken,
                protectedObserved = protectedAtStart,
                // Runtime evidence is deliberately job-local. Starting a protected task means
                // "attempt it and verify every output", not "trust every protected chat".
                approved = protectedAtStart,
                evidenceAtEpochMillis = now.takeIf { protectedAtStart },
                now = System.currentTimeMillis(),
            )
            onTaskCreated(RestoredArchiveTask(jobId, JobState.SCANNING, null, 0, 0, runToken))
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                activeSeriesId?.let { releasePendingSeries(request.accountLocalId, it, jobId) }
            }
            throw error
        }
        try {
            val (summary, readiness) = scanWithHeartbeat(
                jobId,
                runToken,
                guard = {
                    val protectedNow = request.protectedContent || currentChatProtected(request.chatId) == true
                    protectedObserved = protectedObserved || protectedNow
                    val checkpointAt = System.currentTimeMillis()
                    backgroundStore.checkpointGateEvidence(
                        request.accountLocalId, jobId, runToken,
                        protectedObserved = protectedObserved,
                        approved = protectedObserved,
                        evidenceAtEpochMillis = checkpointAt.takeIf { protectedObserved },
                        now = checkpointAt,
                    )
                    true
                },
            ) {
                val scanned = scanner.scan(
                    jobId,
                    MessageScanFilter(
                        chatId = request.chatId,
                        sender = request.sender,
                        minDateInclusive = request.minDateInclusive.takeIf { incrementalHighWater == null },
                        maxDateInclusive = request.maxDateInclusive.takeIf { incrementalHighWater == null },
                        contentKinds = request.contentKinds,
                        minimumMessageIdExclusive = incrementalHighWater,
                        committedMessageAnchors = incrementalAnchors,
                    ),
                    runToken,
                )
                val protectedAfterScan = request.protectedContent || currentChatProtected(request.chatId) == true
                protectedObserved = protectedObserved || protectedAfterScan
                val checkpointAt = System.currentTimeMillis()
                backgroundStore.checkpointGateEvidence(
                    request.accountLocalId, jobId, runToken,
                    protectedObserved = protectedObserved,
                    approved = protectedObserved,
                    evidenceAtEpochMillis = checkpointAt.takeIf { protectedObserved },
                    now = checkpointAt,
                )
                store.transitionJob(jobId, JobState.PROBING, runToken, now = System.currentTimeMillis())
                onTaskCreated(RestoredArchiveTask(jobId, JobState.PROBING, null, scanned.matchedItems, scanned.visitedItems, runToken))
                scanned to SpaceReadinessEvaluator().evaluate(
                    estimate = scanned.spaceEstimate,
                    appCapacity = AppSpaceProbe(context).probe(),
                    targetCapacity = SafCapacityProbe().probe(context.contentResolver, request.targetTreeUri),
                    outputMode = request.outputMode,
                )
            }
            // The summary screen may remain open for minutes. Release the short lease while the
            // user decides, then reclaim it atomically in markReady().
            if (summary.matchedItems == 0L && incrementalHighWater != null && activeSeriesId != null) {
                val seriesStore = ArchiveSeriesStore(database)
                val currentSeries = requireNotNull(seriesStore.get(request.accountLocalId, activeSeriesId!!))
                check(seriesStore.commitNoChanges(
                    request.accountLocalId,
                    activeSeriesId!!,
                    currentSeries.version,
                    jobId,
                    incrementalHighWater!!,
                    seriesStore.anchors(request.accountLocalId, activeSeriesId!!),
                    System.currentTimeMillis(),
                ))
                store.transitionJob(jobId, JobState.CANCELLED, runToken, now = System.currentTimeMillis())
                onTaskCreated(RestoredArchiveTask(jobId, JobState.CANCELLED, null, 0, summary.visitedItems))
                return ArchiveScanResult(
                    jobId, request.chatId, runToken, summary, readiness, protectedObserved,
                    incremental = true, noNewContent = true, lastSuccessEpochMillis = lastSeriesSuccessAt,
                )
            }
            store.transitionJob(jobId, JobState.PAUSED_USER, runToken, now = System.currentTimeMillis())
            onTaskCreated(
                RestoredArchiveTask(
                    jobId, JobState.PAUSED_USER, JobState.PROBING,
                    summary.matchedItems, summary.visitedItems,
                ),
            )
            return ArchiveScanResult(
                jobId, request.chatId, runToken, summary, readiness, protectedObserved,
                incremental = request.keepSavingNewContent,
                lastSuccessEpochMillis = lastSeriesSuccessAt,
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                pauseIfOwned(jobId, runToken)
                activeSeriesId?.let { releasePendingSeries(request.accountLocalId, it, jobId) }
            }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                pauseIfOwned(jobId, runToken)
                activeSeriesId?.let { releasePendingSeries(request.accountLocalId, it, jobId) }
            }
            throw error
        }
    }

    private suspend fun <T> scanWithHeartbeat(
        jobId: String,
        runToken: String,
        guard: suspend () -> Boolean,
        block: suspend () -> T,
    ): T =
        coroutineScope {
            val leaseLost = CompletableDeferred<Unit>()
            val work = async { block() }
            val heartbeat = launch {
                while (isActive) {
                    delay(heartbeatIntervalMillis)
                    if (!guard()) {
                        work.cancel()
                        leaseLost.complete(Unit)
                        return@launch
                    }
                    if (!store.heartbeat(jobId, runToken, System.currentTimeMillis())) {
                        leaseLost.complete(Unit)
                        return@launch
                    }
                }
            }
            try {
                select {
                    work.onAwait { it }
                    leaseLost.onAwait {
                        work.cancel()
                        throw ScanLeaseLostException()
                    }
                }
            } finally {
                heartbeat.cancel()
                work.cancel()
            }
        }

    private suspend fun pauseIfOwned(jobId: String, runToken: String) {
        runCatching {
            val job = store.getJob(jobId) ?: return
            if (job.ownerRunToken == runToken && job.state in setOf(JobState.SCANNING, JobState.PROBING)) {
                store.transitionJob(jobId, JobState.PAUSED_USER, runToken, now = System.currentTimeMillis())
            }
        }
    }

    private suspend fun releasePendingSeries(accountLocalId: String, seriesId: String, jobId: String) {
        val seriesStore = ArchiveSeriesStore(database)
        val current = seriesStore.get(accountLocalId, seriesId) ?: return
        if (current.pendingJobId == jobId) {
            check(seriesStore.releaseBatch(accountLocalId, seriesId, current.version, jobId, System.currentTimeMillis()))
        }
    }

    suspend fun markReady(result: ArchiveScanResult) {
        val protectedNow = result.protectedContent || currentChatProtected(result.chatId) == true
        val current = requireNotNull(store.getJob(result.jobId))
        val token = when {
            current.state == JobState.PROBING && current.ownerRunToken == result.runToken -> result.runToken
            current.state in setOf(JobState.PAUSED_USER, JobState.INTERRUPTED) &&
                current.resumeFromState == JobState.PROBING -> {
                val resumedToken = UUID.randomUUID().toString()
                check(store.claimJob(current.jobId, current.state, resumedToken, System.currentTimeMillis()))
                store.transitionJob(current.jobId, JobState.PROBING, resumedToken, now = System.currentTimeMillis())
                resumedToken
            }
            else -> throw com.wangzexiang.quncang.jobs.ConcurrentJobMutationException()
        }
        try {
            val observed = current.protectedObserved || protectedNow
            val evidenceAt = System.currentTimeMillis()
            backgroundStore.checkpointGateEvidence(
                current.accountLocalId, result.jobId, token,
                protectedObserved = observed,
                approved = observed,
                evidenceAtEpochMillis = evidenceAt.takeIf { observed },
                now = evidenceAt,
            )
            val refreshed = requireNotNull(backgroundStore.get(current.accountLocalId, result.jobId))
            backgroundStore.markReady(
                current.accountLocalId, result.jobId, token, refreshed.gateEvidenceVersion,
                System.currentTimeMillis(),
            )
        } catch (error: Throwable) {
            pauseIfOwned(result.jobId, token)
            throw error
        }
    }

    suspend fun scheduleReady(jobId: String, accountLocalId: String): Boolean {
        val job = backgroundStore.get(accountLocalId, jobId) ?: return false
        if (job.state != JobState.READY) return false
        val scheduled = runCatching { ExportScheduler.schedule(context, job) }.getOrDefault(false)
        if (!scheduled) ExportRecoveryWorker.enqueue(context, initialDelayMillis = 0)
        return scheduled
    }

    suspend fun cancelTask(task: RestoredArchiveTask?): Boolean {
        task ?: return true
        val job = store.getJob(task.jobId) ?: return true
        if (job.state in com.wangzexiang.quncang.jobs.model.JobTransitionPolicy.terminalStates) return true
        if (!isSetupManagedJob(job)) return false
        val now = System.currentTimeMillis()
        val token = when {
            task.runToken != null && job.ownerRunToken == task.runToken -> task.runToken
            job.ownerRunToken == null || (job.ownerLeaseUntilEpochMillis ?: Long.MIN_VALUE) < now ->
                UUID.randomUUID().toString().also { token ->
                    if (!store.claimJob(job.jobId, job.state, token, now)) return false
                }
            else -> return false // Never cancel a worker owned by another live process/run.
        }
        return runCatching {
            store.transitionJob(job.jobId, JobState.CANCELLED, token, now = System.currentTimeMillis())
            job.seriesId?.let { seriesId ->
                val seriesStore = ArchiveSeriesStore(database)
                val current = seriesStore.get(job.accountLocalId, seriesId)
                if (current?.pendingJobId == job.jobId) {
                    check(seriesStore.releaseBatch(
                        job.accountLocalId, seriesId, current.version, job.jobId, System.currentTimeMillis(),
                    ))
                }
            }
        }.isSuccess
    }

    suspend fun incrementalPreset(accountLocalId: String, jobId: String): IncrementalArchivePreset? {
        val job = store.getJob(jobId) ?: return null
        if (job.accountLocalId != accountLocalId) return null
        val seriesId = job.seriesId ?: return null
        val series = ArchiveSeriesStore(database).get(accountLocalId, seriesId) ?: return null
        if (series.pendingJobId != null || series.committedHighWaterMessageId == null) return null
        val codec = AndroidKeystoreSensitiveValueCodec()
        fun decrypt(value: com.wangzexiang.quncang.jobs.security.EncryptedValue, field: String): String {
            val plaintext = codec.decrypt(value, SensitiveFieldAad.forRecord(seriesId, field, seriesId))
            return try { plaintext.toString(Charsets.UTF_8) } finally { plaintext.fill(0) }
        }
        val target = runCatching { Uri.parse(decrypt(series.encryptedTargetTreeUri, "target-tree-uri")) }
            .getOrNull()?.takeIf { it.scheme == "content" }
        val targetValid = target != null && context.contentResolver.persistedUriPermissions.any { permission ->
            permission.isWritePermission && permission.uri.toString() == target.toString()
        }
        val sender = when (series.senderKind) {
            SenderKind.USER -> series.senderId?.let(SenderRef::User)
            SenderKind.CHAT -> series.senderId?.let(SenderRef::Chat)
            else -> null
        } ?: return null
        val title = series.encryptedChatTitle?.let {
            runCatching { decrypt(it, "chat-title") }.getOrNull()
        }.orEmpty().ifBlank { "Telegram 群聊" }
        return IncrementalArchivePreset(
            seriesId = seriesId,
            chatId = series.chatId,
            chatTitle = title,
            sender = sender,
            minDateInclusive = series.baselineRangeStartEpochSeconds,
            maxDateInclusive = series.baselineRangeEndEpochSeconds,
            contentKinds = MessageContentKind.entries.filterTo(linkedSetOf()) { kind ->
                series.includedTypeFlags and (1L shl kind.ordinal) != 0L
            },
            outputMode = series.outputMode,
            targetTreeUri = target,
            targetPermissionValid = targetValid,
            networkPolicy = series.networkPolicy,
            requiresCharging = series.requiresCharging,
        )
    }

    suspend fun restoreAll(accountLocalId: String): List<RestoredArchiveTask> {
        val restored = mutableListOf<com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity>()
        var cursor = JobPageCursor()
        while (true) {
            val page = backgroundStore.pageNonTerminal(accountLocalId, cursor, 100)
            if (page.isEmpty()) break
            restored += page.filter(::isSetupManagedJob)
            val last = page.last()
            cursor = JobPageCursor(last.updatedAtEpochMillis, last.jobId)
            if (page.size < 100) break
        }
        return restored.sortedWith(compareByDescending<com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity> {
            it.updatedAtEpochMillis
        }.thenByDescending { it.jobId }).map {
            RestoredArchiveTask(it.jobId, it.state, it.resumeFromState, it.scannedItems, it.scanVisitedItems)
        }
    }

    suspend fun restoreLatest(accountLocalId: String): RestoredArchiveTask? = restoreAll(accountLocalId).firstOrNull()

    /** Continues a setup-owned scan checkpoint, or rebuilds its already completed summary. */
    suspend fun resumeSetup(
        task: RestoredArchiveTask,
        onTaskChanged: (RestoredArchiveTask) -> Unit = {},
    ): RestoredArchiveSetup? {
        var job = store.getJob(task.jobId) ?: return null
        if (!isSetupManagedJob(job)) return null
        return when (job.resumeFromState ?: job.state) {
            JobState.PROBING -> {
                ensurePendingSeriesOwned(job)
                try {
                    restoredSetup(job, task)
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { releasePendingSeriesFor(job) }
                    throw cancelled
                } catch (error: Throwable) {
                    withContext(NonCancellable) { releasePendingSeriesFor(job) }
                    throw error
                }
            }
            JobState.SCANNING -> {
                val claimedSeries = ensurePendingSeriesOwned(job)
                val token = UUID.randomUUID().toString()
                val claimedAt = System.currentTimeMillis()
                if (!store.claimJob(job.jobId, job.state, token, claimedAt)) {
                    if (claimedSeries) withContext(NonCancellable) { releasePendingSeriesFor(job) }
                    error("Unable to reclaim saved scan task")
                }
                if (job.state != JobState.SCANNING) {
                    store.transitionJob(job.jobId, JobState.SCANNING, token, now = claimedAt)
                }
                job = requireNotNull(store.getJob(job.jobId))
                onTaskChanged(
                    RestoredArchiveTask(
                        job.jobId, JobState.SCANNING, null,
                        job.scannedItems, job.scanVisitedItems, token,
                    ),
                )
                try {
                    val selection = database.failedItemRetryDao().senderSelectionsAfter(
                        job.accountLocalId, job.jobId, "", Long.MIN_VALUE, 2,
                    ).singleOrNull() ?: error("Saved scan sender is unavailable")
                    val sender = when (selection.senderKind) {
                        SenderKind.USER -> SenderRef.User(selection.senderId)
                        SenderKind.CHAT -> SenderRef.Chat(selection.senderId)
                        else -> error("Saved scan sender kind is unavailable")
                    }
                    val target = decryptTarget(job)
                    val kinds = contentKinds(job)
                    val committedHighWater = job.seriesId?.let { seriesId ->
                        ArchiveSeriesStore(database).get(job.accountLocalId, seriesId)?.committedHighWaterMessageId
                    }
                    val committedAnchors = job.seriesId?.let { seriesId ->
                        ArchiveSeriesStore(database).anchors(job.accountLocalId, seriesId)
                    }.orEmpty()
                    val summary = scanWithHeartbeat(job.jobId, token, guard = { true }) {
                        scanner.scan(
                            job.jobId,
                            MessageScanFilter(
                                chatId = job.chatId,
                                sender = sender,
                                minDateInclusive = job.rangeStartEpochSeconds?.toInt().takeIf { committedHighWater == null },
                                maxDateInclusive = job.rangeEndEpochSeconds?.toInt().takeIf { committedHighWater == null },
                                contentKinds = kinds,
                                minimumMessageIdExclusive = committedHighWater,
                                committedMessageAnchors = committedAnchors,
                            ),
                            token,
                        )
                    }
                    val resumedSeriesId = job.seriesId
                    if (summary.matchedItems == 0L && committedHighWater != null && resumedSeriesId != null) {
                        val seriesStore = ArchiveSeriesStore(database)
                        val currentSeries = requireNotNull(seriesStore.get(job.accountLocalId, resumedSeriesId))
                        check(seriesStore.commitNoChanges(
                            job.accountLocalId,
                            resumedSeriesId,
                            currentSeries.version,
                            job.jobId,
                            committedHighWater,
                            seriesStore.anchors(job.accountLocalId, resumedSeriesId),
                            System.currentTimeMillis(),
                        ))
                        store.transitionJob(job.jobId, JobState.CANCELLED, token, now = System.currentTimeMillis())
                        val completed = RestoredArchiveTask(
                            job.jobId, JobState.CANCELLED, null,
                            summary.matchedItems, summary.visitedItems,
                        )
                        onTaskChanged(completed)
                        val readiness = SpaceReadinessEvaluator().evaluate(
                            estimate = summary.spaceEstimate,
                            appCapacity = AppSpaceProbe(context).probe(),
                            targetCapacity = SafCapacityProbe().probe(context.contentResolver, target),
                            outputMode = job.outputMode,
                        )
                        return RestoredArchiveSetup(
                            task = completed,
                            result = ArchiveScanResult(
                                job.jobId, job.chatId, token, summary, readiness,
                                job.protectedObserved, incremental = true, noNewContent = true,
                            ),
                            outputMode = job.outputMode,
                            contentKinds = kinds,
                            targetTreeUri = target,
                        )
                    }
                    store.transitionJob(job.jobId, JobState.PROBING, token, now = System.currentTimeMillis())
                    val readiness = SpaceReadinessEvaluator().evaluate(
                        estimate = summary.spaceEstimate,
                        appCapacity = AppSpaceProbe(context).probe(),
                        targetCapacity = SafCapacityProbe().probe(context.contentResolver, target),
                        outputMode = job.outputMode,
                    )
                    store.transitionJob(job.jobId, JobState.PAUSED_USER, token, now = System.currentTimeMillis())
                    val paused = RestoredArchiveTask(
                        job.jobId, JobState.PAUSED_USER, JobState.PROBING,
                        summary.matchedItems, summary.visitedItems,
                    )
                    onTaskChanged(paused)
                    RestoredArchiveSetup(
                        task = paused,
                        result = ArchiveScanResult(
                            job.jobId, job.chatId, token, summary, readiness, job.protectedObserved,
                        ),
                        outputMode = job.outputMode,
                        contentKinds = kinds,
                        targetTreeUri = target,
                    )
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        pauseIfOwned(job.jobId, token)
                        releasePendingSeriesFor(job)
                    }
                    throw cancelled
                } catch (error: Throwable) {
                    withContext(NonCancellable) {
                        pauseIfOwned(job.jobId, token)
                        releasePendingSeriesFor(job)
                    }
                    throw error
                }
            }
            else -> null
        }
    }

    /** Reclaims a released setup batch, but never steals a series from a different job. */
    private suspend fun ensurePendingSeriesOwned(job: ExportJobEntity): Boolean {
        val seriesId = job.seriesId ?: return false
        val seriesStore = ArchiveSeriesStore(database)
        val current = seriesStore.get(job.accountLocalId, seriesId)
            ?: throw ArchiveSeriesBusyException()
        return when (current.pendingJobId) {
            job.jobId -> false
            null -> {
                seriesStore.claimBatch(
                    job.accountLocalId, seriesId, current.version, job.jobId,
                    System.currentTimeMillis(),
                )
                true
            }
            else -> throw ArchiveSeriesBusyException()
        }
    }

    private suspend fun releasePendingSeriesFor(job: ExportJobEntity) {
        val seriesId = job.seriesId ?: return
        releasePendingSeries(job.accountLocalId, seriesId, job.jobId)
    }

    /** Rebuilds a completed scan summary and performs a fresh capacity probe after process death. */
    suspend fun restoreLatestSetup(accountLocalId: String): RestoredArchiveSetup? {
        val task = restoreLatest(accountLocalId) ?: return null
        if ((task.resumeFromState ?: task.state) != JobState.PROBING) return null
        val job = store.getJob(task.jobId) ?: return null
        return restoredSetup(job, task)
    }

    private fun decryptTarget(job: ExportJobEntity): Uri {
        val plaintext = AndroidKeystoreSensitiveValueCodec().decrypt(
            job.encryptedTargetTreeUri,
            SensitiveFieldAad.forRecord(job.jobId, "target-tree-uri", job.jobId),
        )
        return try {
            Uri.parse(plaintext.toString(Charsets.UTF_8)).also { require(it.scheme == "content") }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun contentKinds(job: ExportJobEntity): Set<MessageContentKind> =
        MessageContentKind.entries.filterTo(linkedSetOf()) { kind ->
            job.includedTypeFlags and (1L shl kind.ordinal) != 0L
        }

    private fun restoredSetup(job: ExportJobEntity, task: RestoredArchiveTask): RestoredArchiveSetup {
        val target = decryptTarget(job)
        val media = SizedBytes(ByteCount(job.expectedBytes), job.unknownSizeItems)
        val summary = MessageScanSummary(
            visitedItems = job.scanVisitedItems,
            matchedItems = job.scannedItems,
            textItems = job.textItems,
            photoItems = job.photoItems,
            videoItems = job.videoItems,
            documentItems = job.documentItems,
            otherItems = job.otherItems,
            mediaBytes = media,
            spaceEstimate = SpaceEstimator().estimate(SpaceEstimateInput(media, job.scannedItems)),
        )
        val readiness = SpaceReadinessEvaluator().evaluate(
            estimate = summary.spaceEstimate,
            appCapacity = AppSpaceProbe(context).probe(),
            targetCapacity = SafCapacityProbe().probe(context.contentResolver, target),
            outputMode = job.outputMode,
        )
        return RestoredArchiveSetup(
            task = task,
            result = ArchiveScanResult(
                jobId = job.jobId,
                chatId = job.chatId,
                runToken = "restored",
                summary = summary,
                readiness = readiness,
                protectedContent = job.protectedObserved,
            ),
            outputMode = job.outputMode,
            contentKinds = contentKinds(job),
            targetTreeUri = target,
        )
    }

    fun clearAndClose(): Boolean = runCatching {
        check(AppJobDatabaseRuntime.closeAndDelete(context))
        AndroidKeystoreSensitiveValueCodec().deleteKey()
    }.isSuccess

    companion object {
        private const val DEFAULT_VOLUME_BYTES = 2L * 1024 * 1024 * 1024
        fun create(
            context: Context,
            messages: TelegramMessageService,
            currentChatProtected: (Long) -> Boolean? = { null },
        ): ArchiveScanCoordinator {
            val app = context.applicationContext
            val database = AppJobDatabaseRuntime.get(app)
            val store = RoomJobStore(database)
            val codec = AndroidKeystoreSensitiveValueCodec()
            return ArchiveScanCoordinator(
                context = app,
                database = database,
                store = store,
                backgroundStore = BackgroundJobStore(database),
                scanner = MessageScanner(messages, store, EncryptedScannedMessageMapper(codec)),
                currentChatProtected = currentChatProtected,
            )
        }
    }
}
