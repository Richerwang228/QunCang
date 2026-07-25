package com.wangzexiang.quncang.background

import android.app.job.JobScheduler
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class ExportSchedulerApi34InstrumentedTest {
    @Test
    fun schedulesUserInitiatedTransferWithDurableIdentityAndByteEstimate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val archiveJobId = "api34-uidt-contract"
        val schedulerJobId = ExportScheduler.stableJobSchedulerId(archiveJobId)
        scheduler.cancel(schedulerJobId)
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation

        try {
            // Keep the job pending so this test can inspect Android's persisted JobInfo instead
            // of racing the service callback. UiAutomation runs these commands as shell.
            uiAutomation.awaitShellCommand("cmd battery unplug")
            uiAutomation.awaitShellCommand("cmd battery set status 3")
            assertTrue(
                ExportScheduler.schedule(
                    context = context,
                    accountLocalId = "api34-account",
                    jobId = archiveJobId,
                    expectedExecutionGeneration = 7,
                    expectedBytes = 12_345,
                    networkPolicy = NetworkPolicy.ANY,
                    requiresCharging = true,
                ),
            )

            val pending = scheduler.getPendingJob(schedulerJobId)
            assertNotNull(pending)
            requireNotNull(pending)
            assertTrue(pending.isUserInitiated)
            assertTrue(pending.isRequireCharging)
            assertEquals(12_345L, pending.estimatedNetworkDownloadBytes)
            assertEquals(0L, pending.estimatedNetworkUploadBytes)
            assertEquals(
                ComponentName(context, ExportUserInitiatedJobService::class.java),
                pending.service,
            )
            assertEquals("api34-account", pending.extras.getString(ExportScheduler.EXTRA_ACCOUNT))
            assertEquals(archiveJobId, pending.extras.getString(ExportScheduler.EXTRA_JOB))
            assertEquals(7L, pending.extras.getLong(ExportScheduler.EXTRA_GENERATION, -1))
            assertTrue(Build.VERSION.SDK_INT >= 34)
        } finally {
            scheduler.cancel(schedulerJobId)
            uiAutomation.awaitShellCommand("cmd battery reset")
        }
    }

    private fun UiAutomation.awaitShellCommand(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(executeShellCommand(command)).use { output ->
            output.readBytes()
        }
    }
}
