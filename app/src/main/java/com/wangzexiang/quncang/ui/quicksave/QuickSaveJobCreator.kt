package com.wangzexiang.quncang.ui.quicksave

import android.content.Context
import androidx.room.withTransaction
import com.wangzexiang.quncang.background.AppJobDatabaseRuntime
import com.wangzexiang.quncang.background.ExportRecoveryWorker
import com.wangzexiang.quncang.background.ExportScheduler
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.EncryptedScannedMessageMapper
import com.wangzexiang.quncang.jobs.RoomJobStore
import com.wangzexiang.quncang.jobs.ScannedMessagePage
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.QuickSaveRequestEntity
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.OutputNamePolicy
import com.wangzexiang.quncang.storage.AndroidMediaStoreResolver
import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.ui.result.QuickSaveOutputVerifier
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class QuickSaveJobCreationResult(
    val jobId: String,
    val scheduledImmediately: Boolean,
    val reuse: QuickSaveJobReuse = QuickSaveJobReuse.NEW,
)

internal enum class QuickSaveJobReuse { NEW, ACTIVE, VERIFIED_COMPLETED }

/** Converts a preview into the existing durable Room/FGS/UIDT task state machine. */
internal class QuickSaveJobCreator private constructor(
    private val database: JobDatabase,
    private val codec: SensitiveValueCodec,
    private val scheduleJob: (ExportJobEntity) -> Boolean,
    private val enqueueRecovery: () -> Unit,
    private val validateCompletedOutputs: suspend (List<DownloadItemEntity>) -> Boolean,
) {
    private val jobs = RoomJobStore(database)
    private val background = BackgroundJobStore(database)
    private val mapper = EncryptedScannedMessageMapper(codec)
    private val names = OutputNamePolicy()
    private val requests = database.quickSaveRequestDao()

    constructor(context: Context) : this(
        database = AppJobDatabaseRuntime.get(context.applicationContext),
        codec = AndroidKeystoreSensitiveValueCodec(),
        scheduleJob = { ExportScheduler.schedule(context.applicationContext, it) },
        enqueueRecovery = { ExportRecoveryWorker.enqueue(context.applicationContext, initialDelayMillis = 0) },
        validateCompletedOutputs = { items ->
            QuickSaveOutputVerifier(
                AndroidKeystoreSensitiveValueCodec(),
                AndroidMediaStoreResolver(context.applicationContext.contentResolver),
            ).verifyAll(items)
        },
    )

    /** Test seam keeps Room/state-machine integration real without starting Android background work. */
    internal constructor(
        database: JobDatabase,
        codec: SensitiveValueCodec,
        scheduleJob: (ExportJobEntity) -> Boolean,
    ) : this(
        database,
        codec,
        scheduleJob,
        enqueueRecovery = {},
        validateCompletedOutputs = { false },
    )

    internal constructor(
        database: JobDatabase,
        codec: SensitiveValueCodec,
        scheduleJob: (ExportJobEntity) -> Boolean,
        validateCompletedOutputs: suspend (List<DownloadItemEntity>) -> Boolean,
    ) : this(database, codec, scheduleJob, {}, validateCompletedOutputs)

    suspend fun create(
        accountLocalId: String,
        items: List<QuickSaveMediaItem>,
    ): QuickSaveJobCreationResult {
        require(accountLocalId.isNotBlank())
        require(items.isNotEmpty())
        require(items.distinctBy { it.messageIdentity }.size == items.size)
        require(items.map { it.messageIdentity.chatId }.distinct().size == 1) {
            "One quick-save task must belong to one Telegram chat"
        }
        require(items.none { !it.canBeSaved && !it.hasProtectedContent }) {
            "Telegram reports that one selected item cannot be saved"
        }
        val fingerprint = requestFingerprint(accountLocalId, items)
        val initial = readBoundCandidate(accountLocalId, fingerprint)
        if (initial?.job?.state !in JobTransitionPolicy.terminalStates && initial != null) {
            return reuseActive(initial.job)
        }
        val verified = initial?.takeIf { it.job.state == JobState.COMPLETED }
            ?.takeIf { candidate ->
                withContext(Dispatchers.IO) { validateCompletedOutputs(candidate.downloads) }
            }
            ?.let { ValidatedCandidate(it.job.jobId, it.job.checkpointVersion, it.downloads) }

        // Nothing durable exists before this point. Once commit starts, resolve the request and
        // create/rebind it in one serialized Room transaction. Concurrent taps therefore converge
        // on exactly one durable job instead of racing two downloads.
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val resolution = database.withTransaction {
                val current = readBoundCandidateInTransaction(accountLocalId, fingerprint)
                when {
                    current != null && current.job.state !in JobTransitionPolicy.terminalStates ->
                        CreationResolution(current.job, QuickSaveJobReuse.ACTIVE)
                    current != null && current.job.state == JobState.COMPLETED &&
                        verified?.matches(current) == true ->
                        CreationResolution(current.job, QuickSaveJobReuse.VERIFIED_COMPLETED)
                    else -> {
                        val ready = createReadyJob(accountLocalId, items, System.currentTimeMillis())
                        if (current == null) {
                            requests.insert(
                                QuickSaveRequestEntity(
                                    accountLocalId, fingerprint, ready.jobId,
                                    ready.createdAtEpochMillis, ready.updatedAtEpochMillis,
                                ),
                            )
                        } else {
                            check(requests.replace(
                                accountLocalId, fingerprint, current.job.jobId, ready.jobId,
                                System.currentTimeMillis(),
                            ) == 1)
                        }
                        CreationResolution(ready, QuickSaveJobReuse.NEW)
                    }
                }
            }
            when (resolution.reuse) {
                QuickSaveJobReuse.VERIFIED_COMPLETED ->
                    QuickSaveJobCreationResult(resolution.job.jobId, true, resolution.reuse)
                QuickSaveJobReuse.ACTIVE -> reuseActive(resolution.job)
                QuickSaveJobReuse.NEW -> {
                    val scheduled = scheduleJob(resolution.job)
                    if (!scheduled) enqueueRecovery()
                    QuickSaveJobCreationResult(resolution.job.jobId, scheduled, resolution.reuse)
                }
            }
        }
    }

    private suspend fun reuseActive(job: ExportJobEntity): QuickSaveJobCreationResult {
        val scheduled = if (job.state == JobState.READY) scheduleJob(job) else true
        if (!scheduled) enqueueRecovery()
        return QuickSaveJobCreationResult(job.jobId, scheduled, QuickSaveJobReuse.ACTIVE)
    }

    private suspend fun readBoundCandidate(accountLocalId: String, fingerprint: String): BoundCandidate? =
        database.withTransaction { readBoundCandidateInTransaction(accountLocalId, fingerprint) }

    private suspend fun readBoundCandidateInTransaction(
        accountLocalId: String,
        fingerprint: String,
    ): BoundCandidate? {
        val binding = requests.get(accountLocalId, fingerprint) ?: return null
        val job = database.jobExecutionDao().get(accountLocalId, binding.jobId) ?: return null
        if (job.jobPurpose != JobPurpose.QUICK_SAVE) return null
        return BoundCandidate(job, database.downloadItemDao().getForJob(job.jobId))
    }

    private suspend fun createReadyJob(
        accountLocalId: String,
        items: List<QuickSaveMediaItem>,
        now: Long,
    ): ExportJobEntity {
        val protected = items.any(QuickSaveMediaItem::hasProtectedContent)
        val evidenceAt = now.takeIf { protected }
        val jobId = UUID.randomUUID().toString()
        val runToken = UUID.randomUUID().toString()
        fun encrypted(field: String, value: String) = codec.encrypt(
            value.toByteArray(Charsets.UTF_8),
            SensitiveFieldAad.forRecord(jobId, field, jobId),
        )
        val mapped = items.mapIndexed { index, item ->
            mapper.map(jobId, index.toLong(), item.toArchiveMessage(), now).let { row ->
                val download = requireNotNull(row.download)
                row.copy(download = download.copy(targetRelativeName = item.targetDisplayName()))
            }
        }
        val includedTypes = mapped.fold(0L) { flags, row ->
            flags or (1L shl row.message.messageType.ordinal)
        }
        val account = database.exportJobDao().getAccount(accountLocalId) ?: AccountEntity(
            accountLocalId, lastAuthenticatedAtEpochMillis = now,
            createdAtEpochMillis = now, updatedAtEpochMillis = now,
        )
        val job = ExportJobEntity(
            jobId = jobId, accountLocalId = accountLocalId,
            chatId = items.first().messageIdentity.chatId,
            includedTypeFlags = includedTypes,
            encryptedTargetTreeUri = encrypted("target-tree-uri", "mediastore://primary/quncang"),
            outputMode = OutputMode.FOLDER_ONLY, jobPurpose = JobPurpose.QUICK_SAVE,
            networkPolicy = NetworkPolicy.ANY, requiresCharging = false,
            createdAtEpochMillis = now, updatedAtEpochMillis = now,
        )
        jobs.createJob(account, job, emptyList())
        check(jobs.claimJob(jobId, JobState.CREATED, runToken, now))
        jobs.transitionJob(jobId, JobState.SCANNING, runToken, now = now)
        val scanning = requireNotNull(jobs.getJob(jobId))
        jobs.insertScannedPage(
            jobId, ScannedMessagePage(
                mapped.map { it.message }, mapped.map { requireNotNull(it.download) },
                nextFromMessageId = 0L, visitedItems = mapped.size.toLong(),
            ),
            scanning.scanNextFromMessageId, scanning.checkpointVersion, runToken,
            System.currentTimeMillis(),
        )
        jobs.transitionJob(jobId, JobState.PROBING, runToken, now = System.currentTimeMillis())
        background.checkpointGateEvidence(
            accountLocalId, jobId, runToken, protected, protected, evidenceAt,
            System.currentTimeMillis(),
        )
        val prepared = requireNotNull(background.get(accountLocalId, jobId))
        background.markReady(
            accountLocalId, jobId, runToken, prepared.gateEvidenceVersion,
            System.currentTimeMillis(),
        )
        return requireNotNull(background.get(accountLocalId, jobId)).also {
            check(it.state == JobState.READY)
        }
    }

    private fun requestFingerprint(accountLocalId: String, items: List<QuickSaveMediaItem>): String {
        val canonical = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(1)
                output.writeSizedUtf8(accountLocalId)
                output.writeLong(items.first().messageIdentity.chatId)
                val albumIds = items.mapNotNull { it.mediaAlbumId?.takeIf { id -> id != 0L } }.distinct()
                output.writeLong(albumIds.singleOrNull() ?: 0L)
                val selected = items.sortedWith(
                    compareBy<QuickSaveMediaItem> { it.messageIdentity.messageId }.thenBy { it.kind.name },
                )
                output.writeInt(selected.size)
                selected.forEach {
                    output.writeLong(it.messageIdentity.messageId)
                    output.writeSizedUtf8(it.kind.name)
                }
            }
        }.toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }

    private fun DataOutputStream.writeSizedUtf8(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private data class BoundCandidate(val job: ExportJobEntity, val downloads: List<DownloadItemEntity>)
    private data class ValidatedCandidate(
        val jobId: String,
        val checkpointVersion: Long,
        val downloads: List<DownloadItemEntity>,
    ) {
        fun matches(current: BoundCandidate): Boolean =
            current.job.jobId == jobId && current.job.checkpointVersion == checkpointVersion &&
                current.downloads == downloads
    }
    private data class CreationResolution(val job: ExportJobEntity, val reuse: QuickSaveJobReuse)

    private fun QuickSaveMediaItem.toArchiveMessage(): ArchiveMessage = ArchiveMessage(
        chatId = messageIdentity.chatId,
        messageId = messageIdentity.messageId,
        sender = null,
        date = sentAtEpochSeconds?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0,
        editDate = 0,
        canBeSaved = canBeSaved,
        mediaAlbumId = mediaAlbumId,
        replyToMessageId = null,
        content = when (kind) {
            QuickSaveMediaKind.PHOTO -> ArchiveMessageContent.Photo(
                file,
                requireNotNull(width),
                requireNotNull(height),
                caption,
            )
            QuickSaveMediaKind.VIDEO -> ArchiveMessageContent.Video(
                file,
                requireNotNull(width),
                requireNotNull(height),
                durationSeconds ?: 0,
                fileName.orEmpty(),
                mimeType,
                caption,
            )
            QuickSaveMediaKind.DOCUMENT -> ArchiveMessageContent.Document(
                file,
                fileName.orEmpty(),
                mimeType,
                caption,
            )
        },
    )

    private fun QuickSaveMediaItem.targetDisplayName(): String {
        val extension = when (kind) {
            QuickSaveMediaKind.PHOTO -> when (mimeType.lowercase()) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "jpg"
            }
            QuickSaveMediaKind.VIDEO -> fileName?.substringAfterLast('.', "")
                ?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "mp4"
            QuickSaveMediaKind.DOCUMENT -> fileName?.substringAfterLast('.', "")
                ?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "bin"
        }
        val messageSuffix = messageIdentity.messageId.toString().replace('-', 'n')
        val original = fileName?.takeIf(String::isNotBlank)
        val originalExtension = original?.substringAfterLast('.', "")
            ?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }
        val stem = if (originalExtension != null) {
            original.substring(0, original.length - originalExtension.length - 1)
        } else {
            original
        }?.takeIf(String::isNotBlank) ?: "群藏-${sentAtEpochSeconds ?: 0}"
        val requested = "$stem-$messageSuffix.${originalExtension ?: extension}"
        val identity = "${messageIdentity.chatId}:${messageIdentity.messageId}:${kind.name}"
        return names.choose(requested, identity).displayName
    }
}
