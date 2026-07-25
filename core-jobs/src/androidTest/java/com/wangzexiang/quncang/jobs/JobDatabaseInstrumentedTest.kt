package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.storage.SizeKnowledge
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JobDatabaseInstrumentedTest {
    private lateinit var database: JobDatabase
    private lateinit var store: RoomJobStore

    @Before fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), JobDatabase::class.java,
        ).build()
        store = RoomJobStore(database)
    }

    @After fun closeDatabase() = database.close()

    @Test fun scanCheckpointUsesCursorVersionAndOwnerCas() = runBlocking {
        store.createJob(testAccount(), testJob(), emptyList())
        assertTrue(store.claimJob("job-1", JobState.CREATED, "run", 2))
        store.transitionJob("job-1", JobState.SCANNING, "run", now = 3)
        assertEquals(2, store.insertScannedPage("job-1", pageOf(10, 11), null, 1, "run", 4))
        val failure = runCatching {
            store.insertScannedPage("job-1", pageOf(12, startOrdinal = 2), null, 1, "run", 5)
        }.exceptionOrNull()
        assertTrue(failure is ConcurrentJobMutationException)
        assertEquals(2L, database.messageItemDao().count("job-1"))
    }

    @Test fun scanSummaryCountsRawVisitsOnceAndUnknownSizeIsUnverified() = runBlocking {
        store.createJob(testAccount(), testJob(), emptyList())
        assertTrue(store.claimJob("job-1", JobState.CREATED, "run", 2))
        store.transitionJob("job-1", JobState.SCANNING, "run", now = 3)
        val photo = testMessage(10, ordinal = 0).copy(messageType = ArchiveMessageType.PHOTO)
        val text = testMessage(11, ordinal = 1).copy(messageType = ArchiveMessageType.TEXT)
        val unknownDownload = testDownload(10).copy(expectedBytes = null)
        assertEquals(
            2,
            store.insertScannedPage(
                "job-1",
                ScannedMessagePage(listOf(photo, text), listOf(unknownDownload), 50, visitedItems = 5),
                null,
                1,
                "run",
                4,
            ),
        )
        assertEquals(
            0,
            store.insertScannedPage(
                "job-1",
                ScannedMessagePage(listOf(photo, text), listOf(unknownDownload), 0, visitedItems = 2),
                50,
                2,
                "run",
                5,
            ),
        )
        val job = store.getJob("job-1")!!
        assertEquals(7L, job.scanVisitedItems)
        assertEquals(2L, job.scannedItems)
        assertEquals(2L, job.expectedItems)
        assertEquals(1L, job.photoItems)
        assertEquals(1L, job.textItems)
        assertEquals(1L, job.unknownSizeItems)
        assertEquals(0L, job.expectedBytes)
        assertEquals(SizeKnowledge.UNVERIFIED, job.sizeKnowledge)
        assertEquals(0L, job.scanNextFromMessageId)
    }

    @Test fun readyReleasesOwnershipAndCanBeClaimed() = runBlocking {
        prepareScanned()
        store.transitionJob("job-1", JobState.PROBING, "run", now = 5)
        store.transitionJob("job-1", JobState.READY, "run", now = 6)
        val ready = database.exportJobDao().getJob("job-1")!!
        assertNull(ready.ownerRunToken)
        assertNull(ready.ownerLeaseUntilEpochMillis)
        assertTrue(store.claimJob("job-1", JobState.READY, "worker", 7))
        store.transitionJob("job-1", JobState.DOWNLOADING, "worker", now = 8)
    }

    @Test fun attemptGenerationRejectsStaleCallbackAndProgressNeverRegresses() = runBlocking {
        prepareDownloading()
        val generation1 = store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
            "worker", 0, now = 9,
        )
        assertTrue(store.recordInFlightProgress("job-1", 100, 10, 8, "10.part", "worker", generation1, 10))
        assertTrue(store.recordInFlightProgress("job-1", 100, 10, 3, "10.part", "worker", generation1, 11))
        assertEquals(8L, database.downloadItemDao().get("job-1", 100, 10)!!.downloadedBytes)
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADING, DownloadItemState.DOWNLOADED,
            "worker", generation1, DownloadCheckpointEvidence.Downloaded(3, 3, "10.part"), now = 12,
        )
        assertEquals(8L, database.downloadItemDao().get("job-1", 100, 10)!!.downloadedBytes)
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADED, DownloadItemState.RETRY_WAIT,
            "worker", generation1, now = 13,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.RETRY_WAIT, DownloadItemState.PENDING,
            "worker", generation1, now = 14,
        )
        val generation2 = store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
            "worker", generation1, now = 15,
        )
        assertEquals(generation1 + 1, generation2)
        val stale = runCatching {
            store.checkpointDownload(
                "job-1", 100, 10, DownloadItemState.DOWNLOADING, DownloadItemState.DOWNLOADED,
                "worker", generation1, DownloadCheckpointEvidence.Downloaded(10, 10, "10.part"), now = 16,
            )
        }.exceptionOrNull()
        assertTrue(stale is ConcurrentJobMutationException)
        assertEquals(DownloadItemState.DOWNLOADING, database.downloadItemDao().get("job-1", 100, 10)!!.status)
    }

    @Test fun milestonesIncrementOnlyOnceAcrossRetry() = runBlocking {
        prepareDownloading()
        val generation = store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
            "worker", 0, now = 9,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADING, DownloadItemState.DOWNLOADED,
            "worker", generation, DownloadCheckpointEvidence.Downloaded(10, 10, "10.part"), now = 10,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADED, DownloadItemState.VERIFIED,
            "worker", generation, DownloadCheckpointEvidence.Verified(
                MediaStructureCheckpoint(10, "a".repeat(64)),
            ), now = 11,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.VERIFIED, DownloadItemState.RETRY_WAIT,
            "worker", generation, now = 12,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.RETRY_WAIT, DownloadItemState.PENDING,
            "worker", generation, now = 13,
        )
        val secondGeneration = store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
            "worker", generation, now = 14,
        )
        val cleared = database.downloadItemDao().get("job-1", 100, 10)!!
        assertEquals(0L, cleared.downloadedBytes)
        assertNull(cleared.actualBytes)
        assertNull(cleared.sha256)
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADING, DownloadItemState.DOWNLOADED,
            "worker", secondGeneration, DownloadCheckpointEvidence.Downloaded(10, 10, "10-retry.part"), now = 15,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADED, DownloadItemState.VERIFIED,
            "worker", secondGeneration, DownloadCheckpointEvidence.Verified(
                MediaStructureCheckpoint(10, "b".repeat(64)),
            ), now = 16,
        )
        store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.VERIFIED, DownloadItemState.COPIED,
            "worker", secondGeneration, DownloadCheckpointEvidence.Copied(encrypted(4, 5)), now = 17,
        )
        val job = database.exportJobDao().getJob("job-1")!!
        assertEquals(1L, job.downloadedItems)
        assertEquals(1L, job.verifiedItems)
        assertEquals(1L, job.copiedItems)
        assertEquals(10L, job.copiedBytes)
    }

    @Test fun liveLeasePreventsRecoveryThenExpiryClearsInFlightHint() = runBlocking {
        prepareDownloading(leaseDuration = 5)
        val generation = store.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
            "worker", 0, now = 9,
        )
        assertFalse(store.recoverInterruptedJobs("local-account", "new", 10).isNotEmpty())
        val recovered = store.recoverInterruptedJobs("local-account", "new", 20)
        assertEquals(1, recovered.size)
        val item = database.downloadItemDao().get("job-1", 100, 10)!!
        assertEquals(DownloadItemState.PENDING, item.status)
        assertNull(item.tdlibFileId)
        assertEquals(generation, item.attemptGeneration)
    }

    private suspend fun prepareScanned() {
        store.createJob(testAccount(), testJob(), emptyList())
        assertTrue(store.claimJob("job-1", JobState.CREATED, "run", 2))
        store.transitionJob("job-1", JobState.SCANNING, "run", now = 3)
        store.insertScannedPage("job-1", pageOf(10), null, 1, "run", 4)
    }

    private suspend fun prepareDownloading(leaseDuration: Long = 100) {
        prepareScanned()
        store.transitionJob("job-1", JobState.PROBING, "run", now = 5)
        store.transitionJob("job-1", JobState.READY, "run", now = 6)
        assertTrue(store.claimJob("job-1", JobState.READY, "worker", 7, leaseDuration))
        store.transitionJob("job-1", JobState.DOWNLOADING, "worker", now = 8)
    }
}
