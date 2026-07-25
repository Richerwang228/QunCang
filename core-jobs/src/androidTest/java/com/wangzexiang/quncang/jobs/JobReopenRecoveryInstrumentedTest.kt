package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JobReopenRecoveryInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    @After fun cleanDatabase() { context.deleteDatabase(JobDatabase.DATABASE_NAME) }

    @Test fun expiredLeaseRecoversAfterDatabaseReopen() = runBlocking {
        context.deleteDatabase(JobDatabase.DATABASE_NAME)
        val first = JobDatabase.create(context)
        try {
            val database = first
            val store = RoomJobStore(database)
            store.createJob(testAccount(), testJob(), emptyList())
            assertTrue(store.claimJob("job-1", JobState.CREATED, "old", 2, 10))
            store.transitionJob("job-1", JobState.SCANNING, "old", now = 3)
            store.insertScannedPage("job-1", pageOf(10), null, 1, "old", 4)
            store.transitionJob("job-1", JobState.PROBING, "old", now = 5)
            store.transitionJob("job-1", JobState.READY, "old", now = 6)
            assertTrue(store.claimJob("job-1", JobState.READY, "old", 7, 10))
            store.transitionJob("job-1", JobState.DOWNLOADING, "old", now = 8)
            val generation = store.checkpointDownload(
                "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
                "old", 0, now = 9,
            )
            store.recordInFlightProgress("job-1", 100, 10, 4, "10.part", "old", generation, 10)
        } finally {
            first.close()
        }
        val reopened = JobDatabase.create(context)
        try {
            val database = reopened
            assertEquals(1, RoomJobStore(database).recoverInterruptedJobs("local-account", "new", 20).size)
            assertEquals(JobState.INTERRUPTED, database.exportJobDao().getJob("job-1")!!.state)
            assertEquals(DownloadItemState.PENDING, database.downloadItemDao().get("job-1", 100, 10)!!.status)
        } finally {
            reopened.close()
        }
    }
}
