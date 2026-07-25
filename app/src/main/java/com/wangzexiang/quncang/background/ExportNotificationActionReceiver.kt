package com.wangzexiang.quncang.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wangzexiang.quncang.jobs.model.RequestedAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ExportNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val account = intent.getStringExtra(ExportScheduler.EXTRA_ACCOUNT) ?: return
        val jobId = intent.getStringExtra(ExportScheduler.EXTRA_JOB) ?: return
        val generation = intent.getLongExtra(ExportScheduler.EXTRA_GENERATION, -1)
        if (generation < 0) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val runtime = AndroidBackgroundRuntime.get(context)
                // The platform notification must be posted before authentication/Room claim.
                // Its running generation is therefore the generation the imminent claim will
                // create. During that short READY window, resolve it back to the scheduled
                // generation so cancel/pause taps are not silently ignored.
                val current = runtime.store.get(account, jobId)
                val actionGeneration = when {
                    current == null -> generation
                    current.executionGeneration == generation -> generation
                    current.state == com.wangzexiang.quncang.jobs.model.JobState.READY &&
                        current.executionGeneration < Long.MAX_VALUE &&
                        current.executionGeneration + 1 == generation -> current.executionGeneration
                    else -> generation
                }
                when (intent.action) {
                    ExportNotification.ACTION_PAUSE -> runtime.store.requestAction(
                        account, jobId, actionGeneration, RequestedAction.PAUSE, System.currentTimeMillis(),
                    )
                    ExportNotification.ACTION_CANCEL -> {
                        // Terminal DB CAS first: if JobScheduler stops the callback immediately,
                        // recovery still observes CANCELLED and can never resurrect this task.
                        if (runtime.store.cancel(account, jobId, actionGeneration, System.currentTimeMillis())) {
                            ExportScheduler.cancel(context, jobId)
                            TempCleanupWorker.enqueueForJob(context, jobId)
                            context.getSystemService(android.app.NotificationManager::class.java)
                                .cancel(ExportNotification.notificationId(jobId))
                        }
                    }
                    ExportNotification.ACTION_RESUME -> {
                        if (runtime.store.resumeToReady(account, jobId, actionGeneration, System.currentTimeMillis())) {
                            runtime.store.get(account, jobId)?.let { ExportScheduler.schedule(context, it) }
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
