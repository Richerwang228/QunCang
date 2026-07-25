package com.wangzexiang.quncang.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.os.DeadObjectException
import android.provider.BaseColumns
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SafeMediaStoreHandle private constructor(private val opaqueValue: String) {
    fun <T> withTransientPlatformValue(block: (String) -> T): T = block(opaqueValue)
    override fun equals(other: Any?): Boolean = other is SafeMediaStoreHandle && opaqueValue == other.opaqueValue
    override fun hashCode(): Int = opaqueValue.hashCode()
    override fun toString(): String = "SafeMediaStoreHandle(<redacted>)"

    companion object {
        fun transient(value: String): SafeMediaStoreHandle {
            require(value.isNotBlank())
            return SafeMediaStoreHandle(value)
        }
    }
}

data class PendingMediaInsert(
    val destination: MediaDestination,
    val displayName: String,
    val mimeType: String,
    val dateTakenEpochMillis: Long?,
) {
    init {
        require(displayName.isNotBlank())
        require(mimeType.isNotBlank())
        require(dateTakenEpochMillis == null || dateTakenEpochMillis >= 0)
    }

    override fun toString(): String =
        "PendingMediaInsert(destination=$destination, displayName=<redacted>, mimeType=$mimeType, dateTaken=<redacted>)"
}

data class MediaStoreItemMetadata(val actualDisplayName: String, val byteLength: Long?) {
    init {
        require(actualDisplayName.isNotBlank())
        require(byteLength == null || byteLength >= 0)
    }
}

interface MediaStoreResolver {
    /** Only returns published media visible to this app; callers must still verify the bytes. */
    fun findPublished(destination: MediaDestination, displayName: String): List<SafeMediaStoreHandle>
    /** Returns only this application's still-pending rows for exact crash recovery. */
    fun findPending(destination: MediaDestination, displayName: String): List<SafeMediaStoreHandle>
    fun state(handle: SafeMediaStoreHandle): MediaStoreItemState
    fun insertPending(request: PendingMediaInsert): SafeMediaStoreHandle?
    fun openForWrite(handle: SafeMediaStoreHandle): OutputStream
    fun openForRead(handle: SafeMediaStoreHandle): InputStream
    fun metadata(handle: SafeMediaStoreHandle): MediaStoreItemMetadata
    fun publish(handle: SafeMediaStoreHandle): Boolean
    fun delete(handle: SafeMediaStoreHandle): Boolean
}

enum class MediaStoreItemState { PENDING, PUBLISHED, MISSING }

interface MediaStorePublishObserver {
    /** Persist a durable precreate marker before crossing into the MediaProvider transaction. */
    suspend fun beforeInsert(request: PendingMediaInsert) = Unit
    /** Attach the provider URI immediately after insert succeeds. */
    suspend fun afterInsert(handle: SafeMediaStoreHandle) = Unit
    /** Clear the durable marker only after the URI is either published or confirmed deleted. */
    suspend fun afterSettled(handle: SafeMediaStoreHandle, published: Boolean) = Unit

    data object None : MediaStorePublishObserver
}

data class MediaStorePublishRequest(
    val kind: MediaDestinationKind,
    val requestedDisplayName: String,
    val stableIdentity: String,
    val mimeType: String,
    val expectedBytes: Long,
    val expectedSha256: String,
    val dateTakenEpochMillis: Long? = null,
) {
    init {
        require(requestedDisplayName.isNotBlank())
        require(stableIdentity.isNotBlank())
        require(expectedBytes >= 0)
        require(SHA256.matches(expectedSha256))
        require(dateTakenEpochMillis == null || dateTakenEpochMillis >= 0)
    }

    override fun toString(): String =
        "MediaStorePublishRequest(kind=$kind, names=<redacted>, mimeType=$mimeType, expectedBytes=$expectedBytes, sha256=<redacted>)"

    private companion object { val SHA256 = Regex("[0-9a-f]{64}") }
}

data class MediaStoreCopyEvidence(val byteLength: Long, val sha256: String) {
    init {
        require(byteLength >= 0)
        require(sha256.matches(Regex("[0-9a-f]{64}")))
    }
    override fun toString(): String = "MediaStoreCopyEvidence(byteLength=$byteLength, sha256=<redacted>)"
}

enum class MediaStorePublishFailureCode {
    LOOKUP_FAILED,
    INSERT_FAILED,
    OPEN_SOURCE_FAILED,
    OPEN_WRITE_FAILED,
    COPY_FAILED,
    SOURCE_EVIDENCE_MISMATCH,
    METADATA_FAILED,
    REOPEN_FAILED,
    TARGET_LENGTH_MISMATCH,
    TARGET_HASH_MISMATCH,
    PUBLISH_FAILED,
    CLEANUP_FAILED,
}

enum class MediaStorePublishFailureCategory {
    STORAGE_FULL,
    PERMISSION,
    TRANSIENT_PROVIDER,
    INTEGRITY,
    PERMANENT,
}

sealed interface MediaStorePublishResult {
    data class Published(
        val handle: SafeMediaStoreHandle,
        val actualDisplayName: String,
        val evidence: MediaStoreCopyEvidence,
    ) : MediaStorePublishResult {
        override fun toString(): String = "Published(handle=<redacted>, name=<redacted>, evidence=$evidence)"
    }

    data class AlreadyPublished(
        val handle: SafeMediaStoreHandle,
        val actualDisplayName: String,
        val evidence: MediaStoreCopyEvidence,
    ) : MediaStorePublishResult {
        override fun toString(): String = "AlreadyPublished(handle=<redacted>, name=<redacted>, evidence=$evidence)"
    }

    data class Failed(
        val code: MediaStorePublishFailureCode,
        val category: MediaStorePublishFailureCategory = code.defaultCategory,
    ) : MediaStorePublishResult
}

sealed interface MediaStorePendingRecoveryResult {
    data object Ready : MediaStorePendingRecoveryResult
    data class Failed(
        val code: MediaStorePublishFailureCode,
        val category: MediaStorePublishFailureCategory,
    ) : MediaStorePendingRecoveryResult
}

/**
 * Scoped-storage transaction for Android 10+: pending insert, streaming copy, reopen/hash, publish.
 * No storage permission is required because the app only reads and writes media that it created.
 */
class MediaStoreOutputStore(
    private val resolver: MediaStoreResolver,
    private val destinationPolicy: MediaDestinationPolicy = MediaDestinationPolicy(),
    private val namePolicy: OutputNamePolicy = OutputNamePolicy(),
    private val copyBufferBytes: Int = DEFAULT_BUFFER_BYTES,
) {
    init { require(copyBufferBytes > 0) }

    suspend fun publish(
        request: MediaStorePublishRequest,
        observer: MediaStorePublishObserver = MediaStorePublishObserver.None,
        openSource: () -> InputStream,
    ): MediaStorePublishResult {
        val destination = destinationPolicy.destination(request.kind, request.mimeType)
        val initialSafeName = namePolicy.choose(request.requestedDisplayName, request.stableIdentity)
        val lockKey = "${destination.collection}:${destination.relativePath}:${initialSafeName.collisionKey}"
        return PublishMutexStripes.forKey(lockKey).withLock {
            publishLocked(request, destination, initialSafeName, openSource, observer)
        }
    }

    /**
     * Reconciles a durable PRECREATE/ATTACHED marker left by process death. An attached published
     * row is never deleted: it must match the verified source and will be found idempotently by
     * [publish]. Exact still-pending rows are safe to delete because they are app-owned and hidden.
     */
    suspend fun recoverPending(
        destination: MediaDestination,
        displayName: String,
        expectedBytes: Long,
        expectedSha256: String,
        attached: SafeMediaStoreHandle? = null,
    ): MediaStorePendingRecoveryResult {
        require(displayName.isNotBlank() && expectedBytes >= 0)
        require(expectedSha256.matches(Regex("[0-9a-f]{64}")))
        val coroutine = currentCoroutineContext()
        val handles = try {
            if (attached != null) listOf(attached) else resolver.findPending(destination, displayName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return recoveryFailure(MediaStorePublishFailureCode.LOOKUP_FAILED, error)
        }
        for (handle in handles) {
            when (try {
                resolver.state(handle)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return recoveryFailure(MediaStorePublishFailureCode.LOOKUP_FAILED, error)
            }) {
                MediaStoreItemState.MISSING -> Unit
                MediaStoreItemState.PENDING -> {
                    val deleted = try { resolver.delete(handle) } catch (error: Throwable) {
                        return recoveryFailure(MediaStorePublishFailureCode.CLEANUP_FAILED, error)
                    }
                    if (!deleted && runCatching { resolver.state(handle) }.getOrNull() != MediaStoreItemState.MISSING) {
                        return MediaStorePendingRecoveryResult.Failed(
                            MediaStorePublishFailureCode.CLEANUP_FAILED,
                            MediaStorePublishFailureCategory.TRANSIENT_PROVIDER,
                        )
                    }
                }
                MediaStoreItemState.PUBLISHED -> {
                    val request = MediaStorePublishRequest(
                        MediaDestinationKind.DOCUMENT,
                        displayName,
                        "pending-recovery",
                        "application/octet-stream",
                        expectedBytes,
                        expectedSha256,
                    )
                    try {
                        verifyTarget(handle, request) { coroutine.ensureActive() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: PublishFailure) {
                        return MediaStorePendingRecoveryResult.Failed(
                            failure.code,
                            failure.code.defaultCategory,
                        )
                    } catch (error: Throwable) {
                        return recoveryFailure(MediaStorePublishFailureCode.REOPEN_FAILED, error)
                    }
                }
            }
        }
        return MediaStorePendingRecoveryResult.Ready
    }

    private suspend fun publishLocked(
        request: MediaStorePublishRequest,
        destination: MediaDestination,
        initialSafeName: SafeOutputName,
        openSource: () -> InputStream,
        observer: MediaStorePublishObserver,
    ): MediaStorePublishResult {
        val context = currentCoroutineContext()
        val cancellationProbe = { context.ensureActive() }
        val occupiedNames = linkedSetOf<String>()
        var safeName = initialSafeName
        while (true) {
            cancellationProbe()
            val existing = try {
                resolver.findPublished(destination, safeName.displayName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return failed(MediaStorePublishFailureCode.LOOKUP_FAILED, error)
            }
            for (handle in existing) {
                val metadata = runCatching { resolver.metadata(handle) }.getOrNull() ?: continue
                if (metadata.byteLength != null && metadata.byteLength != request.expectedBytes) continue
                val evidence = try {
                    verifyTarget(handle, request, cancellationProbe)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    continue
                }
                return MediaStorePublishResult.AlreadyPublished(handle, metadata.actualDisplayName, evidence)
            }
            if (existing.isEmpty()) break
            occupiedNames += safeName.collisionKey
            safeName = namePolicy.choose(request.requestedDisplayName, request.stableIdentity, occupiedNames)
        }

        val pendingRequest = PendingMediaInsert(
            destination, safeName.displayName, request.mimeType, request.dateTakenEpochMillis,
        )
        try {
            cancellationProbe()
            observer.beforeInsert(pendingRequest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        val pending = try {
            resolver.insertPending(pendingRequest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return failed(MediaStorePublishFailureCode.INSERT_FAILED, error)
        } ?: return failed(
            MediaStorePublishFailureCode.INSERT_FAILED,
            category = MediaStorePublishFailureCategory.TRANSIENT_PROVIDER,
        )
        try {
            observer.afterInsert(pending)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { rollback(pending, MediaStorePublishFailureCode.COPY_FAILED, observer) }
            throw cancelled
        } catch (error: Throwable) {
            return rollback(pending, MediaStorePublishFailureCode.COPY_FAILED, observer, error)
        }

        val copy = try {
            copyAndVerifySource(pending, request, openSource, cancellationProbe)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { rollback(pending, MediaStorePublishFailureCode.COPY_FAILED, observer) }
            throw cancelled
        } catch (failure: PublishFailure) {
            return rollback(pending, failure.code, observer, failure.cause)
        } catch (error: Throwable) {
            return rollback(pending, MediaStorePublishFailureCode.COPY_FAILED, observer, error)
        }

        val metadata = try {
            resolver.metadata(pending)
        } catch (error: Throwable) {
            return rollback(pending, MediaStorePublishFailureCode.METADATA_FAILED, observer, error)
        }
        if (metadata.byteLength != null && metadata.byteLength != request.expectedBytes) {
            return rollback(pending, MediaStorePublishFailureCode.TARGET_LENGTH_MISMATCH, observer)
        }

        val target = try {
            verifyTarget(pending, request, cancellationProbe)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { rollback(pending, MediaStorePublishFailureCode.REOPEN_FAILED, observer) }
            throw cancelled
        } catch (failure: PublishFailure) {
            return rollback(pending, failure.code, observer, failure.cause)
        } catch (error: Throwable) {
            return rollback(pending, MediaStorePublishFailureCode.REOPEN_FAILED, observer, error)
        }
        if (copy != target) return rollback(pending, MediaStorePublishFailureCode.TARGET_HASH_MISMATCH, observer)

        val published = try {
            cancellationProbe()
            resolver.publish(pending)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { rollback(pending, MediaStorePublishFailureCode.PUBLISH_FAILED, observer) }
            throw cancelled
        } catch (error: Throwable) {
            return rollback(pending, MediaStorePublishFailureCode.PUBLISH_FAILED, observer, error)
        }
        if (!published) return rollback(
            pending,
            MediaStorePublishFailureCode.PUBLISH_FAILED,
            observer,
            category = MediaStorePublishFailureCategory.TRANSIENT_PROVIDER,
        )
        try {
            observer.afterSettled(pending, published = true)
        } catch (cancelled: CancellationException) {
            // The row is already public and must never be rolled back. The durable ATTACHED
            // marker deliberately remains so the next execution can verify and settle it.
            throw cancelled
        } catch (error: Throwable) {
            return failed(MediaStorePublishFailureCode.CLEANUP_FAILED, error)
        }
        return MediaStorePublishResult.Published(pending, metadata.actualDisplayName, target)
    }

    private fun copyAndVerifySource(
        handle: SafeMediaStoreHandle,
        request: MediaStorePublishRequest,
        openSource: () -> InputStream,
        cancellationProbe: () -> Unit,
    ): MediaStoreCopyEvidence {
        val input = try { openSource() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw PublishFailure(MediaStorePublishFailureCode.OPEN_SOURCE_FAILED, error)
        }
        input.use { source ->
            val output = try { resolver.openForWrite(handle) } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                throw PublishFailure(MediaStorePublishFailureCode.OPEN_WRITE_FAILED, error)
            }
            output.use { target ->
                val evidence = try {
                    copyWithDigest(source, target, cancellationProbe)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    throw PublishFailure(MediaStorePublishFailureCode.COPY_FAILED, error)
                }
                if (evidence.byteLength != request.expectedBytes || evidence.sha256 != request.expectedSha256) {
                    throw PublishFailure(MediaStorePublishFailureCode.SOURCE_EVIDENCE_MISMATCH)
                }
                return evidence
            }
        }
    }

    private fun verifyTarget(
        handle: SafeMediaStoreHandle,
        request: MediaStorePublishRequest,
        cancellationProbe: () -> Unit,
    ): MediaStoreCopyEvidence {
        val input = try { resolver.openForRead(handle) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw PublishFailure(MediaStorePublishFailureCode.REOPEN_FAILED, error)
        }
        val evidence = input.use { digest(it, cancellationProbe) }
        if (evidence.byteLength != request.expectedBytes) {
            throw PublishFailure(MediaStorePublishFailureCode.TARGET_LENGTH_MISMATCH)
        }
        if (evidence.sha256 != request.expectedSha256) {
            throw PublishFailure(MediaStorePublishFailureCode.TARGET_HASH_MISMATCH)
        }
        return evidence
    }

    private fun copyWithDigest(
        input: InputStream,
        output: OutputStream,
        cancellationProbe: () -> Unit,
    ): MediaStoreCopyEvidence {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(copyBufferBytes)
        var total = 0L
        var zeroReads = 0
        while (true) {
            cancellationProbe()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                if (++zeroReads >= MAX_ZERO_READS) throw IOException("Source repeatedly returned zero bytes")
                continue
            }
            zeroReads = 0
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            total = Math.addExact(total, count.toLong())
        }
        output.flush()
        return MediaStoreCopyEvidence(total, digest.digest().hex())
    }

    private fun digest(input: InputStream, cancellationProbe: () -> Unit): MediaStoreCopyEvidence {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(copyBufferBytes)
        var total = 0L
        var zeroReads = 0
        while (true) {
            cancellationProbe()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                if (++zeroReads >= MAX_ZERO_READS) throw IOException("Target repeatedly returned zero bytes")
                continue
            }
            zeroReads = 0
            digest.update(buffer, 0, count)
            total = Math.addExact(total, count.toLong())
        }
        return MediaStoreCopyEvidence(total, digest.digest().hex())
    }

    private suspend fun rollback(
        handle: SafeMediaStoreHandle,
        code: MediaStorePublishFailureCode,
        observer: MediaStorePublishObserver,
        error: Throwable? = null,
        category: MediaStorePublishFailureCategory? = null,
    ): MediaStorePublishResult = try {
        if (resolver.delete(handle)) {
            observer.afterSettled(handle, published = false)
            failed(code, error, category)
        } else {
            failed(
                MediaStorePublishFailureCode.CLEANUP_FAILED,
                category = MediaStorePublishFailureCategory.TRANSIENT_PROVIDER,
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cleanup: Throwable) {
        failed(MediaStorePublishFailureCode.CLEANUP_FAILED, cleanup)
    }

    private fun failed(
        code: MediaStorePublishFailureCode,
        error: Throwable? = null,
        category: MediaStorePublishFailureCategory? = null,
    ) = MediaStorePublishResult.Failed(code, category ?: error?.safeCategory() ?: code.defaultCategory)

    private fun recoveryFailure(
        code: MediaStorePublishFailureCode,
        error: Throwable,
    ) = MediaStorePendingRecoveryResult.Failed(code, error.safeCategory())

    private class PublishFailure(
        val code: MediaStorePublishFailureCode,
        cause: Throwable? = null,
    ) : IOException("MediaStore publish failed: ${code.name}", cause)

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val DEFAULT_BUFFER_BYTES = 64 * 1024
        const val MAX_ZERO_READS = 8
    }
}

/** Fixed stripes avoid an unbounded per-file lock map while closing the lookup/insert race. */
private object PublishMutexStripes {
    private val stripes = Array(64) { Mutex() }
    fun forKey(key: String): Mutex = stripes[(key.hashCode() and Int.MAX_VALUE) % stripes.size]
}

private val MediaStorePublishFailureCode.defaultCategory: MediaStorePublishFailureCategory
    get() = when (this) {
        MediaStorePublishFailureCode.SOURCE_EVIDENCE_MISMATCH,
        MediaStorePublishFailureCode.TARGET_LENGTH_MISMATCH,
        MediaStorePublishFailureCode.TARGET_HASH_MISMATCH,
        -> MediaStorePublishFailureCategory.INTEGRITY
        MediaStorePublishFailureCode.OPEN_SOURCE_FAILED -> MediaStorePublishFailureCategory.PERMANENT
        MediaStorePublishFailureCode.LOOKUP_FAILED,
        MediaStorePublishFailureCode.INSERT_FAILED,
        MediaStorePublishFailureCode.OPEN_WRITE_FAILED,
        MediaStorePublishFailureCode.COPY_FAILED,
        MediaStorePublishFailureCode.METADATA_FAILED,
        MediaStorePublishFailureCode.REOPEN_FAILED,
        MediaStorePublishFailureCode.PUBLISH_FAILED,
        MediaStorePublishFailureCode.CLEANUP_FAILED,
        -> MediaStorePublishFailureCategory.TRANSIENT_PROVIDER
    }

private fun Throwable.safeCategory(): MediaStorePublishFailureCategory {
    var current: Throwable? = this
    repeat(12) {
        when (current) {
            is SecurityException -> return MediaStorePublishFailureCategory.PERMISSION
            is SQLiteFullException -> return MediaStorePublishFailureCategory.STORAGE_FULL
            is DeadObjectException -> return MediaStorePublishFailureCategory.TRANSIENT_PROVIDER
            is ErrnoException -> if ((current as ErrnoException).errno == OsConstants.ENOSPC) {
                return MediaStorePublishFailureCategory.STORAGE_FULL
            }
        }
        current = current?.cause
    }
    return MediaStorePublishFailureCategory.TRANSIENT_PROVIDER
}

class AndroidMediaStoreResolver(private val contentResolver: ContentResolver) : MediaStoreResolver {
    override fun findPublished(
        destination: MediaDestination,
        displayName: String,
    ): List<SafeMediaStoreHandle> {
        val collection = destination.collectionUri()
        val projection = arrayOf(BaseColumns._ID)
        val path = destination.relativePath.trimEnd('/')
        val selection =
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?) AND " +
                "${MediaStore.MediaColumns.IS_PENDING}=0"
        return contentResolver.query(
            collection,
            projection,
            selection,
            arrayOf(displayName, path, "$path/"),
            null,
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(BaseColumns._ID)
            buildList {
                while (cursor.moveToNext()) {
                    add(SafeMediaStoreHandle.transient(ContentUris.withAppendedId(collection, cursor.getLong(idColumn)).toString()))
                }
            }
        }.orEmpty()
    }

    override fun findPending(
        destination: MediaDestination,
        displayName: String,
    ): List<SafeMediaStoreHandle> = findByPendingState(destination, displayName, pending = true)

    override fun state(handle: SafeMediaStoreHandle): MediaStoreItemState {
        val projection = arrayOf(MediaStore.MediaColumns.IS_PENDING)
        return contentResolver.query(handle.uri(), projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) MediaStoreItemState.MISSING
            else if (cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)) == 1) {
                MediaStoreItemState.PENDING
            } else {
                MediaStoreItemState.PUBLISHED
            }
        } ?: MediaStoreItemState.MISSING
    }

    private fun findByPendingState(
        destination: MediaDestination,
        displayName: String,
        pending: Boolean,
    ): List<SafeMediaStoreHandle> {
        val collection = destination.collectionUri()
        val path = destination.relativePath.trimEnd('/')
        val projection = arrayOf(BaseColumns._ID)
        val selection =
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?) AND " +
                "${MediaStore.MediaColumns.IS_PENDING}=?"
        return contentResolver.query(
            collection,
            projection,
            selection,
            arrayOf(displayName, path, "$path/", if (pending) "1" else "0"),
            null,
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(BaseColumns._ID)
            buildList {
                while (cursor.moveToNext()) {
                    add(SafeMediaStoreHandle.transient(ContentUris.withAppendedId(collection, cursor.getLong(idColumn)).toString()))
                }
            }
        }.orEmpty()
    }

    override fun insertPending(request: PendingMediaInsert): SafeMediaStoreHandle? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, request.displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, request.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, request.destination.relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (request.destination.collection != MediaStoreCollection.DOWNLOADS) {
                request.dateTakenEpochMillis?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
            }
        }
        return contentResolver.insert(request.destination.collectionUri(), values)
            ?.let { SafeMediaStoreHandle.transient(it.toString()) }
    }

    override fun openForWrite(handle: SafeMediaStoreHandle): OutputStream =
        contentResolver.openOutputStream(handle.uri(), "w")
            ?: throw IOException("MediaStore rejected write stream")

    override fun openForRead(handle: SafeMediaStoreHandle): InputStream =
        contentResolver.openInputStream(handle.uri())
            ?: throw IOException("MediaStore rejected read stream")

    override fun metadata(handle: SafeMediaStoreHandle): MediaStoreItemMetadata {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        return contentResolver.query(handle.uri(), projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("MediaStore item disappeared")
            val displayName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val size = if (cursor.isNull(sizeIndex)) null else cursor.getLong(sizeIndex)
            MediaStoreItemMetadata(displayName, size)
        } ?: throw IOException("MediaStore metadata unavailable")
    }

    override fun publish(handle: SafeMediaStoreHandle): Boolean = contentResolver.update(
        handle.uri(),
        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
        null,
        null,
    ) == 1

    override fun delete(handle: SafeMediaStoreHandle): Boolean =
        contentResolver.delete(handle.uri(), null, null) == 1

    private fun MediaDestination.collectionUri(): Uri = when (collection) {
        MediaStoreCollection.IMAGES -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaStoreCollection.VIDEOS -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaStoreCollection.DOWNLOADS -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    private fun SafeMediaStoreHandle.uri(): Uri = withTransientPlatformValue(Uri::parse)
}
