package com.wangzexiang.quncang.ui.result

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.JobResultIntegrityReducer
import com.wangzexiang.quncang.jobs.JobResultVerdict
import com.wangzexiang.quncang.jobs.OutputArtifactJournal
import com.wangzexiang.quncang.jobs.OutputArtifactReconciler
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.AndroidDocumentsContractGateway
import com.wangzexiang.quncang.storage.AndroidMediaStoreResolver
import com.wangzexiang.quncang.storage.DocumentFailureCode
import com.wangzexiang.quncang.storage.DocumentOperationException
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.MediaStoreResolver
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class VerifiedArtifactTarget(
    val uri: Uri,
    val mimeType: String,
    val displayName: String,
) {
    override fun toString(): String =
        "VerifiedArtifactTarget(uri=<redacted>, mimeType=$mimeType, displayName=<redacted>)"
}

internal sealed interface VerifiedArtifactResolution {
    data class Verified(val target: VerifiedArtifactTarget) : VerifiedArtifactResolution
    data object WrongAccountOrMissing : VerifiedArtifactResolution
    data object NotReady : VerifiedArtifactResolution
    data object PermissionRequired : VerifiedArtifactResolution
    data object SnapshotSpaceInsufficient : VerifiedArtifactResolution
    data object IntegrityFailed : VerifiedArtifactResolution
    data object ChangedDuringVerification : VerifiedArtifactResolution
}

internal interface VerifiedArtifactResolutionGateway {
    suspend fun resolveQuickSave(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
    ): VerifiedArtifactResolution

    suspend fun resolveZip(accountLocalId: String, jobId: String): VerifiedArtifactResolution

    suspend fun resolveArchiveArtifact(
        accountLocalId: String,
        jobId: String,
        artifactKey: String,
        expectedKind: OutputArtifactKind,
    ): VerifiedArtifactResolution = VerifiedArtifactResolution.NotReady

    fun discardSnapshots(targets: List<VerifiedArtifactTarget>) = Unit
}

/** Resolves only a caller-selected artifact and rechecks every durable proof after hashing. */
internal class VerifiedArtifactResolver(
    context: Context,
    private val database: JobDatabase,
    private val codec: SensitiveValueCodec = AndroidKeystoreSensitiveValueCodec(),
    private val gateway: DocumentsContractGateway = AndroidDocumentsContractGateway(context.contentResolver),
    mediaStore: MediaStoreResolver = AndroidMediaStoreResolver(context.contentResolver),
    private val freezer: VerifiedArtifactFreezer = VerifiedArtifactSnapshotStore(context),
) : VerifiedArtifactResolutionGateway {
    private val quickSaveVerifier = QuickSaveOutputVerifier(codec, mediaStore)

    override suspend fun resolveQuickSave(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
    ): VerifiedArtifactResolution {
        if (accountLocalId.isBlank() || jobId.isBlank()) return VerifiedArtifactResolution.WrongAccountOrMissing
        val before = readQuickSaveSnapshot(accountLocalId, jobId, chatId, messageId)
            ?: return VerifiedArtifactResolution.WrongAccountOrMissing
        if (before.purpose != JobPurpose.QUICK_SAVE ||
            before.item.status != DownloadItemState.COPIED ||
            before.item.encryptedTargetDocumentUri == null ||
            !isExactMime(before.item.mimeType)
        ) return VerifiedArtifactResolution.NotReady

        val output = try {
            quickSaveVerifier.verify(before.item)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return VerifiedArtifactResolution.PermissionRequired
        } catch (_: Throwable) {
            return VerifiedArtifactResolution.IntegrityFailed
        }
        if (output.uri.scheme != CONTENT_SCHEME) return VerifiedArtifactResolution.IntegrityFailed
        return freeze(
            source = VerifiedArtifactTarget(output.uri, requireNotNull(before.item.mimeType), output.displayName),
            expectedBytes = requireNotNull(before.item.actualBytes),
            expectedSha256 = requireNotNull(before.item.sha256),
            evidenceStillCurrent = {
                readQuickSaveSnapshot(accountLocalId, jobId, chatId, messageId) == before
            },
        )
    }

    override suspend fun resolveZip(accountLocalId: String, jobId: String): VerifiedArtifactResolution {
        return resolveArchiveArtifact(
            accountLocalId, jobId, JobResultIntegrityReducer.ZIP_ARTIFACT_KEY, OutputArtifactKind.ZIP,
        )
    }

    override suspend fun resolveArchiveArtifact(
        accountLocalId: String,
        jobId: String,
        artifactKey: String,
        expectedKind: OutputArtifactKind,
    ): VerifiedArtifactResolution {
        if (accountLocalId.isBlank() || jobId.isBlank()) return VerifiedArtifactResolution.WrongAccountOrMissing
        val before = readZipSnapshot(accountLocalId, jobId, artifactKey)
            ?: return VerifiedArtifactResolution.WrongAccountOrMissing
        val zip = before.zip ?: return VerifiedArtifactResolution.NotReady
        if (before.purpose != JobPurpose.ARCHIVE || before.verdict !in SHAREABLE_VERDICTS ||
            zip.kind != expectedKind || zip.phase != OutputArtifactPhase.PUBLISHED ||
            !OutputArtifactReconciler.reconcile(zip).matches
        ) return VerifiedArtifactResolution.NotReady

        val target = try {
            verifyPublishedArtifact(accountLocalId, zip)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: DocumentOperationException) {
            return if (error.code == DocumentFailureCode.PERMISSION_DENIED) {
                VerifiedArtifactResolution.PermissionRequired
            } else VerifiedArtifactResolution.IntegrityFailed
        } catch (_: SecurityException) {
            return VerifiedArtifactResolution.PermissionRequired
        } catch (_: Throwable) {
            return VerifiedArtifactResolution.IntegrityFailed
        }
        return freeze(
            source = target,
            expectedBytes = requireNotNull(zip.targetBytes),
            expectedSha256 = requireNotNull(zip.targetSha256),
            evidenceStillCurrent = {
                readZipSnapshot(accountLocalId, jobId, artifactKey) == before
            },
        )
    }

    override fun discardSnapshots(targets: List<VerifiedArtifactTarget>) = freezer.discard(targets)

    private suspend fun freeze(
        source: VerifiedArtifactTarget,
        expectedBytes: Long,
        expectedSha256: String,
        evidenceStillCurrent: suspend () -> Boolean,
    ): VerifiedArtifactResolution = try {
        VerifiedArtifactResolution.Verified(freezer.freeze(VerifiedArtifactFreezeRequest(
            source.uri,
            expectedBytes,
            expectedSha256,
            source.mimeType,
            source.displayName,
            evidenceStillCurrent,
        )))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: VerifiedSnapshotSpaceException) {
        VerifiedArtifactResolution.SnapshotSpaceInsufficient
    } catch (_: VerifiedSnapshotChangedException) {
        VerifiedArtifactResolution.ChangedDuringVerification
    } catch (_: SecurityException) {
        VerifiedArtifactResolution.PermissionRequired
    } catch (_: Throwable) {
        VerifiedArtifactResolution.IntegrityFailed
    }

    private suspend fun readQuickSaveSnapshot(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
    ): QuickSaveSnapshot? = database.withTransaction {
        val job = database.exportJobDao().getJob(jobId)
            ?.takeIf { it.accountLocalId == accountLocalId }
            ?: return@withTransaction null
        val item = database.downloadItemDao().get(jobId, chatId, messageId)
            ?: return@withTransaction null
        QuickSaveSnapshot(
            purpose = job.jobPurpose,
            state = job.state,
            checkpointVersion = job.checkpointVersion,
            executionGeneration = job.executionGeneration,
            item = item,
        )
    }

    private suspend fun readZipSnapshot(accountLocalId: String, jobId: String, artifactKey: String): ZipSnapshot? =
        database.withTransaction {
            val detail = database.jobResultDao().getDetailSnapshot(accountLocalId, jobId)
                ?: return@withTransaction null
            val downloads = database.jobResultDao().getDownloadAggregateSnapshot(accountLocalId, jobId)
            val artifacts = database.outputArtifactDao().latestForJob(accountLocalId, jobId)
            val volumes = database.archiveVolumeDao().forJob(jobId)
            val verdict = JobResultIntegrityReducer.reduce(
                detail.job.jobPurpose,
                detail.job.state,
                detail.job.outputMode,
                downloads,
                artifacts,
                detail.job.archiveVolumePlanCount,
                volumes,
            )
            ZipSnapshot(
                purpose = detail.job.jobPurpose,
                state = detail.job.state,
                outputMode = detail.job.outputMode,
                checkpointVersion = detail.job.checkpointVersion,
                executionGeneration = detail.job.executionGeneration,
                encryptedTargetTreeUri = detail.job.encryptedTargetTreeUri,
                downloads = downloads,
                artifactTokens = artifacts.map(::artifactToken),
                volumeTokens = volumes.map { listOf(
                    it.volumeIndex, it.expectedVolumeCount, it.archiveArtifactKey, it.state,
                    it.verifiedArchiveBytes, it.verifiedArchiveSha256, it.updatedAtEpochMillis,
                ) },
                verdict = verdict,
                zip = artifacts.singleOrNull {
                    it.artifactKey == artifactKey
                },
            )
        }

    private suspend fun verifyPublishedArtifact(accountLocalId: String, zip: OutputArtifactEntity): VerifiedArtifactTarget {
        val journal = OutputArtifactJournal(database.outputArtifactDao(), codec, accountLocalId)
        val uri = Uri.parse(requireNotNull(journal.decryptDocumentUri(zip)))
        val actualName = requireNotNull(journal.decryptActualDisplayName(zip))
        require(uri.scheme == CONTENT_SCHEME)
        val expectedBytes = requireNotNull(zip.targetBytes).also { require(it >= 0L) }
        val expectedHash = requireNotNull(zip.targetSha256).also { require(it.matches(SHA256)) }
        val handle = SafeDocumentHandle.transient(uri.toString())
        val metadata = gateway.metadata(handle)
        require(metadata.actualDisplayName == actualName)
        var byteCount = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        gateway.openForRead(handle).use { input ->
            val buffer = ByteArray(64 * 1024)
            var zeroReads = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) {
                    if (++zeroReads >= MAX_ZERO_READS) throw IOException("Provider returned no data")
                    delay((1L shl (zeroReads - 1)).coerceAtMost(16L))
                    continue
                }
                zeroReads = 0
                byteCount = Math.addExact(byteCount, count.toLong())
                require(byteCount <= expectedBytes)
                digest.update(buffer, 0, count)
            }
        }
        require(byteCount == expectedBytes)
        require(digest.digest().toHex() == expectedHash)
        val mime = when (zip.kind) {
            OutputArtifactKind.ZIP -> ZIP_MIME
            OutputArtifactKind.MANIFEST -> "application/json"
            else -> "application/octet-stream"
        }
        return VerifiedArtifactTarget(uri, mime, actualName)
    }

    private data class QuickSaveSnapshot(
        val purpose: JobPurpose,
        val state: com.wangzexiang.quncang.jobs.model.JobState,
        val checkpointVersion: Long,
        val executionGeneration: Long,
        val item: DownloadItemEntity,
    )

    private data class ZipSnapshot(
        val purpose: JobPurpose,
        val state: com.wangzexiang.quncang.jobs.model.JobState,
        val outputMode: com.wangzexiang.quncang.storage.OutputMode,
        val checkpointVersion: Long,
        val executionGeneration: Long,
        val encryptedTargetTreeUri: com.wangzexiang.quncang.jobs.security.EncryptedValue?,
        val downloads: com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate,
        val artifactTokens: List<List<Any?>>,
        val volumeTokens: List<List<Any?>>,
        val verdict: JobResultVerdict,
        val zip: OutputArtifactEntity?,
    )

    private companion object {
        const val CONTENT_SCHEME = "content"
        const val ZIP_MIME = "application/zip"
        const val MAX_ZERO_READS = 8
        val MIME = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$")
        val SHA256 = Regex("[0-9a-f]{64}")
        val SHAREABLE_VERDICTS = setOf(JobResultVerdict.COMPLETE, JobResultVerdict.PARTIAL)

        fun isExactMime(value: String?): Boolean = value != null && value == value.lowercase() && MIME.matches(value)
        fun artifactToken(value: OutputArtifactEntity): List<Any?> = listOf(
            value.artifactKey, value.attemptGeneration, value.kind, value.phase,
            value.encryptedDocumentUri, value.encryptedActualDisplayName,
            value.sourceBytes, value.sourceSha256, value.targetBytes, value.targetSha256,
            value.updatedAtEpochMillis,
        )
        fun ByteArray.toHex(): String = joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }
}
