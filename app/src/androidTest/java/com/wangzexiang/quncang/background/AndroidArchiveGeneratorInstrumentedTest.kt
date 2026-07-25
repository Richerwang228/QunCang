package com.wangzexiang.quncang.background

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.OutputArtifactJournal
import com.wangzexiang.quncang.jobs.OutputCommitCoordinator
import com.wangzexiang.quncang.jobs.OutputCommitRequest
import com.wangzexiang.quncang.jobs.OutputCommitResult
import com.wangzexiang.quncang.jobs.RoomJobStore
import com.wangzexiang.quncang.jobs.ScannedMessageContentPayloadCodec
import com.wangzexiang.quncang.jobs.ScannedMessagePage
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.session.TelegramSessionRuntime
import com.wangzexiang.quncang.storage.CapabilitySupport
import com.wangzexiang.quncang.storage.DocumentCapabilities
import com.wangzexiang.quncang.storage.DocumentChild
import com.wangzexiang.quncang.storage.DocumentMetadata
import com.wangzexiang.quncang.storage.DocumentFailureCode
import com.wangzexiang.quncang.storage.DocumentOperationException
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import com.wangzexiang.quncang.storage.SafOutputStore
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidArchiveGeneratorInstrumentedTest {
    private lateinit var appContext: Context
    private lateinit var database: JobDatabase
    private lateinit var foreground: RoomJobStore
    private lateinit var background: BackgroundJobStore
    private lateinit var reference: TelegramSessionRuntime.SessionReference
    private val codec = PlainTestCodec()

    @Before fun setup() {
        appContext = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(appContext, JobDatabase::class.java).build()
        foreground = RoomJobStore(database)
        background = BackgroundJobStore(database)
        reference = TelegramSessionRuntime.get(appContext).retain("archive-generator-test-${UUID.randomUUID()}")
    }

    @After fun close() {
        reference.close()
        database.close()
    }

    @Test fun folderAndZipModesVerifyAndRepeatedWriteRecoversWithoutDuplicates() = runBlocking {
        val gateway = MemoryDocumentsGateway()
        val fixture = readyTextFixture(gateway)
        val generator = AndroidArchiveGenerator(
            appContext, database, background, codec, gateway, appContext.cacheDir.resolve("archive-adapter-test"),
        )

        generator.writeBrowsableArtifacts(fixture.generation)
        val afterFirst = gateway.documentCount()
        generator.writeBrowsableArtifacts(fixture.generation)
        assertEquals(afterFirst, gateway.documentCount())
        assertEquals(JobState.COMPLETED, generator.verifyBrowsableArtifacts(fixture.generation))

        generator.createZip64(fixture.generation)
        assertEquals(JobState.COMPLETED, generator.verifyZipAndManifest(fixture.generation))
        assertTrue(gateway.names().any { it.contains("telegram-archive") && it.endsWith(".zip") })
    }

    @Test fun providerNameMutationFailsClosedInsteadOfPublishingBrokenLinks() = runBlocking {
        val gateway = MemoryDocumentsGateway(mutateFinalNames = true)
        val fixture = readyTextFixture(gateway)
        val generator = AndroidArchiveGenerator(
            appContext, database, background, codec, gateway, appContext.cacheDir.resolve("archive-adapter-mutating-test"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { generator.writeBrowsableArtifacts(fixture.generation) }
        }
        Unit
    }

    @Test fun metadataPermissionAndProviderFailuresMapWithoutSofteningHardMetadataErrors() = runBlocking {
        suspend fun failure(code: DocumentFailureCode): Throwable {
            val gateway = MemoryDocumentsGateway()
            val fixture = readyTextFixture(gateway)
            val generator = AndroidArchiveGenerator(
                appContext, database, background, codec, gateway,
                appContext.cacheDir.resolve("archive-metadata-${UUID.randomUUID()}"),
            )
            generator.writeBrowsableArtifacts(fixture.generation)
            gateway.failNext(GatewayOperation.METADATA, null, code)
            return assertThrows(Throwable::class.java) {
                runBlocking { generator.verifyBrowsableArtifacts(fixture.generation) }
            }
        }
        assertTrue(failure(DocumentFailureCode.PERMISSION_DENIED) is ArchiveOutputPermissionException)
        assertTrue(failure(DocumentFailureCode.PROVIDER_UNAVAILABLE) is ArchiveOutputRetryException)
        assertTrue(failure(DocumentFailureCode.METADATA_UNAVAILABLE) is DocumentOperationException)
    }

    @Test fun manifestAndZipInputProviderFailuresAreTranslatedAtTheActualReadStage() = runBlocking {
        val manifestGateway = MemoryDocumentsGateway()
        val manifestFixture = readyTextFixture(manifestGateway)
        val manifestGenerator = AndroidArchiveGenerator(
            appContext, database, background, codec, manifestGateway,
            appContext.cacheDir.resolve("archive-manifest-${UUID.randomUUID()}"),
        )
        manifestGenerator.writeBrowsableArtifacts(manifestFixture.generation)
        manifestGateway.failNext(GatewayOperation.OPEN_READ, "manifest", DocumentFailureCode.PERMISSION_DENIED)
        assertThrows(ArchiveOutputPermissionException::class.java) {
            runBlocking { manifestGenerator.verifyBrowsableArtifacts(manifestFixture.generation) }
        }

        val zipGateway = MemoryDocumentsGateway()
        val zipFixture = readyTextFixture(zipGateway)
        val zipGenerator = AndroidArchiveGenerator(
            appContext, database, background, codec, zipGateway,
            appContext.cacheDir.resolve("archive-zip-input-${UUID.randomUUID()}"),
        )
        zipGenerator.writeBrowsableArtifacts(zipFixture.generation)
        zipGateway.failNext(GatewayOperation.OPEN_READ, "messages-", DocumentFailureCode.PROVIDER_UNAVAILABLE)
        assertThrows(ArchiveOutputRetryException::class.java) {
            runBlocking { zipGenerator.createZip64(zipFixture.generation) }
        }
        // The provider failure is transient. A retry must replace the abandoned stage and publish a valid ZIP.
        zipGenerator.createZip64(zipFixture.generation)
        zipGenerator.verifyZipAndManifest(zipFixture.generation)
        Unit
    }

    @Test fun manifestMidReadAndCloseFailuresKeepTypedSafClassification() = runBlocking {
        suspend fun verifyFailure(operation: GatewayOperation, code: DocumentFailureCode): Throwable {
            val gateway = MemoryDocumentsGateway()
            val fixture = readyTextFixture(gateway)
            val generator = AndroidArchiveGenerator(
                appContext, database, background, codec, gateway,
                appContext.cacheDir.resolve("archive-stream-${UUID.randomUUID()}"),
            )
            generator.writeBrowsableArtifacts(fixture.generation)
            gateway.failNext(operation, "manifest", code)
            return assertThrows(Throwable::class.java) {
                runBlocking { generator.verifyBrowsableArtifacts(fixture.generation) }
            }
        }
        assertTrue(verifyFailure(GatewayOperation.READ, DocumentFailureCode.PROVIDER_UNAVAILABLE) is ArchiveOutputRetryException)
        assertTrue(verifyFailure(GatewayOperation.CLOSE, DocumentFailureCode.PERMISSION_DENIED) is ArchiveOutputPermissionException)
    }

    @Test fun mediaMetadataProviderFailureIsTranslatedAndPublishedMediaTamperRemainsHard() = runBlocking {
        val retryGateway = MemoryDocumentsGateway()
        val retryFixture = readyMediaFixture(retryGateway)
        val retryGenerator = AndroidArchiveGenerator(
            appContext, database, background, codec, retryGateway,
            appContext.cacheDir.resolve("archive-media-retry-${UUID.randomUUID()}"),
        )
        retryGateway.failNext(GatewayOperation.METADATA, "report", DocumentFailureCode.PROVIDER_UNAVAILABLE)
        assertThrows(ArchiveOutputRetryException::class.java) {
            runBlocking { retryGenerator.writeBrowsableArtifacts(retryFixture.generation) }
        }

        val tamperGateway = MemoryDocumentsGateway()
        val tamperFixture = readyMediaFixture(tamperGateway)
        val tamperGenerator = AndroidArchiveGenerator(
            appContext, database, background, codec, tamperGateway,
            appContext.cacheDir.resolve("archive-media-tamper-${UUID.randomUUID()}"),
        )
        tamperGenerator.writeBrowsableArtifacts(tamperFixture.generation)
        tamperGateway.tamperFirstNameContaining("report")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { tamperGenerator.verifyBrowsableArtifacts(tamperFixture.generation) }
        }
        Unit
    }

    @Test fun partialMediaProducesAResumablePartialArchiveWithoutInventingAReceipt() = runBlocking {
        val gateway = MemoryDocumentsGateway()
        val fixture = readyFixture(gateway, withMedia = true, partialMedia = true)
        val generator = AndroidArchiveGenerator(
            appContext, database, background, codec, gateway,
            appContext.cacheDir.resolve("archive-media-partial-${UUID.randomUUID()}"),
        )
        generator.writeBrowsableArtifacts(fixture.generation)
        assertEquals(JobState.PARTIAL, generator.verifyBrowsableArtifacts(fixture.generation))
    }

    @Test fun largeProductionGenerationCancelsPromptlyAndRemovesBoundedIndexDirectories() = runBlocking {
        val gateway = MemoryDocumentsGateway()
        val fixture = readyFixture(gateway, withMedia = false, messageCount = 20_000)
        val temp = appContext.cacheDir.resolve("archive-cancel-${UUID.randomUUID()}")
        val generator = AndroidArchiveGenerator(appContext, database, background, codec, gateway, temp)
        val worker = launch(Dispatchers.Default) { generator.writeBrowsableArtifacts(fixture.generation) }
        delay(100)
        withTimeout(5_000) { worker.cancelAndJoin() }
        assertTrue(worker.isCancelled)
        val generated = temp.resolve(fixture.jobId).resolve("generated")
        assertTrue(generated.walkTopDown().none { it.isDirectory &&
            (it.name.startsWith("albums-") || it.name.startsWith("messages-") || it.name.startsWith("locations-")) })
    }

    @Test fun jobScratchRootSymbolicLinkIsRejectedBeforeAnyArchiveWrite() = runBlocking {
        val gateway = MemoryDocumentsGateway()
        val fixture = readyTextFixture(gateway)
        val temp = appContext.cacheDir.resolve("archive-symlink-${UUID.randomUUID()}").apply { mkdirs() }
        val outside = appContext.cacheDir.resolve("archive-outside-${UUID.randomUUID()}").apply { mkdirs() }
        val link = temp.resolve(fixture.jobId)
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            val generator = AndroidArchiveGenerator(appContext, database, background, codec, gateway, temp)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { generator.writeBrowsableArtifacts(fixture.generation) }
            }
            assertTrue(outside.listFiles().isNullOrEmpty())
        } finally {
            Files.deleteIfExists(link.toPath())
            outside.deleteRecursively()
            temp.deleteRecursively()
        }
    }

    @Test fun productionRoomBridgeExportsOneHundredThousandMessagesWithBoundedResources() = runBlocking {
        val safRoot = appContext.cacheDir.resolve("archive-saf-100k-${UUID.randomUUID()}")
        val temp = appContext.cacheDir.resolve("archive-temp-100k-${UUID.randomUUID()}")
        val gateway = DiskDocumentsGateway(safRoot)
        Runtime.getRuntime().gc()
        val sampler = ProcessResourceSampler().apply { start() }
        try {
            val fixture = readyFixture(gateway, withMedia = false, messageCount = 100_000)
            val generator = AndroidArchiveGenerator(appContext, database, background, codec, gateway, temp)
            generator.writeBrowsableArtifacts(fixture.generation)
            assertEquals(JobState.COMPLETED, generator.verifyBrowsableArtifacts(fixture.generation))
            assertTrue(gateway.names().any { it.startsWith("messages.") && it.endsWith(".json") })
            assertTrue(gateway.names().any { it.startsWith("manifest.") && it.endsWith(".json") })
            assertTrue(gateway.names().count { it.startsWith("messages-") && it.endsWith(".html") } >= 200)

            sampler.stop()
            assertTrue("file descriptors peaked at ${sampler.peakFileDescriptors}",
                sampler.peakFileDescriptors <= sampler.initialFileDescriptors + 32)
            assertTrue("heap grew by ${sampler.peakHeapBytes - sampler.initialHeapBytes} bytes",
                sampler.peakHeapBytes - sampler.initialHeapBytes <= 192L * 1024 * 1024)
            assertTrue(temp.walkTopDown().none { it.name.endsWith(".chunk") })
            assertTrue(temp.walkTopDown().none { it.isDirectory &&
                (it.name.startsWith("albums-") || it.name.startsWith("messages-") || it.name.startsWith("locations-")) })
            assertTrue(temp.walkTopDown().filter { it.isDirectory && it.name == "manifest-scratch" }
                .all { it.listFiles().isNullOrEmpty() })
        } finally {
            sampler.stop()
            safRoot.deleteRecursively()
            temp.deleteRecursively()
        }
    }

    private suspend fun readyTextFixture(gateway: DocumentsContractGateway): Fixture {
        return readyFixture(gateway, withMedia = false)
    }

    private suspend fun readyMediaFixture(gateway: DocumentsContractGateway): Fixture {
        return readyFixture(gateway, withMedia = true)
    }

    private suspend fun readyFixture(
        gateway: DocumentsContractGateway,
        withMedia: Boolean,
        partialMedia: Boolean = false,
        messageCount: Int = 1,
    ): Fixture {
        require(messageCount > 0 && (!withMedia || messageCount == 1))
        val now = System.currentTimeMillis()
        val account = "account-${UUID.randomUUID()}"
        val jobId = UUID.randomUUID().toString()
        fun encrypted(value: String) = codec.encrypt(value.toByteArray(), byteArrayOf(1))
        val job = ExportJobEntity(
            jobId = jobId,
            accountLocalId = account,
            chatId = -1001,
            encryptedChatTitle = encrypted("测试群"),
            includedTypeFlags = 1,
            encryptedTargetTreeUri = encrypted("memory:root"),
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now,
        )
        val selection = JobSenderSelectionEntity(jobId, 42, SenderKind.USER, encrypted("Alice"))
        foreground.createJob(
            AccountEntity(
                accountLocalId = account,
                lastAuthenticatedAtEpochMillis = now,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            ),
            job,
            listOf(selection),
        )
        check(foreground.claimJob(jobId, JobState.CREATED, "scan", now, 60_000))
        foreground.transitionJob(jobId, JobState.SCANNING, "scan", now = now + 1)
        val mediaBytes = "authenticated-media".toByteArray()
        val payload = ScannedMessageContentPayloadCodec.encode(if (withMedia) {
            ArchiveMessageContent.Document(
                TelegramFileSnapshot(7, mediaBytes.size.toLong(), mediaBytes.size.toLong(), "", true, false, false, 0),
                "report.pdf", "application/pdf", FormattedMessageText("caption"),
            )
        } else ArchiveMessageContent.Text(FormattedMessageText("hello <world>")))
        val encryptedPayload = codec.encrypt(payload, byteArrayOf(2))
        val download = if (withMedia) DownloadItemEntity(
            jobId = jobId, chatId = -1001, messageId = 100, tdlibFileId = 7,
            mediaKind = "document", mimeType = "application/pdf", expectedBytes = mediaBytes.size.toLong(),
            downloadedBytes = if (partialMedia) 1 else mediaBytes.size.toLong(),
            actualBytes = mediaBytes.size.toLong().takeUnless { partialMedia },
            targetRelativeName = "report.pdf",
            status = if (partialMedia) DownloadItemState.PARTIAL else DownloadItemState.COPIED,
            attemptGeneration = if (partialMedia) 0 else 1,
            downloadedMilestone = !partialMedia, verifiedMilestone = !partialMedia, copiedMilestone = !partialMedia,
            createdAtEpochMillis = now, updatedAtEpochMillis = now,
        ) else null
        var cursor: Long? = null
        var pageStart = 0
        while (pageStart < messageCount) {
            val pageEnd = minOf(messageCount, pageStart + 500)
            val messages = (pageStart until pageEnd).map { index ->
                MessageItemEntity(
                    jobId = jobId, chatId = -1001, messageId = 100L + index, ordinal = index.toLong(),
                    senderId = 42, senderKind = SenderKind.USER,
                    sentAtEpochSeconds = 1_700_000_000L + index,
                    messageType = if (withMedia) ArchiveMessageType.DOCUMENT else ArchiveMessageType.TEXT,
                    encryptedContentPayload = encryptedPayload,
                    createdAtEpochMillis = now, updatedAtEpochMillis = now,
                )
            }
            val nextCursor = if (pageEnd == messageCount) 0L else pageEnd.toLong()
            val version = requireNotNull(foreground.getJob(jobId)).checkpointVersion
            foreground.insertScannedPage(
                jobId,
                ScannedMessagePage(messages, if (pageStart == 0) listOfNotNull(download) else emptyList(), nextCursor),
                cursor,
                version,
                "scan",
                now + 2 + pageStart / 500,
            )
            cursor = nextCursor
            pageStart = pageEnd
        }
        foreground.transitionJob(jobId, JobState.PROBING, "scan", now = now + 3)
        background.checkpointGateEvidence(account, jobId, "scan", false, false, null, now + 4)
        val gateVersion = background.get(account, jobId)!!.gateEvidenceVersion
        background.markReady(account, jobId, "scan", gateVersion, now + 5)
        val owned = requireNotNull(background.claimReady(
            account, jobId, ExecutionBackend.DATA_SYNC_FOREGROUND_SERVICE, "worker", now + 6, 0, 600_000,
        ))
        val claimed = requireNotNull(background.get(account, jobId))
        val execution = ExportExecutionContext(appContext, claimed, owned, reference)
        val journal = OutputArtifactJournal(
            database.outputArtifactDao(), codec, account, database.artifactCleanupIntentDao(),
        )
        val commit = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway)
        if (withMedia && !partialMedia) {
            val key = "media:-1001:100"
            val committed = commit.commit(
                OutputCommitRequest(
                    jobId = jobId, artifactKey = key, generation = owned.generation,
                    kind = OutputArtifactKind.MEDIA, parent = SafeDocumentHandle.transient("memory:root"),
                    mimeType = "application/pdf", requestedDisplayName = "report.pdf", stableNameIdentity = key,
                    expectedBytes = mediaBytes.size.toLong(), openSource = { ByteArrayInputStream(mediaBytes) },
                    ownerRunToken = owned.ownerRunToken, now = { now + 7 },
                ),
            )
            check(committed is OutputCommitResult.Committed)
        }
        return Fixture(ArchiveGenerationContext(execution, SafeDocumentHandle.transient("memory:root"), commit), jobId)
    }

    private data class Fixture(val generation: ArchiveGenerationContext, val jobId: String)
}

private class PlainTestCodec : SensitiveValueCodec {
    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue =
        EncryptedValue.fromCiphertext(byteArrayOf(1) + plaintext)

    override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray =
        ciphertext.copyBytes().drop(1).toByteArray()
}

private class MemoryDocumentsGateway(
    private val mutateFinalNames: Boolean = false,
) : DocumentsContractGateway {
    private data class Document(
        val handle: SafeDocumentHandle,
        val parent: SafeDocumentHandle?,
        var name: String,
        var bytes: ByteArray = byteArrayOf(),
    )

    private val root = SafeDocumentHandle.transient("memory:root")
    private val documents = linkedMapOf(root to Document(root, null, "root"))
    private var next = 1
    private var failure: GatewayFailure? = null

    override fun capabilities(document: SafeDocumentHandle) = DocumentCapabilities(
        CapabilitySupport.SUPPORTED, CapabilitySupport.UNKNOWN, CapabilitySupport.SUPPORTED,
    )

    override fun createDocument(parent: SafeDocumentHandle, mimeType: String, displayName: String): SafeDocumentHandle {
        require(documents.containsKey(parent))
        val actual = if (mutateFinalNames && ".ta-" in displayName && !displayName.endsWith(".stage.part")) {
            "provider-$displayName"
        } else displayName
        val handle = SafeDocumentHandle.transient("memory:${next++}")
        documents[handle] = Document(handle, parent, actual)
        return handle
    }

    override fun openForWrite(document: SafeDocumentHandle): OutputStream {
        val target = requireNotNull(documents[document])
        return object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                target.bytes = toByteArray()
            }
        }
    }

    override fun openForRead(document: SafeDocumentHandle): InputStream =
        requireNotNull(documents[document]).let { target ->
            maybeFail(GatewayOperation.OPEN_READ, target)
            val delegate = ByteArrayInputStream(target.bytes)
            object : InputStream() {
                private var total = 0
                override fun read(): Int {
                    failDuringRead(target)
                    return delegate.read().also { if (it >= 0) total++ }
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    failDuringRead(target)
                    return delegate.read(buffer, offset, minOf(length, 32)).also { if (it > 0) total += it }
                }
                private fun failDuringRead(document: Document) {
                    if (total >= 32) maybeFail(GatewayOperation.READ, document)
                }
                override fun close() {
                    delegate.close()
                    maybeFail(GatewayOperation.CLOSE, target)
                }
            }
        }

    override fun metadata(document: SafeDocumentHandle): DocumentMetadata = requireNotNull(documents[document]).let {
        maybeFail(GatewayOperation.METADATA, it)
        DocumentMetadata(it.name, it.bytes.size.toLong())
    }

    override fun rename(document: SafeDocumentHandle, displayName: String): SafeDocumentHandle {
        requireNotNull(documents[document]).name = displayName
        return document
    }

    override fun delete(document: SafeDocumentHandle): Boolean = documents.remove(document) != null

    override fun listChildren(parent: SafeDocumentHandle): List<DocumentChild> = documents.values
        .filter { it.parent == parent }
        .map { DocumentChild(it.handle, DocumentMetadata(it.name, it.bytes.size.toLong())) }

    fun documentCount(): Int = documents.size
    fun names(): List<String> = documents.values.map { it.name }

    fun tamperFirstNameContaining(fragment: String) {
        val target = documents.values.first { fragment in it.name }
        target.bytes = target.bytes + 0x7f.toByte()
    }

    fun failNext(operation: GatewayOperation, nameContains: String?, code: DocumentFailureCode) {
        failure = GatewayFailure(operation, nameContains, code)
    }

    private fun maybeFail(operation: GatewayOperation, document: Document) {
        val planned = failure ?: return
        if (planned.operation == operation && (planned.nameContains == null || planned.nameContains in document.name)) {
            failure = null
            throw DocumentOperationException(planned.code)
        }
    }
}

/** File-backed fake SAF provider so the 100k production-path test never retains outputs in heap. */
private class DiskDocumentsGateway(private val directory: File) : DocumentsContractGateway {
    private data class Document(
        val handle: SafeDocumentHandle,
        val parent: SafeDocumentHandle?,
        var name: String,
        var file: File,
    )

    private val root = SafeDocumentHandle.transient("memory:root")
    private val documents = linkedMapOf<SafeDocumentHandle, Document>()
    private var next = 1

    init {
        require(directory.mkdirs() || directory.isDirectory)
        documents[root] = Document(root, null, "root", directory)
    }

    override fun capabilities(document: SafeDocumentHandle) = DocumentCapabilities(
        CapabilitySupport.SUPPORTED, CapabilitySupport.UNKNOWN, CapabilitySupport.SUPPORTED,
    )

    override fun createDocument(parent: SafeDocumentHandle, mimeType: String, displayName: String): SafeDocumentHandle {
        require(documents.containsKey(parent) && '/' !in displayName && '\\' !in displayName)
        val handle = SafeDocumentHandle.transient("disk:${next++}")
        val file = File(directory, "${next}-${UUID.randomUUID()}.document")
        require(file.createNewFile())
        documents[handle] = Document(handle, parent, displayName, file)
        return handle
    }

    override fun openForWrite(document: SafeDocumentHandle): OutputStream =
        requireNotNull(documents[document]).file.outputStream()

    override fun openForRead(document: SafeDocumentHandle): InputStream =
        requireNotNull(documents[document]).file.inputStream()

    override fun metadata(document: SafeDocumentHandle): DocumentMetadata = requireNotNull(documents[document]).let {
        DocumentMetadata(it.name, it.file.length())
    }

    override fun rename(document: SafeDocumentHandle, displayName: String): SafeDocumentHandle {
        require('/' !in displayName && '\\' !in displayName)
        requireNotNull(documents[document]).name = displayName
        return document
    }

    override fun delete(document: SafeDocumentHandle): Boolean {
        val removed = documents.remove(document) ?: return false
        return removed.file.delete() || !removed.file.exists()
    }

    override fun listChildren(parent: SafeDocumentHandle): List<DocumentChild> = documents.values
        .filter { it.parent == parent }
        .map { DocumentChild(it.handle, DocumentMetadata(it.name, it.file.length())) }

    fun names(): List<String> = documents.values.map { it.name }
}

private class ProcessResourceSampler {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    val initialFileDescriptors = fileDescriptorCount()
    val initialHeapBytes = heapBytes()
    private val filePeak = AtomicLong(initialFileDescriptors)
    private val heapPeak = AtomicLong(initialHeapBytes)
    val peakFileDescriptors: Long get() = filePeak.get()
    val peakHeapBytes: Long get() = heapPeak.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = thread(name = "archive-resource-sampler", isDaemon = true) {
            while (running.get()) {
                filePeak.accumulateAndGet(fileDescriptorCount(), ::maxOf)
                heapPeak.accumulateAndGet(heapBytes(), ::maxOf)
                Thread.sleep(10)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        worker?.join(1_000)
    }

    private fun fileDescriptorCount(): Long = File("/proc/self/fd").list()?.size?.toLong() ?: 0L
    private fun heapBytes(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
}

private enum class GatewayOperation { METADATA, OPEN_READ, READ, CLOSE }
private data class GatewayFailure(
    val operation: GatewayOperation,
    val nameContains: String?,
    val code: DocumentFailureCode,
)
