package com.wangzexiang.quncang.ui.result

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface ArtifactShareResult {
    data object Shared : ArtifactShareResult
    data object WrongAccountOrMissing : ArtifactShareResult
    data object NotReady : ArtifactShareResult
    data object PermissionRequired : ArtifactShareResult
    data object SnapshotSpaceInsufficient : ArtifactShareResult
    data object IntegrityFailed : ArtifactShareResult
    data object ChangedDuringVerification : ArtifactShareResult
    data object NoHandler : ArtifactShareResult
}

/** Shares only a resolver-verified content URI; no Telegram or integrity metadata is attached. */
internal class VerifiedArtifactSharer(
    private val resolver: VerifiedArtifactResolutionGateway,
    private val starter: PlatformIntentStarter,
    private val verificationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val launchDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    /** Convenience production constructor that doesn't rely on test-only/static state. */
    constructor(context: Context, database: JobDatabase) : this(
        VerifiedArtifactResolver(context, database),
        AndroidIntentStarter(context.applicationContext),
        Dispatchers.IO,
        Dispatchers.Main.immediate,
    )

    suspend fun shareQuickSave(
        accountLocalId: String,
        jobId: String,
        chatId: Long,
        messageId: Long,
    ): ArtifactShareResult {
        val resolution = withContext(verificationDispatcher) {
            resolver.resolveQuickSave(accountLocalId, jobId, chatId, messageId)
        }
        return share(resolution)
    }

    suspend fun shareZip(accountLocalId: String, jobId: String): ArtifactShareResult {
        val resolution = withContext(verificationDispatcher) {
            resolver.resolveZip(accountLocalId, jobId)
        }
        return share(resolution)
    }

    suspend fun shareArchiveArtifact(
        accountLocalId: String,
        jobId: String,
        artifactKey: String,
        kind: OutputArtifactKind,
    ): ArtifactShareResult = share(withContext(verificationDispatcher) {
        resolver.resolveArchiveArtifact(accountLocalId, jobId, artifactKey, kind)
    })

    /** Verifies every immutable volume before exposing any URI to another application. */
    suspend fun shareArchiveVolumes(
        accountLocalId: String,
        jobId: String,
        artifactKeys: List<String>,
    ): ArtifactShareResult {
        if (artifactKeys.isEmpty() || artifactKeys.any(String::isBlank) ||
            artifactKeys.distinct().size != artifactKeys.size
        ) return ArtifactShareResult.NotReady

        val ownedSnapshots = mutableListOf<VerifiedArtifactTarget>()
        var ownershipTransferredToChooser = false
        try {
            for (key in artifactKeys) {
                val resolution = withContext(verificationDispatcher) {
                    resolver.resolveArchiveArtifact(accountLocalId, jobId, key, OutputArtifactKind.ZIP)
                }
                val target = (resolution as? VerifiedArtifactResolution.Verified)?.target
                    ?: return resolution.toShareFailure()
                ownedSnapshots += target
            }

            val result = shareMany(ownedSnapshots)
            if (result == ArtifactShareResult.Shared) {
                // The chooser now owns the grants. SnapshotStore's TTL remains the safety net.
                ownershipTransferredToChooser = true
            }
            return result
        } finally {
            if (!ownershipTransferredToChooser) {
                discardIndividually(ownedSnapshots)
            }
        }
    }

    private suspend fun discardIndividually(targets: List<VerifiedArtifactTarget>) {
        withContext(NonCancellable + verificationDispatcher) {
            targets.forEach { target ->
                // A damaged snapshot must not prevent the remaining owned snapshots being removed.
                runCatching { resolver.discardSnapshots(listOf(target)) }
            }
        }
    }

    private suspend fun share(resolution: VerifiedArtifactResolution): ArtifactShareResult {
        val target = (resolution as? VerifiedArtifactResolution.Verified)?.target
            ?: return resolution.toShareFailure()
        if (target.uri.scheme != "content" || !EXACT_MIME.matches(target.mimeType)) {
            return ArtifactShareResult.IntegrityFailed
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = target.mimeType
            putExtra(Intent.EXTRA_STREAM, target.uri)
            clipData = ClipData.newRawUri(target.displayName, target.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "分享已保存文件").apply {
            clipData = send.clipData
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return when (withContext(launchDispatcher) { starter.start(chooser) }) {
            IntentLaunchResult.STARTED -> ArtifactShareResult.Shared
            IntentLaunchResult.DENIED -> ArtifactShareResult.PermissionRequired.also {
                resolver.discardSnapshots(listOf(target))
            }
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED -> ArtifactShareResult.NoHandler.also {
                resolver.discardSnapshots(listOf(target))
            }
        }
    }

    private suspend fun shareMany(targets: List<VerifiedArtifactTarget>): ArtifactShareResult {
        if (targets.isEmpty() || targets.any { it.uri.scheme != "content" || it.mimeType != ZIP_MIME }) {
            return ArtifactShareResult.IntegrityFailed
        }
        val uris = ArrayList<Uri>(targets.map(VerifiedArtifactTarget::uri))
        val clip = ClipData.newRawUri(targets.first().displayName, targets.first().uri).apply {
            targets.drop(1).forEach { addItem(ClipData.Item(it.uri)) }
        }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = ZIP_MIME
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "分享全部文件分卷").apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return when (withContext(launchDispatcher) { starter.start(chooser) }) {
            IntentLaunchResult.STARTED -> ArtifactShareResult.Shared
            IntentLaunchResult.DENIED -> ArtifactShareResult.PermissionRequired
            IntentLaunchResult.NO_HANDLER, IntentLaunchResult.FAILED -> ArtifactShareResult.NoHandler
        }
    }

    private fun VerifiedArtifactResolution.toShareFailure(): ArtifactShareResult = when (this) {
        is VerifiedArtifactResolution.Verified -> error("Verified handled before failure mapping")
        VerifiedArtifactResolution.WrongAccountOrMissing -> ArtifactShareResult.WrongAccountOrMissing
        VerifiedArtifactResolution.NotReady -> ArtifactShareResult.NotReady
        VerifiedArtifactResolution.PermissionRequired -> ArtifactShareResult.PermissionRequired
        VerifiedArtifactResolution.SnapshotSpaceInsufficient -> ArtifactShareResult.SnapshotSpaceInsufficient
        VerifiedArtifactResolution.IntegrityFailed -> ArtifactShareResult.IntegrityFailed
        VerifiedArtifactResolution.ChangedDuringVerification -> ArtifactShareResult.ChangedDuringVerification
    }

    private companion object {
        val EXACT_MIME = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$")
        const val ZIP_MIME = "application/zip"
    }
}
