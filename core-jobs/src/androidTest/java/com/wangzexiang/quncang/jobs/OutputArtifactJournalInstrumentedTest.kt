package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.integrity.HashEvidence
import com.wangzexiang.quncang.integrity.HashEvidenceOrigin
import com.wangzexiang.quncang.integrity.CopyEvidence
import com.wangzexiang.quncang.integrity.SourceEvidence
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.CapabilitySupport
import com.wangzexiang.quncang.storage.DocumentCapabilities
import com.wangzexiang.quncang.storage.DocumentFailureCode
import com.wangzexiang.quncang.storage.DocumentMetadata
import com.wangzexiang.quncang.storage.DocumentOperationException
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import com.wangzexiang.quncang.storage.SafOutputStore
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OutputArtifactJournalInstrumentedTest {
    private lateinit var database: JobDatabase

    @Before fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            JobDatabase::class.java,
        ).build()
    }

    @After fun closeDatabase() = database.close()

    @Test fun encryptedUriAndEvidencePhasesSurviveReopenWorkflow() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 100)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val source = SourceEvidence(
            HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, 12, "a".repeat(64)),
            declaredByteLength = 12,
            declaredLengthMatches = true,
        )

        journal.recordCreated(
            "job-1", "media-1", 3, OutputArtifactKind.MEDIA, "safe.jpg",
            "content://private/staging", source, ownerRunToken = "writer", now = 3,
        )
        journal.transition("job-1", "media-1", 3, OutputArtifactPhase.CREATED, OutputArtifactPhase.WRITING, "writer", 4)
        journal.transition("job-1", "media-1", 3, OutputArtifactPhase.WRITING, OutputArtifactPhase.CLOSED, "writer", 5)
        journal.recordFinalCandidate(
            "job-1", "media-1", 3, "content://private/output",
            OutputArtifactPhase.FINAL_CREATED, "writer", 6,
        )
        journal.transition("job-1", "media-1", 3, OutputArtifactPhase.FINAL_CREATED, OutputArtifactPhase.FINAL_CLOSED, "writer", 7)
        journal.recordReopenedEvidence(
            "job-1", "media-1", 3,
            CopyEvidence(HashEvidence(HashEvidenceOrigin.TARGET_REOPENED, 12, "a".repeat(64))),
            "content://private/output",
            "actual.jpg",
            CapabilitySupport.UNSUPPORTED, "writer", 8,
        )
        journal.transition("job-1", "media-1", 3, OutputArtifactPhase.REOPEN_VERIFIED, OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING, "writer", 9)
        journal.transition("job-1", "media-1", 3, OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING, OutputArtifactPhase.PUBLISHED, "writer", 10)

        val artifact = database.outputArtifactDao().get("local-account", "job-1", "media-1", 3)!!
        assertEquals(OutputArtifactPhase.PUBLISHED, artifact.phase)
        assertEquals("content://private/output", journal.decryptDocumentUri(artifact))
        assertEquals("safe.jpg", journal.decryptRequestedDisplayName(artifact))
        assertEquals("actual.jpg", journal.decryptActualDisplayName(artifact))
        assertEquals("content://private/staging", journal.decryptStagingDocumentUri(artifact))
        assertFalse(artifact.encryptedDocumentUri!!.copyBytes().toString(Charsets.UTF_8).contains("content://"))
        assertFalse(artifact.encryptedRequestedDisplayName.copyBytes().toString(Charsets.UTF_8).contains("safe.jpg"))
    }

    @Test fun productionCoordinatorCommitsFallbackAndDeletesStageOnlyAfterJournalPublish() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 1_000)
        val gateway = FakeGateway(actualRenameWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val coordinator = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway)
        val payload = "production-bridge".toByteArray()
        var now = 3L

        val result = coordinator.commit(
            OutputCommitRequest(
                jobId = "job-1", artifactKey = "media-bridge", generation = 0,
                kind = OutputArtifactKind.MEDIA, parent = SafeDocumentHandle.transient("tree:test"),
                mimeType = "application/octet-stream", requestedDisplayName = "final.bin",
                stableNameIdentity = "stable", expectedBytes = payload.size.toLong(),
                openSource = { ByteArrayInputStream(payload) }, ownerRunToken = "writer",
                now = { now++ },
            ),
        )

        assertTrue("unexpected result: $result", result is OutputCommitResult.Committed)
        val artifact = database.outputArtifactDao().get("local-account", "job-1", "media-bridge", 0)!!
        assertEquals(OutputArtifactPhase.PUBLISHED, artifact.phase)
        assertEquals(1, gateway.documentCount)
        assertTrue(requireNotNull(journal.decryptActualDisplayName(artifact)).matches(Regex("final\\.ta-[a-f0-9]{24}-g0\\.bin")))
    }

    @Test fun staleOwnerCannotCreateGenerationAndOrphanStageIsRemoved() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "real-owner", now = 2, leaseDurationMillis = 100)
        val gateway = FakeGateway(actualRenameWorks = false)
        val coordinator = OutputCommitCoordinator(
            OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao()),
            SafOutputStore(gateway), gateway,
        )
        val payload = byteArrayOf(1, 2, 3)
        val result = coordinator.commit(
            OutputCommitRequest(
                "job-1", "stale", 0, OutputArtifactKind.MEDIA,
                SafeDocumentHandle.transient("tree:test"), "application/octet-stream",
                "final.bin", "stable", 3, { ByteArrayInputStream(payload) },
                "stale-owner", { 3 },
            ),
        )

        assertEquals(OutputCommitFailure.STALE_OWNER, (result as OutputCommitResult.Failed).failure)
        assertEquals(0, gateway.documentCount)
    }

    @Test fun cleanupIntentIsDurableAndCannotCompleteAfterLeaseExpiry() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 10)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val source = SourceEvidence(HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, 1, "a".repeat(64)), 1, true)
        journal.recordCreated("job-1", "media-clean", 0, OutputArtifactKind.MEDIA, "x", "content://stage", source, "writer", 3)
        val intent = journal.recordCleanupIntent(
            "job-1", "media-clean", 0, "0011223344556677", "content://parent", "content://candidate",
            "TEST", "writer", 4,
        )

        assertTrue(runCatching { journal.completeCleanup(intent.intentId, "writer", 13) }.isFailure)
        assertEquals(1, journal.pendingCleanup("job-1").size)
    }

    @Test fun uriUnknownPrecreateCrashIsEnumeratedAndCleanedBeforeRetry() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 1_000)
        val gateway = FakeGateway(actualRenameWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val token = java.security.MessageDigest.getInstance("SHA-256")
            .digest("job-1:precreate:0".toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        val retrySource = SourceEvidence(
            HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, 5, sha256("retry".toByteArray())), 5, true,
        )
        journal.recordPrecreateIntent("job-1", "precreate", 0, token, "tree:test", retrySource, "writer", 3)
        gateway.createDocument(
            SafeDocumentHandle.transient("tree:test"), "application/octet-stream",
            ".telegram-archiver-ta-$token-g0.stage.part",
        ).also { gateway.write(it, "retry".toByteArray()) }
        var now = 4L
        val payload = "retry".toByteArray()
        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).commit(
            OutputCommitRequest("job-1", "precreate", 0, OutputArtifactKind.MEDIA,
                SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "final.bin", "stable",
                payload.size.toLong(), { ByteArrayInputStream(payload) }, "writer", { now++ }),
        )
        assertTrue("precreate retry result: $result", result is OutputCommitResult.Committed)
        assertEquals(1, gateway.documentCount)
    }

    @Test fun createdPhaseRecoveryCleansWithIntentAndRejectsSameGenerationRetry() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 1_000)
        val gateway = FakeGateway(actualRenameWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val stage = gateway.createDocument(SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "stage")
        val source = SourceEvidence(HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, 1, "a".repeat(64)), 1, true)
        journal.recordCreated("job-1", "created-crash", 0, OutputArtifactKind.MEDIA, "x.bin", stage.encodeForEncryptedPersistence(), source, "writer", 3)
        var now = 4L
        val request = OutputCommitRequest("job-1", "created-crash", 0, OutputArtifactKind.MEDIA,
            SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "x.bin", "stable", 1,
            { ByteArrayInputStream(byteArrayOf(1)) }, "writer", { now++ })
        val coordinator = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway)

        assertEquals(OutputCommitFailure.STORAGE, (coordinator.recoverClosed(request) as OutputCommitResult.Failed).failure)
        assertEquals(OutputArtifactPhase.FAILED, database.outputArtifactDao().get("local-account", "job-1", "created-crash", 0)!!.phase)
        assertEquals(0, gateway.documentCount)
        assertEquals(OutputCommitFailure.STALE_OWNER, (coordinator.commit(request) as OutputCommitResult.Failed).failure)
    }

    @Test fun deleteFalseKeepsCleanupPendingAndBlocksCommitEvenWhenMetadataThrows() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 1_000)
        val gateway = FakeGateway(actualRenameWorks = false, deleteWorks = false, metadataThrows = true)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val source = SourceEvidence(HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, 1, "a".repeat(64)), 1, true)
        journal.recordCreated("job-1", "pending", 0, OutputArtifactKind.MEDIA, "x", "document:missing", source, "writer", 3)
        journal.recordCleanupIntent("job-1", "pending", 0, "0011223344556677", "tree:test", "document:missing", "FAILED_PUBLISH", "writer", 4)
        var now = 5L
        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).commit(
            OutputCommitRequest("job-1", "pending", 0, OutputArtifactKind.MEDIA, SafeDocumentHandle.transient("tree:test"),
                "application/octet-stream", "x", "stable", 1, { ByteArrayInputStream(byteArrayOf(1)) }, "writer", { now++ }),
        )
        assertEquals(OutputCommitFailure.CLEANUP_PENDING, (result as OutputCommitResult.Failed).failure)
        assertEquals(1, journal.pendingCleanup("job-1").count { it.reason == "FAILED_PUBLISH" })
    }

    @Test fun jobSweeperDeletesHashVerifiedUriUnknownPrecreateFromOldGeneration() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 2_000)
        val gateway = FakeGateway(actualRenameWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val oldPayload = "same-source".toByteArray()
        val oldSource = SourceEvidence(
            HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, oldPayload.size.toLong(), sha256(oldPayload)),
            oldPayload.size.toLong(), true,
        )
        val oldToken = token("job-1", "old-generation", 2)
        journal.recordPrecreateIntent(
            "job-1", "old-generation", 2, oldToken, "tree:test", oldSource, "writer", 3,
        )
        gateway.createDocument(
            SafeDocumentHandle.transient("tree:test"), "application/octet-stream",
            ".telegram-archiver-ta-$oldToken-g2.stage.part",
        ).also { gateway.write(it, oldPayload) }

        var now = 4L
        val nextPayload = "next".toByteArray()
        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).commit(
            OutputCommitRequest(
                "job-1", "new-artifact", 7, OutputArtifactKind.MEDIA,
                SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "next.bin", "next",
                nextPayload.size.toLong(), { ByteArrayInputStream(nextPayload) }, "writer", { now++ },
            ),
        )

        assertTrue("old-generation drain result: $result", result is OutputCommitResult.Committed)
        assertEquals(1, gateway.documentCount)
        assertTrue(journal.pendingCleanup("job-1").isEmpty())
    }

    @Test fun oldGenerationUriUnknownPrecreateDeleteFalseBlocksNewPublish() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 2_000)
        val gateway = FakeGateway(actualRenameWorks = false, deleteWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val payload = "old".toByteArray()
        val source = SourceEvidence(
            HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, payload.size.toLong(), sha256(payload)),
            payload.size.toLong(), true,
        )
        val oldToken = token("job-1", "old", 1)
        journal.recordPrecreateIntent("job-1", "old", 1, oldToken, "tree:test", source, "writer", 3)
        gateway.createDocument(
            SafeDocumentHandle.transient("tree:test"), "application/octet-stream",
            ".telegram-archiver-ta-$oldToken-g1.stage.part",
        ).also { gateway.write(it, payload) }
        var now = 4L
        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).commit(
            OutputCommitRequest(
                "job-1", "new", 2, OutputArtifactKind.MEDIA, SafeDocumentHandle.transient("tree:test"),
                "application/octet-stream", "new.bin", "new", 1, { ByteArrayInputStream(byteArrayOf(9)) },
                "writer", { now++ },
            ),
        )

        assertEquals(OutputCommitFailure.CLEANUP_PENDING, (result as OutputCommitResult.Failed).failure)
        assertEquals(1, gateway.documentCount)
        assertEquals("ATTACHED", journal.pendingCleanup("job-1").single().state)
    }

    @Test fun finalCreatedDeleteFalseDoesNotResetOrContinue() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 2_000)
        val gateway = FakeGateway(actualRenameWorks = false, deleteWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val payload = "final".toByteArray()
        val source = SourceEvidence(HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, payload.size.toLong(), sha256(payload)), payload.size.toLong(), true)
        val stage = gateway.createDocument(SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "stage")
            .also { gateway.write(it, payload) }
        val final = gateway.createDocument(SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "final")
            .also { gateway.write(it, payload) }
        journal.recordCreated("job-1", "final-crash", 0, OutputArtifactKind.MEDIA, "final", stage.encodeForEncryptedPersistence(), source, "writer", 3)
        journal.transition("job-1", "final-crash", 0, OutputArtifactPhase.CREATED, OutputArtifactPhase.WRITING, "writer", 4)
        journal.transition("job-1", "final-crash", 0, OutputArtifactPhase.WRITING, OutputArtifactPhase.CLOSED, "writer", 5)
        journal.recordFinalCandidate("job-1", "final-crash", 0, final.encodeForEncryptedPersistence(), OutputArtifactPhase.FINAL_CREATED, "writer", 6)
        var now = 7L
        val request = OutputCommitRequest(
            "job-1", "final-crash", 0, OutputArtifactKind.MEDIA, SafeDocumentHandle.transient("tree:test"),
            "application/octet-stream", "final", "stable", payload.size.toLong(), { ByteArrayInputStream(payload) },
            "writer", { now++ },
        )

        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).recoverClosed(request)
        assertEquals(OutputCommitFailure.CLEANUP_PENDING, (result as OutputCommitResult.Failed).failure)
        assertEquals(OutputArtifactPhase.FINAL_CREATED, database.outputArtifactDao().get("local-account", "job-1", "final-crash", 0)!!.phase)
        assertEquals(2, gateway.documentCount)
    }

    @Test fun multipleVerifiedCandidatesDeleteFalseDoesNotContinueRecovery() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 2_000)
        val gateway = FakeGateway(actualRenameWorks = false, deleteWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val payload = "duplicate".toByteArray()
        val source = SourceEvidence(HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, payload.size.toLong(), sha256(payload)), payload.size.toLong(), true)
        val stage = gateway.createDocument(SafeDocumentHandle.transient("tree:test"), "application/octet-stream", "stage")
            .also { gateway.write(it, payload) }
        journal.recordCreated("job-1", "duplicates", 0, OutputArtifactKind.MEDIA, "x.bin", stage.encodeForEncryptedPersistence(), source, "writer", 3)
        journal.transition("job-1", "duplicates", 0, OutputArtifactPhase.CREATED, OutputArtifactPhase.WRITING, "writer", 4)
        journal.transition("job-1", "duplicates", 0, OutputArtifactPhase.WRITING, OutputArtifactPhase.CLOSED, "writer", 5)
        val candidateToken = token("job-1", "duplicates", 0)
        repeat(2) { index ->
            gateway.createDocument(
                SafeDocumentHandle.transient("tree:test"), "application/octet-stream",
                "duplicate-$index.ta-$candidateToken-g0.bin",
            ).also { gateway.write(it, payload) }
        }
        var now = 6L
        val request = OutputCommitRequest(
            "job-1", "duplicates", 0, OutputArtifactKind.MEDIA, SafeDocumentHandle.transient("tree:test"),
            "application/octet-stream", "x.bin", "stable", payload.size.toLong(), { ByteArrayInputStream(payload) },
            "writer", { now++ },
        )

        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).recoverClosed(request)
        assertEquals(OutputCommitFailure.CLEANUP_PENDING, (result as OutputCommitResult.Failed).failure)
        assertEquals(OutputArtifactPhase.CLOSED, database.outputArtifactDao().get("local-account", "job-1", "duplicates", 0)!!.phase)
        assertEquals(3, gateway.documentCount)
    }

    @Test fun failedPublishDeleteFalseReturnsCleanupPendingInsteadOfStorage() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 2_000)
        val gateway = FakeGateway(actualRenameWorks = false, deleteWorks = false, failWrites = true)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val payload = "write-fails".toByteArray()
        var now = 3L

        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).commit(
            OutputCommitRequest(
                "job-1", "failed-write", 0, OutputArtifactKind.MEDIA, SafeDocumentHandle.transient("tree:test"),
                "application/octet-stream", "x.bin", "stable", payload.size.toLong(),
                { ByteArrayInputStream(payload) }, "writer", { now++ },
            ),
        )

        assertEquals(OutputCommitFailure.CLEANUP_PENDING, (result as OutputCommitResult.Failed).failure)
        assertTrue(journal.pendingCleanup("job-1").any { it.reason == "FAILED_PUBLISH" })
        assertEquals(1, gateway.documentCount)
    }

    @Test fun publishedStageDeleteFalseIsNotReportedCommitted() = runBlocking {
        val store = RoomJobStore(database)
        store.createJob(testAccount(), testJob(), emptyList())
        store.claimJob("job-1", JobState.CREATED, "writer", now = 2, leaseDurationMillis = 2_000)
        val gateway = FakeGateway(actualRenameWorks = false, deleteWorks = false)
        val journal = OutputArtifactJournal(database.outputArtifactDao(), ReversibleTestCodec, "local-account", database.artifactCleanupIntentDao())
        val payload = "publish".toByteArray()
        var now = 3L

        val result = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway).commit(
            OutputCommitRequest(
                "job-1", "publish-cleanup", 0, OutputArtifactKind.MEDIA, SafeDocumentHandle.transient("tree:test"),
                "application/octet-stream", "x.bin", "stable", payload.size.toLong(),
                { ByteArrayInputStream(payload) }, "writer", { now++ },
            ),
        )

        assertEquals(OutputCommitFailure.CLEANUP_PENDING, (result as OutputCommitResult.Failed).failure)
        assertEquals(
            OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING,
            database.outputArtifactDao().get("local-account", "job-1", "publish-cleanup", 0)!!.phase,
        )
        assertTrue(journal.pendingCleanup("job-1").any { it.reason == "PUBLISHED_STAGE" })
    }

    private object ReversibleTestCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue =
            EncryptedValue.fromCiphertext(plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())

        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray =
            ciphertext.copyBytes().map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private fun sha256(value: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it) }

    private fun token(jobId: String, artifactKey: String, generation: Long): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("$jobId:$artifactKey:$generation".toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }

    private class FakeGateway(
        private val actualRenameWorks: Boolean,
        private val deleteWorks: Boolean = true,
        private val metadataThrows: Boolean = false,
        private val failWrites: Boolean = false,
    ) : DocumentsContractGateway {
        private val bytes = linkedMapOf<SafeDocumentHandle, ByteArray>()
        private val names = linkedMapOf<SafeDocumentHandle, String>()
        val documentCount get() = bytes.size

        override fun capabilities(document: SafeDocumentHandle) = DocumentCapabilities(
            CapabilitySupport.SUPPORTED, CapabilitySupport.SUPPORTED, CapabilitySupport.SUPPORTED,
        )
        override fun createDocument(parent: SafeDocumentHandle, mimeType: String, displayName: String) =
            SafeDocumentHandle.transient("document:${System.nanoTime()}").also {
                bytes[it] = byteArrayOf(); names[it] = displayName
            }
        override fun openForWrite(document: SafeDocumentHandle): OutputStream {
            if (failWrites) throw DocumentOperationException(DocumentFailureCode.OPEN_WRITE_REJECTED)
            return object : ByteArrayOutputStream() {
                override fun close() { bytes[document] = toByteArray(); super.close() }
            }
        }
        override fun openForRead(document: SafeDocumentHandle): InputStream =
            ByteArrayInputStream(bytes[document] ?: throw DocumentOperationException(DocumentFailureCode.NOT_FOUND))
        override fun metadata(document: SafeDocumentHandle): DocumentMetadata {
            if (metadataThrows) error("malicious metadata failure")
            return DocumentMetadata(names.getValue(document), bytes.getValue(document).size.toLong())
        }
        override fun rename(document: SafeDocumentHandle, displayName: String): SafeDocumentHandle {
            if (!actualRenameWorks) throw DocumentOperationException(DocumentFailureCode.RENAME_UNSUPPORTED)
            names[document] = displayName
            return document
        }
        override fun delete(document: SafeDocumentHandle): Boolean {
            if (!deleteWorks) return false
            names.remove(document)
            return bytes.remove(document) != null
        }
        fun write(document: SafeDocumentHandle, value: ByteArray) {
            bytes[document] = value.copyOf()
        }
        override fun listChildren(parent: SafeDocumentHandle) = bytes.keys.map { handle ->
            com.wangzexiang.quncang.storage.DocumentChild(handle, metadata(handle))
        }
    }
}
