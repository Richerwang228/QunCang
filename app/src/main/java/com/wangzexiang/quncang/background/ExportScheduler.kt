package com.wangzexiang.quncang.background

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest

object AppVisibilityTracker : Application.ActivityLifecycleCallbacks {
    private val started = AtomicInteger(0)
    val isVisible: Boolean get() = started.get() > 0
    override fun onActivityStarted(activity: Activity) {
        if (started.getAndIncrement() == 0) ExportRecoveryWorker.enqueue(activity, initialDelayMillis = 0)
    }
    override fun onActivityStopped(activity: Activity) { started.updateAndGet { (it - 1).coerceAtLeast(0) } }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

object ExportScheduler {
    fun schedule(context: Context, job: ExportJobEntity): Boolean = schedule(
        context, job.accountLocalId, job.jobId, job.executionGeneration,
        job.expectedBytes, job.networkPolicy, job.requiresCharging,
    )

    fun schedule(
        context: Context,
        accountLocalId: String,
        jobId: String,
        expectedExecutionGeneration: Long,
        expectedBytes: Long,
        networkPolicy: NetworkPolicy,
        requiresCharging: Boolean,
    ): Boolean {
        require(accountLocalId.isNotBlank() && jobId.isNotBlank() && expectedBytes >= 0 && expectedExecutionGeneration >= 0)
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 34) {
            val extras = PersistableBundle().apply {
                putString(EXTRA_ACCOUNT, accountLocalId)
                putString(EXTRA_JOB, jobId)
                putLong(EXTRA_GENERATION, expectedExecutionGeneration)
            }
            val network = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .apply {
                    if (networkPolicy == NetworkPolicy.UNMETERED) {
                        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    }
                }.build()
            val schedulerId = stableJobSchedulerId(jobId)
            val scheduler = app.getSystemService(JobScheduler::class.java)
            val collision = scheduler.getPendingJob(schedulerId)?.extras
                ?.getString(EXTRA_JOB)?.takeIf { it != jobId }
            if (collision != null) return false
            val info = JobInfo.Builder(schedulerId, ComponentName(app, ExportUserInitiatedJobService::class.java))
                .setExtras(extras)
                .setRequiredNetwork(network)
                .setRequiresCharging(requiresCharging)
                .setUserInitiated(true)
                .apply { if (expectedBytes > 0) setEstimatedNetworkBytes(expectedBytes, 0) }
                .build()
            val scheduled = runCatching {
                scheduler.schedule(info)
            }.getOrElse { JobScheduler.RESULT_FAILURE }
            if (scheduled == JobScheduler.RESULT_SUCCESS) return true
            // API 34+ direct FGS fallback is legal only while this app is visibly user initiated.
            if (!AppVisibilityTracker.isVisible) return false
        }
        if (Build.VERSION.SDK_INT >= 31 && !AppVisibilityTracker.isVisible) return false
        return runCatching {
            app.startForegroundService(Intent(app, ExportForegroundService::class.java).apply {
                putExtra(EXTRA_ACCOUNT, accountLocalId)
                putExtra(EXTRA_JOB, jobId)
                putExtra(EXTRA_GENERATION, expectedExecutionGeneration)
            })
            true
        }.getOrDefault(false)
    }

    fun cancel(context: Context, jobId: String) {
        if (Build.VERSION.SDK_INT >= 34) {
            context.getSystemService(JobScheduler::class.java).cancel(stableJobSchedulerId(jobId))
        }
    }

    /**
     * Stable per-job IDs prevent a second durable READY task from replacing a running UIDT.
     * Execution remains serialized by the database claim + coordinator; the ID only identifies
     * the Android callback. 24 digest bits keep IDs inside the app's declared scheduler range.
     */
    internal fun stableJobSchedulerId(jobId: String): Int {
        require(jobId.isNotBlank())
        val digest = MessageDigest.getInstance("SHA-256").digest(jobId.toByteArray(Charsets.UTF_8))
        val value = ((digest[0].toInt() and 0xff) shl 16) or
            ((digest[1].toInt() and 0xff) shl 8) or (digest[2].toInt() and 0xff)
        return JOB_ID_BASE + value
    }
    const val EXTRA_ACCOUNT = "account_local_id"
    const val EXTRA_JOB = "job_id"
    const val EXTRA_GENERATION = "execution_generation"
    internal const val JOB_ID_BASE = 20_000
    internal const val JOB_ID_MAX = JOB_ID_BASE + 0x00ff_ffff
}
