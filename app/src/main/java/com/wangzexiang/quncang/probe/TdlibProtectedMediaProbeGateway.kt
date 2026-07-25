package com.wangzexiang.quncang.probe

import com.wangzexiang.quncang.integrity.AndroidMediaVerifier
import com.wangzexiang.quncang.integrity.MediaStructureExpectation
import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.ProbeFailureReason
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.telegram.api.ProbeMediaKind
import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.ProbeFileResult
import com.wangzexiang.quncang.telegram.api.ProbeMedia
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessageResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest as TelegramProbeRequest
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.tdlib.ProbeDownloadTimeoutException
import com.wangzexiang.quncang.telegram.tdlib.ProbeUnsupportedMediaException
import com.wangzexiang.quncang.telegram.tdlib.TdlibProbeService
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Adapts the probe service to MediaStore without creating another TDLib client. */
class TdlibProtectedMediaProbeGateway(
    private val engine: TelegramEngine,
    private val canonicalTargetIdentity: CanonicalTargetIdentity,
    private val mediaVerifier: AndroidMediaVerifier = AndroidMediaVerifier(),
) : ProtectedMediaProbeGateway {
    override suspend fun probe(
        request: ProbeRequest,
        targetStore: ProbeTargetStore,
    ): ProbeGatewayResult {
        var confirmedProtectedContent: Boolean? = null
        var canonicalIdentity: String? = null
        var createdTarget: StoredProbeFile? = null
        var sourceVerification: com.wangzexiang.quncang.integrity.MediaVerification? = null
        var targetVerification: com.wangzexiang.quncang.integrity.MediaVerification? = null
        var sourceMatchesTarget: Boolean? = null
        val observation = AttemptObservation()
        val tracingEngine = ObservingEngine(engine, observation)
        val service = TdlibProbeService(tracingEngine)
        val trace = mutableListOf<DownloadTracePoint>()

        fun partialEvidence(): ProbePartialEvidence = observation.partialEvidence(
            confirmedProtectedContent = confirmedProtectedContent,
            storedFile = createdTarget,
            sourceVerification = sourceVerification,
            targetVerification = targetVerification,
            sourceMatchesTarget = sourceMatchesTarget,
            trace = synchronized(trace) { trace.toList() },
        )

        fun failure(reason: ProbeFailureReason) = ProbeGatewayResult.Failure(
            reason,
            confirmedProtectedContent,
            canonicalIdentity,
            partialEvidence(),
        )
        return try {
            val resolved = service.resolveMessageLink(request.message.originalLink)
            canonicalIdentity = canonicalTargetIdentity.fromServerTarget(
                resolved.target.chatId,
                resolved.target.messageId,
            )
            confirmedProtectedContent =
                (engine.execute(TelegramProbeRequest.GetChat(resolved.target.chatId)) as? ProbeChatResult)
                    ?.chat?.hasProtectedContent
            val batch = coroutineScope {
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    engine.updates.filterIsInstance<ProbeFileChanged>()
                        .filter { observation.isTarget(it.file.fileId) }
                        .collect { update ->
                        observation.observeFile(update.file)
                        val point = DownloadTracePoint(
                            downloadedSize = update.file.downloadedSize,
                            expectedSize = update.file.bestKnownSize.takeIf { it > 0 },
                            active = update.file.isDownloadingActive,
                            completed = update.file.isDownloadingCompleted,
                        )
                        synchronized(trace) {
                            val previous = trace.lastOrNull()
                            val threshold = maxOf(
                                MIN_TRACE_BYTE_STEP,
                                (point.expectedSize ?: 0L) / TRACE_PERCENT_STEPS,
                            )
                            if (previous == null || point.completed ||
                                point.active != previous.active ||
                                point.downloadedSize - previous.downloadedSize >= threshold
                            ) {
                                if (trace.size < MAX_TRACE_POINTS) trace += point
                            }
                        }
                    }
                }
                try {
                    service.probeMessageLink(request.message.originalLink)
                } finally {
                    collector.cancel()
                }
            }
            if (request.sampleKind == ProbeSampleKind.ALBUM && batch.items.size < 2) {
                return failure(ProbeFailureReason.UNSUPPORTED_MEDIA)
            }

            // One original media item is the Gate unit, including for "one media in an album".
            // This preserves an exact source-to-MediaStore byte/hash comparison instead of
            // transforming several originals into a ZIP and weakening the evidence.
            val acquisition = batch.items.first()
            val snapshot = acquisition.downloadedFile
            observation.observeAcquisition(acquisition, batch.items.size)
            val source = File(snapshot.localPath)
            if (!snapshot.isDownloadingCompleted || !source.isFile) {
                return failure(ProbeFailureReason.DOWNLOAD_INCOMPLETE)
            }
            val expectedSize = snapshot.bestKnownSize.takeIf { it > 0 }
                ?: return failure(ProbeFailureReason.DOWNLOAD_INCOMPLETE)
            val kind = acquisition.media.kind.structureKind
            val expectation = MediaStructureExpectation(
                width = acquisition.media.width.takeIf { it > 0 },
                height = acquisition.media.height.takeIf { it > 0 },
                durationMillis = acquisition.media.durationSeconds?.times(1_000L),
            )
            sourceVerification = withContext(Dispatchers.IO) {
                mediaVerifier.verify(source, kind, expectation, expectedSize)
            }
            if (sourceVerification?.lengthMatches != true) {
                return failure(ProbeFailureReason.DOWNLOAD_INCOMPLETE)
            }
            if (sourceVerification?.structural?.isValid != true) {
                return failure(ProbeFailureReason.MEDIA_PARSE_FAILED)
            }

            val stored = targetStore.write(
                displayName = "gate-c-${System.currentTimeMillis()}${extensionFor(acquisition.media.mimeType)}",
                mimeType = acquisition.media.mimeType.ifBlank { "application/octet-stream" },
            ) { output ->
                withContext(Dispatchers.IO) {
                    source.inputStream().buffered().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
                }
            }
            createdTarget = stored

            // MediaStore is the authoritative destination. Reopen it, make a private temporary
            // copy for Android decoders, then independently recompute bytes, SHA-256 and structure.
            val targetCopy = withContext(Dispatchers.IO) {
                File.createTempFile("gate-c-verify-", extensionFor(acquisition.media.mimeType)).also { temp ->
                    try {
                        targetStore.open(stored).use { input ->
                            temp.outputStream().buffered().use { output ->
                                input.copyTo(output, COPY_BUFFER_SIZE)
                            }
                        }
                    } catch (error: Throwable) {
                        temp.delete()
                        throw error
                    }
                }
            }
            targetVerification = try {
                withContext(Dispatchers.IO) {
                    mediaVerifier.verify(
                        targetCopy,
                        kind,
                        expectation,
                        expectedSize = checkNotNull(sourceVerification).byteLength,
                    )
                }
            } finally {
                targetCopy.delete()
            }
            sourceMatchesTarget =
                targetVerification?.byteLength == sourceVerification?.byteLength &&
                    targetVerification?.sha256 == sourceVerification?.sha256 &&
                    targetVerification?.lengthMatches == true
            if (sourceMatchesTarget != true) {
                targetStore.delete(stored)
                createdTarget = null
                return failure(ProbeFailureReason.LENGTH_MISMATCH)
            }
            if (targetVerification?.structural?.isValid != true) {
                targetStore.delete(stored)
                createdTarget = null
                return failure(ProbeFailureReason.MEDIA_PARSE_FAILED)
            }

            ProbeGatewayResult.Success(
                canonicalIdentity = checkNotNull(canonicalIdentity),
                evidence = ProbeEvidence(
                    protectedContent = acquisition.hasProtectedContent,
                    canBeSaved = acquisition.canBeSaved && acquisition.properties.canBeSaved,
                    declaredSize = expectedSize,
                    downloadedSize = checkNotNull(sourceVerification).byteLength,
                    mediaSummary = buildString {
                        append(acquisition.media.kind.name.lowercase())
                        if (acquisition.media.width > 0 && acquisition.media.height > 0) {
                            append(' ').append(acquisition.media.width).append('x')
                                .append(acquisition.media.height)
                        }
                        acquisition.media.durationSeconds?.let { append(" ${it}s") }
                    },
                    storedFile = stored,
                    sourceVerification = checkNotNull(sourceVerification),
                    verification = checkNotNull(targetVerification),
                    sourceMatchesTarget = true,
                    originalFileSelected = sourceVerification.isCompleteMedia,
                    mediaParsed = targetVerification.structural?.isValid == true,
                    telegramFileCount = batch.items.size,
                    isDownloadingCompleted = snapshot.isDownloadingCompleted,
                    downloadTrace = synchronized(trace) { trace.toList() }.ifEmpty {
                        listOf(
                            DownloadTracePoint(
                                downloadedSize = snapshot.downloadedSize,
                                expectedSize = snapshot.bestKnownSize.takeIf { it > 0 },
                                active = snapshot.isDownloadingActive,
                                completed = snapshot.isDownloadingCompleted,
                            ),
                        )
                    },
                ),
            )
        } catch (cancelled: CancellationException) {
            createdTarget?.let { runCatching { targetStore.delete(it) } }
            createdTarget = null
            throw cancelled
        } catch (error: Throwable) {
            createdTarget?.let { runCatching { targetStore.delete(it) } }
            createdTarget = null
            ProbeGatewayResult.Failure(
                classify(error),
                confirmedProtectedContent,
                canonicalIdentity,
                partialEvidence(),
            )
        }
    }

    private fun classify(error: Throwable): ProbeFailureReason = when (error) {
        is ProbeUnsupportedMediaException -> ProbeFailureReason.UNSUPPORTED_MEDIA
        is ProbeDownloadTimeoutException -> ProbeFailureReason.TIMEOUT
        is TelegramRequestException -> when (error.code) {
            401, 403 -> ProbeFailureReason.PERMISSION_REJECTED
            in 500..599 -> ProbeFailureReason.NETWORK_UNSTABLE
            else -> ProbeFailureReason.OTHER
        }
        is IOException -> ProbeFailureReason.INSUFFICIENT_SPACE
        // This exception comes from local source/MediaStore/viewer access, not Telegram.
        is SecurityException -> ProbeFailureReason.OTHER
        else -> ProbeFailureReason.OTHER
    }

    private fun extensionFor(mimeType: String): String = when (mimeType.lowercase()) {
        "image/jpeg" -> ".jpg"
        "image/png" -> ".png"
        "image/webp" -> ".webp"
        "video/mp4" -> ".mp4"
        "video/webm" -> ".webm"
        else -> ".bin"
    }

    private val ProbeMediaKind.structureKind: MediaStructureKind
        get() = when (this) {
            ProbeMediaKind.PHOTO -> MediaStructureKind.IMAGE
            ProbeMediaKind.VIDEO -> MediaStructureKind.VIDEO
        }

    private class ObservingEngine(
        private val delegate: TelegramEngine,
        private val observation: AttemptObservation,
    ) : TelegramEngine by delegate {
        override suspend fun execute(request: TelegramRequest): TelegramResult {
            if (request is TelegramProbeRequest.DownloadFile) observation.addTarget(request.fileId)
            return delegate.execute(request).also { observation.observeResult(it) }
        }
    }

    private class AttemptObservation {
        private val targetFileIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        private val media = java.util.concurrent.CopyOnWriteArrayList<ProbeMedia>()
        @Volatile private var latestFile: com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot? = null
        @Volatile private var canBeSaved: Boolean? = null
        @Volatile private var fileCount: Int? = null

        fun addTarget(fileId: Int) { targetFileIds += fileId }
        fun isTarget(fileId: Int): Boolean = fileId in targetFileIds
        fun observeFile(file: com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot) {
            if (isTarget(file.fileId)) latestFile = file
        }
        fun observeResult(result: TelegramResult) {
            when (result) {
                is ProbeMessageResult -> result.message.media?.let(media::addIfAbsent).also {
                    canBeSaved = result.message.canBeSaved
                }
                is ProbeMessagesResult -> result.messages.mapNotNull { it.message.media }
                    .forEach(media::addIfAbsent)
                is ProbeMessagePropertiesResult -> canBeSaved = result.properties.canBeSaved
                is ProbeFileResult -> observeFile(result.file)
                else -> Unit
            }
        }
        fun observeAcquisition(
            acquisition: com.wangzexiang.quncang.telegram.tdlib.ProbeAcquisition,
            count: Int,
        ) {
            media.addIfAbsent(acquisition.media)
            latestFile = acquisition.downloadedFile
            canBeSaved = acquisition.canBeSaved && acquisition.properties.canBeSaved
            fileCount = count
        }
        fun partialEvidence(
            confirmedProtectedContent: Boolean?,
            storedFile: StoredProbeFile?,
            sourceVerification: com.wangzexiang.quncang.integrity.MediaVerification?,
            targetVerification: com.wangzexiang.quncang.integrity.MediaVerification?,
            sourceMatchesTarget: Boolean?,
            trace: List<DownloadTracePoint>,
        ): ProbePartialEvidence {
            val firstMedia = media.firstOrNull()
            val file = latestFile ?: firstMedia?.file
            return ProbePartialEvidence(
                protectedContent = confirmedProtectedContent,
                canBeSaved = canBeSaved,
                declaredSize = file?.bestKnownSize?.takeIf { it > 0 },
                downloadedSize = sourceVerification?.byteLength ?: file?.downloadedSize,
                mediaSummary = firstMedia?.let(::summary),
                storedFile = storedFile,
                sourceVerification = sourceVerification,
                verification = targetVerification,
                sourceMatchesTarget = sourceMatchesTarget,
                originalFileSelected = sourceVerification?.isCompleteMedia,
                mediaParsed = targetVerification?.structural?.isValid
                    ?: sourceVerification?.structural?.isValid,
                telegramFileCount = fileCount ?: targetFileIds.size.takeIf { it > 0 }
                    ?: media.size.takeIf { it > 0 },
                isDownloadingCompleted = file?.isDownloadingCompleted,
                downloadTrace = trace.ifEmpty {
                    file?.let {
                        listOf(DownloadTracePoint(it.downloadedSize, it.bestKnownSize.takeIf { size -> size > 0 }, it.isDownloadingActive, it.isDownloadingCompleted))
                    }.orEmpty()
                },
            )
        }

        private fun summary(media: ProbeMedia): String = buildString {
            append(media.kind.name.lowercase())
            if (media.width > 0 && media.height > 0) append(" ${media.width}x${media.height}")
            media.durationSeconds?.let { append(" ${it}s") }
        }
    }

    private companion object {
        const val COPY_BUFFER_SIZE = 64 * 1024
        const val MAX_TRACE_POINTS = 64
        const val TRACE_PERCENT_STEPS = 100L
        const val MIN_TRACE_BYTE_STEP = 512 * 1024L
    }
}
