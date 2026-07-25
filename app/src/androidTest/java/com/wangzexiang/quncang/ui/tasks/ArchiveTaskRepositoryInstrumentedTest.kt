package com.wangzexiang.quncang.ui.tasks

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.background.ResourceSnapshot
import com.wangzexiang.quncang.background.ResourceSnapshotProvider
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.MessageItemState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.OutputMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ArchiveTaskRepositoryInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var database: JobDatabase

    @Before fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, JobDatabase::class.java).build()
        runBlocking {
            database.exportJobDao().upsertAccount(AccountEntity(ACCOUNT, createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        }
    }

    @After fun tearDown() = database.close()

    @Test fun keysetRepositoryLoadsMoreThanFiveHundredRowsExactlyOnce() = runBlocking {
        repeat(520) { index ->
            database.exportJobDao().insertJob(job("job-${index.toString().padStart(4, '0')}", 10_000L - index))
        }
        val repository = repository(healthy())
        val loaded = mutableListOf<ArchiveTaskSummaryData>()
        var cursor: ArchiveHistoryCursor? = null
        do {
            val page = repository.loadHistoryPage(cursor, 37)
            loaded += page.rows
            cursor = page.nextCursor
        } while (page.canLoadMore)

        assertEquals(520, loaded.size)
        assertEquals(520, loaded.map { it.jobId }.distinct().size)
        assertEquals("job-0000", loaded.first().jobId)
        assertEquals("job-0519", loaded.last().jobId)
    }

    @Test fun chatTitleIsDecryptedAndFailureNeverLeaksCiphertext() = runBlocking {
        database.exportJobDao().insertJob(
            job("good", 2).copy(encryptedChatTitle = PlainCodec.encrypt("家人群".toByteArray(), byteArrayOf())),
        )
        database.exportJobDao().insertJob(
            job("bad", 1).copy(encryptedChatTitle = EncryptedValue.fromCiphertext("secret-ciphertext".toByteArray())),
        )
        val good = repository(healthy(), PlainCodec).observeRecent(2).first().first { it.jobId == "good" }
        val bad = repository(healthy(), RejectingCodec).observeRecent(2).first().first { it.jobId == "bad" }

        assertEquals("家人群", good.chatTitle)
        assertEquals(UNAVAILABLE_CHAT_TITLE, bad.chatTitle)
        assertFalse(bad.chatTitle.contains("secret"))
    }

    @Test fun resumePreflightReturnsActionableResourceReasonsWithoutChangingState() = runBlocking {
        val cases = listOf(
            ResourceSnapshot(false, false, true, false, true) to ResourcePauseReason.NETWORK_POLICY,
            ResourceSnapshot(true, true, false, false, true) to ResourcePauseReason.CHARGING_REQUIRED,
            ResourceSnapshot(true, true, true, true, true) to ResourcePauseReason.THERMAL,
            ResourceSnapshot(true, true, true, false, false) to ResourcePauseReason.STORAGE,
            ResourceSnapshot(true, false, true, false, true) to ResourcePauseReason.NETWORK_POLICY,
        )
        cases.forEachIndexed { index, (snapshot, expected) ->
            val id = "paused-$index"
            database.exportJobDao().insertJob(job(id, index.toLong()).copy(state = JobState.PAUSED_RESOURCE))
            assertEquals(
                ArchiveTaskActionResult.ResourceBlocked(expected),
                repository(snapshot).resume(id),
            )
            assertEquals(JobState.PAUSED_RESOURCE, database.exportJobDao().getJob(id)?.state)
        }
    }

    @Test fun failedItemRetryUsesTheSameResourcePreflight() = runBlocking {
        database.exportJobDao().insertJob(job("retry-parent", 1))
        val blocked = ResourceSnapshot(false, false, true, false, true)

        assertEquals(
            ArchiveTaskActionResult.ResourceBlocked(ResourcePauseReason.NETWORK_POLICY),
            repository(blocked).retryFailed("retry-parent"),
        )
    }

    @Test fun quickSavePreflightSkipsSafPermissionButUnknownFailsClosed() = runBlocking {
        database.exportJobDao().insertJob(
            job("archive-ready", 3).copy(state = JobState.READY),
        )
        database.exportJobDao().insertJob(
            job("quick-ready", 2).copy(
                state = JobState.READY,
                jobPurpose = JobPurpose.QUICK_SAVE,
            ),
        )
        database.exportJobDao().insertJob(
            job("unknown-ready", 1).copy(
                state = JobState.READY,
                jobPurpose = JobPurpose.UNKNOWN,
            ),
        )
        val blockedNetwork = ResourceSnapshot(false, false, true, false, true)
        val repository = repository(blockedNetwork, storagePermission = false)

        assertEquals(
            ArchiveTaskActionResult.StoragePermissionRequired,
            repository.reschedule("archive-ready"),
        )
        assertEquals(
            ArchiveTaskActionResult.ResourceBlocked(ResourcePauseReason.NETWORK_POLICY),
            repository.reschedule("quick-ready"),
        )
        assertEquals(
            ArchiveTaskActionResult.LocalDataUnavailable,
            repository.reschedule("unknown-ready"),
        )
    }

    @Test fun aggregateUsesRealPerMediaFailureCodesInStablePriorityOrder() = runBlocking {
        val id = "partial"
        database.exportJobDao().insertJob(job(id, 1).copy(state = JobState.PARTIAL))
        val codes = listOf(FailureCode.NETWORK, FailureCode.INTEGRITY_FAILED, FailureCode.NETWORK)
        database.messageItemDao().insertIgnoringDuplicates(codes.mapIndexed { index, _ ->
            MessageItemEntity(
                jobId = id, chatId = 1, messageId = index.toLong() + 1, ordinal = index.toLong(),
                senderId = 1, senderKind = SenderKind.USER, sentAtEpochSeconds = 1,
                messageType = ArchiveMessageType.PHOTO, status = MessageItemState.FAILED,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            )
        })
        database.downloadItemDao().insertIgnoringDuplicates(codes.mapIndexed { index, code ->
            DownloadItemEntity(
                jobId = id, chatId = 1, messageId = index.toLong() + 1,
                mediaKind = "photo", targetRelativeName = "$index.jpg",
                status = DownloadItemState.FAILED, failureCode = code,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            )
        })

        val aggregate = database.jobResultDao().getDownloadAggregateSnapshot(ACCOUNT, id)

        assertEquals(2, aggregate.networkFailureItems)
        assertEquals(1, aggregate.integrityFailureItems)
        assertEquals(
            listOf(FailureCode.INTEGRITY_FAILED to 1L, FailureCode.NETWORK to 2L),
            aggregate.failureSummaries(),
        )
    }

    @Test fun reauthorizeEncryptsNewTreeAndResumesSameJobWithoutLosingProgress() = runBlocking {
        val id = "permission-paused"
        val oldCiphertext = PlainCodec.encrypt("content://old/tree/root".toByteArray(), byteArrayOf())
        database.exportJobDao().insertJob(
            job(id, 1).copy(
                state = JobState.PAUSED_PERMISSION,
                encryptedTargetTreeUri = oldCiphertext,
                scannedItems = 11,
                downloadedItems = 7,
                verifiedItems = 6,
                resourcePauseReason = ResourcePauseReason.PERMISSION_REQUIRED,
            ),
        )
        val codec = RecordingCodec()
        val target = Uri.parse("content://example.documents/tree/new-root")
        val repository = repository(
            healthy(),
            codec = codec,
            storagePermission = false,
            replacementStoragePermission = true,
        )

        val result = repository.reauthorizeStorage(id, target)
        val saved = requireNotNull(database.exportJobDao().getJob(id))

        assertTrue(result is ArchiveTaskActionResult.Updated)
        assertEquals(JobState.READY, saved.state)
        assertEquals(null, saved.resourcePauseReason)
        assertEquals(11, saved.scannedItems)
        assertEquals(7, saved.downloadedItems)
        assertEquals(6, saved.verifiedItems)
        assertEquals(0, saved.copiedItems)
        assertEquals(0, saved.copiedBytes)
        assertEquals(target.toString(), saved.encryptedTargetTreeUri.copyBytes().toString(Charsets.UTF_8))
        assertTrue(codec.lastAad!!.contentEquals(
            com.wangzexiang.quncang.jobs.security.SensitiveFieldAad.forRecord(
                id, "target-tree-uri", id,
            ),
        ))
    }

    @Test fun reauthorizeRejectsUnverifiableCopiedProgressWithoutChangingTarget() = runBlocking {
        val id = "permission-copied-without-private-evidence"
        database.exportJobDao().insertJob(
            job(id, 1).copy(
                state = JobState.PAUSED_PERMISSION,
                copiedItems = 1,
                copiedBytes = 444,
                resourcePauseReason = ResourcePauseReason.PERMISSION_REQUIRED,
            ),
        )
        val before = requireNotNull(database.exportJobDao().getJob(id))
        val repository = repository(
            healthy(), storagePermission = false, replacementStoragePermission = true,
        )

        assertEquals(
            ArchiveTaskActionResult.TargetChangeRequiresNewTask,
            repository.reauthorizeStorage(id, Uri.parse("content://example.documents/tree/new-root")),
        )
        val after = requireNotNull(database.exportJobDao().getJob(id))
        assertEquals(before.state, after.state)
        assertEquals(before.encryptedTargetTreeUri, after.encryptedTargetTreeUri)
        assertEquals(before.checkpointVersion, after.checkpointVersion)
        assertEquals(before.copiedItems, after.copiedItems)
        assertEquals(before.copiedBytes, after.copiedBytes)
    }

    @Test fun reauthorizeFailureLeavesOldUriStateAndProgressUntouched() = runBlocking {
        val id = "permission-failure"
        database.exportJobDao().insertJob(
            job(id, 1).copy(
                state = JobState.PAUSED_PERMISSION,
                copiedItems = 4,
                copiedBytes = 444,
                resourcePauseReason = ResourcePauseReason.PERMISSION_REQUIRED,
            ),
        )
        val before = requireNotNull(database.exportJobDao().getJob(id))
        val repository = repository(
            healthy(),
            codec = EncryptRejectingCodec,
            storagePermission = false,
            replacementStoragePermission = true,
        )

        assertEquals(
            ArchiveTaskActionResult.LocalDataUnavailable,
            repository.reauthorizeStorage(id, Uri.parse("content://example.documents/tree/new-root")),
        )
        val after = requireNotNull(database.exportJobDao().getJob(id))
        assertEquals(before.state, after.state)
        assertEquals(before.encryptedTargetTreeUri, after.encryptedTargetTreeUri)
        assertEquals(before.checkpointVersion, after.checkpointVersion)
        assertEquals(before.copiedItems, after.copiedItems)
        assertEquals(before.copiedBytes, after.copiedBytes)
    }

    @Test fun reauthorizeRejectsWrongStateAndNonTreeUriWithoutMutation() = runBlocking {
        database.exportJobDao().insertJob(job("complete", 1))
        database.exportJobDao().insertJob(
            job("paused", 2).copy(
                state = JobState.PAUSED_PERMISSION,
                resourcePauseReason = ResourcePauseReason.PERMISSION_REQUIRED,
            ),
        )
        val repository = repository(
            healthy(), storagePermission = false, replacementStoragePermission = true,
        )

        assertEquals(
            ArchiveTaskActionResult.Stale,
            repository.reauthorizeStorage("complete", Uri.parse("content://example.documents/tree/new-root")),
        )
        assertEquals(
            ArchiveTaskActionResult.StoragePermissionRequired,
            repository.reauthorizeStorage("paused", Uri.parse("content://example.documents/document/file")),
        )
        assertEquals(JobState.PAUSED_PERMISSION, database.exportJobDao().getJob("paused")?.state)
    }

    @Test fun explicitResumeRefreshesOnlyThisApprovedTasksExpiredEvidence() = runBlocking {
        val now = TimeUnit.HOURS.toMillis(30)
        database.exportJobDao().insertJob(
            job("protected-paused", 1).copy(
                state = JobState.PAUSED_RESOURCE,
                resumeFromState = JobState.DOWNLOADING,
                protectedObserved = true,
                protectedGateStatus = ProtectedGateStatus.APPROVED,
                gateEvidenceEpochMillis = 1,
                gateEvidenceVersion = 4,
            ),
        )
        database.exportJobDao().insertJob(
            job("sibling", 2).copy(
                state = JobState.PAUSED_RESOURCE,
                resumeFromState = JobState.DOWNLOADING,
                protectedObserved = true,
                protectedGateStatus = ProtectedGateStatus.APPROVED,
                gateEvidenceEpochMillis = 2,
                gateEvidenceVersion = 7,
            ),
        )
        val repository = repository(healthy(), now = now)

        val result = repository.resume("protected-paused")
        val resumed = requireNotNull(database.exportJobDao().getJob("protected-paused"))
        val sibling = requireNotNull(database.exportJobDao().getJob("sibling"))

        assertTrue(result is ArchiveTaskActionResult.Updated)
        assertEquals(JobState.READY, resumed.state)
        assertEquals(now, resumed.gateEvidenceEpochMillis)
        assertEquals(5L, resumed.gateEvidenceVersion)
        assertEquals(JobState.PAUSED_RESOURCE, sibling.state)
        assertEquals(2L, sibling.gateEvidenceEpochMillis)
        assertEquals(7L, sibling.gateEvidenceVersion)
    }

    @Test fun explicitProtectedRetryRefreshesOnlyTerminalParentEvidenceAndCopiesItToChild() = runBlocking {
        val timestamp = TimeUnit.HOURS.toMillis(30)
        val id = "protected-retry-parent"
        database.exportJobDao().insertJob(
            job(id, 1).copy(
                state = JobState.FAILED,
                protectedObserved = true,
                protectedGateStatus = ProtectedGateStatus.APPROVED,
                gateEvidenceEpochMillis = 1,
                gateEvidenceVersion = 4,
            ),
        )
        database.messageItemDao().insertIgnoringDuplicates(listOf(
            MessageItemEntity(
                jobId = id, chatId = 1, messageId = 10, ordinal = 0,
                senderId = 1, senderKind = SenderKind.USER, sentAtEpochSeconds = 1,
                messageType = ArchiveMessageType.PHOTO,
                encryptedContentPayload = PlainCodec.encrypt(byteArrayOf(1), byteArrayOf()),
                encryptedMediaReference = PlainCodec.encrypt(byteArrayOf(2), byteArrayOf()),
                status = MessageItemState.FAILED,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            ),
        ))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            DownloadItemEntity(
                jobId = id, chatId = 1, messageId = 10, tdlibFileId = 7,
                mediaKind = "photo", targetRelativeName = "10.jpg",
                status = DownloadItemState.FAILED, failureCode = FailureCode.NETWORK,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            ),
        ))

        val result = repository(healthy(), now = timestamp).retryFailed(id)
        assertTrue(result is ArchiveTaskActionResult.RetryCreated)
        val parent = requireNotNull(database.exportJobDao().getJob(id))
        val child = (result as ArchiveTaskActionResult.RetryCreated).job
        assertEquals(timestamp, parent.gateEvidenceEpochMillis)
        assertEquals(5L, parent.gateEvidenceVersion)
        assertEquals(JobState.FAILED, parent.state)
        assertEquals(id, child.parentJobId)
        assertEquals(JobState.READY, child.state)
        assertEquals(timestamp, child.gateEvidenceEpochMillis)
        assertEquals(1L, child.gateEvidenceVersion)
    }

    private fun repository(
        snapshot: ResourceSnapshot,
        codec: SensitiveValueCodec = PlainCodec,
        storagePermission: Boolean = true,
        replacementStoragePermission: Boolean = true,
        now: Long = 10_000,
    ) = AndroidArchiveTaskRepository(
        context = context,
        accountLocalId = ACCOUNT,
        database = database,
        codec = codec,
        resources = ResourceSnapshotProvider { snapshot },
        storagePermissionOverride = { storagePermission },
        replacementStoragePermissionOverride = { replacementStoragePermission },
        schedule = { _, _ -> true },
        now = { now },
    )

    private fun job(id: String, created: Long) = ExportJobEntity(
        jobId = id,
        accountLocalId = ACCOUNT,
        chatId = 1,
        includedTypeFlags = 1,
        encryptedTargetTreeUri = PlainCodec.encrypt("content://tree".toByteArray(), byteArrayOf()),
        encryptedChatTitle = PlainCodec.encrypt("测试群".toByteArray(), byteArrayOf()),
        outputMode = OutputMode.FOLDER_ONLY,
        state = JobState.COMPLETED,
        networkPolicy = NetworkPolicy.UNMETERED,
        requiresCharging = true,
        createdAtEpochMillis = created,
        updatedAtEpochMillis = created,
    )

    private object PlainCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue =
            EncryptedValue.fromCiphertext(plaintext)
        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray = ciphertext.copyBytes()
    }

    private object RejectingCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue = error("unused")
        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray = throw SecurityException()
    }

    private class RecordingCodec : SensitiveValueCodec {
        var lastAad: ByteArray? = null
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue {
            lastAad = associatedData.copyOf()
            return EncryptedValue.fromCiphertext(plaintext)
        }
        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray =
            ciphertext.copyBytes()
    }

    private object EncryptRejectingCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue =
            throw SecurityException("keystore unavailable")
        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray =
            ciphertext.copyBytes()
    }

    private companion object {
        const val ACCOUNT = "account"
        fun healthy() = ResourceSnapshot(true, true, true, false, true)
    }
}
