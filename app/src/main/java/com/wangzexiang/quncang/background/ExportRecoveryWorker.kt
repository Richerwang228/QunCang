package com.wangzexiang.quncang.background

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.wangzexiang.quncang.jobs.JobPageCursor
import com.wangzexiang.quncang.jobs.db.dao.LiveExecutionLease
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.session.AccountLocalIdProvider
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object LeaseRecoveryTiming {
    fun delayUntilRecoverable(now: Long, leaseUntilEpochMillis: Long): Long {
        require(now >= 0 && leaseUntilEpochMillis >= 0)
        if (leaseUntilEpochMillis < now) return 0
        if (leaseUntilEpochMillis == Long.MAX_VALUE) return Long.MAX_VALUE - now
        return leaseUntilEpochMillis + 1 - now
    }
}

internal object AutomaticExportRecoveryPolicy {
    fun canSchedule(purpose: JobPurpose): Boolean =
        purpose == JobPurpose.ARCHIVE || purpose == JobPurpose.QUICK_SAVE

    private val executionStates = setOf(
        JobState.DOWNLOADING,
        JobState.VERIFYING,
        JobState.WRITING_OUTPUT,
        JobState.ZIPPING,
        JobState.VERIFYING_ZIP,
    )

    fun canResumeInterrupted(state: JobState, resumeFromState: JobState?): Boolean =
        state == JobState.INTERRUPTED && resumeFromState in executionStates
}

internal enum class ConditionRecoveryDecision { NO_OP, RESUME, SCHEDULE }

internal data class ConditionRecoveryRequirements(
    val networkPolicy: NetworkPolicy,
    val requiresCharging: Boolean,
)

/** Pure policy used by the Worker after it re-reads the authoritative Room row. */
internal object ConditionRecoveryPolicy {
    private val recoverableReasons = setOf(
        ResourcePauseReason.NETWORK_POLICY,
        ResourcePauseReason.CHARGING_REQUIRED,
    )

    fun requirements(job: ExportJobEntity) = ConditionRecoveryRequirements(
        networkPolicy = job.networkPolicy,
        requiresCharging = job.requiresCharging,
    )

    fun decide(
        current: ExportJobEntity,
        accountLocalId: String,
        jobId: String,
        generation: Long,
    ): ConditionRecoveryDecision {
        if (current.accountLocalId != accountLocalId || current.jobId != jobId ||
            current.executionGeneration != generation ||
            !AutomaticExportRecoveryPolicy.canSchedule(current.jobPurpose) ||
            current.requestedAction == RequestedAction.CANCEL
        ) return ConditionRecoveryDecision.NO_OP
        return when {
            current.state == JobState.READY -> ConditionRecoveryDecision.SCHEDULE
            current.state == JobState.PAUSED_RESOURCE && current.resourcePauseReason in recoverableReasons ->
                ConditionRecoveryDecision.RESUME
            else -> ConditionRecoveryDecision.NO_OP
        }
    }
}

/** Short reconciliation only: it never downloads, verifies, or writes an archive. */
class ExportRecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val account = AccountLocalIdProvider(applicationContext).currentOrNull() ?: return Result.success()
        val runtime = AndroidBackgroundRuntime.get(applicationContext)
        val retryAccount = inputData.getString(KEY_ACCOUNT)
        val retryJob = inputData.getString(KEY_JOB)
        val retryGeneration = inputData.getLong(KEY_GENERATION, -1)
        if (retryAccount != null || retryJob != null || retryGeneration >= 0) {
            if (retryAccount != account || retryJob == null || retryGeneration < 0) return Result.success()
            if (inputData.getString(KEY_MODE) == MODE_CONDITION) {
                return recoverWhenConditionsMet(runtime, account, retryJob, retryGeneration)
            }
            val current = runtime.store.get(account, retryJob) ?: return Result.success()
            if (!AutomaticExportRecoveryPolicy.canSchedule(current.jobPurpose) ||
                current.executionGeneration != retryGeneration
            ) return Result.success()
            if (current.state == JobState.PAUSED_RESOURCE &&
                current.resourcePauseReason == ResourcePauseReason.NETWORK_POLICY
            ) {
                if (!runtime.store.resumeToReady(account, retryJob, retryGeneration, System.currentTimeMillis())) {
                    return Result.success()
                }
            } else if (current.state != JobState.READY) {
                return Result.success()
            }
            val scheduled = runtime.store.get(account, retryJob)?.let {
                ExportScheduler.schedule(applicationContext, it)
            } == true
            return if (scheduled) Result.success() else Result.retry()
        }
        val now = System.currentTimeMillis()
        val recoveryRunToken = UUID.randomUUID().toString()
        runtime.store.recoverInterruptedJobs(account, recoveryRunToken, now)

        // A force-stopped process leaves a deliberately live Room lease behind. Do not poll it
        // or declare it stuck: persist a one-shot wake-up for the first millisecond at which the
        // strict `< now` recovery CAS can succeed. Application/Activity restarts may run another
        // immediate reconciliation, but this independent work remains durable.
        runtime.store.nextLiveExecutionLease(account, recoveryRunToken, now)?.let { lease ->
            enqueueLeaseExpiry(applicationContext, account, lease, now)
        }

        var cursor = JobPageCursor()
        var runnableScheduleRejected = false
        while (true) {
            val page = runtime.store.pageNonTerminal(account, cursor, PAGE_SIZE)
            if (page.isEmpty()) break
            for (job in page) {
                if (!AutomaticExportRecoveryPolicy.canSchedule(job.jobPurpose)) continue
                val scheduled = when (job.state) {
                    JobState.READY -> ExportScheduler.schedule(applicationContext, job).also {
                        if (!it) runnableScheduleRejected = true
                    }
                    JobState.INTERRUPTED -> if (
                        AutomaticExportRecoveryPolicy.canResumeInterrupted(job.state, job.resumeFromState) &&
                        runtime.store.resumeToReady(
                        account, job.jobId, job.executionGeneration, System.currentTimeMillis(),
                    )) {
                        val accepted = runtime.store.get(account, job.jobId)
                            ?.let { ExportScheduler.schedule(applicationContext, it) } == true
                        if (!accepted) runnableScheduleRejected = true
                        accepted
                    } else {
                        false
                    }
                    else -> false
                }
                // Android exposes one process-wide UIDT slot here. Scheduling more would replace
                // the first request; completion queues another reconciliation for the next job.
                if (scheduled) return Result.success()
            }
            val last = page.last()
            cursor = JobPageCursor(last.updatedAtEpochMillis, last.jobId)
            if (page.size < PAGE_SIZE) break
        }
        // API 31+ may legally reject a foreground start while the app is backgrounded. Keep the
        // reconciliation durable; AppVisibilityTracker also expedites it on the next visible use.
        return if (runnableScheduleRejected && Build.VERSION.SDK_INT >= 31 && !AppVisibilityTracker.isVisible) Result.retry()
        else Result.success()
    }

    private suspend fun recoverWhenConditionsMet(
        runtime: AndroidBackgroundRuntime,
        accountLocalId: String,
        jobId: String,
        generation: Long,
    ): Result {
        val current = runtime.store.get(accountLocalId, jobId) ?: return Result.success()
        when (ConditionRecoveryPolicy.decide(current, accountLocalId, jobId, generation)) {
            ConditionRecoveryDecision.NO_OP -> return Result.success()
            ConditionRecoveryDecision.RESUME -> {
                if (!runtime.store.resumeToReady(accountLocalId, jobId, generation, System.currentTimeMillis())) {
                    return Result.success()
                }
            }
            ConditionRecoveryDecision.SCHEDULE -> Unit
        }
        val ready = runtime.store.get(accountLocalId, jobId) ?: return Result.success()
        if (ConditionRecoveryPolicy.decide(ready, accountLocalId, jobId, generation) !=
            ConditionRecoveryDecision.SCHEDULE
        ) return Result.success()
        return if (ExportScheduler.schedule(applicationContext, ready)) Result.success() else Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK = "export-recovery-v1"
        private const val RETRY_WORK_PREFIX = "export-retry-v1-"
        private const val CONDITION_WORK_PREFIX = "export-condition-v1-"
        private const val LEASE_WORK_PREFIX = "export-lease-expiry-v1-"
        private const val KEY_ACCOUNT = "account"
        private const val KEY_JOB = "job"
        private const val KEY_GENERATION = "generation"
        private const val KEY_MODE = "mode"
        private const val MODE_RETRY = "retry"
        private const val MODE_CONDITION = "condition"
        private const val PAGE_SIZE = 50
        fun enqueue(context: Context, initialDelayMillis: Long = 0) {
            val request = OneTimeWorkRequestBuilder<ExportRecoveryWorker>()
                .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE, request)
        }

        fun enqueueRetry(
            context: Context,
            accountLocalId: String,
            jobId: String,
            generation: Long,
            retryAtEpochMillis: Long,
            networkPolicy: NetworkPolicy,
            requiresCharging: Boolean,
        ) {
            val delay = (retryAtEpochMillis - System.currentTimeMillis()).coerceAtLeast(0)
            val request = OneTimeWorkRequestBuilder<ExportRecoveryWorker>()
                .setConstraints(conditionConstraints(networkPolicy, requiresCharging))
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(
                    KEY_ACCOUNT to accountLocalId, KEY_JOB to jobId, KEY_GENERATION to generation,
                    KEY_MODE to MODE_RETRY,
                ))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "$RETRY_WORK_PREFIX$jobId-$generation", ExistingWorkPolicy.REPLACE, request,
            )
        }

        fun enqueueCondition(context: Context, job: ExportJobEntity) {
            val requirements = ConditionRecoveryPolicy.requirements(job)
            val request = OneTimeWorkRequestBuilder<ExportRecoveryWorker>()
                .setConstraints(conditionConstraints(
                    requirements.networkPolicy, requirements.requiresCharging,
                ))
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(
                    KEY_ACCOUNT to job.accountLocalId,
                    KEY_JOB to job.jobId,
                    KEY_GENERATION to job.executionGeneration,
                    KEY_MODE to MODE_CONDITION,
                ))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                conditionWorkName(job.jobId, job.executionGeneration),
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        internal fun conditionConstraints(
            networkPolicy: NetworkPolicy,
            requiresCharging: Boolean,
        ): Constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (networkPolicy == NetworkPolicy.UNMETERED) NetworkType.UNMETERED
                else NetworkType.CONNECTED,
            )
            .setRequiresCharging(requiresCharging)
            .build()

        internal fun conditionWorkName(jobId: String, generation: Long): String {
            require(jobId.isNotBlank() && generation >= 0)
            return "$CONDITION_WORK_PREFIX$jobId-$generation"
        }

        internal fun delayUntilLeaseIsRecoverable(now: Long, leaseUntilEpochMillis: Long): Long {
            return LeaseRecoveryTiming.delayUntilRecoverable(now, leaseUntilEpochMillis)
        }

        private fun enqueueLeaseExpiry(
            context: Context,
            accountLocalId: String,
            lease: LiveExecutionLease,
            now: Long,
        ) {
            val request = OneTimeWorkRequestBuilder<ExportRecoveryWorker>()
                .setInitialDelay(
                    delayUntilLeaseIsRecoverable(now, lease.leaseUntilEpochMillis),
                    TimeUnit.MILLISECONDS,
                )
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            // Include the persisted lease value. If a still-live process heartbeats and extends
            // it, the early wake schedules a distinct later deadline instead of KEEP-ing itself.
            val name = "$LEASE_WORK_PREFIX$accountLocalId-${lease.jobId}-" +
                "${lease.executionGeneration}-${lease.leaseUntilEpochMillis}"
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
        }
    }
}
