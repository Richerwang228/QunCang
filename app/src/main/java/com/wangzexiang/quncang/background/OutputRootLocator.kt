package com.wangzexiang.quncang.background

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.OutputNamePolicy
import com.wangzexiang.quncang.storage.SafeDocumentHandle

/**
 * Single source of truth for a job's deterministic SAF output directory.
 * Result browsing uses [locateExisting]; only the export pipeline may call [locateOrCreate].
 */
internal class OutputRootLocator(
    private val gateway: DocumentsContractGateway,
    private val codec: SensitiveValueCodec,
    private val hasPersistedReadWritePermission: (Uri) -> Boolean,
) {
    constructor(
        resolver: ContentResolver,
        gateway: DocumentsContractGateway,
        codec: SensitiveValueCodec,
    ) : this(
        gateway,
        codec,
        hasPersistedReadWritePermission = { target ->
            resolver.persistedUriPermissions.any {
                it.uri == target && it.isReadPermission && it.isWritePermission
            }
        },
    )

    fun locateOrCreate(job: ExportJobEntity): SafeDocumentHandle {
        val parent = parent(job)
        val name = outputDirectoryName(job)
        locateUnique(parent, name)?.let { return it }
        gateway.createDocument(parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
        return requireNotNull(locateUnique(parent, name)) {
            "Output directory could not be reconciled"
        }
    }

    fun locateExisting(job: ExportJobEntity): SafeDocumentHandle? =
        locateUnique(parent(job), outputDirectoryName(job))

    fun locateOrCreateChild(parent: SafeDocumentHandle, name: String): SafeDocumentHandle {
        require(name.isNotBlank() && '/' !in name && '\\' !in name) { "Invalid child directory name" }
        locateUnique(parent, name)?.let { return it }
        gateway.createDocument(parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
        return requireNotNull(locateUnique(parent, name)) {
            "Child directory could not be reconciled"
        }
    }

    fun parentTreeUri(job: ExportJobEntity): Uri = decodeTreeUri(job).also(::requirePermission)

    private fun parent(job: ExportJobEntity): SafeDocumentHandle =
        SafeDocumentHandle.transient(parentTreeUri(job).toString())

    private fun outputDirectoryName(job: ExportJobEntity): String {
        val title = job.encryptedChatTitle?.let { encrypted ->
            val plaintext = codec.decrypt(
                encrypted,
                SensitiveFieldAad.forRecord(job.jobId, "chat-title", job.jobId),
            )
            try {
                plaintext.toString(Charsets.UTF_8)
            } finally {
                plaintext.fill(0)
            }
        } ?: "聊天"
        return OutputNamePolicy(maxUtf8Bytes = 120)
            .choose("群藏_${title}_${job.jobId.take(8)}", job.jobId)
            .displayName
    }

    private fun decodeTreeUri(job: ExportJobEntity): Uri {
        val plaintext = codec.decrypt(
            job.encryptedTargetTreeUri,
            SensitiveFieldAad.forRecord(job.jobId, "target-tree-uri", job.jobId),
        )
        return try {
            Uri.parse(plaintext.toString(Charsets.UTF_8)).also {
                require(it.scheme == "content" && DocumentsContract.isTreeUri(it))
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun requirePermission(target: Uri) {
        if (!hasPersistedReadWritePermission(target)) {
            throw SecurityException("Persisted SAF read/write permission is missing")
        }
    }

    private fun locateUnique(parent: SafeDocumentHandle, name: String): SafeDocumentHandle? {
        val matches = gateway.listChildren(parent).filter { it.metadata.actualDisplayName == name }
        require(matches.size <= 1) { "Ambiguous output directory" }
        return matches.singleOrNull()?.handle
    }
}
