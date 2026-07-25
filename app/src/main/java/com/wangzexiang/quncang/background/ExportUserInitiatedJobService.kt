package com.wangzexiang.quncang.background

import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.JobState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class UserInitiatedJobKey(
    val schedulerJobId: Int,
    val accountLocalId: String,
    val archiveJobId: String,
    val expectedGeneration: Long,
)

/** Per-callback completion state. No flag is shared by two JobParameters instances. */
internal class JobCompletionGate {
    private val state = AtomicInteger(RUNNING)

    fun markStoppedByPlatform(): Boolean = state.compareAndSet(RUNNING, STOPPED)

    fun reportCompletionOnce(report: () -> Unit): Boolean {
        if (!state.compareAndSet(RUNNING, REPORTED)) return false
        report()
        return true
    }

    private companion object {
        const val RUNNING = 0
        const val STOPPED = 1
        const val REPORTED = 2
    }
}

internal class IsolatedExecutionRegistry<K : Any, V : Any> {
    private val values = ConcurrentHashMap<K, V>()
    fun register(key: K, value: V): Boolean = values.putIfAbsent(key, value) == null
    fun get(key: K): V? = values[key]
    fun remove(key: K, value: V): Boolean = values.remove(key, value)
    fun snapshot(): List<V> = values.values.toList()
}

/** API 34+ user-initiated data-transfer backend. */
class ExportUserInitiatedJobService : JobService() {
    private data class Execution(
        val params: JobParameters,
        val scope: CoroutineScope,
        val completion: JobCompletionGate = JobCompletionGate(),
        @Volatile var work: Job? = null,
    )

    private val executions = IsolatedExecutionRegistry<UserInitiatedJobKey, Execution>()

    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val key = params.executionKeyOrNull() ?: return false
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val execution = Execution(params, localScope)
        // JobScheduler does not normally redeliver an already-running parameter set. Fail closed
        // if it does instead of letting a duplicate callback steal completion/stop state.
        if (!executions.register(key, execution)) {
            localScope.cancel()
            return false
        }
        try {
            setNotification(
                params,
                ExportNotification.notificationId(key.archiveJobId),
                ExportNotification.running(this, key.accountLocalId, key.archiveJobId, key.expectedGeneration + 1L),
                JOB_END_NOTIFICATION_POLICY_DETACH,
            )
        } catch (_: Throwable) {
            executions.remove(key, execution)
            localScope.cancel()
            ExportRecoveryWorker.enqueue(this, initialDelayMillis = 2_000)
            return false
        }
        val runtime = AndroidBackgroundRuntime.get(this)
        execution.work = localScope.launch {
            try {
                // JobScheduler already supplies the required network. Avoid process-wide
                // bindProcessToNetwork(), which would reroute foreground login/probe traffic.
                runtime.execute(
                    key.accountLocalId,
                    key.archiveJobId,
                    key.expectedGeneration,
                    ExecutionBackend.USER_INITIATED_JOB,
                )
            } finally {
                withContext(NonCancellable) {
                    val current = try {
                        runtime.store.get(key.accountLocalId, key.archiveJobId)
                    } catch (_: Throwable) {
                        null
                    }
                    runNonSkippingCompletionStages(
                        notification = {
                            if (current?.state in PAUSED_STATES) {
                                ExportNotification.postPaused(
                                    this@ExportUserInitiatedJobService,
                                    key.accountLocalId,
                                    key.archiveJobId,
                                    current!!.executionGeneration,
                                )
                            } else {
                                getSystemService(NotificationManager::class.java)
                                    .cancel(ExportNotification.notificationId(key.archiveJobId))
                            }
                        },
                        enqueueRecovery = {
                            ExportRecoveryWorker.enqueue(
                                this@ExportUserInitiatedJobService,
                                initialDelayMillis = 1_000,
                            )
                        },
                        alwaysComplete = {
                            executions.remove(key, execution)
                            try {
                                execution.completion.reportCompletionOnce {
                                    jobFinished(execution.params, false)
                                }
                            } finally {
                                localScope.cancel()
                            }
                        },
                    )
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val key = params.executionKeyOrNull() ?: return false
        val execution = executions.get(key) ?: return false
        execution.completion.markStoppedByPlatform()
        execution.work?.cancel()
        execution.scope.cancel()
        // Reconcile immediately. The Worker reads the exact persisted lease and installs the
        // durable leaseUntil+1ms wake-up; a fixed 35s guess can be early or needlessly late.
        ExportRecoveryWorker.enqueue(this, initialDelayMillis = 0)
        return false
    }

    override fun onDestroy() {
        executions.snapshot().forEach {
            it.completion.markStoppedByPlatform()
            it.scope.cancel()
        }
        super.onDestroy()
    }

    private fun JobParameters.executionKeyOrNull(): UserInitiatedJobKey? {
        val account = extras.getString(ExportScheduler.EXTRA_ACCOUNT)?.takeIf { it.isNotBlank() } ?: return null
        val jobId = extras.getString(ExportScheduler.EXTRA_JOB)?.takeIf { it.isNotBlank() } ?: return null
        val generation = extras.getLong(ExportScheduler.EXTRA_GENERATION, -1).takeIf { it >= 0 } ?: return null
        return UserInitiatedJobKey(this.jobId, account, jobId, generation)
    }

    private companion object {
        val PAUSED_STATES = setOf(
            JobState.PAUSED_USER, JobState.PAUSED_RESOURCE, JobState.PAUSED_PERMISSION,
            JobState.PAUSED_AUTH, JobState.INTERRUPTED,
        )
    }
}
