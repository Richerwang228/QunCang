package com.wangzexiang.quncang.ui.result

import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.background.OutputRootLocator
import com.wangzexiang.quncang.jobs.JobResultIntegrityReducer
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.CapabilitySupport
import com.wangzexiang.quncang.storage.DocumentCapabilities
import com.wangzexiang.quncang.storage.DocumentChild
import com.wangzexiang.quncang.storage.DocumentMetadata
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.MediaDestination
import com.wangzexiang.quncang.storage.MediaStoreItemMetadata
import com.wangzexiang.quncang.storage.MediaStoreItemState
import com.wangzexiang.quncang.storage.MediaStoreResolver
import com.wangzexiang.quncang.storage.PendingMediaInsert
import com.wangzexiang.quncang.storage.SafeMediaStoreHandle
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VerifiedArtifactOpenerInstrumentedTest {
    private lateinit var database: JobDatabase
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, JobDatabase::class.java).build()
    }

    @After fun tearDown() = database.close()

    @Test fun wrongAccountNeverOpensOrLeaksTask() = runBlocking {
        insertJob()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val gateway = ResultGateway()
        val opener = opener(gateway, starter)

        assertEquals(ArtifactOpenResult.WrongAccountOrMissing, opener.openBestAvailable("other", JOB_ID))
        assertTrue(starter.intents.isEmpty())
    }

    @Test fun zipWithoutHandlerFallsBackToExactOutputDirectory() = runBlocking {
        insertJob()
        insertCompleteArtifacts()
        val starter = RecordingStarter(
            listOf(IntentLaunchResult.NO_HANDLER, IntentLaunchResult.STARTED),
        )
        val gateway = ResultGateway()
        val opener = opener(gateway, starter)

        assertTrue(opener.openBestAvailable(ACCOUNT, JOB_ID) is ArtifactOpenResult.OpenedDirectory)
        assertEquals(2, starter.intents.size)
        val zipIntent = starter.intents[0]
        assertEquals(Intent.ACTION_VIEW, zipIntent.action)
        assertEquals("application/zip", zipIntent.type)
        assertTrue(zipIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNotNull(zipIntent.clipData)
        assertEquals(Intent.ACTION_VIEW, starter.intents[1].action)
        assertEquals(ROOT_DOCUMENT, starter.intents[1].data.toString())
    }

    @Test fun changedZipBytesFallBackToVerifiedExactDirectory() = runBlocking {
        insertJob()
        insertCompleteArtifacts()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val opener = opener(ResultGateway(bytes = "evil".toByteArray()), starter)

        val result = opener.openBestAvailable(ACCOUNT, JOB_ID)

        assertTrue(result is ArtifactOpenResult.OpenedDirectory)
        assertEquals(1, starter.intents.size)
        assertEquals(ROOT_DOCUMENT, starter.intents.single().data.toString())
    }

    @Test fun reducerMutationDuringHashIsRejectedBeforeIntentLaunch() = runBlocking {
        insertJob()
        insertCompleteArtifacts()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val gateway = ResultGateway(onRead = {
            database.openHelper.writableDatabase.execSQL(
                """INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,sourceBytes,sourceSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('$JOB_ID','${JobResultIntegrityReducer.MANIFEST_ARTIFACT_KEY}',1,'MANIFEST',X'01',X'02',4,'${hash(ZIP_BYTES)}','FAILED','UNKNOWN',3,3)""",
            )
        })

        val result = opener(gateway, starter).openBestAvailable(ACCOUNT, JOB_ID)

        assertTrue(result is ArtifactOpenResult.FriendlyHint)
        assertTrue(starter.intents.isEmpty())
    }

    @Test fun invalidAbsoluteLatestZipNeverResurrectsOlderAndFallsBackToFolder() = runBlocking {
        insertJob()
        insertCompleteArtifacts()
        database.openHelper.writableDatabase.execSQL(
            """INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,sourceBytes,sourceSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('$JOB_ID','${JobResultIntegrityReducer.ZIP_ARTIFACT_KEY}',1,'ZIP',X'01',X'02',4,'${hash(ZIP_BYTES)}','FAILED','UNKNOWN',3,3)""",
        )
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))

        val result = opener(ResultGateway(), starter).openBestAvailable(ACCOUNT, JOB_ID)

        assertTrue(result is ArtifactOpenResult.OpenedDirectory)
        assertEquals(ROOT_DOCUMENT, starter.intents.single().data.toString())
    }

    @Test fun repeatedZeroReadsAreBoundedCloseStreamAndFallBackToFolder() = runBlocking {
        insertJob()
        insertCompleteArtifacts()
        val zeroStream = ZeroInputStream()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))

        val result = opener(ResultGateway(inputFactory = { zeroStream }), starter)
            .openBestAvailable(ACCOUNT, JOB_ID)

        assertTrue(zeroStream.closed)
        assertTrue(result is ArtifactOpenResult.OpenedDirectory)
        assertEquals(1, starter.intents.size)
    }

    @Test fun cancellationDuringZeroReadBackoffClosesStreamAndStartsNoIntent() = runBlocking {
        insertJob()
        insertCompleteArtifacts()
        val firstRead = CompletableDeferred<Unit>()
        val zeroStream = ZeroInputStream { firstRead.complete(Unit) }
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val work = launch {
            opener(ResultGateway(inputFactory = { zeroStream }), starter)
                .openBestAvailable(ACCOUNT, JOB_ID)
        }
        firstRead.await()
        work.cancelAndJoin()

        assertTrue(zeroStream.closed)
        assertTrue(starter.intents.isEmpty())
    }

    @Test fun folderOnlyMutationDuringLookupFailsClosedBeforeIntent() = runBlocking {
        insertJob(OutputMode.FOLDER_ONLY)
        insertCompleteArtifacts(includeZip = false)
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val gateway = ResultGateway(onListChildren = {
            database.openHelper.writableDatabase.execSQL(
                "UPDATE export_jobs SET checkpointVersion=checkpointVersion+1 WHERE jobId='$JOB_ID'",
            )
        })

        val result = opener(gateway, starter).openBestAvailable(ACCOUNT, JOB_ID)

        assertTrue(result is ArtifactOpenResult.FriendlyHint)
        assertTrue(starter.intents.isEmpty())
    }

    @Test fun wrongAccountFolderOnlyStartsNoIntent() = runBlocking {
        insertJob(OutputMode.FOLDER_ONLY)
        insertCompleteArtifacts(includeZip = false)
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))

        val result = opener(ResultGateway(), starter).openBestAvailable("other", JOB_ID)

        assertEquals(ArtifactOpenResult.WrongAccountOrMissing, result)
        assertTrue(starter.intents.isEmpty())
    }

    @Test fun quickSaveReopensHashesAndViewsPublishedMediaStoreItem() = runBlocking {
        insertQuickSave()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val media = ResultMediaStore()

        val result = opener(ResultGateway(), starter, media).openBestAvailable(ACCOUNT, JOB_ID)

        assertEquals(ArtifactOpenResult.OpenedSavedContent, result)
        assertEquals(1, media.readCount)
        assertEquals(Intent.ACTION_VIEW, starter.intents.single().action)
        assertTrue(starter.intents.single().data.toString().startsWith(SNAPSHOT_URI_PREFIX))
        assertEquals("image/jpeg", starter.intents.single().type)
        assertTrue(starter.intents.single().flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test fun quickSaveChangedBytesAreRejectedBeforeIntentLaunch() = runBlocking {
        insertQuickSave()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))

        val result = opener(
            ResultGateway(), starter, ResultMediaStore("other".toByteArray()),
        ).openBestAvailable(ACCOUNT, JOB_ID)

        assertTrue(result is ArtifactOpenResult.FriendlyHint)
        assertTrue(starter.intents.isEmpty())
    }

    @Test fun exactQuickSaveItemIsRehashedBeforeOpening() = runBlocking {
        insertQuickSave()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val media = ResultMediaStore()

        val result = opener(ResultGateway(), starter, media).openQuickSaveItem(
            ACCOUNT, JOB_ID, chatId = 1, messageId = 2,
        )

        assertEquals(ArtifactOpenResult.OpenedSavedContent, result)
        assertEquals(1, media.readCount)
        assertTrue(starter.intents.single().data.toString().startsWith(SNAPSHOT_URI_PREFIX))
    }

    @Test fun exactQuickSaveItemRejectsWrongIdentityAndChangedBytes() = runBlocking {
        insertQuickSave()
        val starter = RecordingStarter(listOf(IntentLaunchResult.STARTED))
        val opener = opener(ResultGateway(), starter, ResultMediaStore("changed".toByteArray()))

        assertEquals(
            ArtifactOpenResult.WrongAccountOrMissing,
            opener.openQuickSaveItem(ACCOUNT, JOB_ID, chatId = 1, messageId = 999),
        )
        assertTrue(opener.openQuickSaveItem(ACCOUNT, JOB_ID, chatId = 1, messageId = 2) is
            ArtifactOpenResult.FriendlyHint)
        assertTrue(starter.intents.isEmpty())
    }

    private fun opener(
        gateway: ResultGateway,
        starter: RecordingStarter,
        mediaStore: MediaStoreResolver = ResultMediaStore(),
    ) = VerifiedArtifactOpener(
        context = context,
        database = database,
        codec = PlainCodec,
        gateway = gateway,
        mediaStore = mediaStore,
        resolver = VerifiedArtifactResolver(
            context, database, PlainCodec, gateway, mediaStore,
            VerifiedArtifactFreezer { request ->
                if (!request.evidenceStillCurrent()) throw VerifiedSnapshotChangedException()
                VerifiedArtifactTarget(
                    android.net.Uri.parse("$SNAPSHOT_URI_PREFIX${request.displayName.hashCode()}"),
                    request.mimeType,
                    request.displayName,
                )
            },
        ),
        starter = starter,
        rootLocator = OutputRootLocator(gateway, PlainCodec) { true },
    )

    private suspend fun insertJob(outputMode: OutputMode = OutputMode.FOLDER_AND_ZIP) {
        database.exportJobDao().upsertAccount(AccountEntity(ACCOUNT, createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        database.exportJobDao().insertJob(
            ExportJobEntity(
                jobId = JOB_ID, accountLocalId = ACCOUNT, chatId = 1, includedTypeFlags = 1,
                encryptedTargetTreeUri = PlainCodec.encrypt(TREE_URI.toByteArray(), byteArrayOf(1)),
                outputMode = outputMode, state = JobState.COMPLETED,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 2,
            ),
        )
    }

    private suspend fun insertQuickSave() {
        database.exportJobDao().upsertAccount(AccountEntity(ACCOUNT, createdAtEpochMillis = 1, updatedAtEpochMillis = 1))
        database.exportJobDao().insertJob(
            ExportJobEntity(
                jobId = JOB_ID, accountLocalId = ACCOUNT, chatId = 1, includedTypeFlags = 1,
                encryptedTargetTreeUri = PlainCodec.encrypt("quick-save".toByteArray(), byteArrayOf(1)),
                jobPurpose = JobPurpose.QUICK_SAVE, outputMode = OutputMode.FOLDER_ONLY,
                state = JobState.COMPLETED, scannedItems = 1, copiedItems = 1,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 2,
            ),
        )
        database.messageItemDao().insertIgnoringDuplicates(listOf(
            MessageItemEntity(
                jobId = JOB_ID, chatId = 1, messageId = 2, ordinal = 0, senderId = 3,
                senderKind = SenderKind.USER, sentAtEpochSeconds = 1,
                messageType = ArchiveMessageType.PHOTO,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            ),
        ))
        database.downloadItemDao().insertIgnoringDuplicates(listOf(
            DownloadItemEntity(
                jobId = JOB_ID, chatId = 1, messageId = 2, mediaKind = "photo",
                mimeType = "image/jpeg", actualBytes = QUICK_BYTES.size.toLong(),
                sha256 = hash(QUICK_BYTES), targetRelativeName = "photo.jpg",
                encryptedTargetDocumentUri = PlainCodec.encrypt(QUICK_URI.toByteArray(), byteArrayOf(1)),
                status = DownloadItemState.COPIED, downloadedMilestone = true,
                verifiedMilestone = true, copiedMilestone = true,
                createdAtEpochMillis = 1, updatedAtEpochMillis = 2,
            ),
        ))
    }

    private suspend fun insertCompleteArtifacts(includeZip: Boolean = true) {
        val digest = hash(ZIP_BYTES)
        (listOf(
            JobResultIntegrityReducer.HTML_INDEX_ARTIFACT_KEY to OutputArtifactKind.MESSAGES_HTML,
            JobResultIntegrityReducer.JSON_ARTIFACT_KEY to OutputArtifactKind.MESSAGES_JSON,
            JobResultIntegrityReducer.MANIFEST_ARTIFACT_KEY to OutputArtifactKind.MANIFEST,
        ) + if (includeZip) listOf(
            JobResultIntegrityReducer.ZIP_ARTIFACT_KEY to OutputArtifactKind.ZIP,
        ) else emptyList()).forEach { (key, kind) -> database.outputArtifactDao().insert(
            OutputArtifactEntity(
                jobId = JOB_ID,
                artifactKey = key,
                attemptGeneration = 0,
                kind = kind,
                encryptedRequestedDisplayName = PlainCodec.encrypt("archive.zip".toByteArray(), byteArrayOf(1)),
                encryptedActualDisplayName = PlainCodec.encrypt("archive.zip".toByteArray(), byteArrayOf(1)),
                encryptedStagingDocumentUri = PlainCodec.encrypt(ZIP_URI.toByteArray(), byteArrayOf(1)),
                encryptedDocumentUri = PlainCodec.encrypt(ZIP_URI.toByteArray(), byteArrayOf(1)),
                sourceBytes = 4,
                sourceSha256 = digest,
                targetBytes = 4,
                targetSha256 = digest,
                phase = OutputArtifactPhase.PUBLISHED,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 2,
            ),
        ) }
    }

    private class RecordingStarter(results: List<IntentLaunchResult>) : PlatformIntentStarter {
        private val pending = ArrayDeque(results)
        val intents = mutableListOf<Intent>()
        override fun start(intent: Intent): IntentLaunchResult {
            intents += intent
            return pending.removeFirstOrNull() ?: IntentLaunchResult.FAILED
        }
    }

    private class ResultGateway(
        private val bytes: ByteArray = ZIP_BYTES,
        private val onRead: () -> Unit = {},
        private val inputFactory: (() -> InputStream)? = null,
        private val onListChildren: () -> Unit = {},
    ) : DocumentsContractGateway {
        override fun capabilities(document: SafeDocumentHandle) = DocumentCapabilities(
            CapabilitySupport.SUPPORTED, CapabilitySupport.SUPPORTED, CapabilitySupport.SUPPORTED,
        )
        override fun createDocument(parent: SafeDocumentHandle, mimeType: String, displayName: String) =
            error("No creation is allowed while browsing results")
        override fun openForWrite(document: SafeDocumentHandle) = ByteArrayOutputStream()
        override fun openForRead(document: SafeDocumentHandle): InputStream {
            onRead()
            return inputFactory?.invoke() ?: ByteArrayInputStream(bytes)
        }
        override fun metadata(document: SafeDocumentHandle) = DocumentMetadata("archive.zip", 4)
        override fun rename(document: SafeDocumentHandle, displayName: String) = document
        override fun delete(document: SafeDocumentHandle) = false
        override fun listChildren(parent: SafeDocumentHandle): List<DocumentChild> {
            onListChildren()
            return listOf(
                DocumentChild(
                    SafeDocumentHandle.transient(ROOT_DOCUMENT),
                    DocumentMetadata("群藏_聊天_job-1", null),
                ),
            )
        }
    }

    private class ZeroInputStream(private val onRead: () -> Unit = {}) : InputStream() {
        var closed = false
            private set
        override fun read(): Int { onRead(); return 0 }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int { onRead(); return 0 }
        override fun close() { closed = true }
    }

    private class ResultMediaStore(private val bytes: ByteArray = QUICK_BYTES) : MediaStoreResolver {
        var readCount = 0
        override fun findPublished(destination: MediaDestination, displayName: String) = emptyList<SafeMediaStoreHandle>()
        override fun findPending(destination: MediaDestination, displayName: String) = emptyList<SafeMediaStoreHandle>()
        override fun state(handle: SafeMediaStoreHandle) = MediaStoreItemState.MISSING
        override fun insertPending(request: PendingMediaInsert): SafeMediaStoreHandle? = null
        override fun openForWrite(handle: SafeMediaStoreHandle) = ByteArrayOutputStream()
        override fun openForRead(handle: SafeMediaStoreHandle): InputStream {
            readCount += 1
            return ByteArrayInputStream(bytes)
        }
        override fun metadata(handle: SafeMediaStoreHandle) =
            MediaStoreItemMetadata("photo.jpg", bytes.size.toLong())
        override fun publish(handle: SafeMediaStoreHandle) = false
        override fun delete(handle: SafeMediaStoreHandle) = false
    }

    private object PlainCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue =
            EncryptedValue.fromCiphertext(plaintext)
        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray =
            ciphertext.copyBytes()
    }

    private companion object {
        const val ACCOUNT = "account"
        const val JOB_ID = "job-1"
        const val TREE_URI = "content://provider/tree/root"
        const val ZIP_URI = "content://provider/document/archive.zip"
        const val ROOT_DOCUMENT = "content://provider/tree/root/document/root%2FTelegramArchive"
        const val QUICK_URI = "content://media/external/images/media/42"
        const val SNAPSHOT_URI_PREFIX = "content://test.verified.snapshot/"
        val ZIP_BYTES = "test".toByteArray()
        val QUICK_BYTES = "photo".toByteArray()
        fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}
