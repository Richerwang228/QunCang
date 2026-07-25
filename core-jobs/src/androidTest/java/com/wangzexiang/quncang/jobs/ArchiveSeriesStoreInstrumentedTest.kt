package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.model.JobState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveSeriesStoreInstrumentedTest {
    private lateinit var database: JobDatabase
    private lateinit var jobs: RoomJobStore
    private lateinit var series: ArchiveSeriesStore

    @Before fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            JobDatabase::class.java,
        ).build()
        jobs = RoomJobStore(database)
        series = ArchiveSeriesStore(database)
    }

    @After fun closeDatabase() = database.close()

    @Test fun seriesIsAccountScopedAndOnlyOneBatchCanOwnItsCas() = runBlocking {
        jobs.createJob(testAccount(), testJob(id = "seed"), emptyList())
        series.create(testSeries())

        assertNull(series.get("other-account", "series-1"))
        val claimedVersion = series.claimBatch("local-account", "series-1", 0, "batch-1", 2)
        assertEquals(1L, claimedVersion)
        assertThrows(ArchiveSeriesBusyException::class.java) {
            runBlocking { series.claimBatch("local-account", "series-1", 0, "batch-2", 3) }
        }
        assertFalse(series.releaseBatch("local-account", "series-1", claimedVersion, "wrong", 4))
        assertTrue(series.releaseBatch("local-account", "series-1", claimedVersion, "batch-1", 5))
    }

    @Test fun noChangeBatchAdvancesCoverageWithoutCreatingArchiveAndStoresBoundedAnchors() = runBlocking {
        jobs.createJob(testAccount(), testJob(id = "seed"), emptyList())
        series.create(testSeries())
        val claimedVersion = series.claimBatch("local-account", "series-1", 0, "scan-only", 2)

        assertTrue(
            series.commitNoChanges(
                "local-account", "series-1", claimedVersion, "scan-only",
                candidateHighWaterMessageId = 110, anchors = listOf(110, 109, 108), now = 3,
            ),
        )
        val committed = requireNotNull(series.get("local-account", "series-1"))
        assertEquals(110L, committed.committedHighWaterMessageId)
        assertNull(committed.pendingJobId)
        assertEquals(listOf(110L, 109L, 108L), series.anchors("local-account", "series-1"))
        assertEquals(0, database.archiveVolumeDao().forJob("scan-only").size)
    }

    @Test fun incompleteJobCannotAdvanceAndOriginalWatermarkRemainsRetryable() = runBlocking {
        jobs.createJob(testAccount(), testJob(id = "seed"), emptyList())
        series.create(testSeries())
        val batch = testJob(id = "batch-1").copy(seriesId = "series-1")
        jobs.createJob(testAccount(), batch, emptyList())
        database.openHelper.writableDatabase.execSQL(
            "UPDATE export_jobs SET state='PARTIAL' WHERE jobId='batch-1'",
        )
        val claimedVersion = series.claimBatch("local-account", "series-1", 0, "batch-1", 2)

        assertThrows(ArchiveSeriesEvidenceException::class.java) {
            runBlocking {
                series.commitCompleteBatch(
                    "local-account", "series-1", claimedVersion, "batch-1", 120, listOf(120), 3,
                )
            }
        }
        val unchanged = requireNotNull(series.get("local-account", "series-1"))
        assertNull(unchanged.committedHighWaterMessageId)
        assertEquals("batch-1", unchanged.pendingJobId)
        assertTrue(series.releaseBatch("local-account", "series-1", claimedVersion, "batch-1", 4))
    }

    @Test fun deletingAccountCascadesSeriesAndAnchors() = runBlocking {
        jobs.createJob(testAccount(), testJob(id = "seed"), emptyList())
        series.create(testSeries())
        val claimedVersion = series.claimBatch("local-account", "series-1", 0, "scan-only", 2)
        series.commitNoChanges(
            "local-account", "series-1", claimedVersion, "scan-only", 100, listOf(100), 3,
        )

        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM accounts WHERE accountLocalId='local-account'",
        )
        assertNull(series.get("local-account", "series-1"))
        database.openHelper.writableDatabase.query("SELECT COUNT(*) FROM series_anchors").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
    }

    private fun testSeries() = ArchiveSeriesEntity(
        seriesId = "series-1",
        accountLocalId = "local-account",
        chatId = 100,
        includedTypeFlags = 3,
        encryptedTargetTreeUri = encrypted(1, 2, 3),
        createdAtEpochMillis = 1,
        updatedAtEpochMillis = 1,
    )
}
