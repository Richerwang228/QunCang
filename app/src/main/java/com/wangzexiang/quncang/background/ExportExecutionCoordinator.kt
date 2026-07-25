package com.wangzexiang.quncang.background

import android.content.Context
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.OwnedExecution
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.session.TelegramSessionRuntime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ExportExecutionContext(
    val appContext: Context,
    val job: ExportJobEntity,
    val owned: OwnedExecution,
    val session: TelegramSessionRuntime.SessionReference,
)

sealed interface ExportPipelineResult {
    data class Finished(val state: JobState) : ExportPipelineResult {
        init { require(state == JobState.COMPLETED || state == JobState.PARTIAL) }
    }
    data class Retry(val retryAtEpochMillis: Long) : ExportPipelineResult
    data class Paused(val reason: ResourcePauseReason) : ExportPipelineResult
    data class Failed(val failureCode: com.wangzexiang.quncang.jobs.model.FailureCode) : ExportPipelineResult
}

fun interface ExportPipeline {
    suspend fun run(context: ExportExecutionContext): ExportPipelineResult
}

data class ResourceSnapshot(
    val connected: Boolean,
    val unmetered: Boolean,
    val charging: Boolean,
    val thermalSevere: Boolean,
    val storageReady: Boolean,
)

fun interface ResourceSnapshotProvider { fun snapshot(): ResourceSnapshot }

object ExportResourcePolicy {
    fun blockingReason(job: ExportJobEntity, value: ResourceSnapshot): ResourcePauseReason? = when {
        !value.storageReady -> ResourcePauseReason.STORAGE
        value.thermalSevere -> ResourcePauseReason.THERMAL
        !value.connected -> ResourcePauseReason.NETWORK_POLICY
        job.networkPolicy == NetworkPolicy.UNMETERED && !value.unmetered -> ResourcePauseReason.NETWORK_POLICY
        job.requiresCharging && !value.charging -> ResourcePauseReason.CHARGING_REQUIRED
        else -> null
    }
}

/** Account-wide Telegram flood wait; one 429 stops sibling item launches instead of amplifying it. */
class AccountFloodWaitRegistry {
    private val mutex = Mutex()
    private val deadlines = mutableMapOf<String, Long>()
    suspend fun extend(accountLocalId: String, retryAtEpochMillis: Long) = mutex.withLock {
        deadlines[accountLocalId] = maxOf(deadlines[accountLocalId] ?: Long.MIN_VALUE, retryAtEpochMillis)
    }
    suspend fun retryAt(accountLocalId: String): Long? = mutex.withLock { deadlines[accountLocalId] }
    suspend fun awaitPermit(accountLocalId: String, clock: () -> Long = System::currentTimeMillis) {
        while (true) {
            val remaining = (retryAt(accountLocalId) ?: return) - clock()
            if (remaining <= 0) return
            delay(remaining.coerceAtMost(60_000L))
        }
    }
}

class ExportRetryPolicy {
    fun permits(retryNumber: Int): Boolean = retryNumber in 1..MAX_RETRIES

    /** retryNumber is one-based: the first, second and final retry are 5s, 30s and 2m. */
    fun delayMillis(retryNumber: Int): Long {
        require(permits(retryNumber))
        return RETRY_DELAYS_MILLIS[retryNumber - 1]
    }

    companion object {
        const val MAX_RETRIES = 3
        private val RETRY_DELAYS_MILLIS = longArrayOf(5_000L, 30_000L, 120_000L)
    }
}

/**
 * Unified owner for JobService and foreground-service runs. A process-global mutex intentionally
 * limits v1 to one execution so process network binding can never leak across simultaneous jobs.
 */
class ExportExecutionCoordinator(
    private val appContext: Context,
    private val store: BackgroundJobStore,
    private val sessionRuntime: TelegramSessionRuntime,
    private val pipeline: ExportPipeline,
    private val resources: ResourceSnapshotProvider,
    private val onSuccessfulCompletion: suspend (OwnedExecution) -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val heartbeatMillis: Long = 10_000,
    private val executionDeadlineMillis: Long = DEFAULT_EXECUTION_DEADLINE_MILLIS,
) {
    init { require(heartbeatMillis > 0 && executionDeadlineMillis > heartbeatMillis) }

    suspend fun run(
        accountLocalId: String,
        jobId: String,
        expectedExecutionGeneration: Long,
        backend: ExecutionBackend,
    ): Boolean =
        processExecutionMutex.withLock {
            val before = store.get(accountLocalId, jobId) ?: return@withLock false
            sessionRuntime.requireAccount(accountLocalId)
            val runToken = UUID.randomUUID().toString()
            val owned = store.claimReady(
                accountLocalId, jobId, backend, runToken, clock(), expectedExecutionGeneration,
            ) ?: return@withLock false
            ExportResourcePolicy.blockingReason(before, resources.snapshot())?.let { reason ->
                pauseForRecoverableCondition(owned, JobState.DOWNLOADING, reason)
                return@withLock false
            }
            val reference = sessionRuntime.retain("export-${owned.jobId}-${owned.generation}", accountLocalId)
            try {
                executeOwned(owned, reference, safeDeadline(clock(), executionDeadlineMillis))
            } finally {
                reference.close()
            }
        }

    private suspend fun executeOwned(
        owned: OwnedExecution,
        reference: TelegramSessionRuntime.SessionReference,
        deadlineEpochMillis: Long,
    ): Boolean = coroutineScope {
        val job = store.get(owned.accountLocalId, owned.jobId) ?: return@coroutineScope false
        val pipelineWork = async {
            try { pipeline.run(ExportExecutionContext(appContext, job, owned, reference)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Throwable) {
                ExportPipelineResult.Failed(com.wangzexiang.quncang.jobs.model.FailureCode.INTERNAL)
            }
        }
        val stop = CompletableDeferred<MonitorStop>()
        val monitor = async {
            while (isActive) {
                delay(heartbeatMillis)
                if (clock() >= deadlineEpochMillis) {
                    return@async stop.complete(MonitorStop.Deadline)
                }
                val current = store.get(owned.accountLocalId, owned.jobId)
                    ?: return@async stop.complete(MonitorStop.LeaseLost)
                val action = current.requestedAction.takeIf {
                    current.requestedActionGeneration == owned.generation
                }
                if (action == RequestedAction.PAUSE || action == RequestedAction.CANCEL) {
                    return@async stop.complete(MonitorStop.Action(action))
                }
                val resource = ExportResourcePolicy.blockingReason(current, resources.snapshot())
                if (resource != null) return@async stop.complete(MonitorStop.Resource(resource))
                if (!store.heartbeat(owned, clock())) return@async stop.complete(MonitorStop.LeaseLost)
            }
        }
        try {
            select {
                pipelineWork.onAwait { result -> finishPipeline(owned, result) }
                stop.onAwait { reason ->
                    pipelineWork.cancelAndJoin()
                    when (reason) {
                        is MonitorStop.Action -> {
                            if (reason.action == RequestedAction.CANCEL) {
                                // Cancellation is already terminal and has revoked this lease in
                                // one database statement. A stale worker must not clear the
                                // durable CANCEL marker while winding down.
                                store.stop(owned, JobState.CANCELLED, null, null, ExecutionStopReason.USER_CANCELLED, clock())
                            } else {
                                store.acknowledgeAction(owned, reason.action, clock())
                                val current = store.get(owned.accountLocalId, owned.jobId)
                                store.stop(owned, JobState.PAUSED_USER, current?.state, null, ExecutionStopReason.USER_PAUSED, clock())
                            }
                        }
                        is MonitorStop.Resource -> {
                            val current = store.get(owned.accountLocalId, owned.jobId)
                            pauseForRecoverableCondition(owned, current?.state, reason.reason)
                        }
                        MonitorStop.Deadline -> {
                            val current = store.get(owned.accountLocalId, owned.jobId)
                            store.stop(
                                owned, JobState.PAUSED_RESOURCE, current?.state,
                                ResourcePauseReason.EXECUTION_DEADLINE,
                                ExecutionStopReason.PREEMPTED, clock(),
                            )
                        }
                        MonitorStop.LeaseLost -> Unit
                    }
                    false
                }
            }
        } catch (cancelled: CancellationException) {
            pipelineWork.cancelAndJoin()
            withContext(NonCancellable) {
                val current = store.get(owned.accountLocalId, owned.jobId)
                store.stop(
                    owned, JobState.PAUSED_RESOURCE, current?.state,
                    ResourcePauseReason.BACKEND_STOPPED, ExecutionStopReason.PREEMPTED, clock(),
                )
            }
            throw cancelled
        } finally {
            monitor.cancelAndJoin()
        }
    }

    private suspend fun finishPipeline(owned: OwnedExecution, result: ExportPipelineResult): Boolean {
        val current = store.get(owned.accountLocalId, owned.jobId) ?: return false
        return when (result) {
            is ExportPipelineResult.Finished -> {
                val stopped = store.stop(
                    owned, result.state, null, null, ExecutionStopReason.COMPLETED, clock(),
                )
                if (stopped) TempCleanupWorker.enqueueForJob(appContext, owned.jobId)
                if (!stopped || result.state != JobState.COMPLETED) stopped
                else runCatching { onSuccessfulCompletion(owned) }.getOrDefault(false)
            }
            is ExportPipelineResult.Paused -> store.stop(
                owned,
                when (result.reason) {
                    ResourcePauseReason.PERMISSION_REQUIRED -> JobState.PAUSED_PERMISSION
                    ResourcePauseReason.AUTH_REQUIRED -> JobState.PAUSED_AUTH
                    else -> JobState.PAUSED_RESOURCE
                },
                current.state, result.reason, ExecutionStopReason.CONSTRAINTS, clock(),
            ).also { stopped ->
                if (stopped && result.reason in setOf(
                        ResourcePauseReason.NETWORK_POLICY,
                        ResourcePauseReason.CHARGING_REQUIRED,
                    )
                ) {
                    store.get(owned.accountLocalId, owned.jobId)?.let {
                        ExportRecoveryWorker.enqueueCondition(appContext, it)
                    }
                }
            }
            is ExportPipelineResult.Retry -> store.stop(
                owned, JobState.PAUSED_RESOURCE, current.state, ResourcePauseReason.NETWORK_POLICY,
                ExecutionStopReason.CONSTRAINTS, clock(),
            ).also { stopped ->
                if (stopped) ExportRecoveryWorker.enqueueRetry(
                    appContext, owned.accountLocalId, owned.jobId, owned.generation, result.retryAtEpochMillis,
                    current.networkPolicy, current.requiresCharging,
                )
            }
            is ExportPipelineResult.Failed -> store.stop(
                owned, JobState.FAILED, null, null, ExecutionStopReason.FAILED, clock(),
            ).also { if (it) TempCleanupWorker.enqueueForJob(appContext, owned.jobId) }
        }
    }

    private suspend fun pauseForRecoverableCondition(
        owned: OwnedExecution,
        resumeFrom: JobState?,
        reason: ResourcePauseReason,
    ): Boolean {
        val stopped = store.stop(
            owned, JobState.PAUSED_RESOURCE, resumeFrom, reason,
            ExecutionStopReason.CONSTRAINTS, clock(),
        )
        if (stopped && reason in setOf(
                ResourcePauseReason.NETWORK_POLICY,
                ResourcePauseReason.CHARGING_REQUIRED,
            )
        ) {
            store.get(owned.accountLocalId, owned.jobId)?.let {
                ExportRecoveryWorker.enqueueCondition(appContext, it)
            }
        }
        return stopped
    }

    private sealed interface MonitorStop {
        data class Action(val action: RequestedAction) : MonitorStop
        data class Resource(val reason: ResourcePauseReason) : MonitorStop
        data object Deadline : MonitorStop
        data object LeaseLost : MonitorStop
    }

    private fun safeDeadline(now: Long, duration: Long): Long =
        if (Long.MAX_VALUE - now < duration) Long.MAX_VALUE else now + duration

    private companion object {
        val processExecutionMutex = Mutex()
        const val DEFAULT_EXECUTION_DEADLINE_MILLIS = 5 * 60 * 60 * 1_000L
    }
}
