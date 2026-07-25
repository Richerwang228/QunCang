package com.wangzexiang.quncang.background

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.JobState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Android 10-13 data-sync backend. Foreground promotion happens synchronously in onStartCommand. */
class ExportForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private val running = AtomicBoolean(false)
    private val latestStartId = AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId.set(startId)
        val account = intent?.getStringExtra(ExportScheduler.EXTRA_ACCOUNT)
        val jobId = intent?.getStringExtra(ExportScheduler.EXTRA_JOB)
        val expectedGeneration = intent?.getLongExtra(ExportScheduler.EXTRA_GENERATION, -1L) ?: -1L
        if (account.isNullOrBlank() || jobId.isNullOrBlank() || expectedGeneration < 0L) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (!running.compareAndSet(false, true)) {
            // The existing start has already promoted this service. Keep its notification and
            // leave this task READY for durable reconciliation instead of dropping/relabeling it.
            ExportRecoveryWorker.enqueue(this, initialDelayMillis = 2_000)
            return START_NOT_STICKY
        }

        // Android enforces a short promotion deadline after startForegroundService(). No Room,
        // coroutine dispatch or session startup may happen before this call.
        try {
            startForeground(
                ExportNotification.notificationId(jobId),
                ExportNotification.running(this, account, jobId, expectedGeneration + 1L),
            )
        } catch (_: Throwable) {
            running.set(false)
            // OEM/Harmony compatibility layers may accept startForegroundService() but reject
            // promotion. Keep the READY job discoverable instead of silently stranding it.
            ExportRecoveryWorker.enqueue(this, initialDelayMillis = 2_000)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        val runtime = AndroidBackgroundRuntime.get(this)
        scope.launch {
            var lock: PowerManager.WakeLock? = null
            try {
                lock = getSystemService(PowerManager::class.java).newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "TelegramLocalArchiver:export",
                ).apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LOCK_TIMEOUT_MILLIS)
                }
                wakeLock = lock
                // This is later than the coordinator's durable deadline. The outer timeout is a
                // last-resort platform guard, never the normal checkpoint mechanism.
                withTimeoutOrNull(SERVICE_TIMEOUT_MILLIS) {
                    runtime.execute(
                        account, jobId, expectedGeneration,
                        ExecutionBackend.DATA_SYNC_FOREGROUND_SERVICE,
                    )
                }
            } finally {
                if (lock?.isHeld == true) lock.release()
                wakeLock = null
                // Timeout/onDestroy cancels this scope. Notification reconciliation and durable
                // recovery enqueue must still run after the coordinator checkpoints its pause.
                withContext(NonCancellable) { finishRun(runtime, account, jobId) }
                running.set(false)
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelfResult(latestStartId.get())
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun finishRun(runtime: AndroidBackgroundRuntime, account: String, jobId: String) {
        // A corrupt/unavailable local store must not prevent durable reconciliation either.
        val after = try {
            runtime.store.get(account, jobId)
        } catch (_: Throwable) {
            null
        }
        runNonSkippingCompletionStages(
            notification = {
                if (after?.state in PAUSED_STATES) {
                    ExportNotification.postPaused(this, account, jobId, after!!.executionGeneration)
                } else {
                    getSystemService(NotificationManager::class.java)
                        .cancel(ExportNotification.notificationId(jobId))
                }
            },
            enqueueRecovery = { ExportRecoveryWorker.enqueue(this, initialDelayMillis = 1_000) },
        )
    }

    /** Android 15 dataSync timeout callback. The coordinator normally checkpoints first. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (Build.VERSION.SDK_INT >= 35) {
            scope.cancel("Foreground-service deadline")
            ExportRecoveryWorker.enqueue(this, initialDelayMillis = 35_000)
            stopSelfResult(startId)
        }
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val COORDINATOR_DEADLINE_MILLIS = 5L * 60 * 60 * 1_000
        const val SERVICE_TIMEOUT_MILLIS = COORDINATOR_DEADLINE_MILLIS + 5 * 60_000
        const val WAKE_LOCK_TIMEOUT_MILLIS = SERVICE_TIMEOUT_MILLIS + 60_000
        val PAUSED_STATES = setOf(
            JobState.PAUSED_USER, JobState.PAUSED_RESOURCE, JobState.PAUSED_PERMISSION,
            JobState.PAUSED_AUTH, JobState.INTERRUPTED,
        )
    }
}

/**
 * Completion work is deliberately staged so an OEM notification failure cannot strand durable
 * work or suppress JobScheduler's required completion callback. Each best-effort Android side
 * effect is isolated; [alwaysComplete] is the lifecycle boundary and is therefore never skipped.
 */
internal inline fun runNonSkippingCompletionStages(
    notification: () -> Unit,
    enqueueRecovery: () -> Unit,
    alwaysComplete: () -> Unit = {},
) {
    try {
        notification()
    } catch (_: Throwable) {
        // Some OEM/Harmony compatibility layers throw while posting or cancelling notifications.
    }
    try {
        enqueueRecovery()
    } catch (_: Throwable) {
        // JobScheduler/WorkManager can also reject a best-effort reconciliation request.
    }
    alwaysComplete()
}
