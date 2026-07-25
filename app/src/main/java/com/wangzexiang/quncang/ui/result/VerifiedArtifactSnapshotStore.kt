package com.wangzexiang.quncang.ui.result

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class VerifiedSnapshotSpaceException : IOException("Not enough space for verified snapshot")
internal class VerifiedSnapshotChangedException : IOException("Evidence changed while freezing snapshot")

internal fun interface VerifiedArtifactFreezer {
    suspend fun freeze(request: VerifiedArtifactFreezeRequest): VerifiedArtifactTarget
    fun discard(targets: List<VerifiedArtifactTarget>) = Unit
}

internal data class VerifiedArtifactFreezeRequest(
    val sourceUri: Uri,
    val expectedBytes: Long,
    val expectedSha256: String,
    val mimeType: String,
    val displayName: String,
    val evidenceStillCurrent: suspend () -> Boolean,
)

/** Freezes verified provider bytes before any URI is granted to another application. */
internal class VerifiedArtifactSnapshotStore(context: Context) : VerifiedArtifactFreezer {
    private val app = context.applicationContext
    private val root = File(app.cacheDir, DIRECTORY)

    override suspend fun freeze(request: VerifiedArtifactFreezeRequest): VerifiedArtifactTarget = with(request) {
        require(sourceUri.scheme == "content")
        require(expectedBytes >= 0L && expectedSha256.matches(SHA256))
        require(mimeType.matches(MIME))
        cleanupExpired()
        check(root.exists() || root.mkdirs())
        val available = StatFs(root.absolutePath).availableBytes
        val reserve = minOf(MAX_SPACE_RESERVE_BYTES, maxOf(MIN_SPACE_RESERVE_BYTES, expectedBytes / 100L))
        if (available < saturatingAdd(expectedBytes, reserve)) throw VerifiedSnapshotSpaceException()

        val safeName = safeDisplayName(displayName, mimeType)
        val token = UUID.randomUUID().toString()
        val stagingDirectory = File(root, ".$token.staging")
        val finalDirectory = File(root, token)
        val partial = File(stagingDirectory, safeName)
        val final = File(finalDirectory, safeName)
        try {
            check(stagingDirectory.mkdir())
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            val source = app.contentResolver.openInputStream(sourceUri)
                ?: throw IOException("Unable to open verified source")
            source.use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var zeroReads = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) {
                            if (++zeroReads >= MAX_ZERO_READS) throw IOException("Provider returned no bytes")
                            continue
                        }
                        zeroReads = 0
                        copied = Math.addExact(copied, count.toLong())
                        if (copied > expectedBytes) throw IOException("Source grew while freezing")
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (copied != expectedBytes || digest.digest().toHex() != expectedSha256) {
                throw IOException("Source integrity changed while freezing")
            }
            if (!evidenceStillCurrent()) throw VerifiedSnapshotChangedException()
            Files.move(
                stagingDirectory.toPath(), finalDirectory.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
            )
            if (!final.isFile || final.length() != expectedBytes) throw IOException("Snapshot publication failed")
            val uri = FileProvider.getUriForFile(app, authority(app), final)
            return VerifiedArtifactTarget(uri, mimeType, displayName)
        } catch (cancelled: CancellationException) {
            stagingDirectory.deleteRecursively()
            finalDirectory.deleteRecursively()
            throw cancelled
        } catch (error: Throwable) {
            stagingDirectory.deleteRecursively()
            finalDirectory.deleteRecursively()
            if (error.isNoSpace()) throw VerifiedSnapshotSpaceException()
            throw error
        }
    }

    fun cleanupExpired(
        now: Long = System.currentTimeMillis(),
        removeFreshPartials: Boolean = false,
    ) {
        if (!root.isDirectory) return
        root.listFiles()?.forEach { entry ->
            val age = now - entry.lastModified()
            if (age !in 0..TTL_MILLIS ||
                (removeFreshPartials && entry.name.endsWith(".staging"))
            ) {
                entry.deleteRecursively()
            }
        }
    }

    override fun discard(targets: List<VerifiedArtifactTarget>) {
        targets.forEach { target ->
            val uri = target.uri
            if (uri.scheme != "content" || uri.authority != authority(app)) return@forEach
            val token = uri.pathSegments.getOrNull(1)?.takeIf { it.matches(UUID_TOKEN) } ?: return@forEach
            val directory = File(root, token)
            val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return@forEach
            val canonical = runCatching { directory.canonicalFile }.getOrNull() ?: return@forEach
            if (canonical.parentFile == canonicalRoot) canonical.deleteRecursively()
        }
    }

    private fun Throwable.isNoSpace(): Boolean {
        var value: Throwable? = this
        while (value != null) {
            if (value is ErrnoException && value.errno == OsConstants.ENOSPC) return true
            if (value.message.orEmpty().contains("ENOSPC", ignoreCase = true) ||
                value.message.orEmpty().contains("no space left", ignoreCase = true)
            ) return true
            value = value.cause
        }
        return false
    }

    private fun safeDisplayName(value: String, mimeType: String): String {
        val cleaned = value.substringAfterLast('/').substringAfterLast('\\')
            .map { if (it.isLetterOrDigit() || it in " ._-") it else '_' }
            .joinToString("").trim().trim('.').take(MAX_NAME_CHARS)
        val fallback = when (mimeType) {
            "application/zip" -> "archive.zip"
            "application/json" -> "archive-set.json"
            else -> "saved-file"
        }
        return cleaned.ifBlank { fallback }
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun ByteArray.toHex() = joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }

    companion object {
        private const val DIRECTORY = "verified-artifacts"
        private const val BUFFER_BYTES = 128 * 1024
        private const val MAX_ZERO_READS = 8
        private const val MAX_NAME_CHARS = 96
        private const val TTL_MILLIS = 6L * 60L * 60L * 1_000L
        private const val MIN_SPACE_RESERVE_BYTES = 8L * 1024L * 1024L
        private const val MAX_SPACE_RESERVE_BYTES = 64L * 1024L * 1024L
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val UUID_TOKEN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val MIME = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$")

        fun authority(context: Context): String = "${context.packageName}.verified-artifacts"
        fun cleanupOnStartup(context: Context) =
            VerifiedArtifactSnapshotStore(context).cleanupExpired(removeFreshPartials = true)
        fun clearAll(context: Context): Boolean =
            File(context.applicationContext.cacheDir, DIRECTORY).let { !it.exists() || it.deleteRecursively() }
    }
}
