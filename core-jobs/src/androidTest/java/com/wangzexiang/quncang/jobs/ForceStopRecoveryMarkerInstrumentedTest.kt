package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.storage.SizeKnowledge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Invoked in two separate instrumentation processes by scripts/adb-force-stop-recovery.sh. */
@RunWith(AndroidJUnit4::class)
class ForceStopRecoveryMarkerInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun phaseOneSeedPersistentMarker() = runBlocking {
        assumeTrue(phase() == "seed")
        context.deleteDatabase(JobDatabase.DATABASE_NAME)
        marker().edit().clear().commit()
        val database = JobDatabase.create(context)
        try {
            val store = RoomJobStore(database)
            store.createJob(testAccount(), testJob(), emptyList())
            assertTrue(store.claimJob("job-1", JobState.CREATED, "killed-run", 1, 1))
            store.transitionJob("job-1", JobState.SCANNING, "killed-run", now = 1)
            store.insertScannedPage("job-1", pageOf(10), null, 1, "killed-run", 1)
            store.transitionJob("job-1", JobState.PROBING, "killed-run", now = 1)
            store.transitionJob("job-1", JobState.READY, "killed-run", now = 1)
            assertTrue(store.claimJob("job-1", JobState.READY, "killed-run", 1, 1))
            store.transitionJob("job-1", JobState.DOWNLOADING, "killed-run", now = 1)
            store.checkpointDownload(
                "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
                "killed-run", 0, now = 1,
            )
            assertTrue(marker().edit().putBoolean(SEEDED, true).commit())
        } finally {
            database.close()
        }
    }

    @Test fun phaseTwoVerifyMarkerAndRecovery() = runBlocking {
        assumeTrue(phase() == "verify")
        assertTrue("Phase one marker was not persisted", marker().getBoolean(SEEDED, false))
        val database = JobDatabase.create(context)
        try {
            assertEquals(1, RoomJobStore(database).recoverInterruptedJobs("local-account", "replacement-run", 20).size)
            assertEquals(JobState.INTERRUPTED, database.exportJobDao().getJob("job-1")!!.state)
            val job = database.exportJobDao().getJob("job-1")!!
            assertEquals(1L, job.scanVisitedItems)
            assertEquals(1L, job.expectedItems)
            assertEquals(10L, job.expectedBytes)
            assertEquals(SizeKnowledge.VERIFIED, job.sizeKnowledge)
            assertEquals(
                DownloadItemState.PENDING,
                database.downloadItemDao().get("job-1", 100, 10)!!.status,
            )
        } finally {
            database.close()
            context.deleteDatabase(JobDatabase.DATABASE_NAME)
            marker().edit().clear().commit()
        }
    }

    private fun marker() = context.getSharedPreferences(MARKER, Context.MODE_PRIVATE)
    private fun phase(): String? = InstrumentationRegistry.getArguments().getString("forceStopPhase")

    private companion object {
        const val MARKER = "force-stop-recovery-marker"
        const val SEEDED = "seeded"
    }
}
