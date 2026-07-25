package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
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
class BackgroundJobStoreInstrumentedTest {
    private lateinit var database: JobDatabase
    private lateinit var foreground: RoomJobStore
    private lateinit var background: BackgroundJobStore

    @Before fun setup() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), JobDatabase::class.java,
        ).build()
        foreground = RoomJobStore(database)
        background = BackgroundJobStore(database, gateEvidenceMaxAgeMillis = 100)
    }

    @After fun close() = database.close()

    @Test fun accountScopeAndGenerationRejectWrongAccountAndStaleNotification() = runBlocking {
        readyJob(protected = false)
        assertNull(background.get("other-account", "job-1"))
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "worker",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        assertEquals(1, owned.generation)
        assertFalse(background.requestAction("other-account", "job-1", 1, RequestedAction.CANCEL, 11))
        assertFalse(background.requestAction("local-account", "job-1", 0, RequestedAction.CANCEL, 11))
        assertTrue(background.requestAction("local-account", "job-1", 1, RequestedAction.PAUSE, 11))
    }

    @Test fun protectedObservationIsStickyAndExpiredEvidenceDownshiftsOnHeartbeat() = runBlocking {
        readyJob(protected = true)
        val ready = background.get("local-account", "job-1")!!
        assertTrue(ready.protectedObserved)
        assertEquals(ProtectedGateStatus.APPROVED, ready.protectedGateStatus)
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "worker",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        assertFalse(background.heartbeat(owned, now = 200, leaseDurationMillis = 100))
        val paused = background.get("local-account", "job-1")!!
        assertTrue(paused.protectedObserved)
        assertEquals(JobState.PAUSED_RESOURCE, paused.state)
    }

    @Test fun protectedActiveTaskRefreshesOnlyItsOwnEvidenceOnHealthyHeartbeats() = runBlocking {
        readyJob(protected = true)
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "worker",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 200,
        )!!

        assertTrue(background.heartbeat(owned, now = 100, leaseDurationMillis = 200))
        assertEquals(100L, background.get("local-account", "job-1")!!.gateEvidenceEpochMillis)
        assertTrue(background.heartbeat(owned, now = 190, leaseDurationMillis = 200))
        val active = background.get("local-account", "job-1")!!
        assertEquals(JobState.DOWNLOADING, active.state)
        assertEquals(190L, active.gateEvidenceEpochMillis)
    }

    @Test fun readyPublicationRejectsProtectedJobWithoutApprovedEvidence() = runBlocking {
        foreground.createJob(testAccount(), testJob(), emptyList())
        assertTrue(foreground.claimJob("job-1", JobState.CREATED, "scan", 1, 100))
        foreground.transitionJob("job-1", JobState.SCANNING, "scan", now = 2)
        foreground.transitionJob("job-1", JobState.PROBING, "scan", now = 3)
        background.checkpointGateEvidence("local-account", "job-1", "scan", true, false, null, 4)
        val version = background.get("local-account", "job-1")!!.gateEvidenceVersion
        assertTrue(runCatching {
            background.markReady("local-account", "job-1", "scan", version, 5)
        }.exceptionOrNull() is ConcurrentJobMutationException)
    }

    @Test fun protectedGateEvidenceUsesClosedTimeIntervalAcrossExecutionLifecycle() = runBlocking {
        foreground.createJob(testAccount(), testJob(), emptyList())
        assertTrue(foreground.claimJob("job-1", JobState.CREATED, "scan", 1, 100))
        foreground.transitionJob("job-1", JobState.SCANNING, "scan", now = 2)
        foreground.transitionJob("job-1", JobState.PROBING, "scan", now = 3)

        assertTrue(runCatching {
            background.checkpointGateEvidence(
                "local-account", "job-1", "scan",
                protectedObserved = true,
                approved = true,
                evidenceAtEpochMillis = 6,
                now = 5,
            )
        }.exceptionOrNull() is IllegalArgumentException)

        background.checkpointGateEvidence(
            "local-account", "job-1", "scan",
            protectedObserved = true,
            approved = true,
            evidenceAtEpochMillis = 5,
            now = 5,
        )
        val version = background.get("local-account", "job-1")!!.gateEvidenceVersion
        background.markReady("local-account", "job-1", "scan", version, now = 5)

        setFutureGateEvidence("job-1", evidenceAt = 101)
        assertNull(background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "future-worker",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        ))

        setFutureGateEvidence("job-1", evidenceAt = 10)
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "worker",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        setFutureGateEvidence("job-1", evidenceAt = 201)
        assertFalse(background.heartbeat(owned, now = 20, leaseDurationMillis = 100))
        val paused = background.get("local-account", "job-1")!!
        assertEquals(JobState.PAUSED_RESOURCE, paused.state)
        assertEquals(ResourcePauseReason.GATE_EVIDENCE_EXPIRED, paused.resourcePauseReason)
        assertFalse(background.resumeToReady("local-account", "job-1", owned.generation, now = 20))
    }

    @Test fun keysetDownloadPagesDoNotRepeatOrSkipEqualOrdinals() = runBlocking {
        foreground.createJob(testAccount(), testJob(), emptyList())
        foreground.claimJob("job-1", JobState.CREATED, "scan", 1, 100)
        foreground.transitionJob("job-1", JobState.SCANNING, "scan", now = 2)
        foreground.insertScannedPage("job-1", pageOf(10, 11, 12), null, 1, "scan", 3)
        foreground.transitionJob("job-1", JobState.PROBING, "scan", now = 4)
        background.checkpointGateEvidence("local-account", "job-1", "scan", false, false, null, 5)
        val version = background.get("local-account", "job-1")!!.gateEvidenceVersion
        background.markReady("local-account", "job-1", "scan", version, 6)
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.DATA_SYNC_FOREGROUND_SERVICE, "worker",
            now = 7, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        val first = background.runnableDownloads(owned, DownloadPageCursor(), 8, 2)
        assertEquals(listOf(10L, 11L), first.map { it.item.messageId })
        val cursor = DownloadPageCursor(first.last().messageOrdinal, first.last().item.messageId)
        val second = background.runnableDownloads(owned, cursor, 8, 2)
        assertEquals(listOf(12L), second.map { it.item.messageId })
    }

    @Test fun retryThatExpiresBehindKeysetCursorForcesRestartBeforeOutput() = runBlocking {
        foreground.createJob(testAccount(), testJob(), emptyList())
        foreground.claimJob("job-1", JobState.CREATED, "scan", 1, 100)
        foreground.transitionJob("job-1", JobState.SCANNING, "scan", now = 2)
        foreground.insertScannedPage("job-1", pageOf(10, 11), null, 1, "scan", 3)
        foreground.transitionJob("job-1", JobState.PROBING, "scan", now = 4)
        background.checkpointGateEvidence("local-account", "job-1", "scan", false, false, null, 5)
        background.markReady(
            "local-account", "job-1", "scan",
            background.get("local-account", "job-1")!!.gateEvidenceVersion, 6,
        )
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.DATA_SYNC_FOREGROUND_SERVICE, "worker",
            now = 7, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        val attempt = foreground.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.PENDING, DownloadItemState.DOWNLOADING,
            "worker", 0, attemptDelta = 1, now = 8,
        )
        foreground.checkpointDownload(
            "job-1", 100, 10, DownloadItemState.DOWNLOADING, DownloadItemState.RETRY_WAIT,
            "worker", attempt, retryAtEpochMillis = 20, now = 9,
        )

        val first = background.runnableDownloads(owned, DownloadPageCursor(), now = 10, limit = 1)
        assertEquals(listOf(11L), first.map { it.item.messageId })
        val cursor = DownloadPageCursor(first.single().messageOrdinal, first.single().item.messageId)
        assertTrue(background.runnableDownloads(owned, cursor, now = 20, limit = 1).isEmpty())
        assertEquals(20L, background.earliestRetry(owned, now = 20))
        // ProductionMediaExportPipeline sees this due deadline and starts a fresh keyset walk.
        assertEquals(
            10L,
            background.runnableDownloads(owned, DownloadPageCursor(), now = 20, limit = 1)
                .single().item.messageId,
        )
    }

    @Test fun liveLeasePublishesExactDurableRecoveryDeadlineAndRecoversAfterIt() = runBlocking {
        readyJob(protected = false)
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "dead-process",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        val live = background.nextLiveExecutionLease("local-account", "replacement-process", now = 50)!!
        assertEquals("job-1", live.jobId)
        assertEquals(owned.generation, live.executionGeneration)
        assertEquals(110L, live.leaseUntilEpochMillis)
        assertTrue(background.recoverInterruptedJobs("local-account", "replacement-process", now = 110).isEmpty())
        assertEquals(
            1,
            background.recoverInterruptedJobs("local-account", "replacement-process", now = 111).size,
        )
        assertEquals(JobState.INTERRUPTED, background.get("local-account", "job-1")!!.state)
    }

    @Test fun exportPagesUseChronologicalNumericOrderAndRemainOwned() = runBlocking {
        foreground.createJob(testAccount(), testJob(), emptyList())
        foreground.claimJob("job-1", JobState.CREATED, "scan", 1, 100)
        foreground.transitionJob("job-1", JobState.SCANNING, "scan", now = 2)
        val messages = listOf(
            testMessage(30, ordinal = 0).copy(sentAtEpochSeconds = 300),
            testMessage(20, ordinal = 1).copy(sentAtEpochSeconds = 100),
            testMessage(10, ordinal = 2).copy(sentAtEpochSeconds = 100),
        )
        foreground.insertScannedPage(
            "job-1",
            ScannedMessagePage(messages, messages.map { testDownload(it.messageId) }, null),
            null,
            1,
            "scan",
            3,
        )
        foreground.transitionJob("job-1", JobState.PROBING, "scan", now = 4)
        background.checkpointGateEvidence("local-account", "job-1", "scan", false, false, null, 5)
        background.markReady(
            "local-account",
            "job-1",
            "scan",
            background.get("local-account", "job-1")!!.gateEvidenceVersion,
            6,
        )
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.DATA_SYNC_FOREGROUND_SERVICE, "worker",
            now = 7, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        val first = background.ownedMessagesInExportOrder(owned, ExportMessagePageCursor(), 8, 2)
        assertEquals(listOf(10L, 20L), first.map { it.messageId })
        val last = first.last()
        val second = background.ownedMessagesInExportOrder(
            owned, ExportMessagePageCursor(last.sentAtEpochSeconds, last.messageId), 8, 2,
        )
        assertEquals(listOf(30L), second.map { it.messageId })
        assertTrue(background.ownedMessagesInExportOrder(owned.copy(accountLocalId = "other"), ExportMessagePageCursor(), 8).isEmpty())
        assertTrue(background.ownedMessagesInExportOrder(owned, ExportMessagePageCursor(), 108).isEmpty())
    }

    @Test fun staleScheduledGenerationCannotClaimAndCancelIsTerminalWithOrWithoutOwner() = runBlocking {
        readyJob(protected = false)
        assertNull(background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "stale",
            now = 10, expectedExecutionGeneration = 9, leaseDurationMillis = 100,
        ))
        val owned = background.claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "live",
            now = 10, expectedExecutionGeneration = 0, leaseDurationMillis = 100,
        )!!
        assertTrue(background.cancel("local-account", "job-1", owned.generation, 11))
        val cancelledOwned = background.get("local-account", "job-1")!!
        assertEquals(JobState.CANCELLED, cancelledOwned.state)
        assertEquals(RequestedAction.CANCEL, cancelledOwned.requestedAction)
        assertNull(cancelledOwned.ownerRunToken)
        assertNull(cancelledOwned.ownerLeaseUntilEpochMillis)
        assertEquals(ExecutionBackend.NONE, cancelledOwned.executionBackend)
        assertFalse(background.resumeToReady("local-account", "job-1", owned.generation, 12))

        readyJobWithId("job-2")
        assertTrue(background.cancel("local-account", "job-2", 0, 20))
        val cancelledUnowned = background.get("local-account", "job-2")!!
        assertEquals(JobState.CANCELLED, cancelledUnowned.state)
        assertEquals(RequestedAction.CANCEL, cancelledUnowned.requestedAction)
    }

    @Test fun setupManagedPausedScanAndProbeCanNeverUseGenericResumeToReady() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        assertTrue(store.claimJob("job-1", JobState.CREATED, "scan-1", 1, 100))
        store.transitionJob("job-1", JobState.SCANNING, "scan-1", now = 2)
        store.transitionJob("job-1", JobState.PAUSED_USER, "scan-1", now = 3)
        assertFalse(background.resumeToReady("local-account", "job-1", 0, 4))

        assertTrue(store.claimJob("job-1", JobState.PAUSED_USER, "scan-2", 5, 100))
        store.transitionJob("job-1", JobState.SCANNING, "scan-2", now = 6)
        store.transitionJob("job-1", JobState.PROBING, "scan-2", now = 7)
        store.transitionJob("job-1", JobState.PAUSED_USER, "scan-2", now = 8)
        assertFalse(background.resumeToReady("local-account", "job-1", 0, 9))
    }

    private suspend fun readyJobWithId(id: String) {
        val original = testJob()
        foreground.createJob(testAccount(), original.copy(jobId = id), emptyList())
        foreground.claimJob(id, JobState.CREATED, "scan", 1, 100)
        foreground.transitionJob(id, JobState.SCANNING, "scan", now = 2)
        foreground.transitionJob(id, JobState.PROBING, "scan", now = 3)
        background.checkpointGateEvidence("local-account", id, "scan", false, false, null, 4)
        val version = background.get("local-account", id)!!.gateEvidenceVersion
        background.markReady("local-account", id, "scan", version, 5)
    }

    private suspend fun readyJob(protected: Boolean) {
        foreground.createJob(testAccount(), testJob(), emptyList())
        foreground.claimJob("job-1", JobState.CREATED, "scan", 1, 100)
        foreground.transitionJob("job-1", JobState.SCANNING, "scan", now = 2)
        foreground.transitionJob("job-1", JobState.PROBING, "scan", now = 3)
        background.checkpointGateEvidence(
            "local-account", "job-1", "scan", protected, protected,
            4.takeIf { protected }?.toLong(), 4,
        )
        val version = background.get("local-account", "job-1")!!.gateEvidenceVersion
        background.markReady("local-account", "job-1", "scan", version, 5)
    }

    private fun setFutureGateEvidence(jobId: String, evidenceAt: Long) {
        database.openHelper.writableDatabase.execSQL(
            """
            UPDATE export_jobs
            SET protectedObserved=1, protectedGateStatus='APPROVED', gateEvidenceEpochMillis=?
            WHERE accountLocalId='local-account' AND jobId=?
            """.trimIndent(),
            arrayOf<Any>(evidenceAt, jobId),
        )
    }
}
