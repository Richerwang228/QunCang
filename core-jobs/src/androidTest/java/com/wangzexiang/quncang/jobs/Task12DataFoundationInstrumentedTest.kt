package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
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
class Task12DataFoundationInstrumentedTest {
    private lateinit var database: JobDatabase

    @Before fun setup() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), JobDatabase::class.java,
        ).build()
    }

    @After fun close() = database.close()

    @Test fun resultFlowsAreAccountScopedAndZipQueryRejectsGenericLatestArtifact() = runBlocking {
        val jobs = database.exportJobDao()
        jobs.upsertAccount(AccountEntity("a", createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        jobs.upsertAccount(AccountEntity("b", createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        jobs.insertJob(testJob("a-job", JobState.COMPLETED, now = 10).copy(accountLocalId = "a"))
        jobs.insertJob(testJob("b-job", JobState.FAILED, now = 20).copy(accountLocalId = "b"))
        val sql = database.openHelper.writableDatabase
        // Use explicit SQL here so the test can create malformed/non-published competitors that
        // the result query must ignore.
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','archive:zip64',1,'ZIP',X'01',X'02',X'04',X'03',1,'${"a".repeat(64)}',1,'${"a".repeat(64)}','PUBLISHED','UNKNOWN',1,2)""")
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','archive:zip64',0,'ZIP',X'01',X'02',X'04',X'03',1,'${"a".repeat(64)}',1,'${"a".repeat(64)}','PUBLISHED','UNKNOWN',1,1)""")
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','arbitrary-zip',99,'ZIP',X'01',X'02',X'04',X'03',1,'${"e".repeat(64)}',1,'${"e".repeat(64)}','PUBLISHED','UNKNOWN',1,101)""")
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','newer-html',9,'MESSAGES_HTML',X'01',X'02',X'04',X'03',1,'${"b".repeat(64)}',1,'${"b".repeat(64)}','PUBLISHED','UNKNOWN',1,99)""")
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','bad-zip',10,'ZIP',X'01',X'02',X'03',1,'${"c".repeat(64)}',1,'${"d".repeat(64)}','PUBLISHED','UNKNOWN',1,100)""")

        val results = database.jobResultDao()
        assertEquals(listOf("a-job"), results.observeHistory("a", 100).first().map { it.jobId })
        assertEquals(listOf("b-job"), results.observeHistory("b", 100).first().map { it.jobId })
        assertEquals("archive:zip64", results.observeLatestPublishedZip("a", "a-job").first()!!.artifactKey)
        assertEquals(
            listOf(1L),
            results.observeBrowseArtifacts("a", "a-job").first()
                .filter { it.artifactKey == "archive:zip64" }.map { it.attemptGeneration },
        )
        // The absolute newest stable-key attempt is authoritative. Invalid generation 2 must
        // hide, rather than resurrect, valid generation 1.
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedDocumentUri,sourceBytes,sourceSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','archive:zip64',2,'ZIP',X'01',X'02',X'03',1,'${"a".repeat(64)}','FAILED','UNKNOWN',1,3)""")
        assertNull(results.observeLatestPublishedZip("a", "a-job").first())
        assertTrue(results.observeBrowseArtifacts("a", "a-job").first()
            .none { it.artifactKey == "archive:zip64" })
        val validCountWithoutArchive = results.observeDetail("a", "a-job").first()!!.publishedArtifactCount
        // Equal hashes are not evidence unless both are canonical lower-hex SHA-256. The
        // malformed absolute latest generation must stay authoritative but hidden; it must not
        // crash Room mapping or resurrect generation 1.
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','archive:zip64',3,'ZIP',X'01',X'02',X'04',X'03',1,'${"f".repeat(63)}',1,'${"f".repeat(63)}','PUBLISHED','UNKNOWN',1,4)""")
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('a-job','uppercase-hash',1,'MANIFEST',X'01',X'02',X'04',X'03',1,'${"A".repeat(64)}',1,'${"A".repeat(64)}','PUBLISHED','UNKNOWN',1,4)""")
        assertNull(results.observeLatestPublishedZip("a", "a-job").first())
        assertTrue(results.observeBrowseArtifacts("a", "a-job").first()
            .none { it.artifactKey in setOf("archive:zip64", "uppercase-hash") })
        assertEquals(validCountWithoutArchive, results.observeDetail("a", "a-job").first()!!.publishedArtifactCount)
        assertEquals(validCountWithoutArchive, results.observeHistory("a", 10).first().single().publishedArtifactCount)
        assertNull(results.observeLatestPublishedZip("b", "a-job").first())
        assertNull(results.observeDetail("b", "a-job").first())
    }

    @Test fun resultHistoryUsesBoundedStableKeysetPages() = runBlocking {
        val jobs = database.exportJobDao()
        jobs.upsertAccount(AccountEntity("a", createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        jobs.insertJob(testJob("job-c", JobState.COMPLETED, now = 20).copy(accountLocalId = "a"))
        jobs.insertJob(testJob("job-b", JobState.COMPLETED, now = 20).copy(accountLocalId = "a"))
        jobs.insertJob(testJob("job-a", JobState.COMPLETED, now = 10).copy(accountLocalId = "a"))
        val results = database.jobResultDao()
        assertEquals(listOf("job-c", "job-b"), results.observeHistory("a", 2).first().map { it.jobId })
        // updatedAt is intentionally mutable and must not be the page identity.
        database.openHelper.writableDatabase.execSQL(
            "UPDATE export_jobs SET updatedAtEpochMillis=999 WHERE jobId='job-a'",
        )
        assertEquals(
            listOf("job-a"),
            results.observeHistoryAfter("a", 20, "job-b", 2).first().map { it.jobId },
        )
    }

    @Test fun successfulDownloadRequiresExactLatestMediaArtifactEvidence() = runBlocking {
        val account = "a"
        val jobId = "media-job"
        database.exportJobDao().upsertAccount(
            AccountEntity(account, createdAtEpochMillis = 1, updatedAtEpochMillis = 1),
        )
        database.exportJobDao().insertJob(
            testJob(jobId, JobState.COMPLETED, now = 1).copy(accountLocalId = account),
        )
        database.messageItemDao().insertIgnoringDuplicates(listOf(testMessage(7, jobId = jobId)))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            testDownload(7, jobId, DownloadItemState.COPIED).copy(attemptGeneration = 3),
        ))
        val results = database.jobResultDao()
        assertEquals(1L, results.observeDownloadAggregate(account, jobId).first().unverifiedSuccessfulItems)

        val sql = database.openHelper.writableDatabase
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('media-job','media:100:7',3,'MEDIA',X'01',X'02',X'04',X'03',10,'${"a".repeat(64)}',10,'${"a".repeat(64)}','PUBLISHED','UNKNOWN',1,1)""")
        assertEquals(0L, results.observeDownloadAggregate(account, jobId).first().unverifiedSuccessfulItems)

        // A newer invalid generation is authoritative and must invalidate the older evidence.
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,sourceBytes,sourceSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('media-job','media:100:7',4,'MEDIA',X'01',X'02',10,'${"a".repeat(64)}','FAILED','UNKNOWN',2,2)""")
        assertEquals(1L, results.observeDownloadAggregate(account, jobId).first().unverifiedSuccessfulItems)

        database.messageItemDao().insertIgnoringDuplicates(listOf(testMessage(8, jobId = jobId)))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            testDownload(8, jobId, DownloadItemState.COPIED).copy(attemptGeneration = 1),
        ))
        sql.execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,encryptedActualDisplayName,encryptedDocumentUri,sourceBytes,sourceSha256,targetBytes,targetSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('media-job','media:100:8',1,'MEDIA',X'01',X'02',X'04',X'03',10,'${"b".repeat(63)}',10,'${"b".repeat(63)}','PUBLISHED','UNKNOWN',1,1)""")
        assertEquals(2L, results.observeDownloadAggregate(account, jobId).first().unverifiedSuccessfulItems)
    }

    @Test fun retryChildReencryptsEverySensitiveFieldAndLeavesParentUntouched() = runBlocking {
        val codec = AadCheckingCodec
        val account = "a"
        val parentId = "parent"
        database.exportJobDao().upsertAccount(AccountEntity(account, createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        fun enc(field: String, key: String, text: String) = codec.encrypt(
            text.toByteArray(), SensitiveFieldAad.forRecord(parentId, field, key),
        )
        val parent = testJob(parentId, JobState.PARTIAL, now = 5).copy(
            accountLocalId = account,
            jobPurpose = JobPurpose.QUICK_SAVE,
            encryptedChatTitle = enc("chat-title", parentId, "chat"),
            encryptedTargetTreeUri = enc("target-tree-uri", parentId, "tree"),
            expectedItems = 99,
            failedItems = 3,
        )
        database.exportJobDao().insertJob(parent)
        database.exportJobDao().insertSenderSelections(listOf(
            JobSenderSelectionEntity(
                parentId, 7, SenderKind.USER,
                enc("sender-display-name", parentId, "sender"),
            ),
        ))
        val specs = listOf(
            Triple(10L, ArchiveMessageType.PHOTO, DownloadItemState.FAILED),
            Triple(11L, ArchiveMessageType.VIDEO, DownloadItemState.PARTIAL),
            Triple(12L, ArchiveMessageType.OTHER, DownloadItemState.FAILED),
            Triple(13L, ArchiveMessageType.PHOTO, DownloadItemState.COPIED),
        )
        specs.forEachIndexed { ordinal, (id, type, state) ->
            val key = "100:$id"
            database.messageItemDao().insertIgnoringDuplicates(listOf(
                testMessage(id, ordinal.toLong(), parentId).copy(
                    messageType = type,
                    encryptedContentPayload = enc("message-content", key, "content-$id"),
                    encryptedMediaReference = enc("media-reference", key, "media-$id"),
                ),
            ))
            database.downloadItemDao().insertIgnoringDuplicates(listOf(
                testDownload(id, parentId, state).copy(
                    downloadedBytes = 9,
                    actualBytes = 9,
                    sha256 = "f".repeat(64),
                    tempRelativeName = "$id.part",
                    encryptedTargetDocumentUri = enc("download-target-uri", key, "uri-$id"),
                    attemptCount = 4,
                    attemptGeneration = 3,
                    downloadedMilestone = true,
                    verifiedMilestone = true,
                    failedMilestone = true,
                    failureCode = com.wangzexiang.quncang.jobs.model.FailureCode.INTEGRITY_FAILED,
                ),
            ))
        }
        val parentBefore = database.exportJobDao().getJob(parentId)
        assertTrue(runCatching {
            FailedItemRetryCreator(database, codec) { "wrong-account-child" }.create("other", parentId, 99)
        }.exceptionOrNull() is RetryParentUnavailableException)
        val childId = FailedItemRetryCreator(database, codec) { "child" }.create(account, parentId, 100)
        assertEquals("child", childId)
        assertEquals(parentBefore, database.exportJobDao().getJob(parentId))
        val child = database.exportJobDao().getJob(childId)!!
        assertEquals(parentId, child.parentJobId)
        assertEquals(JobPurpose.QUICK_SAVE, child.jobPurpose)
        assertEquals(JobState.READY, child.state)
        assertEquals(2L, child.expectedItems)
        assertEquals(1L, child.photoItems)
        assertEquals(1L, child.videoItems)
        assertEquals("tree", codec.decrypt(
            child.encryptedTargetTreeUri,
            SensitiveFieldAad.forRecord(childId, "target-tree-uri", childId),
        ).toString(Charsets.UTF_8))
        assertTrue(runCatching {
            codec.decrypt(child.encryptedTargetTreeUri, SensitiveFieldAad.forRecord(parentId, "target-tree-uri", parentId))
        }.isFailure)
        val childMessages = database.messageItemDao().page(childId, 10, 0)
        assertEquals(listOf(10L, 11L), childMessages.map { it.messageId })
        assertEquals(listOf(0L, 1L), childMessages.map { it.ordinal })
        assertEquals("content-10", codec.decrypt(
            childMessages.first().encryptedContentPayload!!,
            SensitiveFieldAad.forRecord(childId, "message-content", "100:10"),
        ).toString(Charsets.UTF_8))
        assertEquals("media-10", codec.decrypt(
            childMessages.first().encryptedMediaReference!!,
            SensitiveFieldAad.forRecord(childId, "media-reference", "100:10"),
        ).toString(Charsets.UTF_8))
        val sender = database.failedItemRetryDao()
            .senderSelectionsAfter(account, childId, "", Long.MIN_VALUE, 10)
            .single()
        assertEquals("sender", codec.decrypt(
            sender.encryptedDisplayName!!,
            SensitiveFieldAad.forRecord(childId, "sender-display-name", childId),
        ).toString(Charsets.UTF_8))
        val childDownloads = database.downloadItemDao().getForJob(childId)
        assertEquals(2, childDownloads.size)
        childDownloads.forEach {
            assertEquals(DownloadItemState.PENDING, it.status)
            assertNull(it.tdlibFileId); assertEquals(0L, it.downloadedBytes)
            assertNull(it.actualBytes); assertNull(it.sha256); assertNull(it.tempRelativeName)
            assertNull(it.encryptedTargetDocumentUri); assertEquals(0, it.attemptCount)
            assertEquals(0L, it.attemptGeneration); assertFalse(it.failedMilestone)
        }
        assertTrue(runCatching {
            FailedItemRetryCreator(database, codec) { "other-child" }.create(account, parentId, 101)
        }.exceptionOrNull() is RetryAlreadyRunningException)
    }

    @Test fun retryCreationPagesAcrossMoreThanTwoInternalBatches() = runBlocking {
        val codec = AadCheckingCodec
        val account = "a"
        val parentId = "large-parent"
        val childId = "large-child"
        database.exportJobDao().upsertAccount(
            AccountEntity(account, createdAtEpochMillis = 1, updatedAtEpochMillis = 1),
        )
        val target = codec.encrypt(
            "tree".toByteArray(),
            SensitiveFieldAad.forRecord(parentId, "target-tree-uri", parentId),
        )
        database.exportJobDao().insertJob(
            testJob(parentId, JobState.PARTIAL, now = 1).copy(
                accountLocalId = account,
                encryptedTargetTreeUri = target,
            ),
        )
        val ids = 1L..257L
        database.messageItemDao().insertIgnoringDuplicates(ids.mapIndexed { index, id ->
            val key = "100:$id"
            testMessage(id, index.toLong(), parentId).copy(
                encryptedContentPayload = codec.encrypt(
                    "content-$id".toByteArray(),
                    SensitiveFieldAad.forRecord(parentId, "message-content", key),
                ),
                encryptedMediaReference = codec.encrypt(
                    "media-$id".toByteArray(),
                    SensitiveFieldAad.forRecord(parentId, "media-reference", key),
                ),
            )
        })
        database.downloadItemDao().insertIgnoringDuplicates(ids.map { id ->
            testDownload(id, parentId, DownloadItemState.FAILED)
        })

        assertEquals(
            childId,
            FailedItemRetryCreator(database, codec) { childId }.create(account, parentId, 2),
        )
        val child = database.exportJobDao().getJob(childId)!!
        assertEquals(257L, child.expectedItems)
        assertEquals(257, database.downloadItemDao().getForJob(childId).size)
        val messages = database.messageItemDao().page(childId, 300, 0)
        assertEquals(257, messages.size)
        assertEquals((0L..256L).toList(), messages.map { it.ordinal })
        assertEquals((1L..257L).toList(), messages.map { it.messageId })
    }

    @Test fun cleanupLeaseExcludesClaimsRecoveryAndResumeAndCanResetStaleEvidence() = runBlocking {
        val jobs = database.exportJobDao()
        jobs.upsertAccount(testAccount())
        jobs.insertJob(testJob(state = JobState.READY, now = 1))
        val cleanup = TempCleanupStore(database)
        assertTrue(cleanup.claimStaleNonTerminal(
            "local-account", "job-1", JobState.READY, 0, 1, "cleaner", 10, 100,
        ))
        assertEquals(1L, jobs.getJob("job-1")!!.updatedAtEpochMillis)
        assertTrue(cleanup.heartbeat("local-account", "job-1", "cleaner", 11, 100))
        assertEquals(1L, jobs.getJob("job-1")!!.updatedAtEpochMillis)
        assertFalse(RoomJobStore(database).claimJob("job-1", JobState.READY, "scanner", 11, 100))
        assertNull(BackgroundJobStore(database).claimReady(
            "local-account", "job-1", ExecutionBackend.USER_INITIATED_JOB, "worker", 11, 0, 100,
        ))
        assertFalse(BackgroundJobStore(database).pauseReadyForUser("local-account", "job-1", 0, 11))
        assertTrue(cleanup.release("local-account", "job-1", "cleaner", 12))
        assertTrue(BackgroundJobStore(database).pauseReadyForUser("local-account", "job-1", 0, 13))
        assertEquals(JobState.PAUSED_USER, jobs.getJob("job-1")!!.state)
        assertEquals(JobState.READY, jobs.getJob("job-1")!!.resumeFromState)
        val paused = jobs.getJob("job-1")!!
        assertTrue(cleanup.claimStaleNonTerminal(
            "local-account", "job-1", paused.state, paused.checkpointVersion, 13,
            "cleaner", 14, 100,
        ))
        assertFalse(BackgroundJobStore(database).resumeToReady("local-account", "job-1", 0, 15))
        assertTrue(cleanup.release("local-account", "job-1", "cleaner", 16))
        assertTrue(BackgroundJobStore(database).resumeToReady("local-account", "job-1", 0, 17))

        jobs.insertJob(testJob("dirty", JobState.INTERRUPTED, now = 1).copy(
            downloadedItems = 1,
        ))
        database.messageItemDao().insertIgnoringDuplicates(listOf(testMessage(20, jobId = "dirty")))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            testDownload(20, "dirty", DownloadItemState.DOWNLOADED).copy(
                downloadedBytes = 10, actualBytes = 10, sha256 = "a".repeat(64),
                tempRelativeName = "20.part", downloadedMilestone = true,
            ),
        ))
        assertTrue(cleanup.claimStaleNonTerminal(
            "local-account", "dirty", JobState.INTERRUPTED, 0, 1, "cleaner", 20, 100,
        ))
        assertEquals(1, cleanup.resetStaleDownloadEvidenceBeforeDeletion("local-account", "dirty", "cleaner", 21))
        val reset = database.downloadItemDao().get("dirty", 100, 20)!!
        assertEquals(DownloadItemState.PENDING, reset.status)
        assertEquals(0L, reset.downloadedBytes)
        assertNull(reset.tempRelativeName)
        assertEquals(0L, jobs.getJob("dirty")!!.downloadedItems)

        jobs.insertJob(testJob("recover", JobState.DOWNLOADING, owner = "dead", now = 1).copy(
            ownerLeaseUntilEpochMillis = 5,
        ))
        assertTrue(cleanup.claimStaleNonTerminal(
            "local-account", "recover", JobState.DOWNLOADING, 0, 1, "cleaner", 30, 100,
        ))
        assertTrue(BackgroundJobStore(database).recoverInterruptedJobs("local-account", "new", 31).isEmpty())
        assertTrue(cleanup.release("local-account", "recover", "cleaner", 32))
        assertEquals(
            listOf("recover"),
            BackgroundJobStore(database).recoverInterruptedJobs("local-account", "new", 33).map { it.jobId },
        )
    }

    @Test fun cleanupClaimRejectsReadResumeClaimInterleavingAndSupportsExactTerminalSnapshot() = runBlocking {
        val jobs = database.exportJobDao()
        jobs.upsertAccount(testAccount())
        jobs.insertJob(testJob("race", JobState.INTERRUPTED, now = 1).copy(
            resumeFromState = JobState.DOWNLOADING,
        ))
        val observed = requireNotNull(jobs.getJob("race"))
        assertTrue(BackgroundJobStore(database).resumeToReady("local-account", "race", 0, 2))
        assertFalse(TempCleanupStore(database).claimStaleNonTerminal(
            "local-account", "race", observed.state, observed.checkpointVersion, 1,
            "cleaner", 10, 100,
        ))

        jobs.insertJob(testJob("terminal", JobState.COMPLETED, now = 9))
        assertFalse(TempCleanupStore(database).claimTerminal(
            "local-account", "terminal", JobState.COMPLETED, 1, "cleaner", 10, 100,
        ))
        assertTrue(TempCleanupStore(database).claimTerminal(
            "local-account", "terminal", JobState.COMPLETED, 0, "cleaner", 10, 100,
        ))
    }

    @Test fun retryRejectsExpiredProtectedGateAndMissingDurableSourceMetadata() = runBlocking {
        val account = "a"
        val jobs = database.exportJobDao()
        jobs.upsertAccount(AccountEntity(account, createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        val expired = testJob("expired", JobState.PARTIAL, now = 1).copy(
            accountLocalId = account,
            protectedObserved = true,
            protectedGateStatus = ProtectedGateStatus.APPROVED,
            gateEvidenceEpochMillis = 1,
            gateEvidenceVersion = 1,
        )
        jobs.insertJob(expired)
        database.messageItemDao().insertIgnoringDuplicates(listOf(testMessage(1, jobId = "expired")))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            testDownload(1, "expired", DownloadItemState.FAILED),
        ))
        assertTrue(runCatching {
            FailedItemRetryCreator(
                database, AadCheckingCodec, gateEvidenceMaxAgeMillis = 10,
                newJobId = { "expired-child" },
            )
                .create(account, "expired", 100)
        }.exceptionOrNull() is RetryGateEvidenceUnavailableException)

        jobs.insertJob(testJob("missing", JobState.PARTIAL, now = 1).copy(accountLocalId = account))
        database.messageItemDao().insertIgnoringDuplicates(listOf(
            testMessage(2, jobId = "missing").copy(encryptedMediaReference = null),
        ))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            testDownload(2, "missing", DownloadItemState.FAILED),
        ))
        val error = runCatching {
            FailedItemRetryCreator(database, AadCheckingCodec) { "missing-child" }
                .create(account, "missing", 100)
        }.exceptionOrNull()
        assertTrue(error is RetrySourceDataUnavailableException)
        assertEquals(1, (error as RetrySourceDataUnavailableException).unavailableItems)

        val future = testJob("future", JobState.PARTIAL, now = 1).copy(
            accountLocalId = account,
            protectedObserved = true,
            protectedGateStatus = ProtectedGateStatus.APPROVED,
            gateEvidenceEpochMillis = 101,
            gateEvidenceVersion = 1,
        )
        jobs.insertJob(future)
        database.messageItemDao().insertIgnoringDuplicates(listOf(testMessage(3, jobId = "future")))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            testDownload(3, "future", DownloadItemState.FAILED),
        ))
        assertTrue(runCatching {
            FailedItemRetryCreator(database, AadCheckingCodec) { "future-child" }
                .create(account, "future", 100)
        }.exceptionOrNull() is RetryGateEvidenceUnavailableException)
    }

    private object AadCheckingCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue {
            val tag = MessageDigest.getInstance("SHA-256").digest(associatedData)
            return EncryptedValue.fromCiphertext(tag + plaintext)
        }

        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray {
            val bytes = ciphertext.copyBytes()
            val tag = MessageDigest.getInstance("SHA-256").digest(associatedData)
            require(bytes.size >= tag.size && bytes.copyOfRange(0, tag.size).contentEquals(tag))
            return bytes.copyOfRange(tag.size, bytes.size)
        }
    }
}
