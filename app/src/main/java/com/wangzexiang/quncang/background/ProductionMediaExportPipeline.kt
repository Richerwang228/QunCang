package com.wangzexiang.quncang.background

import android.content.Context
import android.provider.DocumentsContract
import com.wangzexiang.quncang.integrity.AndroidMediaVerifier
import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.MediaVerifier
import com.wangzexiang.quncang.integrity.HashEvidence
import com.wangzexiang.quncang.integrity.HashEvidenceOrigin
import com.wangzexiang.quncang.integrity.SourceEvidence
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.ArchiveSeriesStore
import com.wangzexiang.quncang.jobs.DownloadPageCursor
import com.wangzexiang.quncang.jobs.DownloadCheckpointEvidence
import com.wangzexiang.quncang.jobs.MediaStructureCheckpoint
import com.wangzexiang.quncang.jobs.OutputArtifactJournal
import com.wangzexiang.quncang.jobs.OutputCommitCoordinator
import com.wangzexiang.quncang.jobs.OutputCommitRequest
import com.wangzexiang.quncang.jobs.OutputCommitResult
import com.wangzexiang.quncang.jobs.OutputCommitFailure
import com.wangzexiang.quncang.jobs.RoomJobStore
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.storage.AndroidDocumentsContractGateway
import com.wangzexiang.quncang.storage.DocumentFailureCode
import com.wangzexiang.quncang.storage.DocumentOperationException
import com.wangzexiang.quncang.storage.OutputNamePolicy
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.PublishFailureCode
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import com.wangzexiang.quncang.storage.SafOutputStore
import com.wangzexiang.quncang.storage.AndroidMediaStoreResolver
import com.wangzexiang.quncang.storage.MediaDestinationKind
import com.wangzexiang.quncang.storage.MediaDestination
import com.wangzexiang.quncang.storage.MediaStoreCollection
import com.wangzexiang.quncang.storage.MediaStoreOutputStore
import com.wangzexiang.quncang.storage.MediaStorePendingRecoveryResult
import com.wangzexiang.quncang.storage.MediaStorePublishFailureCategory
import com.wangzexiang.quncang.storage.MediaStorePublishFailureCode
import com.wangzexiang.quncang.storage.MediaStorePublishObserver
import com.wangzexiang.quncang.storage.MediaStorePublishRequest
import com.wangzexiang.quncang.storage.MediaStorePublishResult
import com.wangzexiang.quncang.storage.PendingMediaInsert
import com.wangzexiang.quncang.storage.SafeMediaStoreHandle
import com.wangzexiang.quncang.telegram.api.DownloadProgress
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import com.wangzexiang.quncang.telegram.api.TelegramFailureCategory
import com.wangzexiang.quncang.telegram.api.TelegramFileService
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.safeCategory
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class ArchiveGenerationContext(
    val execution: ExportExecutionContext,
    val outputRoot: SafeDocumentHandle,
    val outputCommit: OutputCommitCoordinator,
)

internal data class ArchiveOutputPlan(val createZip: Boolean) {
    companion object {
        fun forMode(mode: OutputMode) = ArchiveOutputPlan(mode == OutputMode.FOLDER_AND_ZIP)
    }
}

/** Task 11 adapter. Missing implementation is a hard failure and can never mark a job complete. */
interface ArchiveGenerator {
    suspend fun writeBrowsableArtifacts(context: ArchiveGenerationContext)
    suspend fun verifyBrowsableArtifacts(context: ArchiveGenerationContext): JobState
    suspend fun createZip64(context: ArchiveGenerationContext)
    suspend fun verifyZipAndManifest(context: ArchiveGenerationContext): JobState
}

/** Retry signal shared by media and archive SAF commit adapters. */
internal class ArchiveOutputRetryException(val attempt: Int = 0) :
    java.io.IOException("SAF provider temporarily unavailable") {
    init { require(attempt >= 0) }
}

/** Typed permission signal; the pipeline maps it to PAUSED_PERMISSION, never FAILED. */
internal class ArchiveOutputPermissionException : SecurityException("SAF permission revoked")

/** Real TDLib -> private temp -> structural/hash verify -> journaled SAF media pipeline. */
class ProductionMediaExportPipeline(
    private val context: Context,
    private val database: JobDatabase,
    private val background: BackgroundJobStore,
    private val parallelDownloads: Int = 2,
    private val retryPolicy: ExportRetryPolicy = ExportRetryPolicy(),
    private val floodWaits: AccountFloodWaitRegistry = AccountFloodWaitRegistry(),
    private val fileService: () -> TelegramFileService,
    private val messageService: () -> TelegramMessageService,
    private val archiveGenerator: ArchiveGenerator,
) : ExportPipeline {
    init { require(parallelDownloads in 2..4) }
    private val jobs = RoomJobStore(database)
    private val downloads = database.downloadItemDao()
    private val codec = AndroidKeystoreSensitiveValueCodec()

    override suspend fun run(context: ExportExecutionContext): ExportPipelineResult {
        rejectUnknownPurposeBeforeIo(context.job.jobPurpose)?.let { return it }
        return PrivateArchiveJobLocks.withJob(context.owned.jobId) { runWithPrivateTempLock(context) }
    }

    private suspend fun runWithPrivateTempLock(context: ExportExecutionContext): ExportPipelineResult = try {
        runVerified(context)
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) {
            val cancelledJob = background.get(context.owned.accountLocalId, context.owned.jobId)
            if (cancelledJob?.state == JobState.CANCELLED) {
                TempCleanupWorker.enqueueForJob(this@ProductionMediaExportPipeline.context, context.owned.jobId)
                cancelledJob.seriesId?.let { seriesId ->
                    val seriesStore = ArchiveSeriesStore(database)
                    val current = seriesStore.get(cancelledJob.accountLocalId, seriesId)
                    if (current?.pendingJobId == cancelledJob.jobId) {
                        seriesStore.releaseBatch(
                            cancelledJob.accountLocalId, seriesId, current.version,
                            cancelledJob.jobId, System.currentTimeMillis(),
                        )
                    }
                }
            }
        }
        throw cancelled
    } catch (error: ArchiveOutputRetryException) {
        ExportPipelineResult.Retry(
            System.currentTimeMillis() + retryPolicy.delayMillis(
                (error.attempt + 1).coerceIn(1, ExportRetryPolicy.MAX_RETRIES),
            ),
        )
    } catch (_: AuthenticationRequiredException) {
        ExportPipelineResult.Paused(com.wangzexiang.quncang.jobs.model.ResourcePauseReason.AUTH_REQUIRED)
    } catch (error: SecurityException) {
        ExportPipelineResult.Paused(com.wangzexiang.quncang.jobs.model.ResourcePauseReason.PERMISSION_REQUIRED)
    } catch (error: Throwable) {
        if (error.hasErrno(OsConstants.ENOSPC)) {
            ExportPipelineResult.Paused(com.wangzexiang.quncang.jobs.model.ResourcePauseReason.STORAGE)
        } else {
            ExportPipelineResult.Failed(error.outputFailureCode())
        }
    }

    private suspend fun runVerified(context: ExportExecutionContext): ExportPipelineResult {
        val job = requireNotNull(background.get(context.owned.accountLocalId, context.owned.jobId))
        require(job.executionGeneration == context.owned.generation && job.ownerRunToken == context.owned.ownerRunToken)
        val tempRoot = PrivateArchiveTempStore(this.context).jobDirectory(job.jobId, create = true)

        val retryAt = downloadPending(context, tempRoot)
        if (retryAt != null) return ExportPipelineResult.Retry(retryAt)
        jobs.transitionJob(job.jobId, JobState.VERIFYING, context.owned.ownerRunToken, now = System.currentTimeMillis())
        verifyDownloaded(context, tempRoot)
        jobs.transitionJob(job.jobId, JobState.WRITING_OUTPUT, context.owned.ownerRunToken, now = System.currentTimeMillis())

        if (job.jobPurpose == JobPurpose.QUICK_SAVE) {
            publishVerifiedToMediaStore(context, tempRoot)
            val finalItems = downloads.getForJob(job.jobId)
            val copied = finalItems.count {
                it.status == DownloadItemState.COPIED || it.status == DownloadItemState.PACKED
            }
            val failed = finalItems.count {
                it.status == DownloadItemState.FAILED || it.status == DownloadItemState.MISSING ||
                    it.status == DownloadItemState.PARTIAL
            }
            val terminal = when {
                copied == finalItems.size && copied > 0 -> JobState.COMPLETED
                copied > 0 && failed > 0 -> JobState.PARTIAL
                else -> null
            } ?: return ExportPipelineResult.Failed(FailureCode.OUTPUT_FAILED)
            JobTransitionPolicy.requireTransition(
                job.jobPurpose, JobState.WRITING_OUTPUT, terminal,
            )
            return ExportPipelineResult.Finished(terminal)
        }
        if (job.jobPurpose != JobPurpose.ARCHIVE) {
            return ExportPipelineResult.Failed(FailureCode.INTERNAL)
        }

        val gateway = AndroidDocumentsContractGateway(this.context.contentResolver)
        val outputRoot = archiveSafOperation {
            OutputRootLocator(this.context.contentResolver, gateway, codec).locateOrCreate(job)
        }
        val journal = OutputArtifactJournal(
            database.outputArtifactDao(), codec, job.accountLocalId, database.artifactCleanupIntentDao(),
        )
        val commit = OutputCommitCoordinator(journal, SafOutputStore(gateway), gateway)
        publishVerified(context, tempRoot, outputRoot, commit, journal)

        val generator = archiveGenerator
        val generationContext = ArchiveGenerationContext(context, outputRoot, commit)
        generator.writeBrowsableArtifacts(generationContext)
        val terminal = if (ArchiveOutputPlan.forMode(job.outputMode).createZip) {
            jobs.transitionJob(job.jobId, JobState.ZIPPING, context.owned.ownerRunToken, now = System.currentTimeMillis())
            generator.createZip64(generationContext)
            jobs.transitionJob(job.jobId, JobState.VERIFYING_ZIP, context.owned.ownerRunToken, now = System.currentTimeMillis())
            generator.verifyZipAndManifest(generationContext)
        } else {
            generator.verifyBrowsableArtifacts(generationContext)
        }
        require(terminal == JobState.COMPLETED || terminal == JobState.PARTIAL)
        return ExportPipelineResult.Finished(terminal)
    }

    private suspend fun downloadPending(execution: ExportExecutionContext, tempRoot: File): Long? {
        val semaphore = Semaphore(parallelDownloads)
        while (true) {
            forEachBoundedPage(execution) { page ->
                val ready = page.map { it.item }.filter {
                    it.status == DownloadItemState.PENDING || it.status == DownloadItemState.RETRY_WAIT
                }
                coroutineScope {
                    // At most PAGE_SIZE coroutines exist. The semaphore bounds active TDLib downloads.
                    ready.map { item ->
                        async { semaphore.withPermit { downloadOne(execution, item, tempRoot) } }
                    }.awaitAll()
                }
            }
            val now = System.currentTimeMillis()
            val retryAt = background.earliestRetry(execution.owned, now) ?: return null
            // A future retry was deliberately filtered from a prior keyset page. Pause this
            // execution. If it became due while later pages were processed, restart at the
            // beginning so it cannot be skipped and mistaken for a finished download phase.
            if (retryAt > now) return retryAt
        }
    }

    private suspend fun downloadOne(execution: ExportExecutionContext, original: DownloadItemEntity, tempRoot: File) {
        val now = System.currentTimeMillis()
        val startState = original.status
        val generation = jobs.checkpointDownload(
            original.jobId, original.chatId, original.messageId, startState, DownloadItemState.DOWNLOADING,
            execution.owned.ownerRunToken, original.attemptGeneration,
            attemptDelta = 1, now = now,
        )
        try {
            floodWaits.awaitPermit(execution.owned.accountLocalId)
            val refreshedFileId = resolveCurrentFileId(execution, original, generation)
            var completed: DownloadProgress.Completed? = null
            fileService().download(refreshedFileId).collect { progress ->
                when (progress) {
                    is DownloadProgress.Active -> jobs.recordInFlightProgress(
                        original.jobId, original.chatId, original.messageId, progress.file.downloadedSize,
                        null, execution.owned.ownerRunToken, generation, System.currentTimeMillis(),
                    )
                    is DownloadProgress.Completed -> completed = progress
                }
            }
            val snapshot = requireNotNull(completed).file
            val source = File(snapshot.localPath)
            require(source.isFile && source.canRead() && source.length() > 0)
            val actualBytes = source.length()
            val completedDeclaredBytes = snapshot.declaredSize.takeIf { it > 0L }
            require(snapshot.isDownloadingCompleted)
            require(snapshot.downloadedSize <= 0L || snapshot.downloadedSize == actualBytes)
            require(completedDeclaredBytes == null || completedDeclaredBytes == actualBytes)
            val relative = "${original.messageId}-$generation.part"
            val target = File(tempRoot, relative)
            copyAtomically(source, target)
            jobs.checkpointDownload(
                original.jobId, original.chatId, original.messageId,
                DownloadItemState.DOWNLOADING, DownloadItemState.DOWNLOADED,
                execution.owned.ownerRunToken, generation,
                DownloadCheckpointEvidence.Downloaded(target.length(), target.length(), relative), now = System.currentTimeMillis(),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (error is SecurityException || error.hasErrno(OsConstants.ENOSPC)) throw error
            val category = error.telegramCategory()
            if (category == TelegramFailureCategory.Unauthorized) throw AuthenticationRequiredException()
            val retry = category is TelegramFailureCategory.FloodWait || category == TelegramFailureCategory.Transient
            val waitSeconds = (category as? TelegramFailureCategory.FloodWait)?.retryAfterSeconds
            val retryNumber = original.attemptCount + 1
            val retryAt = System.currentTimeMillis() + (waitSeconds?.times(1_000L)
                ?: retryPolicy.delayMillis(retryNumber.coerceAtMost(ExportRetryPolicy.MAX_RETRIES)))
            if (category is TelegramFailureCategory.FloodWait) {
                floodWaits.extend(execution.owned.accountLocalId, retryAt)
            }
            val terminal = error is MediaReferenceUnavailableException ||
                category == TelegramFailureCategory.NotFound ||
                category == TelegramFailureCategory.PermissionDenied ||
                !retry || !retryPolicy.permits(retryNumber)
            jobs.checkpointDownload(
                original.jobId, original.chatId, original.messageId,
                DownloadItemState.DOWNLOADING,
                if (terminal) DownloadItemState.FAILED else DownloadItemState.RETRY_WAIT,
                execution.owned.ownerRunToken, generation,
                retryAtEpochMillis = retryAt.takeUnless { terminal },
                failureCode = when {
                    error is MediaReferenceUnavailableException -> FailureCode.SOURCE_MISSING
                    category == TelegramFailureCategory.NotFound ||
                        category == TelegramFailureCategory.PermissionDenied -> FailureCode.SOURCE_MISSING
                    category is TelegramFailureCategory.FloodWait -> FailureCode.RATE_LIMITED
                    else -> FailureCode.NETWORK
                },
                now = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun verifyDownloaded(execution: ExportExecutionContext, tempRoot: File) {
        val coroutine = currentCoroutineContext()
        val cancellationProbe = { coroutine.ensureActive() }
        forEachBoundedPage(execution) { page ->
        for (item in page.map { it.item }.filter { it.status == DownloadItemState.DOWNLOADED }) {
            val file = File(tempRoot, requireNotNull(item.tempRelativeName))
            val expected = requireNotNull(item.actualBytes)
            val structure = when (item.mediaKind.lowercase()) {
                "photo", "image" -> AndroidMediaVerifier().verify(
                    file,
                    MediaStructureKind.IMAGE,
                    expectedSize = expected,
                    cancellationProbe = cancellationProbe,
                )
                "video" -> AndroidMediaVerifier().verify(
                    file,
                    MediaStructureKind.VIDEO,
                    expectedSize = expected,
                    cancellationProbe = cancellationProbe,
                )
                else -> MediaVerifier().verify(file::inputStream, expected, cancellationProbe)
            }
            val structuralValid = structure.structural?.isValid ?: true
            if (structure.lengthMatches != true || !structuralValid) {
                jobs.checkpointDownload(
                    item.jobId, item.chatId, item.messageId, DownloadItemState.DOWNLOADED, DownloadItemState.FAILED,
                    execution.owned.ownerRunToken, item.attemptGeneration,
                    failureCode = FailureCode.INTEGRITY_FAILED, now = System.currentTimeMillis(),
                )
                continue
            }
            jobs.checkpointDownload(
                item.jobId, item.chatId, item.messageId, DownloadItemState.DOWNLOADED, DownloadItemState.VERIFIED,
                execution.owned.ownerRunToken, item.attemptGeneration,
                DownloadCheckpointEvidence.Verified(MediaStructureCheckpoint(
                    structure.byteLength, structure.sha256, structure.structural?.width, structure.structural?.height,
                    structure.structural?.durationMillis, structure.structural?.tailSampleTimeMillis,
                    structure.structural?.decodedTailFrame,
                )), now = System.currentTimeMillis(),
            )
        }
        }
    }

    private suspend fun publishVerified(
        execution: ExportExecutionContext,
        tempRoot: File,
        root: SafeDocumentHandle,
        commit: OutputCommitCoordinator,
        journal: OutputArtifactJournal,
    ) {
        val gateway = AndroidDocumentsContractGateway(context.contentResolver)
        val outputRootLocator = OutputRootLocator(context.contentResolver, gateway, codec)
        val imageDir = archiveSafOperation { outputRootLocator.locateOrCreateChild(root, "images") }
        val videoDir = archiveSafOperation { outputRootLocator.locateOrCreateChild(root, "videos") }
        val fileDir = archiveSafOperation { outputRootLocator.locateOrCreateChild(root, "files") }
        forEachBoundedPage(execution) { page ->
        for (item in page.map { it.item }.filter { it.status == DownloadItemState.VERIFIED }) {
            val source = File(tempRoot, requireNotNull(item.tempRelativeName))
            val parent = when (item.mediaKind.lowercase()) {
                "photo", "image" -> imageDir
                "video" -> videoDir
                else -> fileDir
            }
            val request = OutputCommitRequest(
                item.jobId, "media:${item.chatId}:${item.messageId}", item.attemptGeneration,
                OutputArtifactKind.MEDIA, parent, item.mimeType ?: "application/octet-stream",
                item.targetRelativeName, "${item.chatId}:${item.messageId}", source.length(), source::inputStream,
                execution.owned.ownerRunToken, System::currentTimeMillis,
            )
            val previous = journal.latest(item.jobId, request.artifactKey)
            val result = when {
                previous?.attemptGeneration == item.attemptGeneration && previous.phase == OutputArtifactPhase.PUBLISHED ->
                    OutputCommitResult.Committed(request.artifactKey, item.attemptGeneration, true)
                previous?.attemptGeneration == item.attemptGeneration -> commit.recoverClosed(request)
                else -> commit.commit(request)
            }
            if (result is OutputCommitResult.Failed) throw result.asPipelineException(item.attemptCount)
            val artifact = requireNotNull(journal.latest(item.jobId, "media:${item.chatId}:${item.messageId}"))
            val uri = requireNotNull(journal.decryptDocumentUri(artifact))
            val encryptedUri = codec.encrypt(
                uri.toByteArray(), SensitiveFieldAad.forRecord(item.jobId, "download-target-uri", "${item.chatId}:${item.messageId}"),
            )
            jobs.checkpointDownload(
                item.jobId, item.chatId, item.messageId, DownloadItemState.VERIFIED, DownloadItemState.COPIED,
                execution.owned.ownerRunToken, item.attemptGeneration,
                DownloadCheckpointEvidence.Copied(encryptedUri), now = System.currentTimeMillis(),
            )
        }
        }
    }

    /** Quick-save output: verified private temp -> pending MediaStore -> reopen/hash -> publish. */
    private suspend fun publishVerifiedToMediaStore(
        execution: ExportExecutionContext,
        tempRoot: File,
    ) {
        val output = MediaStoreOutputStore(AndroidMediaStoreResolver(context.contentResolver))
        val journal = OutputArtifactJournal(
            database.outputArtifactDao(),
            codec,
            execution.owned.accountLocalId,
            database.artifactCleanupIntentDao(),
        )
        forEachBoundedPage(execution) { page ->
            for (item in page.map { it.item }.filter { it.status == DownloadItemState.VERIFIED }) {
                val source = File(tempRoot, requireNotNull(item.tempRelativeName))
                val sha256 = requireNotNull(item.sha256)
                val message = background.ownedMessage(
                    execution.owned,
                    item.chatId,
                    item.messageId,
                    System.currentTimeMillis(),
                ) ?: throw MediaReferenceUnavailableException()
                val mediaKind = item.mediaKind.lowercase()
                val request = MediaStorePublishRequest(
                    kind = when (mediaKind) {
                        "photo", "image" -> MediaDestinationKind.PHOTO
                        "video" -> MediaDestinationKind.VIDEO
                        else -> MediaDestinationKind.DOCUMENT
                    },
                    requestedDisplayName = item.targetRelativeName,
                    stableIdentity = "quick-save:${item.chatId}:${item.messageId}:$sha256",
                    mimeType = item.mimeType ?: "application/octet-stream",
                    expectedBytes = requireNotNull(item.actualBytes),
                    expectedSha256 = sha256,
                    dateTakenEpochMillis = message.sentAtEpochSeconds.takeIf {
                        it > 0 && mediaKind in setOf("photo", "image", "video")
                    }?.times(1_000L),
                )
                val artifactKey = "mediastore:${item.chatId}:${item.messageId}"
                val recovery = drainMediaStorePending(
                    execution,
                    item,
                    artifactKey,
                    journal,
                    output,
                )
                if (recovery is MediaStorePendingRecoveryResult.Failed) {
                    handleRecoverableMediaStoreFailure(execution, recovery.category)
                    checkpointMediaStoreFailure(execution, item, recovery.category)
                    continue
                }
                val sourceEvidence = SourceEvidence(
                    HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, requireNotNull(item.actualBytes), sha256),
                    requireNotNull(item.actualBytes),
                    true,
                )
                var precreate: com.wangzexiang.quncang.jobs.db.entity.ArtifactCleanupIntentEntity? = null
                val observer = object : MediaStorePublishObserver {
                    override suspend fun beforeInsert(pending: PendingMediaInsert) {
                        precreate = journal.recordPrecreateIntent(
                            item.jobId,
                            artifactKey,
                            item.attemptGeneration,
                            MEDIASTORE_PENDING_TOKEN,
                            encodeMediaStorePendingLocation(pending),
                            sourceEvidence,
                            execution.owned.ownerRunToken,
                            System.currentTimeMillis(),
                        )
                    }

                    override suspend fun afterInsert(handle: SafeMediaStoreHandle) {
                        journal.attachPrecreate(
                            requireNotNull(precreate),
                            handle.withTransientPlatformValue { it },
                            execution.owned.ownerRunToken,
                            System.currentTimeMillis(),
                        )
                    }

                    override suspend fun afterSettled(handle: SafeMediaStoreHandle, published: Boolean) {
                        precreate?.let {
                            journal.completeCleanup(
                                it.intentId,
                                execution.owned.ownerRunToken,
                                System.currentTimeMillis(),
                            )
                        }
                    }
                }
                when (val result = output.publish(request, observer, source::inputStream)) {
                    is MediaStorePublishResult.Published,
                    is MediaStorePublishResult.AlreadyPublished,
                    -> {
                        val handle = when (result) {
                            is MediaStorePublishResult.Published -> result.handle
                            is MediaStorePublishResult.AlreadyPublished -> result.handle
                            else -> error("unreachable")
                        }
                        val encryptedUri = codec.encrypt(
                            handle.withTransientPlatformValue { it }.toByteArray(Charsets.UTF_8),
                            SensitiveFieldAad.forRecord(
                                item.jobId,
                                "download-target-uri",
                                "${item.chatId}:${item.messageId}",
                            ),
                        )
                        jobs.checkpointDownload(
                            item.jobId,
                            item.chatId,
                            item.messageId,
                            DownloadItemState.VERIFIED,
                            DownloadItemState.COPIED,
                            execution.owned.ownerRunToken,
                            item.attemptGeneration,
                            DownloadCheckpointEvidence.Copied(encryptedUri),
                            now = System.currentTimeMillis(),
                        )
                    }
                    is MediaStorePublishResult.Failed -> {
                        handleRecoverableMediaStoreFailure(execution, result.category)
                        checkpointMediaStoreFailure(execution, item, result.category)
                    }
                }
            }
        }
    }

    private suspend fun drainMediaStorePending(
        execution: ExportExecutionContext,
        item: DownloadItemEntity,
        artifactKey: String,
        journal: OutputArtifactJournal,
        output: MediaStoreOutputStore,
    ): MediaStorePendingRecoveryResult {
        for (intent in journal.pendingCleanup(item.jobId)) {
            if (intent.artifactKey != artifactKey || intent.candidateToken != MEDIASTORE_PENDING_TOKEN) continue
            if (!journal.assertJobOwned(item.jobId, execution.owned.ownerRunToken, System.currentTimeMillis())) {
                throw CancellationException("MediaStore cleanup ownership changed")
            }
            val source = journal.cleanupSourceEvidence(intent)
                ?: return MediaStorePendingRecoveryResult.Failed(
                    MediaStorePublishFailureCode.REOPEN_FAILED,
                    MediaStorePublishFailureCategory.PERMANENT,
                )
            val location = decodeMediaStorePendingLocation(journal.decryptCleanupParentUri(intent))
                ?: return MediaStorePendingRecoveryResult.Failed(
                    MediaStorePublishFailureCode.LOOKUP_FAILED,
                    MediaStorePublishFailureCategory.PERMANENT,
                )
            val attached = intent.encryptedDocumentUri?.let {
                SafeMediaStoreHandle.transient(journal.decryptCleanupUri(intent))
            }
            when (val recovered = output.recoverPending(
                location.destination,
                location.displayName,
                source.hash.byteLength,
                source.hash.sha256,
                attached,
            )) {
                MediaStorePendingRecoveryResult.Ready -> journal.completeCleanup(
                    intent.intentId,
                    execution.owned.ownerRunToken,
                    System.currentTimeMillis(),
                )
                is MediaStorePendingRecoveryResult.Failed -> return recovered
            }
        }
        return MediaStorePendingRecoveryResult.Ready
    }

    private fun handleRecoverableMediaStoreFailure(
        execution: ExportExecutionContext,
        category: MediaStorePublishFailureCategory,
    ) {
        when (mediaStoreFailureDisposition(category, execution.owned.generation)) {
            MediaStoreFailureDisposition.PAUSE_STORAGE ->
                throw ErrnoException("MediaStore", OsConstants.ENOSPC)
            MediaStoreFailureDisposition.PAUSE_PERMISSION -> throw ArchiveOutputPermissionException()
            MediaStoreFailureDisposition.RETRY ->
                throw ArchiveOutputRetryException(execution.owned.generation.toInt().coerceAtLeast(0))
            MediaStoreFailureDisposition.FAIL -> Unit
        }
    }

    private suspend fun checkpointMediaStoreFailure(
        execution: ExportExecutionContext,
        item: DownloadItemEntity,
        category: MediaStorePublishFailureCategory,
    ) {
        jobs.checkpointDownload(
            item.jobId,
            item.chatId,
            item.messageId,
            DownloadItemState.VERIFIED,
            DownloadItemState.FAILED,
            execution.owned.ownerRunToken,
            item.attemptGeneration,
            failureCode = when (category) {
                MediaStorePublishFailureCategory.INTEGRITY -> FailureCode.INTEGRITY_FAILED
                MediaStorePublishFailureCategory.STORAGE_FULL -> FailureCode.STORAGE_FULL
                MediaStorePublishFailureCategory.PERMISSION -> FailureCode.STORAGE_PERMISSION
                else -> FailureCode.OUTPUT_FAILED
            },
            now = System.currentTimeMillis(),
        )
    }

    private data class MediaStorePendingLocation(
        val destination: MediaDestination,
        val displayName: String,
    )

    private fun encodeMediaStorePendingLocation(request: PendingMediaInsert): String = buildString {
        append(MEDIASTORE_LOCATION_VERSION).append('|')
        append(request.destination.collection.name).append('|')
        append(android.net.Uri.encode(request.destination.relativePath)).append('|')
        append(android.net.Uri.encode(request.displayName))
    }

    private fun decodeMediaStorePendingLocation(value: String): MediaStorePendingLocation? = runCatching {
        val fields = value.split('|', limit = 4)
        require(fields.size == 4 && fields[0] == MEDIASTORE_LOCATION_VERSION)
        val destination = MediaDestination(
            MediaStoreCollection.valueOf(fields[1]),
            android.net.Uri.decode(fields[2]),
        )
        val name = android.net.Uri.decode(fields[3]).also { require(it.isNotBlank()) }
        MediaStorePendingLocation(destination, name)
    }.getOrNull()

    private suspend fun forEachBoundedPage(
        execution: ExportExecutionContext,
        block: suspend (List<com.wangzexiang.quncang.jobs.db.dao.RunnableDownloadRow>) -> Unit,
    ) {
        var cursor = DownloadPageCursor()
        while (true) {
            val page = background.runnableDownloads(
                execution.owned, cursor, System.currentTimeMillis(), PAGE_SIZE,
            )
            if (page.isEmpty()) return
            block(page)
            val last = page.last()
            cursor = DownloadPageCursor(last.messageOrdinal, last.item.messageId)
            if (page.size < PAGE_SIZE) return
        }
    }

    private suspend fun resolveCurrentFileId(
        execution: ExportExecutionContext,
        item: DownloadItemEntity,
        attemptGeneration: Long,
    ): Int {
        val now = System.currentTimeMillis()
        val messageRow = background.ownedMessage(execution.owned, item.chatId, item.messageId, now)
            ?: throw MediaReferenceUnavailableException()
        val encrypted = messageRow.encryptedMediaReference ?: throw MediaReferenceUnavailableException()
        val recordKey = "${item.chatId}:${item.messageId}"
        val durable = codec.decrypt(
            encrypted, SensitiveFieldAad.forRecord(item.jobId, "media-reference", recordKey),
        )
        // Parse the complete v1 envelope but deliberately ignore its old process-local file ID.
        DataInputStream(ByteArrayInputStream(durable)).use { input ->
            input.readInt().also { if (it <= 0) throw MediaReferenceUnavailableException() }
            input.readLong().also { if (it < 0) throw MediaReferenceUnavailableException() }
            input.readLong().also { if (it < 0) throw MediaReferenceUnavailableException() }
            input.readUTF()
            if (input.available() != 0) throw MediaReferenceUnavailableException()
        }
        val exact = messageService().getMessage(item.chatId, item.messageId)
            ?: throw MediaReferenceUnavailableException()
        val current = exact.content.currentMediaFile() ?: throw MediaReferenceUnavailableException()
        if (!background.refreshTdlibFileId(
                execution.owned, item.chatId, item.messageId, attemptGeneration,
                current.fileId, System.currentTimeMillis(),
            )
        ) throw CancellationException("Download ownership changed")
        return current.fileId
    }

    private inline fun <T> archiveSafOperation(block: () -> T): T = try {
        block()
    } catch (error: DocumentOperationException) {
        throw when (error.code) {
            DocumentFailureCode.PERMISSION_DENIED -> ArchiveOutputPermissionException()
            DocumentFailureCode.PROVIDER_UNAVAILABLE -> ArchiveOutputRetryException()
            else -> error
        }
    }

    private suspend fun copyAtomically(source: File, target: File) {
        val coroutine = currentCoroutineContext()
        val partial = File(target.parentFile, ".${target.name}.copying")
        partial.delete()
        try {
            source.inputStream().use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutine.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            require(partial.length() == source.length())
            if (target.exists()) require(target.delete())
            require(partial.renameTo(target))
        } finally {
            partial.delete()
        }
    }

    private fun Throwable.telegramCategory(): TelegramFailureCategory {
        var current: Throwable? = this
        repeat(8) {
            val request = current as? TelegramRequestException
            if (request != null) return request.safeCategory()
            current = current?.cause
        }
        return TelegramFailureCategory.Transient
    }

    private fun ArchiveMessageContent.currentMediaFile(): TelegramFileSnapshot? = when (this) {
        is ArchiveMessageContent.Photo -> original
        is ArchiveMessageContent.Video -> original
        is ArchiveMessageContent.Document -> original
        else -> null
    }

    private fun Throwable.hasErrno(errno: Int): Boolean {
        var current: Throwable? = this
        repeat(12) {
            if ((current as? ErrnoException)?.errno == errno) return true
            current = current?.cause
        }
        return false
    }

    private fun Throwable.outputFailureCode(): FailureCode {
        var current: Throwable? = this
        repeat(12) {
            if (current is SecurityException) return FailureCode.STORAGE_PERMISSION
            current = current?.cause
        }
        return when (this) {
            is java.io.FileNotFoundException -> FailureCode.SOURCE_MISSING
            is java.io.IOException -> FailureCode.OUTPUT_FAILED
            else -> FailureCode.INTERNAL
        }
    }

    private fun OutputCommitResult.Failed.asPipelineException(attempt: Int): Throwable = when {
        storageCode == PublishFailureCode.PERMISSION_DENIED -> ArchiveOutputPermissionException()
        storageCode == PublishFailureCode.PROVIDER_UNAVAILABLE ||
            failure == OutputCommitFailure.CLEANUP_PENDING -> ArchiveOutputRetryException(attempt.coerceAtLeast(0))
        failure == OutputCommitFailure.SOURCE_INVALID ->
            java.io.FileNotFoundException("Verified source is no longer available")
        failure == OutputCommitFailure.STALE_OWNER -> CancellationException("Output owner changed")
        else -> java.io.IOException("SAF output commit failed")
    }

    private class MediaReferenceUnavailableException : IllegalStateException("Durable media identity unavailable")
    private class AuthenticationRequiredException : IllegalStateException("Telegram authentication is not ready")

    private companion object {
        const val PAGE_SIZE = 32
        const val MEDIASTORE_PENDING_TOKEN = "MEDIASTORE_PENDING_V1"
        const val MEDIASTORE_LOCATION_VERSION = "mediastore-pending-v1"
    }
}

/** Kept pure so the entry guard can be regression-tested without constructing Android I/O. */
internal fun rejectUnknownPurposeBeforeIo(purpose: JobPurpose): ExportPipelineResult.Failed? =
    if (purpose == JobPurpose.UNKNOWN) {
        ExportPipelineResult.Failed(FailureCode.INTERNAL)
    } else {
        null
    }

internal enum class MediaStoreFailureDisposition { PAUSE_STORAGE, PAUSE_PERMISSION, RETRY, FAIL }

internal fun mediaStoreFailureDisposition(
    category: MediaStorePublishFailureCategory,
    executionGeneration: Long,
): MediaStoreFailureDisposition = when (category) {
    MediaStorePublishFailureCategory.STORAGE_FULL -> MediaStoreFailureDisposition.PAUSE_STORAGE
    MediaStorePublishFailureCategory.PERMISSION -> MediaStoreFailureDisposition.PAUSE_PERMISSION
    MediaStorePublishFailureCategory.TRANSIENT_PROVIDER -> if (executionGeneration <= 3L) {
        MediaStoreFailureDisposition.RETRY
    } else {
        MediaStoreFailureDisposition.FAIL
    }
    MediaStorePublishFailureCategory.INTEGRITY,
    MediaStorePublishFailureCategory.PERMANENT,
    -> MediaStoreFailureDisposition.FAIL
}
