package com.wangzexiang.quncang.ui.archive

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.RoomJobStore
import com.wangzexiang.quncang.jobs.ArchiveSeriesStore
import com.wangzexiang.quncang.jobs.ArchiveSeriesBusyException
import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.background.AppJobDatabaseRuntime
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessagePage
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveScanCoordinatorInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before fun clean() { AppJobDatabaseRuntime.closeAndDelete(context) }
    @After fun cleanup() { AppJobDatabaseRuntime.closeAndDelete(context) }

    @Test fun protectedTaskLocalVerificationIsPersistedAndReadyPublicationIsAtomic() = runBlocking {
        val coordinator = ArchiveScanCoordinator.create(
            context, EmptyMessages,
            currentChatProtected = { true },
        )
        try {
            val result = coordinator.scan(request(protected = true))
            val paused = readJob(result.jobId)
            assertTrue(paused.protectedObserved)
            assertEquals(JobState.PAUSED_USER, paused.state)
            coordinator.markReady(result)
            val ready = readJob(result.jobId)
            assertEquals(JobState.READY, ready.state)
        } finally { coordinator.clearAndClose() }
    }

    @Test fun protectedTaskDoesNotDependOnUnrelatedGlobalProbeState() = runBlocking {
        val coordinator = ArchiveScanCoordinator.create(
            context, EmptyMessages,
            currentChatProtected = { true },
        )
        try {
            val result = coordinator.scan(request(protected = true))
            coordinator.markReady(result)
            val ready = readJob(result.jobId)
            assertEquals(JobState.READY, ready.state)
            assertTrue(ready.protectedObserved)
            assertTrue(ready.gateEvidenceEpochMillis != null)
        } finally { coordinator.clearAndClose() }
    }

    @Test fun probingSummaryRebuildsAfterCoordinatorRecreationAndCanContinueToReady() = runBlocking {
        val first = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            val original = first.scan(request(protected = false))
            val rebuilt = ArchiveScanCoordinator.create(context, EmptyMessages)
            val restored = requireNotNull(rebuilt.restoreLatestSetup("account-a"))

            assertEquals(original.jobId, restored.result.jobId)
            assertEquals(original.summary, restored.result.summary)
            assertEquals(OutputMode.FOLDER_ONLY, restored.outputMode)
            assertEquals("content", restored.targetTreeUri.scheme)
            assertTrue(restored.targetTreeUri.toString().contains("dev.local.fake"))
            rebuilt.markReady(restored.result)
            assertEquals(JobState.READY, readJob(original.jobId).state)
        } finally { first.clearAndClose() }
    }

    @Test fun interruptedProbingSummaryCanStillBeConfirmedWithoutGenericResume() = runBlocking {
        val first = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            val result = first.scan(request(protected = false))
            val database = JobDatabase.create(context)
            try {
                val store = RoomJobStore(database)
                assertTrue(store.claimJob(result.jobId, JobState.PAUSED_USER, "probe", 1, 1))
                store.transitionJob(result.jobId, JobState.PROBING, "probe", now = 2)
                assertEquals(
                    1,
                    database.exportJobDao().markInterrupted(
                        result.jobId, JobState.PROBING, "different-run", Long.MAX_VALUE,
                    ),
                )
            } finally { database.close() }

            val rebuilt = ArchiveScanCoordinator.create(context, EmptyMessages)
            val restored = requireNotNull(rebuilt.restoreLatestSetup("account-a"))
            assertEquals(JobState.INTERRUPTED, restored.task.state)
            assertEquals(JobState.PROBING, restored.task.resumeFromState)
            rebuilt.markReady(restored.result)
            assertEquals(JobState.READY, readJob(result.jobId).state)
        } finally { first.clearAndClose() }
    }

    @Test fun interruptedScanningCheckpointContinuesInsteadOfBeingPublishedAsReady() = runBlocking {
        val blocked = BlockingSecondPageMessages()
        val first = ArchiveScanCoordinator.create(context, blocked)
        val running = launch { first.scan(request(protected = false)) }
        blocked.secondPageRequested.await()
        running.cancelAndJoin()

        val saved = requireNotNull(first.restoreLatest("account-a"))
        assertEquals(JobState.PAUSED_USER, saved.state)
        assertEquals(JobState.SCANNING, saved.resumeFromState)
        assertEquals(1, saved.visitedItems)

        val rebuilt = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            val resumed = requireNotNull(rebuilt.resumeSetup(saved))
            assertEquals(saved.jobId, resumed.result.jobId)
            assertEquals(1, resumed.result.summary.visitedItems)
            assertEquals(JobState.PAUSED_USER, readJob(saved.jobId).state)
            assertEquals(JobState.PROBING, readJob(saved.jobId).resumeFromState)
        } finally { rebuilt.clearAndClose() }
    }

    @Test fun eachNewBatchPersistsItsOwnDownloadConditionSnapshot() = runBlocking {
        val coordinator = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            val first = coordinator.scan(
                request(false).copy(networkPolicy = NetworkPolicy.ANY, requiresCharging = false),
            )
            val second = coordinator.scan(
                request(false).copy(networkPolicy = NetworkPolicy.UNMETERED, requiresCharging = true),
            )

            val firstRow = readJob(first.jobId)
            val secondRow = readJob(second.jobId)
            assertEquals(NetworkPolicy.ANY, firstRow.networkPolicy)
            assertEquals(false, firstRow.requiresCharging)
            assertEquals(NetworkPolicy.UNMETERED, secondRow.networkPolicy)
            assertEquals(true, secondRow.requiresCharging)
        } finally { coordinator.clearAndClose() }
    }

    @Test fun interruptedFirstSeriesReclaimsTheSameBatchBeforeSetupResume() = runBlocking {
        val blocked = BlockingSecondPageMessages()
        val first = ArchiveScanCoordinator.create(context, blocked)
        val running = launch { first.scan(request(false).copy(keepSavingNewContent = true)) }
        blocked.secondPageRequested.await()
        running.cancelAndJoin()
        val saved = requireNotNull(first.restoreLatest("account-a"))
        val job = readJob(saved.jobId)
        val seriesId = requireNotNull(job.seriesId)
        assertNull(readSeries(seriesId).pendingJobId)

        val rebuilt = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            requireNotNull(rebuilt.resumeSetup(saved))
            assertEquals(saved.jobId, readSeries(seriesId).pendingJobId)
            assertEquals(JobState.PAUSED_USER, readJob(saved.jobId).state)
        } finally { rebuilt.clearAndClose() }
    }

    @Test fun interruptedExistingSeriesReclaimsThenCommitsNoChangesWithoutStrandingLock() = runBlocking {
        val seriesId = seedExistingSeries(highWater = 40L)
        val blocked = BlockingSecondPageMessages()
        val first = ArchiveScanCoordinator.create(context, blocked)
        val running = launch { first.scan(request(false).copy(keepSavingNewContent = true)) }
        blocked.secondPageRequested.await()
        running.cancelAndJoin()
        val saved = requireNotNull(first.restoreLatest("account-a"))
        assertEquals(seriesId, readJob(saved.jobId).seriesId)
        assertNull(readSeries(seriesId).pendingJobId)

        val rebuilt = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            val resumed = requireNotNull(rebuilt.resumeSetup(saved))
            assertTrue(resumed.result.noNewContent)
            assertEquals(JobState.CANCELLED, readJob(saved.jobId).state)
            assertEquals(40L, readSeries(seriesId).committedHighWaterMessageId)
            assertNull(readSeries(seriesId).pendingJobId)
        } finally { rebuilt.clearAndClose() }
    }

    @Test fun resumeNeverStealsSeriesOwnedByAnotherJob() = runBlocking {
        val blocked = BlockingSecondPageMessages()
        val first = ArchiveScanCoordinator.create(context, blocked)
        val running = launch { first.scan(request(false).copy(keepSavingNewContent = true)) }
        blocked.secondPageRequested.await()
        running.cancelAndJoin()
        val saved = requireNotNull(first.restoreLatest("account-a"))
        val seriesId = requireNotNull(readJob(saved.jobId).seriesId)
        val seriesStore = ArchiveSeriesStore(AppJobDatabaseRuntime.get(context))
        val available = requireNotNull(seriesStore.get("account-a", seriesId))
        seriesStore.claimBatch(
            "account-a",
            seriesId,
            available.version,
            "other-job",
            System.currentTimeMillis(),
        )

        val rebuilt = ArchiveScanCoordinator.create(context, EmptyMessages)
        try {
            try {
                rebuilt.resumeSetup(saved)
                throw AssertionError("resume must not steal another job's series claim")
            } catch (_: ArchiveSeriesBusyException) {
                // Expected: the saved task remains paused and the competing owner is untouched.
            }
            assertEquals("other-job", readSeries(seriesId).pendingJobId)
            assertEquals(JobState.PAUSED_USER, readJob(saved.jobId).state)
        } finally { rebuilt.clearAndClose() }
    }

    private fun request(protected: Boolean) = ArchiveScanRequest(
        accountLocalId = "account-a", chatId = -100L, chatTitle = "test",
        sender = SenderRef.User(42), senderDisplayName = "sender",
        minDateInclusive = null, maxDateInclusive = null,
        contentKinds = setOf(MessageContentKind.TEXT), outputMode = OutputMode.FOLDER_ONLY,
        targetTreeUri = Uri.parse("content://dev.local.fake/tree/root"),
        protectedContent = protected,
    )

    private suspend fun readJob(jobId: String): com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity {
        return requireNotNull(
            AppJobDatabaseRuntime.get(context).jobExecutionDao().get("account-a", jobId),
        )
    }

    private suspend fun readSeries(seriesId: String) = requireNotNull(
        ArchiveSeriesStore(AppJobDatabaseRuntime.get(context)).get("account-a", seriesId),
    )

    private suspend fun seedExistingSeries(highWater: Long): String {
        val database = AppJobDatabaseRuntime.get(context)
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) " +
                "VALUES('account-a',1,1)",
        )
        val seriesId = "existing-series-$highWater"
        val codec = AndroidKeystoreSensitiveValueCodec()
        fun encrypted(field: String, value: String) = codec.encrypt(
            value.toByteArray(), SensitiveFieldAad.forRecord(seriesId, field, seriesId),
        )
        val store = ArchiveSeriesStore(database)
        store.create(ArchiveSeriesEntity(
            seriesId = seriesId,
            accountLocalId = "account-a",
            chatId = -100L,
            encryptedChatTitle = encrypted("chat-title", "test"),
            senderId = 42L,
            senderKind = SenderKind.USER,
            includedTypeFlags = 1L shl MessageContentKind.TEXT.ordinal,
            encryptedTargetTreeUri = encrypted("target-tree-uri", "content://dev.local.fake/tree/root"),
            outputMode = OutputMode.FOLDER_ONLY,
            networkPolicy = NetworkPolicy.UNMETERED,
            requiresCharging = true,
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        ))
        val claimed = store.claimBatch("account-a", seriesId, 0, "seed", 2)
        assertTrue(store.commitNoChanges(
            "account-a", seriesId, claimed, "seed", highWater, listOf(highWater), 3,
        ))
        return seriesId
    }

    private object EmptyMessages : TelegramMessageService {
        override suspend fun searchPage(request: MessageSearchRequest) = MessagePage(emptyList(), 0, 0)
        override fun scan(request: MessageSearchRequest): Flow<MessagePage> = flow { emit(searchPage(request)) }
    }

    private class BlockingSecondPageMessages : TelegramMessageService {
        val secondPageRequested = CompletableDeferred<Unit>()
        private val never = CompletableDeferred<Unit>()

        override suspend fun searchPage(request: MessageSearchRequest): MessagePage =
            if (request.fromMessageId == 0L) {
                MessagePage(
                    emptyList(), nextFromMessageId = 50L,
                    approximateTotalCount = 1, scannedMessageCount = 1,
                )
            } else {
                secondPageRequested.complete(Unit)
                never.await()
                error("unreachable")
            }

        override fun scan(request: MessageSearchRequest): Flow<MessagePage> = flow {
            emit(searchPage(request))
        }
    }
}
