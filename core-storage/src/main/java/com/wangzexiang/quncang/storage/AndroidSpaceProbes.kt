package com.wangzexiang.quncang.storage

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import android.system.Os

class AppSpaceProbe(private val context: Context) {
    fun probe(): CapacityObservation = runCatching {
        val path = context.applicationContext.filesDir.absolutePath
        val identity = runCatching {
            VolumeIdentity("unix-device", Os.stat(path).st_dev.toString())
        }.getOrNull()
        CapacityObservation.verified(
            StatFs(path).availableBytes,
            SOURCE,
            StorageDomain.APP_PRIVATE,
            identity,
        )
    }.getOrElse { CapacityObservation.unverified(SOURCE, StorageDomain.APP_PRIVATE) }

    private companion object { const val SOURCE = "app-files-statfs" }
}

fun interface SafCapacityStrategy {
    fun query(contentResolver: ContentResolver, treeUri: Uri): CapacityObservation?
}

class SafCapacityProbe(
    private val strategies: List<SafCapacityStrategy> = listOf(DocumentsRootCapacityStrategy()),
) {
    init { require(strategies.isNotEmpty()) }

    fun probe(contentResolver: ContentResolver, treeUri: Uri): CapacityObservation {
        if (!DocumentsContract.isTreeUri(treeUri)) {
            return CapacityObservation.unverified("invalid-tree-uri", StorageDomain.SAF_TARGET)
        }
        strategies.forEach { strategy ->
            runCatching { strategy.query(contentResolver, treeUri) }.getOrNull()?.let { observation ->
                if (observation.domain == StorageDomain.APP_PRIVATE) return@let
                return observation.copy(domain = StorageDomain.SAF_TARGET)
            }
        }
        return CapacityObservation.unverified("saf-provider-unverified", StorageDomain.SAF_TARGET)
    }
}

/** Uses the standard DocumentsProvider root capacity column when the tree can be tied to a root. */
class DocumentsRootCapacityStrategy : SafCapacityStrategy {
    override fun query(contentResolver: ContentResolver, treeUri: Uri): CapacityObservation? {
        val authority = treeUri.authority ?: return null
        val treeDocumentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return null
        val volumeHint = treeDocumentId.substringBefore(':')
        val rootsUri = DocumentsContract.buildRootsUri(authority)
        val projection = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        )
        return contentResolver.query(rootsUri, projection, null, null, null)?.use { cursor ->
            findCapacity(cursor, authority, volumeHint)
        }
    }

    private fun findCapacity(cursor: Cursor, authority: String, volumeHint: String): CapacityObservation? {
        val rootIndex = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_ROOT_ID)
        val documentIndex = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_DOCUMENT_ID)
        val availableIndex = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_AVAILABLE_BYTES)
        if (availableIndex < 0) return null
        while (cursor.moveToNext()) {
            if (cursor.isNull(availableIndex)) continue
            val available = cursor.getLong(availableIndex)
            if (available < 0) continue
            val root = rootIndex.takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getString)
            val document = documentIndex.takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getString)
            if (root == volumeHint || document == volumeHint || document?.startsWith("$volumeHint:") == true) {
                val stableRoot = root ?: document?.substringBefore(':') ?: volumeHint
                return CapacityObservation.verified(
                    available,
                    "saf-root-column",
                    StorageDomain.SAF_TARGET,
                    VolumeIdentity("documents-root:$authority", stableRoot),
                )
            }
        }
        return null
    }
}
