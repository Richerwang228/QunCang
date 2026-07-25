package com.wangzexiang.quncang.background

import android.content.Context
import com.wangzexiang.quncang.export.AcquisitionEngine
import com.wangzexiang.quncang.export.ArchiveSetManifest
import com.wangzexiang.quncang.export.ArchiveSetManifestCodec
import com.wangzexiang.quncang.export.ArchiveSetVolume
import com.wangzexiang.quncang.export.ArchiveResultStatus
import com.wangzexiang.quncang.export.ArtifactReceipt
import com.wangzexiang.quncang.export.DateTimeFormat
import com.wangzexiang.quncang.export.DateTimeFormatKind
import com.wangzexiang.quncang.export.DateTimePartPrecision
import com.wangzexiang.quncang.export.ExportFormattedText
import com.wangzexiang.quncang.export.ExportMedia
import com.wangzexiang.quncang.export.ExportMessage
import com.wangzexiang.quncang.export.ExportTextEntity
import com.wangzexiang.quncang.export.ExportTextEntityType
import com.wangzexiang.quncang.export.HtmlPageSinkFactory
import com.wangzexiang.quncang.export.HtmlWriter
import com.wangzexiang.quncang.export.JsonWriter
import com.wangzexiang.quncang.export.MANIFEST_ENTRY_NAME
import com.wangzexiang.quncang.export.ManifestItemStatus
import com.wangzexiang.quncang.export.ManifestRecord
import com.wangzexiang.quncang.export.ManifestWriter
import com.wangzexiang.quncang.export.StreamingManifestReader
import com.wangzexiang.quncang.export.StreamingManifestSource
import com.wangzexiang.quncang.export.StreamingManifestSummary
import com.wangzexiang.quncang.export.ReplyAvailability
import com.wangzexiang.quncang.export.ReplyReference
import com.wangzexiang.quncang.export.TextEntityParameters
import com.wangzexiang.quncang.export.VerifiedArtifact
import com.wangzexiang.quncang.export.VolumeArtifact
import com.wangzexiang.quncang.export.VolumePlanner
import com.wangzexiang.quncang.export.ZipResourceLimits
import com.wangzexiang.quncang.export.ZipVolumeBudget
import com.wangzexiang.quncang.export.Zip64Writer
import com.wangzexiang.quncang.export.ZipCentralDirectoryVerifier
import com.wangzexiang.quncang.export.ZipEntryName
import com.wangzexiang.quncang.integrity.HashVerifier
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.ArchiveVolumeStore
import com.wangzexiang.quncang.jobs.ConcurrentJobMutationException
import com.wangzexiang.quncang.jobs.ExportMessagePageCursor
import com.wangzexiang.quncang.jobs.OutputArtifactJournal
import com.wangzexiang.quncang.jobs.OutputCommitFailure
import com.wangzexiang.quncang.jobs.OutputCommitRequest
import com.wangzexiang.quncang.jobs.OutputCommitResult
import com.wangzexiang.quncang.jobs.ScannedMessageContentPayload
import com.wangzexiang.quncang.jobs.ScannedMessageContentPayloadCodec
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.AndroidDocumentsContractGateway
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.DocumentFailureCode
import com.wangzexiang.quncang.storage.DocumentOperationException
import com.wangzexiang.quncang.storage.PublishFailureCode
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Base64
import java.util.PriorityQueue
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Production Room/SAF adapter for the acquisition-neutral core-export writers.
 *
 * No Telegram text or media bytes are accumulated in memory. Room is read in owned pages, writer
 * output is staged in the job's app-private directory, and every public artifact crosses the same
 * journaled SAF commit boundary as media files. The output provider's actual display name is part
 * of the archive contract; a provider that silently changes it is rejected instead of producing
 * broken HTML links.
 */
class AndroidArchiveGenerator(
    context: Context,
    private val database: JobDatabase,
    private val background: BackgroundJobStore,
    private val codec: SensitiveValueCodec = AndroidKeystoreSensitiveValueCodec(),
    private val gateway: DocumentsContractGateway = AndroidDocumentsContractGateway(context.contentResolver),
    private val tempBase: File = File(context.filesDir, "archive-temp"),
) : ArchiveGenerator {
    private val journalByAccount = mutableMapOf<String, OutputArtifactJournal>()

    override suspend fun writeBrowsableArtifacts(context: ArchiveGenerationContext) = withContext(Dispatchers.IO) {
        val materialized = materialize(context)
        materialized.browsable.forEach { plan -> commitLocal(context, plan) }
        commitLocal(context, materialized.manifest)
        Unit
    }

    override suspend fun verifyBrowsableArtifacts(context: ArchiveGenerationContext): JobState =
        withContext(Dispatchers.IO) {
            val materialized = materialize(context)
            materialized.browsable.forEach { plan -> verifyPublished(context, plan) }
            val manifestArtifact = verifyPublished(context, materialized.manifest)
            val externalManifest = verifyManifestArtifacts(context, materialized, manifestArtifact)
            require(externalManifest == materialized.manifestSummary) { "Published manifest changed" }
            externalManifest.resultStatus.toJobState()
        }

    override suspend fun createZip64(context: ArchiveGenerationContext) = withContext(Dispatchers.IO) {
        val job = requireNotNull(background.get(context.execution.owned.accountLocalId, context.execution.owned.jobId))
        if (job.zipPackagingPolicy == ZipPackagingPolicy.INDEPENDENT_VOLUMES) {
            createIndependentVolumes(context, job.zipVolumeLimitBytes ?: error("Missing ZIP volume limit"))
            return@withContext
        }
        val materialized = materialize(context)
        val externalManifestArtifact = verifyPublished(context, materialized.manifest)
        val manifest = readManifest(externalManifestArtifact, materialized)
        require(manifest == materialized.manifestSummary)
        val embeddedManifest = RenamedVerifiedArtifact(externalManifestArtifact, MANIFEST_ENTRY_NAME)
        val zipFile = privateFile(context.execution.owned.jobId, ZIP_TEMP_NAME)
        zipFile.parentFile?.mkdirs()
        val partial = File(zipFile.parentFile, ".${zipFile.name}.writing")
        partial.delete()
        try {
            withManifestArtifacts(context, materialized) { artifacts ->
                partial.outputStream().buffered(ZIP_BUFFER_BYTES).use { output ->
                    Zip64Writer().write(
                        artifacts + sequenceOf(embeddedManifest),
                        output,
                        ZIP_LOGICAL_NAME,
                        retainEntryReceipts = false,
                        canonicalInput = true,
                    )
                }
            }
            if (zipFile.exists()) require(zipFile.delete()) { "Unable to replace private ZIP checkpoint" }
            check(partial.renameTo(zipFile)) { "Unable to checkpoint ZIP" }
        } finally {
            partial.delete()
        }
        commitLocal(
            context,
            LocalArtifactPlan(
                key = ZIP_ARTIFACT_KEY,
                kind = OutputArtifactKind.ZIP,
                requestedName = ZIP_LOGICAL_NAME,
                expectedPublishedName = expectedPublishedName(context, ZIP_ARTIFACT_KEY, ZIP_LOGICAL_NAME),
                mimeType = ZIP_MIME,
                file = zipFile,
            ),
        )
        Unit
    }

    override suspend fun verifyZipAndManifest(context: ArchiveGenerationContext): JobState =
        withContext(Dispatchers.IO) {
            val job = requireNotNull(background.get(context.execution.owned.accountLocalId, context.execution.owned.jobId))
            if (job.zipPackagingPolicy == ZipPackagingPolicy.INDEPENDENT_VOLUMES) {
                return@withContext verifyIndependentVolumes(context)
            }
            val materialized = materialize(context)
            val zipPlan = LocalArtifactPlan(
                ZIP_ARTIFACT_KEY,
                OutputArtifactKind.ZIP,
                ZIP_LOGICAL_NAME,
                expectedPublishedName(context, ZIP_ARTIFACT_KEY, ZIP_LOGICAL_NAME),
                ZIP_MIME,
                privateFile(context.execution.owned.jobId, ZIP_TEMP_NAME),
            )
            val published = verifyPublished(context, zipPlan)
            // verifyPublished() has just re-read the SAF target, compared its whole-file digest
            // with this private source, and rejected any mismatch. Verify the seekable private
            // twin so providers backed by non-seekable pipes remain supported.
            val verified = verifyWholeZip(published, zipPlan.file)
            require(verified.manifest == materialized.manifestSummary) { "ZIP manifest changed" }
            require(verified.archive.byteLength == published.byteLength && verified.archive.sha256 == published.sha256)
            verified.manifest.resultStatus.toJobState()
        }

    private suspend fun createIndependentVolumes(context: ArchiveGenerationContext, maximumBytes: Long) {
        val materialized = materialize(context)
        val rows = mediaRows(materialized.mediaIndex).toList()
        val ordered = rows.groupBy { it.albumId?.let { id -> "a:$id" } ?: "m:${it.messageId}" }
            .values.sortedBy { group -> group.minOf(MediaIndexRow::messageId) }.flatten()
        val budget = ZipVolumeBudget(maximumBytes)
        val plans = VolumePlanner.forIndependentZipVolumes(budget).plan(ordered.map {
            VolumeArtifact(it.media.artifactEntryName, it.media.actualBytes, it.albumId?.toString())
        })
        val byEntry = rows.associateBy { it.media.artifactEntryName }
        val planHash = volumePlanSha256(plans.map { volume -> volume.artifacts })
        val now = System.currentTimeMillis()
        require(database.exportJobDao().recordArchiveVolumePlan(
            context.execution.owned.accountLocalId,
            context.execution.owned.jobId,
            context.execution.owned.ownerRunToken,
            plans.size,
            now,
        ) == 1) { "Unable to persist immutable ZIP volume plan" }
        val persisted = plans.map { volume ->
            ArchiveVolumeEntity(
                jobId = context.execution.owned.jobId,
                volumeIndex = volume.index,
                expectedVolumeCount = plans.size,
                archiveArtifactKey = volumeArtifactKey(volume.index),
                planSha256 = planHash,
                payloadBytes = volume.payloadBytes,
                estimatedArchiveBytes = volume.estimatedArchiveBytes,
                entryCount = volume.artifacts.size,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            )
        }
        val volumeStore = ArchiveVolumeStore(database)
        if (persisted.isNotEmpty()) volumeStore.ensurePlan(
            context.execution.owned.accountLocalId, context.execution.owned.jobId, persisted,
        )
        val run = MappingRun(context, archiveChatTitle(context))
        val setRows = mutableListOf<ArchiveSetVolume>()
        plans.forEach { volume ->
            val volumeRows = volume.artifacts.map { requireNotNull(byEntry[it.key]) }
            val manifestFile = privateFile(
                context.execution.owned.jobId, "$GENERATED_DIR/volume-${volume.index}-manifest.json",
            )
            val records = volumeRows.map { row ->
                val message = requireNotNull(background.ownedMessage(
                    context.execution.owned, row.chatId, row.messageId, System.currentTimeMillis(),
                ))
                manifestRecord(run, message)
            }
            val manifest = ManifestWriter().create(volumeRows.map(MediaIndexRow::receipt), records)
            val manifestReceipt = manifestFile.outputStream().buffered(OUTPUT_BUFFER_BYTES).use {
                ManifestWriter().write(manifest, it)
            }
            val name = volumeFileName(volume.index, plans.size)
            val key = volumeArtifactKey(volume.index)
            val zipFile = privateFile(context.execution.owned.jobId, "$GENERATED_DIR/$name")
            val partial = File(zipFile.parentFile, ".${zipFile.name}.writing")
            partial.delete()
            when (volumeStore.forJob(
                context.execution.owned.accountLocalId, context.execution.owned.jobId,
            ).single { it.volumeIndex == volume.index }.state) {
                ArchiveVolumeState.PLANNED -> require(volumeStore.markWriting(
                    context.execution.owned.accountLocalId, context.execution.owned.jobId, volume.index,
                    context.execution.owned.ownerRunToken, System.currentTimeMillis(),
                ))
                ArchiveVolumeState.FAILED -> require(volumeStore.restartFailed(
                    context.execution.owned.accountLocalId, context.execution.owned.jobId, volume.index,
                    context.execution.owned.ownerRunToken, System.currentTimeMillis(),
                ))
                ArchiveVolumeState.WRITING, ArchiveVolumeState.PUBLISHED, ArchiveVolumeState.VERIFIED -> Unit
                ArchiveVolumeState.UNKNOWN -> error("Unknown ZIP volume state")
            }
            try {
                val media = volumeRows.sortedWith(compareBy { ZipEntryName.collisionKey(it.media.artifactEntryName) })
                    .map { openIndexedMedia(context, it) }
                partial.outputStream().buffered(ZIP_BUFFER_BYTES).use { output ->
                    Zip64Writer(
                        limits = ZipResourceLimits(
                            maximumArchiveBytes = maximumBytes,
                            maximumEntryBytes = maximumBytes,
                            maximumTotalUncompressedBytes = maximumBytes,
                            maximumManifestBytes = minOf(maximumBytes, MAX_MANIFEST_BYTES),
                            maximumEntries = budget.maximumEntries + 1,
                        ),
                    ).write(
                        media.asSequence() + RenamedFileArtifact(manifestFile, manifestReceipt),
                        output, name, retainEntryReceipts = false, canonicalInput = true,
                    )
                }
                if (zipFile.exists()) require(zipFile.delete())
                check(partial.renameTo(zipFile))
            } finally {
                partial.delete()
            }
            val outputPlan = LocalArtifactPlan(
                key, OutputArtifactKind.ZIP, name, expectedPublishedName(context, key, name), ZIP_MIME, zipFile,
            )
            commitLocal(context, outputPlan)
            val afterPublish = volumeStore.forJob(
                context.execution.owned.accountLocalId, context.execution.owned.jobId,
            ).single { it.volumeIndex == volume.index }
            if (afterPublish.state == ArchiveVolumeState.WRITING) require(volumeStore.markPublished(
                context.execution.owned.accountLocalId, context.execution.owned.jobId, volume.index,
                context.execution.owned.ownerRunToken, System.currentTimeMillis(),
            ))
            val published = verifyPublished(context, outputPlan)
            val verified = verifyWholeZip(published, zipFile, name, retainEntries = true)
            val embedded = verified.entries.single { it.entryName == MANIFEST_ENTRY_NAME }
            val artifact = requireNotNull(journal(context.execution.owned.accountLocalId).latest(context.execution.owned.jobId, key))
            val currentVolume = volumeStore.forJob(
                context.execution.owned.accountLocalId, context.execution.owned.jobId,
            ).single { it.volumeIndex == volume.index }
            if (currentVolume.state == ArchiveVolumeState.VERIFIED) {
                require(currentVolume.verifiedArchiveBytes == published.byteLength &&
                    currentVolume.verifiedArchiveSha256 == published.sha256)
            } else require(volumeStore.recordVerified(
                context.execution.owned.accountLocalId, context.execution.owned.jobId, volume.index,
                requireNotNull(artifact.encryptedDocumentUri), published.byteLength, published.sha256,
                context.execution.owned.ownerRunToken, System.currentTimeMillis(),
            ))
            setRows += ArchiveSetVolume(
                volume.index, plans.size, outputPlan.expectedPublishedName,
                published.byteLength, published.sha256, embedded.sha256,
            )
        }
        val setFile = privateFile(context.execution.owned.jobId, "$GENERATED_DIR/$ARCHIVE_SET_LOGICAL_NAME")
        setFile.outputStream().buffered(OUTPUT_BUFFER_BYTES).use {
            ArchiveSetManifestCodec.write(ArchiveSetManifest(planHash, setRows), it)
        }
        commitLocal(context, LocalArtifactPlan(
            ARCHIVE_SET_ARTIFACT_KEY, OutputArtifactKind.MANIFEST, ARCHIVE_SET_LOGICAL_NAME,
            expectedPublishedName(context, ARCHIVE_SET_ARTIFACT_KEY, ARCHIVE_SET_LOGICAL_NAME),
            JSON_MIME, setFile,
        ))
    }

    private suspend fun verifyIndependentVolumes(context: ArchiveGenerationContext): JobState {
        val materialized = materialize(context)
        materialized.browsable.forEach { verifyPublished(context, it) }
        val globalManifestArtifact = verifyPublished(context, materialized.manifest)
        val globalManifest = verifyManifestArtifacts(context, materialized, globalManifestArtifact)
        require(globalManifest == materialized.manifestSummary)
        val setPlan = LocalArtifactPlan(
            ARCHIVE_SET_ARTIFACT_KEY, OutputArtifactKind.MANIFEST, ARCHIVE_SET_LOGICAL_NAME,
            expectedPublishedName(context, ARCHIVE_SET_ARTIFACT_KEY, ARCHIVE_SET_LOGICAL_NAME), JSON_MIME,
            privateFile(context.execution.owned.jobId, "$GENERATED_DIR/$ARCHIVE_SET_LOGICAL_NAME"),
        )
        val publishedSet = verifyPublished(context, setPlan)
        val set = safInput(publishedSet::openStream).use { ArchiveSetManifestCodec.read(it, publishedSet.byteLength) }
        val stored = ArchiveVolumeStore(database).forJob(context.execution.owned.accountLocalId, context.execution.owned.jobId)
        require(stored.size == set.volumes.size && stored.all { it.planSha256 == set.planSha256 })
        set.volumes.forEach { row ->
            val key = volumeArtifactKey(row.index)
            val file = privateFile(context.execution.owned.jobId, "$GENERATED_DIR/${volumeFileName(row.index, row.total)}")
            val plan = LocalArtifactPlan(key, OutputArtifactKind.ZIP, volumeFileName(row.index, row.total), row.fileName, ZIP_MIME, file)
            val published = verifyPublished(context, plan)
            require(published.byteLength == row.byteLength && published.sha256 == row.sha256)
            val verified = verifyWholeZip(published, file, plan.requestedName, retainEntries = true)
            require(verified.entries.single { it.entryName == MANIFEST_ENTRY_NAME }.sha256 == row.embeddedManifestSha256)
            require(stored.single { it.volumeIndex == row.index }.state == ArchiveVolumeState.VERIFIED)
        }
        return globalManifest.resultStatus.toJobState()
    }

    private suspend fun materialize(context: ArchiveGenerationContext): MaterializedArchive {
        val owned = context.execution.owned
        val job = background.get(owned.accountLocalId, owned.jobId)
            ?: throw ConcurrentJobMutationException()
        require(job.executionGeneration == owned.generation && job.ownerRunToken == owned.ownerRunToken)
        val chatTitle = job.encryptedChatTitle?.let {
            codec.decrypt(it, SensitiveFieldAad.forRecord(job.jobId, "chat-title", job.jobId))
                .toString(Charsets.UTF_8)
        } ?: "聊天"
        val run = MappingRun(context, chatTitle)
        val cancellationContext = currentCoroutineContext()
        val directory = privateFile(owned.jobId, GENERATED_DIR).apply { mkdirs() }
        require(directory.isDirectory)

        val htmlWriter = HtmlWriter(entryNameTransform = { logical ->
            val key = htmlArtifactKey(logical)
            expectedPublishedName(context, key, logical)
        })
        val htmlReceipts = withMessageSequence(run) { messages ->
            htmlWriter.write(messages, scratchDirectory = directory,
                checkpoint = { cancellationContext.ensureActive() }, sinks = HtmlPageSinkFactory { entryName ->
                safePrivateChild(directory, entryName).outputStream().buffered(OUTPUT_BUFFER_BYTES)
            })
        }
        val htmlPlans = htmlReceipts.mapIndexed { index, receipt ->
            val logical = if (index == htmlReceipts.lastIndex) "index.html" else {
                "messages-%04d.html".format(index + 1)
            }
            val key = htmlArtifactKey(logical)
            require(expectedPublishedName(context, key, logical) == receipt.entryName) {
                "HTML writer emitted a non-deterministic entry name"
            }
            LocalArtifactPlan(
                key,
                OutputArtifactKind.MESSAGES_HTML,
                logical,
                receipt.entryName,
                HTML_MIME,
                safePrivateChild(directory, receipt.entryName),
            )
        }

        val jsonLogical = JSON_LOGICAL_NAME
        val jsonKey = JSON_ARTIFACT_KEY
        val jsonPublished = expectedPublishedName(context, jsonKey, jsonLogical)
        val jsonFile = safePrivateChild(directory, jsonPublished)
        val jsonReceipt = withMessageSequence(run) { messages ->
            jsonFile.outputStream().buffered(OUTPUT_BUFFER_BYTES).use { output ->
                JsonWriter().write(
                    messages, output, jsonPublished, trustedUniqueIds = true,
                    checkpoint = { cancellationContext.ensureActive() },
                )
            }
        }
        val jsonPlan = LocalArtifactPlan(
            jsonKey, OutputArtifactKind.MESSAGES_JSON, jsonLogical, jsonReceipt.entryName, JSON_MIME, jsonFile,
        )

        val media = buildMediaIndex(run, directory)
        val smallReceipts = (htmlReceipts + jsonReceipt).sortedWith(ARTIFACT_RECEIPT_COMPARATOR)
        val resultStatus = if (media.containsIncomplete) ArchiveResultStatus.PARTIAL else ArchiveResultStatus.COMPLETE
        val manifestFile = safePrivateChild(directory, MANIFEST_TEMP_NAME)
        withManifestRecordSequence(run) { records ->
            manifestFile.outputStream().buffered(OUTPUT_BUFFER_BYTES).use { output ->
                ManifestWriter().writeStreaming(
                    StreamingManifestSource(
                        artifactCount = Math.addExact(media.mediaCount, smallReceipts.size.toLong()),
                        recordCount = media.messageCount,
                        resultStatus = resultStatus,
                        artifacts = { mergeReceipts(smallReceipts.asSequence(), mediaRows(media.file).map(MediaIndexRow::receipt)) },
                        records = { records },
                    ),
                    output,
                    checkpoint = { cancellationContext.ensureActive() },
                )
            }
        }
        val manifestSummary = manifestFile.inputStream().buffered(INPUT_BUFFER_BYTES).use { input ->
            StreamingManifestReader(MAX_MANIFEST_BYTES).read(
                input,
                manifestFile.length(),
                privateFile(owned.jobId, MANIFEST_SCRATCH_DIR).apply { mkdirs() },
            )
        }
        val manifestPlan = LocalArtifactPlan(
            MANIFEST_ARTIFACT_KEY,
            OutputArtifactKind.MANIFEST,
            MANIFEST_LOGICAL_NAME,
            expectedPublishedName(context, MANIFEST_ARTIFACT_KEY, MANIFEST_LOGICAL_NAME),
            JSON_MIME,
            manifestFile,
        )
        require(manifestSummary.recordCount == media.messageCount)
        return MaterializedArchive(htmlPlans + jsonPlan, manifestPlan, manifestSummary, media.file)
    }

    private suspend fun <R> withMessageSequence(
        run: MappingRun,
        consume: (Sequence<ExportMessage>) -> R,
    ): R = withBoundedSequence(
        produce = { emit -> forEachMessage(run.context) { emit(mapMessage(run, it)) } },
        consume = consume,
    )

    private suspend fun mapMessage(run: MappingRun, row: MessageItemEntity): ExportMessage {
        val content = decodeContent(row)
        val sender = senderSnapshot(run, row)
        val media = publishedMedia(run.context, row)?.let { listOf(it.exportMedia) }.orEmpty()
        val reply = row.replyToMessageId?.let { replyId ->
            ReplyReference(
                replyId.toString(),
                if (background.containsOwnedMessageId(run.context.execution.owned, replyId, System.currentTimeMillis())) {
                    ReplyAvailability.EXPORTED
                } else ReplyAvailability.NOT_EXPORTED,
            )
        }
        return ExportMessage(
            messageId = row.messageId.toString(),
            chatId = tdlibChatWireId(row.chatId),
            chatTitle = run.chatTitle,
            senderId = tdlibSenderWireId(row.senderId, row.senderKind),
            senderDisplayName = sender,
            senderKind = row.senderKind.wireCode.lowercase(),
            sentAtEpochSeconds = row.sentAtEpochSeconds,
            text = content.text,
            caption = content.caption,
            albumId = row.albumId?.let(::tdlibAlbumWireId),
            reply = reply,
            media = media,
        )
    }

    private suspend fun senderSnapshot(run: MappingRun, row: MessageItemEntity): String {
        val key = row.senderId to row.senderKind
        run.senderNames[key]?.let { return it }
        val selection = background.ownedSenderSelection(
            run.context.execution.owned, row.senderId, row.senderKind, System.currentTimeMillis(),
        )
        val name = selection?.encryptedDisplayName?.let {
            codec.decrypt(
                it,
                SensitiveFieldAad.forRecord(row.jobId, "sender-display-name", row.jobId),
            ).toString(Charsets.UTF_8)
        }?.takeIf(String::isNotBlank) ?: when (row.senderKind) {
            SenderKind.ANONYMOUS -> "匿名身份"
            SenderKind.DELETED -> "已删除账号"
            else -> "未知发送者"
        }
        if (run.senderNames.size >= MAX_SENDER_CACHE) run.senderNames.clear()
        run.senderNames[key] = name
        return name
    }

    private fun decodeContent(row: MessageItemEntity): DecodedContent {
        val encrypted = requireNotNull(row.encryptedContentPayload) { "Message content is unavailable" }
        val bytes = codec.decrypt(
            encrypted,
            SensitiveFieldAad.forRecord(row.jobId, "message-content", "${row.chatId}:${row.messageId}"),
        )
        return ArchiveContentPayloadDecoder.decode(bytes, row.messageType)
    }

    private suspend fun publishedMedia(context: ArchiveGenerationContext, row: MessageItemEntity): PublishedMedia? {
        if (row.messageType !in MEDIA_MESSAGE_TYPES) return null
        val download = background.ownedDownload(
            context.execution.owned, row.chatId, row.messageId, System.currentTimeMillis(),
        ) ?: return null
        if (download.status != DownloadItemState.COPIED) return null
        val artifactKey = mediaArtifactKey(row)
        val journal = journal(context.execution.owned.accountLocalId)
        val artifact = journal.latest(row.jobId, artifactKey) ?: return null
        if (artifact.phase != OutputArtifactPhase.PUBLISHED ||
            artifact.attemptGeneration != download.attemptGeneration || artifact.targetBytes == null || artifact.targetSha256 == null
        ) return null
        val handle = SafeDocumentHandle.transient(requireNotNull(journal.decryptDocumentUri(artifact)))
        val actualName = requireNotNull(journal.decryptActualDisplayName(artifact))
        val metadata = safOperation { gateway.metadata(handle) }
        require(metadata.actualDisplayName == actualName &&
            (metadata.byteLength == null || metadata.byteLength == artifact.targetBytes)) {
            "Published media metadata changed"
        }
        val directory = mediaDirectory(row.messageType)
        val entryName = ZipEntryName.validate("$directory/$actualName")
        val content = decodeContent(row)
        return PublishedMedia(
            ExportMedia(
                artifactEntryName = entryName,
                kind = download.mediaKind,
                mimeType = download.mimeType?.takeIf(String::isNotBlank) ?: DEFAULT_BINARY_MIME,
                originalFileName = content.originalFileName,
                declaredBytes = download.expectedBytes,
                actualBytes = requireNotNull(artifact.targetBytes),
                sha256 = requireNotNull(artifact.targetSha256),
            ),
            handle,
        )
    }

    private suspend fun buildMediaIndex(run: MappingRun, directory: File): MediaIndexBuild {
        val unsorted = safePrivateChild(directory, MEDIA_INDEX_UNSORTED)
        val sorted = safePrivateChild(directory, MEDIA_INDEX_SORTED)
        var messages = 0L
        var mediaCount = 0L
        var containsIncomplete = false
        unsorted.bufferedWriter().use { output ->
            forEachMessage(run.context) { row ->
                val media = publishedMedia(run.context, row)
                val download = downloadFor(run.context, row)
                val status = manifestStatus(row, download, media).first
                messages = Math.addExact(messages, 1)
                containsIncomplete = containsIncomplete || status != ManifestItemStatus.EXPORTED
                media?.let {
                    output.write(MediaIndexRow(row.chatId, row.messageId, row.albumId, it.exportMedia).encode())
                    output.newLine()
                    mediaCount = Math.addExact(mediaCount, 1)
                }
            }
        }
        require(messages > 0) { "A scan with zero matching messages cannot be exported" }
        BoundedLineSorter(MEDIA_SORT_CHUNK_ROWS).sort(unsorted, sorted, directory)
        require(unsorted.delete() || !unsorted.exists())
        var previous: ArtifactReceipt? = null
        var counted = 0L
        mediaRows(sorted).forEach { row ->
            previous?.let { require(ARTIFACT_RECEIPT_COMPARATOR.compare(it, row.receipt) < 0) {
                "Two media files map to the same published name"
            } }
            previous = row.receipt
            counted = Math.addExact(counted, 1)
        }
        require(counted == mediaCount)
        return MediaIndexBuild(sorted, messages, mediaCount, containsIncomplete)
    }

    private suspend fun <R> withManifestRecordSequence(
        run: MappingRun,
        consume: (Sequence<ManifestRecord>) -> R,
    ): R = withBoundedSequence(
        produce = { emit -> forEachMessage(run.context) { emit(manifestRecord(run, it)) } },
        consume = consume,
    )

    private suspend fun manifestRecord(run: MappingRun, row: MessageItemEntity): ManifestRecord {
        val content = decodeContent(row)
        val media = publishedMedia(run.context, row)
        val download = downloadFor(run.context, row)
        val status = manifestStatus(row, download, media)
        val placeholder = if (row.messageType == ArchiveMessageType.OTHER) content.otherDescription else null
        return ManifestRecord(
            chatId = tdlibChatWireId(row.chatId), chatTitle = run.chatTitle,
            messageId = row.messageId.toString(), sentAtEpochSeconds = row.sentAtEpochSeconds,
            senderId = tdlibSenderWireId(row.senderId, row.senderKind),
            senderDisplayName = senderSnapshot(run, row), senderKind = row.senderKind.wireCode.lowercase(),
            text = content.text?.text ?: placeholder, caption = content.caption?.text,
            mediaType = download?.mediaKind ?: row.messageType.takeIf { it in MEDIA_MESSAGE_TYPES }?.wireCode?.lowercase(),
            originalFileName = content.originalFileName,
            mimeType = (download?.mimeType ?: content.mimeType)?.takeIf(String::isNotBlank)
                ?: DEFAULT_BINARY_MIME.takeIf { row.messageType in MEDIA_MESSAGE_TYPES },
            declaredBytes = download?.expectedBytes, actualBytes = media?.exportMedia?.actualBytes,
            sha256 = media?.exportMedia?.sha256, artifactEntryName = media?.exportMedia?.artifactEntryName,
            acquisitionEngine = AcquisitionEngine.TDLIB, status = status.first, failureReason = status.second,
        )
    }

    private suspend fun downloadFor(context: ArchiveGenerationContext, row: MessageItemEntity): DownloadItemEntity? =
        if (row.messageType in MEDIA_MESSAGE_TYPES) {
            background.ownedDownload(context.execution.owned, row.chatId, row.messageId, System.currentTimeMillis())
        } else null

    private fun manifestStatus(
        row: MessageItemEntity,
        download: DownloadItemEntity?,
        media: PublishedMedia?,
    ): Pair<ManifestItemStatus, String?> = when {
        row.messageType == ArchiveMessageType.OTHER -> ManifestItemStatus.PARTIAL to "unsupported_message_type"
        row.messageType !in MEDIA_MESSAGE_TYPES -> ManifestItemStatus.EXPORTED to null
        media != null -> ManifestItemStatus.EXPORTED to null
        download == null || download.status == DownloadItemState.MISSING -> ManifestItemStatus.MISSING to "media_missing"
        download.status == DownloadItemState.PARTIAL -> ManifestItemStatus.PARTIAL to "media_partial"
        download.status == DownloadItemState.FAILED -> ManifestItemStatus.FAILED to
            (download.failureCode?.wireCode?.lowercase() ?: "media_failed")
        else -> ManifestItemStatus.FAILED to "media_not_published"
    }

    private suspend fun forEachMessage(
        context: ArchiveGenerationContext,
        block: suspend (MessageItemEntity) -> Unit,
    ) {
        var cursor = ExportMessagePageCursor()
        while (true) {
            val page = background.ownedMessagesInExportOrder(
                context.execution.owned, cursor, System.currentTimeMillis(), DB_PAGE_SIZE,
            )
            if (page.isEmpty()) return
            page.forEach {
                currentCoroutineContext().ensureActive()
                block(it)
            }
            val last = page.last()
            val next = ExportMessagePageCursor(last.sentAtEpochSeconds, last.messageId)
            require(next.sentAtEpochSeconds > cursor.sentAtEpochSeconds ||
                (next.sentAtEpochSeconds == cursor.sentAtEpochSeconds && next.messageId > cursor.messageId)) {
                "Room export page did not advance"
            }
            cursor = next
            if (page.size < DB_PAGE_SIZE) return
        }
    }

    /** Bridges suspend Room paging into the synchronous export writers with fixed memory and prompt cancellation. */
    private suspend fun <T : Any, R> withBoundedSequence(
        produce: suspend (suspend (T) -> Unit) -> Unit,
        consume: (Sequence<T>) -> R,
    ): R = coroutineScope {
        val queue = ArrayBlockingQueue<ProducedValue<T>>(DB_PAGE_SIZE)
        val producer = launch(Dispatchers.IO) {
            try {
                produce { value ->
                    while (!queue.offer(ProducedValue.Value(value), QUEUE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                        currentCoroutineContext().ensureActive()
                    }
                }
                while (!queue.offer(ProducedValue.End, QUEUE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    currentCoroutineContext().ensureActive()
                }
            } catch (error: Throwable) {
                while (!queue.offer(ProducedValue.Failure(error), QUEUE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val parent = currentCoroutineContext()
                consume(sequence {
                    while (true) {
                        parent.ensureActive()
                        when (val item = queue.poll(QUEUE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                            null -> continue
                            is ProducedValue.Value -> yield(item.value)
                            is ProducedValue.Failure -> throw item.error
                            ProducedValue.End -> break
                        }
                    }
                })
            }
        } finally {
            producer.cancelAndJoin()
        }
    }

    private suspend fun commitLocal(context: ArchiveGenerationContext, plan: LocalArtifactPlan): PublishedSafArtifact {
        require(plan.file.isFile)
        val source = HashVerifier().source(plan.file::inputStream, plan.file.length())
        val request = OutputCommitRequest(
            jobId = context.execution.owned.jobId,
            artifactKey = plan.key,
            generation = context.execution.owned.generation,
            kind = plan.kind,
            parent = context.outputRoot,
            mimeType = plan.mimeType,
            requestedDisplayName = plan.requestedName,
            stableNameIdentity = plan.key,
            expectedBytes = source.hash.byteLength,
            openSource = plan.file::inputStream,
            ownerRunToken = context.execution.owned.ownerRunToken,
            now = System::currentTimeMillis,
        )
        val journal = journal(context.execution.owned.accountLocalId)
        val previous = journal.latest(request.jobId, request.artifactKey)
        if (previous?.attemptGeneration == request.generation && previous.phase == OutputArtifactPhase.PUBLISHED) {
            require(previous.sourceBytes == source.hash.byteLength && previous.sourceSha256 == source.hash.sha256) {
                "A published artifact no longer matches deterministic output"
            }
        } else {
            val result = if (previous?.attemptGeneration == request.generation) {
                context.outputCommit.recoverClosed(request)
            } else context.outputCommit.commit(request)
            when (result) {
                is OutputCommitResult.Committed -> Unit
                is OutputCommitResult.Failed -> throw archiveCommitFailureException(result)
            }
        }
        val artifact = requireNotNull(journal.latest(request.jobId, request.artifactKey))
        require(artifact.phase == OutputArtifactPhase.PUBLISHED && artifact.attemptGeneration == request.generation)
        val actual = requireNotNull(journal.decryptActualDisplayName(artifact))
        require(actual == plan.expectedPublishedName) { "Output provider changed the deterministic display name" }
        val handle = SafeDocumentHandle.transient(requireNotNull(journal.decryptDocumentUri(artifact)))
        val metadata = safOperation { gateway.metadata(handle) }
        require(metadata.actualDisplayName == actual &&
            (metadata.byteLength == null || metadata.byteLength == artifact.targetBytes))
        return PublishedSafArtifact(
            plan.expectedPublishedName,
            plan.mimeType,
            requireNotNull(artifact.targetBytes),
            requireNotNull(artifact.targetSha256),
        ) { safInput { gateway.openForRead(handle) } }
    }

    private suspend fun verifyPublished(
        context: ArchiveGenerationContext,
        plan: LocalArtifactPlan,
    ): PublishedSafArtifact {
        val journal = journal(context.execution.owned.accountLocalId)
        val artifact = requireNotNull(journal.latest(context.execution.owned.jobId, plan.key))
        require(artifact.phase == OutputArtifactPhase.PUBLISHED)
        val handle = SafeDocumentHandle.transient(requireNotNull(journal.decryptDocumentUri(artifact)))
        val actual = requireNotNull(journal.decryptActualDisplayName(artifact))
        require(actual == plan.expectedPublishedName)
        val metadata = safOperation { gateway.metadata(handle) }
        require(metadata.actualDisplayName == actual &&
            (metadata.byteLength == null || metadata.byteLength == artifact.targetBytes))
        val copy = HashVerifier().reopenedTarget { safInput { gateway.openForRead(handle) } }
        require(copy.hash.byteLength == artifact.targetBytes && copy.hash.sha256 == artifact.targetSha256)
        if (plan.file.isFile) {
            val local = HashVerifier().source(plan.file::inputStream, plan.file.length())
            require(local.hash.byteLength == copy.hash.byteLength && local.hash.sha256 == copy.hash.sha256)
        }
        return PublishedSafArtifact(actual, plan.mimeType, copy.hash.byteLength, copy.hash.sha256) {
            safInput { gateway.openForRead(handle) }
        }
    }

    private suspend fun verifyManifestArtifacts(
        context: ArchiveGenerationContext,
        materialized: MaterializedArchive,
        manifestArtifact: VerifiedArtifact,
    ): StreamingManifestSummary {
        return withManifestArtifacts(context, materialized) { artifacts ->
            val expected = artifacts.iterator()
            val summary = safInput(manifestArtifact::openStream).use { input ->
                StreamingManifestReader(MAX_MANIFEST_BYTES).read(
                    input,
                    manifestArtifact.byteLength,
                    manifestScratch(context),
                    onArtifact = { receipt ->
                        require(expected.hasNext()) { "Manifest lists an unexpected artifact" }
                        val artifact = expected.next()
                        require(receipt == ArtifactReceipt(artifact.entryName, artifact.byteLength, artifact.sha256))
                        val copy = HashVerifier().reopenedTarget { safInput(artifact::openStream) }
                        require(copy.hash.byteLength == artifact.byteLength && copy.hash.sha256 == artifact.sha256)
                    },
                )
            }
            require(!expected.hasNext()) { "Manifest omitted an artifact" }
            summary
        }
    }

    private suspend fun <R> withManifestArtifacts(
        context: ArchiveGenerationContext,
        materialized: MaterializedArchive,
        consume: (Sequence<VerifiedArtifact>) -> R,
    ): R {
        val local = materialized.browsable
            .sortedWith(compareBy { ZipEntryName.collisionKey(it.expectedPublishedName) })
            .map { verifyPublished(context, it) }
        return withBoundedSequence(
            produce = { emit ->
                mediaRows(materialized.mediaIndex).forEach { row ->
                    currentCoroutineContext().ensureActive()
                    emit(openIndexedMedia(context, row))
                }
            },
            consume = { media -> consume(mergeArtifacts(local.asSequence(), media)) },
        )
    }

    private suspend fun openIndexedMedia(
        context: ArchiveGenerationContext,
        row: MediaIndexRow,
    ): VerifiedArtifact {
        val journal = journal(context.execution.owned.accountLocalId)
        val artifact = requireNotNull(journal.latest(context.execution.owned.jobId, "media:${row.chatId}:${row.messageId}"))
        require(artifact.phase == OutputArtifactPhase.PUBLISHED)
        require(artifact.targetBytes == row.media.actualBytes && artifact.targetSha256 == row.media.sha256)
        val handle = SafeDocumentHandle.transient(requireNotNull(journal.decryptDocumentUri(artifact)))
        val actualName = requireNotNull(journal.decryptActualDisplayName(artifact))
        require(row.media.artifactEntryName.substringAfterLast('/') == actualName)
        val metadata = safOperation { gateway.metadata(handle) }
        require(metadata.actualDisplayName == actualName &&
            (metadata.byteLength == null || metadata.byteLength == row.media.actualBytes))
        return PublishedSafArtifact(
            row.media.artifactEntryName,
            row.media.mimeType,
            row.media.actualBytes,
            row.media.sha256,
        ) { safInput { gateway.openForRead(handle) } }
    }

    private fun readManifest(
        artifact: VerifiedArtifact,
        materialized: MaterializedArchive,
    ): StreamingManifestSummary = safInput(artifact::openStream).use { input ->
        StreamingManifestReader(MAX_MANIFEST_BYTES).read(
            input,
            artifact.byteLength,
            materialized.manifest.file.parentFile?.let { File(it, MANIFEST_SCRATCH_DIR).apply { mkdirs() } },
        )
    }

    private fun verifyWholeZip(
        artifact: PublishedSafArtifact,
        verifiedPrivateTwin: File,
        logicalName: String = ZIP_LOGICAL_NAME,
        retainEntries: Boolean = false,
    ) =
        FileInputStream(verifiedPrivateTwin).channel.use { channel ->
            ZipCentralDirectoryVerifier().verify(
                channel,
                ArtifactReceipt(logicalName, artifact.byteLength, artifact.sha256),
                File(verifiedPrivateTwin.parentFile, MANIFEST_SCRATCH_DIR).apply { mkdirs() },
                retainEntryReceipts = retainEntries,
            )
        }

    private suspend fun archiveChatTitle(context: ArchiveGenerationContext): String {
        val job = requireNotNull(background.get(context.execution.owned.accountLocalId, context.execution.owned.jobId))
        return job.encryptedChatTitle?.let {
            codec.decrypt(it, SensitiveFieldAad.forRecord(job.jobId, "chat-title", job.jobId))
                .toString(Charsets.UTF_8)
        } ?: "聊天"
    }

    private fun volumePlanSha256(volumes: List<List<VolumeArtifact>>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        volumes.forEachIndexed { volumeIndex, artifacts ->
            digest.update("volume:${volumeIndex + 1}:${artifacts.size}\n".toByteArray())
            artifacts.forEachIndexed { index, artifact ->
                digest.update("$index\u0000${artifact.key}\u0000${artifact.byteLength}\u0000${artifact.albumId ?: "-"}\n".toByteArray())
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun volumeArtifactKey(index: Int) = "archive:zip64:${index.toString().padStart(6, '0')}"
    private fun volumeFileName(index: Int, total: Int) =
        "part-${index.toString().padStart(3, '0')}-of-${total.toString().padStart(3, '0')}.zip"

    private fun manifestScratch(context: ArchiveGenerationContext): File =
        privateFile(context.execution.owned.jobId, MANIFEST_SCRATCH_DIR).apply { mkdirs() }

    private inline fun <T> safOperation(block: () -> T): T = try {
        block()
    } catch (error: DocumentOperationException) {
        throw when (error.code) {
            DocumentFailureCode.PERMISSION_DENIED -> ArchiveOutputPermissionException()
            DocumentFailureCode.PROVIDER_UNAVAILABLE -> ArchiveOutputRetryException()
            else -> error
        }
    }

    /** Translates provider failures for the complete stream lifetime, not only openForRead(). */
    private fun safInput(open: () -> InputStream): InputStream = object : FilterInputStream(safOperation(open)) {
        override fun read(): Int = safOperation { super.read() }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            safOperation { super.read(buffer, offset, length) }
        override fun skip(count: Long): Long = safOperation { super.skip(count) }
        override fun available(): Int = safOperation { super.available() }
        override fun close() = safOperation { super.close() }
    }

    private fun expectedPublishedName(context: ArchiveGenerationContext, key: String, requested: String): String {
        return context.outputCommit.expectedFinalDisplayName(
            jobId = context.execution.owned.jobId,
            artifactKey = key,
            generation = context.execution.owned.generation,
            requestedDisplayName = requested,
            stableNameIdentity = key,
        )
    }

    private fun mediaRows(file: File): Sequence<MediaIndexRow> = sequence {
        file.bufferedReader().useLines { lines -> lines.forEach { yield(MediaIndexRow.decode(it)) } }
    }

    private fun mergeReceipts(
        first: Sequence<ArtifactReceipt>,
        second: Sequence<ArtifactReceipt>,
    ): Sequence<ArtifactReceipt> = mergeCanonical(first, second) { it }

    private fun mergeArtifacts(
        first: Sequence<VerifiedArtifact>,
        second: Sequence<VerifiedArtifact>,
    ): Sequence<VerifiedArtifact> = mergeCanonical(first, second) {
        ArtifactReceipt(it.entryName, it.byteLength, it.sha256)
    }

    private fun <T> mergeCanonical(
        first: Sequence<T>,
        second: Sequence<T>,
        receipt: (T) -> ArtifactReceipt,
    ): Sequence<T> = sequence {
        val left = first.iterator()
        val right = second.iterator()
        var l: T? = if (left.hasNext()) left.next() else null
        var r: T? = if (right.hasNext()) right.next() else null
        while (l != null || r != null) {
            when {
                l == null -> { yield(requireNotNull(r)); r = if (right.hasNext()) right.next() else null }
                r == null -> { yield(l); l = if (left.hasNext()) left.next() else null }
                else -> {
                    val comparison = ARTIFACT_RECEIPT_COMPARATOR.compare(receipt(l), receipt(r))
                    require(comparison != 0) { "Duplicate or colliding artifact entry" }
                    if (comparison < 0) {
                        yield(l); l = if (left.hasNext()) left.next() else null
                    } else {
                        yield(r); r = if (right.hasNext()) right.next() else null
                    }
                }
            }
        }
    }

    private fun htmlArtifactKey(logical: String): String = if (logical == "index.html") {
        HTML_INDEX_ARTIFACT_KEY
    } else {
        require(HTML_PAGE_NAME.matches(logical))
        "browse:html:${logical.removePrefix("messages-").removeSuffix(".html").toInt()}"
    }

    private fun journal(account: String): OutputArtifactJournal = synchronized(journalByAccount) {
        journalByAccount.getOrPut(account) {
            OutputArtifactJournal(
                database.outputArtifactDao(), codec, account, database.artifactCleanupIntentDao(),
            )
        }
    }

    private fun privateFile(jobId: String, relative: String): File {
        require(SAFE_JOB_ID.matches(jobId))
        require(relative.isNotBlank() && !File(relative).isAbsolute)
        val base = tempBase.canonicalFile
        require(base.mkdirs() || base.isDirectory)
        require(!Files.isSymbolicLink(tempBase.toPath())) { "Archive temp base must not be a symbolic link" }
        val rawRoot = File(tempBase, jobId).absoluteFile
        require(requireNotNull(rawRoot.parentFile).canonicalFile == base)
        require(!Files.isSymbolicLink(rawRoot.toPath())) { "Archive job directory must not be a symbolic link" }
        val root = rawRoot.canonicalFile
        require(root.parentFile == base) { "Archive job directory escaped its private temp base" }

        val rawRelative = java.nio.file.Paths.get(relative).normalize()
        require(!rawRelative.isAbsolute && rawRelative.none { it.toString() == ".." })
        var rawComponent = rawRoot.toPath()
        rawRelative.forEach { component ->
            rawComponent = rawComponent.resolve(component)
            if (Files.exists(rawComponent, LinkOption.NOFOLLOW_LINKS)) {
                require(!Files.isSymbolicLink(rawComponent)) { "Archive scratch path must not contain a symbolic link" }
            }
        }
        val file = File(root, rawRelative.toString()).canonicalFile
        require(file.toPath().startsWith(root.toPath()))
        return file
    }

    private fun safePrivateChild(parent: File, entryName: String): File {
        ZipEntryName.validate(entryName)
        require('/' !in entryName)
        val child = File(parent, entryName).canonicalFile
        require(child.parentFile == parent.canonicalFile)
        return child
    }

    private fun ArchiveResultStatus.toJobState(): JobState = when (this) {
        ArchiveResultStatus.COMPLETE -> JobState.COMPLETED
        ArchiveResultStatus.PARTIAL -> JobState.PARTIAL
    }

    private fun mediaArtifactKey(row: MessageItemEntity) = "media:${row.chatId}:${row.messageId}"
    private fun mediaDirectory(type: ArchiveMessageType): String = when (type) {
        ArchiveMessageType.PHOTO -> "images"
        ArchiveMessageType.VIDEO -> "videos"
        ArchiveMessageType.DOCUMENT -> "files"
        else -> error("Not a media type")
    }

    private fun tdlibChatWireId(value: Long) = value.toString()
    private fun tdlibSenderWireId(value: Long, kind: SenderKind) = when (kind) {
        SenderKind.UNKNOWN, SenderKind.ANONYMOUS -> "0"
        else -> value.toString()
    }
    private fun tdlibAlbumWireId(value: Long) = value.toString()

    private data class MappingRun(
        val context: ArchiveGenerationContext,
        val chatTitle: String,
        val senderNames: MutableMap<Pair<Long, SenderKind>, String> = linkedMapOf(),
    )

    private sealed interface ProducedValue<out T> {
        data class Value<T>(val value: T) : ProducedValue<T>
        data class Failure(val error: Throwable) : ProducedValue<Nothing>
        data object End : ProducedValue<Nothing>
    }

    private data class PublishedMedia(val exportMedia: ExportMedia, val handle: SafeDocumentHandle)
    private data class MediaIndexBuild(
        val file: File,
        val messageCount: Long,
        val mediaCount: Long,
        val containsIncomplete: Boolean,
    )

    private data class LocalArtifactPlan(
        val key: String,
        val kind: OutputArtifactKind,
        val requestedName: String,
        val expectedPublishedName: String,
        val mimeType: String,
        val file: File,
    )

    private data class MaterializedArchive(
        val browsable: List<LocalArtifactPlan>,
        val manifest: LocalArtifactPlan,
        val manifestSummary: StreamingManifestSummary,
        val mediaIndex: File,
    )

    private companion object {
        const val DB_PAGE_SIZE = 128
        const val QUEUE_POLL_MILLIS = 100L
        const val MAX_SENDER_CACHE = 32
        const val OUTPUT_BUFFER_BYTES = 64 * 1024
        const val INPUT_BUFFER_BYTES = 64 * 1024
        const val ZIP_BUFFER_BYTES = 128 * 1024
        const val MAX_MANIFEST_BYTES = 2L * 1024 * 1024 * 1024
        const val MEDIA_SORT_CHUNK_ROWS = 1_024
        const val GENERATED_DIR = "generated"
        const val MANIFEST_SCRATCH_DIR = "generated/manifest-scratch"
        const val MEDIA_INDEX_UNSORTED = "media-index.unsorted"
        const val MEDIA_INDEX_SORTED = "media-index.sorted"
        const val JSON_LOGICAL_NAME = "messages.json"
        const val MANIFEST_LOGICAL_NAME = "manifest.json"
        const val MANIFEST_TEMP_NAME = "manifest.embedded.json"
        const val ZIP_LOGICAL_NAME = "telegram-archive.zip"
        const val ZIP_TEMP_NAME = "generated/telegram-archive.zip"
        const val JSON_ARTIFACT_KEY = "browse:json"
        const val MANIFEST_ARTIFACT_KEY = "browse:manifest"
        const val HTML_INDEX_ARTIFACT_KEY = "browse:html:index"
        const val ZIP_ARTIFACT_KEY = "archive:zip64"
        const val ARCHIVE_SET_ARTIFACT_KEY = "archive:set"
        const val ARCHIVE_SET_LOGICAL_NAME = "archive-set.json"
        const val HTML_MIME = "text/html"
        const val JSON_MIME = "application/json"
        const val ZIP_MIME = "application/zip"
        const val DEFAULT_BINARY_MIME = "application/octet-stream"
        val SAFE_JOB_ID = Regex("[A-Za-z0-9._-]{1,128}")
        val HTML_PAGE_NAME = Regex("messages-[0-9]{4,10}\\.html")
        val MEDIA_MESSAGE_TYPES = setOf(
            ArchiveMessageType.PHOTO, ArchiveMessageType.VIDEO, ArchiveMessageType.DOCUMENT,
        )
        val ARTIFACT_RECEIPT_COMPARATOR: Comparator<ArtifactReceipt> =
            compareBy<ArtifactReceipt> { ZipEntryName.collisionKey(it.entryName) }.thenBy { it.entryName }
    }
}

private data class MediaIndexRow(
    val chatId: Long,
    val messageId: Long,
    val albumId: Long?,
    val media: ExportMedia,
) {
    val receipt: ArtifactReceipt get() = ArtifactReceipt(media.artifactEntryName, media.actualBytes, media.sha256)

    fun encode(): String = listOf(
        ZipEntryName.collisionKey(media.artifactEntryName),
        encodeText(media.artifactEntryName),
        chatId.toString(),
        messageId.toString(),
        albumId?.toString() ?: "-",
        encodeText(media.kind),
        encodeText(media.mimeType),
        media.originalFileName?.let(::encodeText) ?: "-",
        media.declaredBytes?.toString() ?: "-",
        media.actualBytes.toString(),
        media.sha256,
    ).joinToString("\t")

    companion object {
        fun decode(line: String): MediaIndexRow {
            val fields = line.split('\t')
            require(fields.size == 10 || fields.size == 11)
            val entry = decodeText(fields[1])
            require(fields[0] == ZipEntryName.collisionKey(entry))
            val offset = if (fields.size == 11) 1 else 0
            return MediaIndexRow(
                fields[2].toLong(),
                fields[3].toLong(),
                if (offset == 1) fields[4].takeUnless { it == "-" }?.toLong() else null,
                ExportMedia(
                    artifactEntryName = entry,
                    kind = decodeText(fields[4 + offset]),
                    mimeType = decodeText(fields[5 + offset]),
                    originalFileName = fields[6 + offset].takeUnless { it == "-" }?.let(::decodeText),
                    declaredBytes = fields[7 + offset].takeUnless { it == "-" }?.toLong(),
                    actualBytes = fields[8 + offset].toLong(),
                    sha256 = fields[9 + offset],
                ),
            )
        }

        private fun encodeText(value: String): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
        private fun decodeText(value: String): String = Base64.getUrlDecoder().decode(value).toString(Charsets.UTF_8)
    }
}

private class BoundedLineSorter(
    private val chunkRows: Int,
    private val mergeFanIn: Int = 16,
) {
    init { require(chunkRows > 0 && mergeFanIn >= 2) }

    fun sort(input: File, output: File, scratch: File) {
        require(scratch.isDirectory && !java.nio.file.Files.isSymbolicLink(scratch.toPath()))
        val temporary = mutableListOf<File>()
        try {
            var chunks = mutableListOf<File>()
            input.bufferedReader().use { reader ->
                while (true) {
                    val rows = ArrayList<String>(chunkRows)
                    while (rows.size < chunkRows) rows += reader.readLine() ?: break
                    if (rows.isEmpty()) break
                    rows.sort()
                    secureScratchFile(scratch, "media-sort-", ".chunk").also { chunk ->
                        chunk.bufferedWriter().use { writer -> rows.forEach { writer.write(it); writer.newLine() } }
                        chunks += chunk
                        temporary += chunk
                    }
                }
            }
            if (chunks.isEmpty()) {
                output.bufferedWriter().use { }
                return
            }
            while (chunks.size > mergeFanIn) {
                val next = mutableListOf<File>()
                chunks.chunked(mergeFanIn).forEach { group ->
                    val merged = secureScratchFile(scratch, "media-merge-", ".chunk")
                    temporary += merged
                    merge(group, merged)
                    next += merged
                }
                chunks = next
            }
            merge(chunks, output)
        } finally {
            temporary.forEach(File::delete)
        }
    }

    private fun merge(chunks: List<File>, output: File) = output.bufferedWriter().use { writer ->
        data class Head(val line: String, val readerIndex: Int)
        val readers = chunks.map(File::bufferedReader)
        try {
            val queue = PriorityQueue<Head>(compareBy<Head> { it.line }.thenBy { it.readerIndex })
            readers.forEachIndexed { index, reader -> reader.readLine()?.let { queue += Head(it, index) } }
            while (queue.isNotEmpty()) {
                val head = queue.remove()
                writer.write(head.line); writer.newLine()
                readers[head.readerIndex].readLine()?.let { queue += Head(it, head.readerIndex) }
            }
        } finally {
            readers.forEach(BufferedReader::close)
        }
    }

    private fun secureScratchFile(root: File, prefix: String, suffix: String): File {
        val canonicalRoot = root.canonicalFile
        val created = java.nio.file.Files.createTempFile(canonicalRoot.toPath(), prefix, suffix).toFile()
        require(created.canonicalFile.parentFile == canonicalRoot)
        return created
    }
}

internal fun archiveCommitFailureException(result: OutputCommitResult.Failed): Throwable = when {
    result.storageCode == PublishFailureCode.PERMISSION_DENIED -> ArchiveOutputPermissionException()
    result.storageCode == PublishFailureCode.PROVIDER_UNAVAILABLE ||
        result.failure == OutputCommitFailure.CLEANUP_PENDING -> ArchiveOutputRetryException()
    result.failure == OutputCommitFailure.STALE_OWNER -> CancellationException("Output ownership changed")
    result.failure == OutputCommitFailure.SOURCE_INVALID ->
        java.io.FileNotFoundException("Generated source is unavailable")
    else -> java.io.IOException("Generated artifact commit failed")
}

internal data class DecodedContent(
    val text: ExportFormattedText? = null,
    val caption: ExportFormattedText? = null,
    val originalFileName: String? = null,
    val mimeType: String? = null,
    val otherDescription: String? = null,
)

/** Strict decoder for the authenticated MessageScanner v1 payload. */
internal object ArchiveContentPayloadDecoder {
    fun decode(bytes: ByteArray, expectedType: ArchiveMessageType): DecodedContent {
        val payload = ScannedMessageContentPayloadCodec.decode(bytes)
        require(payload.archiveType == expectedType)
        return when (payload) {
            is ScannedMessageContentPayload.Text -> DecodedContent(text = payload.text.toExport())
            is ScannedMessageContentPayload.Photo -> {
                require(payload.width >= 0 && payload.height >= 0)
                DecodedContent(caption = payload.caption.toExport(), mimeType = "image/jpeg")
            }
            is ScannedMessageContentPayload.Video -> {
                require(payload.width >= 0 && payload.height >= 0 && payload.durationSeconds >= 0)
                DecodedContent(
                    caption = payload.caption.toExport(),
                    originalFileName = payload.fileName,
                    mimeType = payload.mimeType,
                )
            }
            is ScannedMessageContentPayload.Document -> DecodedContent(
                caption = payload.caption.toExport(),
                originalFileName = payload.fileName,
                mimeType = payload.mimeType,
            )
            is ScannedMessageContentPayload.Other ->
                DecodedContent(otherDescription = "[不支持的消息类型：${payload.constructor}]")
        }
    }

    private fun com.wangzexiang.quncang.telegram.api.FormattedMessageText.toExport() =
        ExportFormattedText(text, entities.map { entity ->
            val type = when (entity.kind) {
                com.wangzexiang.quncang.telegram.api.TextEntityKind.MENTION -> ExportTextEntityType.MENTION
                com.wangzexiang.quncang.telegram.api.TextEntityKind.HASHTAG -> ExportTextEntityType.HASHTAG
                com.wangzexiang.quncang.telegram.api.TextEntityKind.CASHTAG -> ExportTextEntityType.CASHTAG
                com.wangzexiang.quncang.telegram.api.TextEntityKind.BOT_COMMAND -> ExportTextEntityType.BOT_COMMAND
                com.wangzexiang.quncang.telegram.api.TextEntityKind.URL -> ExportTextEntityType.URL
                com.wangzexiang.quncang.telegram.api.TextEntityKind.EMAIL -> ExportTextEntityType.EMAIL_ADDRESS
                com.wangzexiang.quncang.telegram.api.TextEntityKind.PHONE -> ExportTextEntityType.PHONE_NUMBER
                com.wangzexiang.quncang.telegram.api.TextEntityKind.BANK_CARD -> ExportTextEntityType.BANK_CARD_NUMBER
                com.wangzexiang.quncang.telegram.api.TextEntityKind.BOLD -> ExportTextEntityType.BOLD
                com.wangzexiang.quncang.telegram.api.TextEntityKind.ITALIC -> ExportTextEntityType.ITALIC
                com.wangzexiang.quncang.telegram.api.TextEntityKind.UNDERLINE -> ExportTextEntityType.UNDERLINE
                com.wangzexiang.quncang.telegram.api.TextEntityKind.STRIKETHROUGH -> ExportTextEntityType.STRIKETHROUGH
                com.wangzexiang.quncang.telegram.api.TextEntityKind.SPOILER -> ExportTextEntityType.SPOILER
                com.wangzexiang.quncang.telegram.api.TextEntityKind.CODE -> ExportTextEntityType.CODE
                com.wangzexiang.quncang.telegram.api.TextEntityKind.PRE -> ExportTextEntityType.PRE
                com.wangzexiang.quncang.telegram.api.TextEntityKind.PRE_CODE -> ExportTextEntityType.PRE_CODE
                com.wangzexiang.quncang.telegram.api.TextEntityKind.BLOCK_QUOTE -> ExportTextEntityType.BLOCK_QUOTE
                com.wangzexiang.quncang.telegram.api.TextEntityKind.EXPANDABLE_BLOCK_QUOTE -> ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE
                com.wangzexiang.quncang.telegram.api.TextEntityKind.TEXT_URL -> ExportTextEntityType.TEXT_URL
                com.wangzexiang.quncang.telegram.api.TextEntityKind.MENTION_NAME -> ExportTextEntityType.MENTION_NAME
                com.wangzexiang.quncang.telegram.api.TextEntityKind.CUSTOM_EMOJI -> ExportTextEntityType.CUSTOM_EMOJI
                com.wangzexiang.quncang.telegram.api.TextEntityKind.MEDIA_TIMESTAMP -> ExportTextEntityType.MEDIA_TIMESTAMP
                com.wangzexiang.quncang.telegram.api.TextEntityKind.DATE_TIME -> ExportTextEntityType.DATE_TIME
                com.wangzexiang.quncang.telegram.api.TextEntityKind.OTHER ->
                    throw IllegalArgumentException("Unsupported formatted-text entity")
            }
            ExportTextEntity(entity.offset, entity.length, type, entity.parameters.toExport())
        })

    private fun com.wangzexiang.quncang.telegram.api.TextEntityParameters.toExport(): TextEntityParameters =
        when (this) {
            com.wangzexiang.quncang.telegram.api.TextEntityParameters.None -> TextEntityParameters.None
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.PreCode ->
                TextEntityParameters.PreCode(language)
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.TextUrl ->
                TextEntityParameters.TextUrl(url)
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.MentionName ->
                TextEntityParameters.MentionName(userId.toString())
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.CustomEmoji ->
                TextEntityParameters.CustomEmoji(customEmojiId.toString())
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.MediaTimestamp ->
                TextEntityParameters.MediaTimestamp(seconds)
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.DateTime ->
                TextEntityParameters.DateTime(unixTime, formatting.toExport())
            is com.wangzexiang.quncang.telegram.api.TextEntityParameters.RawUnknown ->
                throw IllegalArgumentException("Unsupported future formatted-text entity")
        }

    private fun com.wangzexiang.quncang.telegram.api.DateTimeFormatting.toExport(): DateTimeFormat = when (this) {
        com.wangzexiang.quncang.telegram.api.DateTimeFormatting.Original ->
            DateTimeFormat(DateTimeFormatKind.ORIGINAL)
        com.wangzexiang.quncang.telegram.api.DateTimeFormatting.Relative ->
            DateTimeFormat(DateTimeFormatKind.RELATIVE)
        is com.wangzexiang.quncang.telegram.api.DateTimeFormatting.Absolute -> DateTimeFormat(
            DateTimeFormatKind.ABSOLUTE,
            timePrecision.toExport(),
            datePrecision.toExport(),
            showDayOfWeek,
        )
        is com.wangzexiang.quncang.telegram.api.DateTimeFormatting.RawUnknown ->
            throw IllegalArgumentException("Unsupported future date/time formatting")
    }

    private fun com.wangzexiang.quncang.telegram.api.DateTimePartPrecision.toExport(): DateTimePartPrecision =
        when (this) {
            com.wangzexiang.quncang.telegram.api.DateTimePartPrecision.None -> DateTimePartPrecision.NONE
            com.wangzexiang.quncang.telegram.api.DateTimePartPrecision.Short -> DateTimePartPrecision.SHORT
            com.wangzexiang.quncang.telegram.api.DateTimePartPrecision.Long -> DateTimePartPrecision.LONG
            is com.wangzexiang.quncang.telegram.api.DateTimePartPrecision.RawUnknown ->
                throw IllegalArgumentException("Unsupported future date/time precision")
        }
}

private class PublishedSafArtifact(
    override val entryName: String,
    override val contentType: String,
    override val byteLength: Long,
    override val sha256: String,
    private val open: () -> InputStream,
) : VerifiedArtifact {
    init { ZipEntryName.validate(entryName) }
    override fun openStream(): InputStream = open()
    override fun toString(): String = "PublishedSafArtifact(identity=<redacted>, bytes=$byteLength)"
}

private class RenamedVerifiedArtifact(
    private val delegate: VerifiedArtifact,
    override val entryName: String,
) : VerifiedArtifact {
    override val contentType: String get() = delegate.contentType
    override val byteLength: Long get() = delegate.byteLength
    override val sha256: String get() = delegate.sha256
    override fun openStream(): InputStream = delegate.openStream()
}

private class RenamedFileArtifact(
    private val file: File,
    private val receipt: ArtifactReceipt,
) : VerifiedArtifact {
    override val entryName: String = MANIFEST_ENTRY_NAME
    override val contentType: String = "application/json"
    override val byteLength: Long get() = receipt.byteLength
    override val sha256: String get() = receipt.sha256
    override fun openStream(): InputStream = file.inputStream()
}
