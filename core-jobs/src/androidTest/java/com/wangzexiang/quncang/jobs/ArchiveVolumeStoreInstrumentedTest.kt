package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveVolumeStoreInstrumentedTest {
    private lateinit var database: JobDatabase
    private lateinit var jobs: RoomJobStore
    private lateinit var volumes: ArchiveVolumeStore

    @Before fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            JobDatabase::class.java,
        ).build()
        jobs = RoomJobStore(database)
        volumes = ArchiveVolumeStore(database)
    }

    @After fun closeDatabase() = database.close()

    @Test fun immutablePlanIsIdempotentAcrossResumeButRejectsDifferentNumberingOrPayload() = runBlocking {
        val job = testJob().copy(
            zipPackagingPolicy = ZipPackagingPolicy.INDEPENDENT_VOLUMES,
            zipVolumeLimitBytes = 2_000,
        )
        jobs.createJob(testAccount(), job, emptyList())
        val plan = listOf(volume(1, 2, 900), volume(2, 2, 800))
        volumes.ensurePlan("local-account", "job-1", plan)
        volumes.ensurePlan(
            "local-account", "job-1", plan.map { it.copy(createdAtEpochMillis = 9, updatedAtEpochMillis = 9) },
        )
        assertEquals(listOf(1, 2), volumes.forJob("local-account", "job-1").map { it.volumeIndex })

        assertThrows(ArchiveVolumePlanConflictException::class.java) {
            runBlocking {
                volumes.ensurePlan("local-account", "job-1", plan.mapIndexed { index, value ->
                    if (index == 1) value.copy(payloadBytes = 801) else value
                })
            }
        }
        assertTrue(volumes.forJob("other-account", "job-1").isEmpty())
    }

    @Test fun onlyLeasedOwnerCanAdvanceAndVerifiedReceiptSurvivesResume() = runBlocking {
        val job = testJob().copy(
            zipPackagingPolicy = ZipPackagingPolicy.INDEPENDENT_VOLUMES,
            zipVolumeLimitBytes = 2_000,
        )
        jobs.createJob(testAccount(), job, emptyList())
        volumes.ensurePlan("local-account", "job-1", listOf(volume(1, 1, 900)))
        jobs.claimJob("job-1", JobState.CREATED, "owner", now = 2, leaseDurationMillis = 100)

        assertTrue(!volumes.markWriting("local-account", "job-1", 1, "stale", 3))
        assertTrue(volumes.markWriting("local-account", "job-1", 1, "owner", 3))
        assertTrue(
            volumes.recordVerified(
                "local-account", "job-1", 1, encrypted(7), 950, "b".repeat(64), "owner", 4,
            ),
        )
        val verified = volumes.forJob("local-account", "job-1").single()
        assertEquals(ArchiveVolumeState.VERIFIED, verified.state)
        assertEquals(950L, verified.verifiedArchiveBytes)
        assertEquals("b".repeat(64), verified.verifiedArchiveSha256)
    }

    private fun volume(index: Int, count: Int, payloadBytes: Long) = ArchiveVolumeEntity(
        jobId = "job-1",
        volumeIndex = index,
        expectedVolumeCount = count,
        archiveArtifactKey = "archive:zip64:${index.toString().padStart(6, '0')}",
        planSha256 = "a".repeat(64),
        payloadBytes = payloadBytes,
        estimatedArchiveBytes = payloadBytes + 100,
        entryCount = 1,
        createdAtEpochMillis = 1,
        updatedAtEpochMillis = 1,
    )
}
