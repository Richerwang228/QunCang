package com.wangzexiang.quncang

import android.app.Application
import com.wangzexiang.quncang.session.TelegramSessionRuntime
import com.wangzexiang.quncang.background.AppVisibilityTracker
import com.wangzexiang.quncang.background.ExportRecoveryWorker
import com.wangzexiang.quncang.background.TempCleanupWorker
import androidx.work.Configuration
import com.wangzexiang.quncang.ui.result.VerifiedArtifactSnapshotStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TelegramArchiverApplication : Application(), Configuration.Provider {
    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val telegramRuntime: TelegramSessionRuntime by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TelegramSessionRuntime.get(this)
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(AppVisibilityTracker)
        maintenanceScope.launch { VerifiedArtifactSnapshotStore.cleanupOnStartup(this@TelegramArchiverApplication) }
        ExportRecoveryWorker.enqueue(this, initialDelayMillis = 1_000)
        TempCleanupWorker.enqueuePeriodic(this)
    }

    /** Keep WorkManager's JobScheduler IDs disjoint from our UIDT job IDs (20,000+). */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setJobSchedulerJobIdRange(WORK_MANAGER_JOB_ID_MIN, WORK_MANAGER_JOB_ID_MAX)
            .build()

    private companion object {
        const val WORK_MANAGER_JOB_ID_MIN = 1_000
        const val WORK_MANAGER_JOB_ID_MAX = 19_999
    }
}
