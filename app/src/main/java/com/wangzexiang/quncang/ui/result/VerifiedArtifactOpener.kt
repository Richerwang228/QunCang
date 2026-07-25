package com.wangzexiang.quncang.ui.result

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.withTransaction
import com.wangzexiang.quncang.background.OutputRootLocator
import com.wangzexiang.quncang.jobs.JobResultIntegrityReducer
import com.wangzexiang.quncang.jobs.JobResultVerdict
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.AndroidDocumentsContractGateway
import com.wangzexiang.quncang.storage.DocumentFailureCode
import com.wangzexiang.quncang.storage.DocumentOperationException
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.AndroidMediaStoreResolver
import com.wangzexiang.quncang.storage.MediaStoreResolver
import com.wangzexiang.quncang.storage.SafeMediaStoreHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal sealed interface ArtifactOpenResult {
    data object OpenedZip : ArtifactOpenResult
    data object OpenedSavedContent : ArtifactOpenResult
    data class OpenedDirectory(val hint: String? = null) : ArtifactOpenResult
    data class OpenedDirectoryPicker(val hint: String) : ArtifactOpenResult
    data class FriendlyHint(val message: String) : ArtifactOpenResult
    data object WrongAccountOrMissing : ArtifactOpenResult
    data object PermissionRequired : ArtifactOpenResult
}

internal enum class IntentLaunchResult { STARTED, NO_HANDLER, DENIED, FAILED }

internal fun interface PlatformIntentStarter {
    fun start(intent: Intent): IntentLaunchResult
}

internal class VerifiedArtifactOpener(
    context: Context,
    private val database: JobDatabase,
    private val codec: SensitiveValueCodec = AndroidKeystoreSensitiveValueCodec(),
    private val gateway: DocumentsContractGateway = AndroidDocumentsContractGateway(context.contentResolver),
    private val mediaStore: MediaStoreResolver = AndroidMediaStoreResolver(context.contentResolver),
    private val resolver: VerifiedArtifactResolver = VerifiedArtifactResolver(
        context, database, codec, gateway, mediaStore,
    ),
    private val starter: PlatformIntentStarter = AndroidIntentStarter(context.applicationContext),
    private val rootLocator: OutputRootLocator = OutputRootLocator(
        context.contentResolver,
        gateway,
        codec,
    ),
) {

    suspend fun openArchiveArtifact(
        accountLocalId: String,
        jobId: String,
        artifactKey: String,
        kind: OutputArtifactKind,
    ): ArtifactOpenResult = withContext(Dispatchers.IO) {
        val target = when (val resolution = resolver.resolveArchiveArtifact(
            accountLocalId, jobId, artifactKey, kind,
        )) {
            is VerifiedArtifactResolution.Verified -> resolution.target
            VerifiedArtifactResolution.WrongAccountOrMissing ->
                return@withContext ArtifactOpenResult.WrongAccountOrMissing
            VerifiedArtifactResolution.PermissionRequired ->
                return@withContext ArtifactOpenResult.PermissionRequired
            VerifiedArtifactResolution.SnapshotSpaceInsufficient ->
                return@withContext ArtifactOpenResult.FriendlyHint(SNAPSHOT_SPACE_MESSAGE)
            VerifiedArtifactResolution.NotReady ->
                return@withContext ArtifactOpenResult.FriendlyHint("这个文件还没有完成校验。")
            VerifiedArtifactResolution.IntegrityFailed ->
                return@withContext ArtifactOpenResult.FriendlyHint("文件可能已被移动、删除或修改。")
            VerifiedArtifactResolution.ChangedDuringVerification ->
                return@withContext ArtifactOpenResult.FriendlyHint("校验期间结果已更新，请再点一次。")
        }
        when (withContext(Dispatchers.Main.immediate) {
            starter.start(savedContentIntent(target.uri, target.mimeType, target.displayName))
        }) {
            IntentLaunchResult.STARTED -> if (kind == OutputArtifactKind.ZIP) {
                ArtifactOpenResult.OpenedZip
            } else ArtifactOpenResult.OpenedSavedContent
            IntentLaunchResult.DENIED -> ArtifactOpenResult.PermissionRequired.also {
                resolver.discardSnapshots(listOf(target))
            }
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED ->
                ArtifactOpenResult.FriendlyHint("手机没有可查看这个文件的应用。").also {
                    resolver.discardSnapshots(listOf(target))
                }
        }
    }

    suspend fun openBestAvailable(accountLocalId: String, jobId: String): ArtifactOpenResult =
        withContext(Dispatchers.IO) {
            if (accountLocalId.isBlank() || jobId.isBlank()) return@withContext ArtifactOpenResult.WrongAccountOrMissing
            val before = readSnapshot(accountLocalId, jobId)
                ?: return@withContext ArtifactOpenResult.WrongAccountOrMissing
            if (before.detail.job.jobPurpose == JobPurpose.QUICK_SAVE) {
                return@withContext openVerifiedQuickSave(accountLocalId, before)
            }
            if (before.detail.job.jobPurpose != JobPurpose.ARCHIVE) {
                return@withContext ArtifactOpenResult.FriendlyHint("无法确认这个任务的保存方式，本次未打开。")
            }
            if (before.folderVerdict !in OPENABLE_VERDICTS) {
                return@withContext ArtifactOpenResult.FriendlyHint(
                    "保存记录已发生变化，为避免打开错误文件，请返回后重试。",
                )
            }
            if (before.detail.job.outputMode == com.wangzexiang.quncang.storage.OutputMode.FOLDER_ONLY) {
                return@withContext openVerifiedDirectory(accountLocalId, before)
            }
            val zip = before.latestZip
            if (before.verdict !in OPENABLE_VERDICTS || zip == null) {
                return@withContext openVerifiedDirectory(
                    accountLocalId,
                    before,
                    "ZIP 压缩包已被移动或无法确认完整，已改为打开完整的保存文件夹。",
                )
            }
            val verified = when (val resolution = resolver.resolveZip(accountLocalId, jobId)) {
                is VerifiedArtifactResolution.Verified -> resolution.target
                VerifiedArtifactResolution.PermissionRequired -> {
                return@withContext openVerifiedDirectory(
                    accountLocalId,
                    before,
                    "群藏已无法读取 ZIP 压缩包，已尝试打开保存文件夹。",
                )
                }
                VerifiedArtifactResolution.WrongAccountOrMissing ->
                    return@withContext ArtifactOpenResult.WrongAccountOrMissing
                VerifiedArtifactResolution.SnapshotSpaceInsufficient ->
                    return@withContext ArtifactOpenResult.FriendlyHint(SNAPSHOT_SPACE_MESSAGE)
                VerifiedArtifactResolution.ChangedDuringVerification ->
                    return@withContext ArtifactOpenResult.FriendlyHint(
                        "校验期间任务结果已更新，请再点一次“打开已保存内容”。",
                    )
                VerifiedArtifactResolution.NotReady,
                VerifiedArtifactResolution.IntegrityFailed -> {
                return@withContext openVerifiedDirectory(
                    accountLocalId, before,
                    "ZIP 压缩包不完整或已被修改，已改为打开保存文件夹。",
                )
                }
            }
            // Re-read every reducer input after the potentially long provider stream. A task or
            // artifact mutation during hashing must invalidate this click before an Intent starts.
            val after = readSnapshot(accountLocalId, jobId)
                ?: return@withContext ArtifactOpenResult.WrongAccountOrMissing
            if (!before.sameOpeningEvidence(after)) {
                return@withContext ArtifactOpenResult.FriendlyHint(
                    "校验期间任务结果已更新，请再点一次“打开已保存内容”。",
                )
            }
            when (starter.start(fileIntent(verified.uri, verified.displayName))) {
                IntentLaunchResult.STARTED -> return@withContext ArtifactOpenResult.OpenedZip
                IntentLaunchResult.DENIED -> {
                    resolver.discardSnapshots(listOf(verified))
                    return@withContext ArtifactOpenResult.PermissionRequired
                }
                IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED ->
                    resolver.discardSnapshots(listOf(verified))
            }
            openVerifiedDirectory(
                accountLocalId,
                after,
                "手机没有可打开 ZIP 的应用，已改为打开保存文件夹。",
            )
        }

    /** Opens exactly one quick-save row; aggregate success can never select a different item. */
    suspend fun openQuickSaveItem(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
    ): ArtifactOpenResult = withContext(Dispatchers.IO) {
        if (accountLocalId.isBlank() || jobId.isBlank()) {
            return@withContext ArtifactOpenResult.WrongAccountOrMissing
        }
        val target = when (val resolution = resolver.resolveQuickSave(
            accountLocalId, jobId, chatId, messageId,
        )) {
            is VerifiedArtifactResolution.Verified -> resolution.target
            VerifiedArtifactResolution.WrongAccountOrMissing ->
                return@withContext ArtifactOpenResult.WrongAccountOrMissing
            VerifiedArtifactResolution.NotReady ->
                return@withContext ArtifactOpenResult.FriendlyHint(
                    "这一项还没有成功保存，可以在页面上查看失败原因或重试。",
                )
            VerifiedArtifactResolution.PermissionRequired ->
                return@withContext ArtifactOpenResult.PermissionRequired
            VerifiedArtifactResolution.SnapshotSpaceInsufficient ->
                return@withContext ArtifactOpenResult.FriendlyHint(SNAPSHOT_SPACE_MESSAGE)
            VerifiedArtifactResolution.IntegrityFailed ->
                return@withContext ArtifactOpenResult.FriendlyHint(
                    "文件可能已被移动、删除或修改，完整性校验未通过。",
                )
            VerifiedArtifactResolution.ChangedDuringVerification ->
                return@withContext ArtifactOpenResult.FriendlyHint(
                    "校验期间保存结果已更新，请再点一次“打开”。",
                )
        }
        when (withContext(Dispatchers.Main.immediate) {
            starter.start(savedContentIntent(target.uri, target.mimeType, target.displayName))
        }) {
            IntentLaunchResult.STARTED -> ArtifactOpenResult.OpenedSavedContent
            IntentLaunchResult.DENIED -> ArtifactOpenResult.PermissionRequired.also {
                resolver.discardSnapshots(listOf(target))
            }
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED ->
                ArtifactOpenResult.FriendlyHint("手机没有可查看这个文件的应用。").also {
                    resolver.discardSnapshots(listOf(target))
                }
        }
    }

    private suspend fun readSnapshot(accountLocalId: String, jobId: String): OpenSnapshot? {
        return database.withTransaction {
            val results = database.jobResultDao()
            val detail = results.getDetailSnapshot(accountLocalId, jobId) ?: return@withTransaction null
            val downloads = results.getDownloadAggregateSnapshot(accountLocalId, jobId)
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
            val zip = artifacts.singleOrNull {
                it.artifactKey == JobResultIntegrityReducer.ZIP_ARTIFACT_KEY
            }
            val folderVerdict = JobResultIntegrityReducer.reduce(
                detail.job.jobPurpose,
                detail.job.state,
                com.wangzexiang.quncang.storage.OutputMode.FOLDER_ONLY,
                downloads,
                artifacts,
                detail.job.archiveVolumePlanCount,
                volumes,
            )
            val downloadItems = database.downloadItemDao().getForJob(jobId)
            OpenSnapshot(detail, downloads, artifacts, downloadItems, verdict, folderVerdict, zip)
        }
    }

    private suspend fun openVerifiedQuickSave(
        accountLocalId: String,
        before: OpenSnapshot,
    ): ArtifactOpenResult {
        if (before.verdict !in OPENABLE_VERDICTS) {
            return ArtifactOpenResult.FriendlyHint("还没有可以查看的已保存内容，请等待保存完成。")
        }
        val candidates = before.downloadItems.filter { item ->
            item.status == DownloadItemState.COPIED &&
                item.encryptedTargetDocumentUri != null &&
                (item.actualBytes ?: -1L) >= 0L &&
                item.sha256?.matches(SHA256) == true
        }
        if (candidates.isEmpty()) {
            return ArtifactOpenResult.FriendlyHint("没有找到仍可验证的已保存内容。")
        }
        var permissionDenied = false
        var snapshotSpaceInsufficient = false
        var target: VerifiedArtifactTarget? = null
        for (candidate in candidates) {
            when (val resolution = resolver.resolveQuickSave(
                accountLocalId, candidate.jobId, candidate.chatId, candidate.messageId,
            )) {
                is VerifiedArtifactResolution.Verified -> {
                    target = resolution.target
                    break
                }
                VerifiedArtifactResolution.PermissionRequired -> permissionDenied = true
                VerifiedArtifactResolution.SnapshotSpaceInsufficient -> snapshotSpaceInsufficient = true
                VerifiedArtifactResolution.WrongAccountOrMissing,
                VerifiedArtifactResolution.NotReady,
                VerifiedArtifactResolution.IntegrityFailed,
                VerifiedArtifactResolution.ChangedDuringVerification,
                -> Unit // Another successfully copied item may still be present and verifiable.
            }
        }
        target ?: return if (snapshotSpaceInsufficient) {
            ArtifactOpenResult.FriendlyHint(SNAPSHOT_SPACE_MESSAGE)
        } else if (permissionDenied) {
            ArtifactOpenResult.PermissionRequired
        } else {
            ArtifactOpenResult.FriendlyHint("已保存内容可能被移动、删除或修改，本次未打开。")
        }
        val after = readSnapshot(accountLocalId, before.detail.job.jobId)
            ?: return ArtifactOpenResult.WrongAccountOrMissing
        if (!before.sameQuickSaveEvidence(after)) {
            return ArtifactOpenResult.FriendlyHint("校验期间保存结果已更新，请再点一次“查看已保存内容”。")
        }
        return when (starter.start(savedContentIntent(target.uri, target.mimeType, target.displayName))) {
            IntentLaunchResult.STARTED -> ArtifactOpenResult.OpenedSavedContent
            IntentLaunchResult.DENIED -> ArtifactOpenResult.PermissionRequired.also {
                resolver.discardSnapshots(listOf(target))
            }
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED ->
                ArtifactOpenResult.FriendlyHint("手机没有可查看这个文件的应用。").also {
                    resolver.discardSnapshots(listOf(target))
                }
        }
    }

    private suspend fun openVerifiedDirectory(
        accountLocalId: String,
        before: OpenSnapshot,
        fallbackHint: String? = null,
    ): ArtifactOpenResult {
        val job = before.detail.job
        val root = try {
            rootLocator.locateExisting(job) ?: return ArtifactOpenResult.FriendlyHint(
                "还没有可打开的保存文件夹，请先等待任务完成。",
            )
        } catch (error: DocumentOperationException) {
            return if (error.code == DocumentFailureCode.PERMISSION_DENIED) {
                ArtifactOpenResult.PermissionRequired
            } else {
                ArtifactOpenResult.FriendlyHint("保存文件所在的存储设备暂时不可用。")
            }
        } catch (_: SecurityException) {
            return ArtifactOpenResult.PermissionRequired
        } catch (_: Throwable) {
            return ArtifactOpenResult.FriendlyHint("无法确认该任务的精确输出文件夹。")
        }
        val uri = root.withTransientPlatformValue(Uri::parse)
        val beforeView = readSnapshot(accountLocalId, job.jobId)
            ?: return ArtifactOpenResult.WrongAccountOrMissing
        if (!before.sameFolderEvidence(beforeView)) {
            return ArtifactOpenResult.FriendlyHint("定位文件夹期间任务结果已变化，本次未打开。")
        }
        when (starter.start(directoryViewIntent(uri))) {
            IntentLaunchResult.STARTED -> return ArtifactOpenResult.OpenedDirectory(fallbackHint)
            IntentLaunchResult.DENIED -> return ArtifactOpenResult.PermissionRequired
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED -> Unit
        }
        val beforePicker = readSnapshot(accountLocalId, job.jobId)
            ?: return ArtifactOpenResult.WrongAccountOrMissing
        if (!beforeView.sameFolderEvidence(beforePicker)) {
            return ArtifactOpenResult.FriendlyHint("打开文件管理器前任务结果已变化，本次未打开。")
        }
        return when (starter.start(directoryPickerIntent(uri))) {
            IntentLaunchResult.STARTED -> ArtifactOpenResult.OpenedDirectoryPicker(
                listOfNotNull(
                    fallbackHint,
                    "系统文件管理器已打开，保存文件夹已作为初始位置。",
                ).joinToString(" "),
            )
            IntentLaunchResult.DENIED -> ArtifactOpenResult.PermissionRequired
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED -> ArtifactOpenResult.FriendlyHint(
                "手机没有可打开该文件夹的系统文件管理器。",
            )
        }
    }

    private fun fileIntent(uri: Uri, displayName: String) = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, ZIP_MIME)
        clipData = ClipData.newRawUri(displayName, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun savedContentIntent(uri: Uri, mimeType: String, displayName: String) =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            clipData = ClipData.newRawUri(displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun directoryViewIntent(uri: Uri) = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
        clipData = ClipData.newRawUri("保存文件夹", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun directoryPickerIntent(uri: Uri) = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private data class OpenSnapshot(
        val detail: com.wangzexiang.quncang.jobs.db.dao.JobResultDetail,
        val downloads: com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate,
        val artifacts: List<com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity>,
        val downloadItems: List<com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity>,
        val verdict: JobResultVerdict,
        val folderVerdict: JobResultVerdict,
        val latestZip: com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity?,
    ) {
        fun sameQuickSaveEvidence(other: OpenSnapshot): Boolean =
            verdict == other.verdict && verdict in OPENABLE_VERDICTS &&
                detail.job.accountLocalId == other.detail.job.accountLocalId &&
                detail.job.jobId == other.detail.job.jobId &&
                detail.job.jobPurpose == other.detail.job.jobPurpose &&
                detail.job.state == other.detail.job.state &&
                detail.job.checkpointVersion == other.detail.job.checkpointVersion &&
                detail.job.executionGeneration == other.detail.job.executionGeneration &&
                downloadTokens(downloadItems) == downloadTokens(other.downloadItems)

        fun sameOpeningEvidence(other: OpenSnapshot): Boolean =
            verdict == other.verdict && verdict in OPENABLE_VERDICTS &&
                detail.job.accountLocalId == other.detail.job.accountLocalId &&
                detail.job.jobId == other.detail.job.jobId &&
                detail.job.state == other.detail.job.state &&
                detail.job.outputMode == other.detail.job.outputMode &&
                detail.job.checkpointVersion == other.detail.job.checkpointVersion &&
                detail.job.executionGeneration == other.detail.job.executionGeneration &&
                detail.job.encryptedTargetTreeUri == other.detail.job.encryptedTargetTreeUri &&
                detail.job.encryptedChatTitle == other.detail.job.encryptedChatTitle &&
                downloads == other.downloads &&
                artifactTokens(artifacts) == artifactTokens(other.artifacts)

        fun sameFolderEvidence(other: OpenSnapshot): Boolean =
            folderVerdict == other.folderVerdict && folderVerdict in OPENABLE_VERDICTS &&
                detail.job.accountLocalId == other.detail.job.accountLocalId &&
                detail.job.jobId == other.detail.job.jobId &&
                detail.job.state == other.detail.job.state &&
                detail.job.checkpointVersion == other.detail.job.checkpointVersion &&
                detail.job.executionGeneration == other.detail.job.executionGeneration &&
                detail.job.encryptedTargetTreeUri == other.detail.job.encryptedTargetTreeUri &&
                detail.job.encryptedChatTitle == other.detail.job.encryptedChatTitle &&
                downloads == other.downloads &&
                artifactTokens(artifacts) == artifactTokens(other.artifacts)

        private fun artifactTokens(values: List<com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity>) =
            values.map {
                listOf(
                    it.artifactKey, it.attemptGeneration, it.kind, it.phase,
                    it.sourceBytes, it.sourceSha256, it.targetBytes, it.targetSha256,
                    it.updatedAtEpochMillis,
                )
            }

        private fun downloadTokens(values: List<com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity>) =
            values.map {
                listOf(
                    it.chatId, it.messageId, it.status, it.mimeType, it.actualBytes, it.sha256,
                    it.encryptedTargetDocumentUri, it.attemptGeneration, it.updatedAtEpochMillis,
                )
            }
    }

    private companion object {
        const val ZIP_MIME = "application/zip"
        const val SNAPSHOT_SPACE_MESSAGE =
            "手机可用空间不足，无法创建安全副本。本次没有打开原文件；请清理空间后重试。"
        val SHA256 = Regex("[0-9a-f]{64}")
        val OPENABLE_VERDICTS = setOf(JobResultVerdict.COMPLETE, JobResultVerdict.PARTIAL)
    }
}

internal class AndroidIntentStarter(private val context: Context) : PlatformIntentStarter {
    override fun start(intent: Intent): IntentLaunchResult = try {
        context.startActivity(intent)
        IntentLaunchResult.STARTED
    } catch (_: ActivityNotFoundException) {
        IntentLaunchResult.NO_HANDLER
    } catch (_: SecurityException) {
        IntentLaunchResult.DENIED
    } catch (_: RuntimeException) {
        IntentLaunchResult.FAILED
    }
}
