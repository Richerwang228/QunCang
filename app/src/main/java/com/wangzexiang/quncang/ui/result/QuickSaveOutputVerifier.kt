package com.wangzexiang.quncang.ui.result

import android.net.Uri
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.MediaStoreResolver
import com.wangzexiang.quncang.storage.SafeMediaStoreHandle
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class VerifiedQuickSaveOutput(
    val uri: Uri,
    val mimeType: String,
    val displayName: String,
)

/** Reopens a published MediaStore item and proves its complete byte length and SHA-256. */
internal class QuickSaveOutputVerifier(
    private val codec: SensitiveValueCodec,
    private val mediaStore: MediaStoreResolver,
) {
    suspend fun verify(item: DownloadItemEntity): VerifiedQuickSaveOutput {
        require(item.status == DownloadItemState.COPIED)
        val encryptedUri = requireNotNull(item.encryptedTargetDocumentUri)
        val plaintext = codec.decrypt(
            encryptedUri,
            SensitiveFieldAad.forRecord(
                item.jobId,
                "download-target-uri",
                "${item.chatId}:${item.messageId}",
            ),
        )
        val uriValue = try {
            plaintext.toString(Charsets.UTF_8)
        } finally {
            plaintext.fill(0)
        }
        val uri = Uri.parse(uriValue)
        require(uri.scheme == "content")
        val expectedBytes = requireNotNull(item.actualBytes).also { require(it >= 0L) }
        val expectedHash = requireNotNull(item.sha256).also { require(it.matches(SHA256)) }
        val handle = SafeMediaStoreHandle.transient(uriValue)
        val metadata = mediaStore.metadata(handle)
        metadata.byteLength?.let { require(it == expectedBytes) }

        var byteCount = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        mediaStore.openForRead(handle).use { input ->
            val buffer = ByteArray(64 * 1024)
            var consecutiveZeroReads = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) {
                    if (++consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                        throw IOException("MediaStore repeatedly returned zero bytes")
                    }
                    continue
                }
                consecutiveZeroReads = 0
                byteCount = Math.addExact(byteCount, count.toLong())
                require(byteCount <= expectedBytes)
                digest.update(buffer, 0, count)
            }
        }
        require(byteCount == expectedBytes)
        require(digest.digest().toHex() == expectedHash)
        return VerifiedQuickSaveOutput(
            uri,
            item.mimeType ?: "application/octet-stream",
            metadata.actualDisplayName.takeIf(String::isNotBlank) ?: item.targetRelativeName,
        )
    }

    suspend fun verifyAll(items: List<DownloadItemEntity>): Boolean {
        if (items.isEmpty()) return false
        return try {
            items.forEach { verify(it) }
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }

    private companion object {
        const val MAX_CONSECUTIVE_ZERO_READS = 8
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}
