package com.wangzexiang.quncang.background

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.work.WorkManager
import com.wangzexiang.quncang.MainActivity
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29, maxSdkVersion = 33)
class ExportSchedulerLegacyInstrumentedTest {
    @Test
    fun visibleActivityUserStartUsesDeclaredDataSyncForegroundService() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val identity = TestIdentity("visible-${System.nanoTime()}")
        cleanup(context, identity)
        assertDataSyncServiceDeclaration(context)

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    assertTrue(AppVisibilityTracker.isVisible)
                    assertTrue(
                        ExportScheduler.schedule(
                            context = activity,
                            accountLocalId = identity.account,
                            jobId = identity.job,
                            expectedExecutionGeneration = 0,
                            expectedBytes = 1,
                            networkPolicy = NetworkPolicy.ANY,
                            requiresCharging = false,
                        ),
                    )
                }
            }
        } finally {
            cleanup(context, identity)
        }

        assertFalse(AppVisibilityTracker.isVisible)
        assertNull(AndroidBackgroundRuntime.get(context).store.get(identity.account, identity.job))
    }

    @Test
    fun backgroundStartFollowsApi29VersusApi31To33PolicyWithoutIllegalServiceLaunch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val identity = TestIdentity("background-${System.nanoTime()}")
        cleanup(context, identity)

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.moveToState(Lifecycle.State.CREATED)
                awaitCondition("Activity visibility did not become background") {
                    !AppVisibilityTracker.isVisible
                }
                assertFalse(isExportServiceRunning(context))

                val accepted = ExportScheduler.schedule(
                    context = context,
                    accountLocalId = identity.account,
                    jobId = identity.job,
                    expectedExecutionGeneration = 0,
                    expectedBytes = 1,
                    networkPolicy = NetworkPolicy.ANY,
                    requiresCharging = false,
                )

                if (Build.VERSION.SDK_INT >= 31) {
                    assertFalse("API 31-33 must reject background FGS scheduling before a platform start", accepted)
                    SystemClock.sleep(250)
                    assertFalse("Rejected scheduling must not start ExportForegroundService", isExportServiceRunning(context))
                } else {
                    assertTrue("API 29 policy allows the legacy background dataSync FGS start", accepted)
                }
            }
        } finally {
            cleanup(context, identity)
        }

        assertFalse(AppVisibilityTracker.isVisible)
        assertNull(AndroidBackgroundRuntime.get(context).store.get(identity.account, identity.job))
    }

    private fun assertDataSyncServiceDeclaration(context: Context) {
        val component = ComponentName(context, ExportForegroundService::class.java)
        val service = context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
        assertTrue(service.enabled)
        assertFalse(service.exported)
        assertTrue(
            service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0,
        )
    }

    private fun cleanup(context: Context, identity: TestIdentity) {
        context.stopService(Intent(context, ExportForegroundService::class.java))
        awaitCondition("ExportForegroundService did not stop") { !isExportServiceRunning(context) }
        context.getSystemService(NotificationManager::class.java)
            .cancel(ExportNotification.notificationId(identity.job))
        // The service completion path enqueues this global reconciliation. Cancel only that exact
        // one-time work name; do not delete real jobs, the database, or periodic cleanup work.
        WorkManager.getInstance(context).cancelUniqueWork(EXPORT_RECOVERY_WORK).result
            .get(5, TimeUnit.SECONDS)
    }

    @Suppress("DEPRECATION")
    private fun isExportServiceRunning(context: Context): Boolean {
        val component = ComponentName(context, ExportForegroundService::class.java)
        return context.getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE)
            .any { it.service == component }
    }

    private fun awaitCondition(message: String, timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (!condition() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(25)
        }
        assertTrue(message, condition())
    }

    private data class TestIdentity(val suffix: String) {
        val account = "legacy-scheduler-test-account-$suffix"
        val job = "legacy-scheduler-test-job-$suffix"
    }

    private companion object {
        // Mirrors ExportRecoveryWorker's private stable name solely for test cleanup.
        const val EXPORT_RECOVERY_WORK = "export-recovery-v1"
    }
}
