package com.wangzexiang.quncang.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import android.database.sqlite.SQLiteFullException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaStoreOutputStoreTest {
    @Test fun pendingCopyIsReopenedAndVerifiedBeforePublication() = runTest {
        val bytes = ByteArray(256 * 1024) { (it % 251).toByte() }
        val resolver = FakeMediaStoreResolver()
        val result = MediaStoreOutputStore(resolver).publish(request(bytes)) {
            ByteArrayInputStream(bytes)
        }

        assertTrue(result is MediaStorePublishResult.Published)
        result as MediaStorePublishResult.Published
        assertEquals("Pictures/群藏", resolver.lastInsert!!.destination.relativePath)
        assertEquals(MediaStoreCollection.IMAGES, resolver.lastInsert!!.destination.collection)
        assertEquals(1_700_000_000_000L, resolver.lastInsert!!.dateTakenEpochMillis)
        assertEquals(listOf("find", "insert", "write", "metadata", "read", "publish"), resolver.events)
        assertArrayEquals(bytes, resolver.bytes(result.handle))
        assertTrue(resolver.isPublished(result.handle))
        assertFalse(resolver.deleted)
    }

    @Test fun existingOwnedItemWithMatchingLengthAndHashIsIdempotent() = runTest {
        val bytes = "same media".encodeToByteArray()
        val resolver = FakeMediaStoreResolver().apply {
            seedPublished("photo.jpg", "Pictures/群藏", bytes)
            events.clear()
        }

        val result = MediaStoreOutputStore(resolver).publish(request(bytes)) {
            error("source must not be opened for an already-published item")
        }

        assertTrue("result=$result events=${resolver.events}", result is MediaStorePublishResult.AlreadyPublished)
        assertEquals(listOf("find", "metadata", "read"), resolver.events)
        assertEquals(0, resolver.insertCount)
    }

    @Test fun occupiedNameWithDifferentBytesGetsStableCollisionSuffix() = runTest {
        val expected = "wanted bytes".encodeToByteArray()
        val resolver = FakeMediaStoreResolver().apply {
            seedPublished("photo.jpg", "Pictures/群藏", "somebody else".encodeToByteArray())
        }

        val result = MediaStoreOutputStore(resolver).publish(request(expected)) {
            ByteArrayInputStream(expected)
        }

        assertTrue(result is MediaStorePublishResult.Published)
        val actualName = (result as MediaStorePublishResult.Published).actualDisplayName
        assertTrue(actualName.matches(Regex("photo-[0-9a-f]{8}\\.jpg")))
        assertEquals(1, resolver.insertCount)
    }

    @Test fun sourceEvidenceMismatchDeletesPendingItemWithoutPublishing() = runTest {
        val expected = "expected".encodeToByteArray()
        val actual = "different".encodeToByteArray()
        val resolver = FakeMediaStoreResolver()

        val result = MediaStoreOutputStore(resolver).publish(request(expected)) {
            ByteArrayInputStream(actual)
        }

        assertEquals(
            MediaStorePublishFailureCode.SOURCE_EVIDENCE_MISMATCH,
            (result as MediaStorePublishResult.Failed).code,
        )
        assertTrue(resolver.deleted)
        assertFalse(resolver.anyPublished())
    }

    @Test fun corruptReopenedTargetIsDeletedWithoutPublishing() = runTest {
        val bytes = "verified source".encodeToByteArray()
        val resolver = FakeMediaStoreResolver(corruptOnRead = true)

        val result = MediaStoreOutputStore(resolver).publish(request(bytes)) {
            ByteArrayInputStream(bytes)
        }

        assertEquals(
            MediaStorePublishFailureCode.TARGET_HASH_MISMATCH,
            (result as MediaStorePublishResult.Failed).code,
        )
        assertTrue(resolver.deleted)
        assertFalse(resolver.anyPublished())
    }

    @Test fun publishFailureRollsBackThePendingItem() = runTest {
        val bytes = "verified source".encodeToByteArray()
        val resolver = FakeMediaStoreResolver(failPublish = true)

        val result = MediaStoreOutputStore(resolver).publish(request(bytes)) {
            ByteArrayInputStream(bytes)
        }

        assertEquals(
            MediaStorePublishFailureCode.PUBLISH_FAILED,
            (result as MediaStorePublishResult.Failed).code,
        )
        assertTrue(resolver.deleted)
        assertFalse(resolver.anyPublished())
    }

    @Test fun unsafeRequestedNameIsSanitizedByTheSharedPolicy() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        val resolver = FakeMediaStoreResolver()

        MediaStoreOutputStore(resolver).publish(
            request(bytes).copy(requestedDisplayName = "../secret\u202egpj.exe/photo.jpg"),
        ) { ByteArrayInputStream(bytes) }

        val name = resolver.lastInsert!!.displayName
        assertFalse(name.contains('/'))
        assertFalse(name.contains('\u202e'))
        assertTrue(name.endsWith(".jpg"))
    }

    @Test fun concurrentStoresPublishIdenticalMediaOnlyOnce() = runBlocking {
        val bytes = ByteArray(256 * 1024) { (it % 241).toByte() }
        val resolver = FakeMediaStoreResolver()
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = async(Dispatchers.Default) {
            MediaStoreOutputStore(resolver).publish(request(bytes)) {
                BlockingInputStream(bytes, firstRead, release)
            }
        }
        assertTrue(firstRead.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.Default) {
            MediaStoreOutputStore(resolver).publish(request(bytes)) { ByteArrayInputStream(bytes) }
        }

        release.countDown()
        val results = listOf(first.await(), second.await())
        assertEquals(1, results.count { it is MediaStorePublishResult.Published })
        assertEquals(1, results.count { it is MediaStorePublishResult.AlreadyPublished })
        assertEquals(1, resolver.insertCount)
    }

    @Test fun cancellationDuringCopyDeletesPendingItemWithoutPublishing() = runBlocking {
        val bytes = ByteArray(256 * 1024) { (it % 239).toByte() }
        val resolver = FakeMediaStoreResolver()
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val publish = async(Dispatchers.Default) {
            MediaStoreOutputStore(resolver).publish(request(bytes)) {
                BlockingInputStream(bytes, firstRead, release)
            }
        }
        assertTrue(firstRead.await(5, TimeUnit.SECONDS))
        publish.cancel()
        release.countDown()
        publish.join()

        assertTrue(resolver.deleted)
        assertFalse(resolver.anyPublished())
    }

    @Test fun unattachedCrashMarkerDeletesExactHiddenPendingBeforeRetry() = runTest {
        val bytes = "crash recovery".encodeToByteArray()
        val resolver = FakeMediaStoreResolver()
        resolver.seedPending("photo.jpg", "Pictures/群藏", bytes)

        val recovered = MediaStoreOutputStore(resolver).recoverPending(
            MediaDestination(MediaStoreCollection.IMAGES, "Pictures/群藏"),
            "photo.jpg",
            bytes.size.toLong(),
            sha256(bytes),
        )

        assertEquals(MediaStorePendingRecoveryResult.Ready, recovered)
        assertTrue(resolver.deleted)
        assertFalse(resolver.hasPending())
    }

    @Test fun attachedPublishedCrashMarkerIsVerifiedAndNeverDeleted() = runTest {
        val bytes = "already committed".encodeToByteArray()
        val resolver = FakeMediaStoreResolver()
        val handle = resolver.seedPublished("photo.jpg", "Pictures/群藏", bytes)

        val recovered = MediaStoreOutputStore(resolver).recoverPending(
            MediaDestination(MediaStoreCollection.IMAGES, "Pictures/群藏"),
            "photo.jpg",
            bytes.size.toLong(),
            sha256(bytes),
            attached = handle,
        )

        assertEquals(MediaStorePendingRecoveryResult.Ready, recovered)
        assertFalse(resolver.deleted)
        assertTrue(resolver.isPublished(handle))
    }

    @Test fun storageFullDuringWriteIsSafelyClassifiedAndRolledBack() = runTest {
        val bytes = "no space".encodeToByteArray()
        val resolver = FakeMediaStoreResolver(writeFailure = SQLiteFullException("full"))

        val result = MediaStoreOutputStore(resolver).publish(request(bytes)) { ByteArrayInputStream(bytes) }

        result as MediaStorePublishResult.Failed
        assertEquals(MediaStorePublishFailureCategory.STORAGE_FULL, result.category)
        assertTrue(resolver.deleted)
    }

    @Test fun permissionFailureDuringInsertIsSafelyClassified() = runTest {
        val bytes = "permission".encodeToByteArray()
        val resolver = FakeMediaStoreResolver(insertFailure = SecurityException("denied"))

        val result = MediaStoreOutputStore(resolver).publish(request(bytes)) { ByteArrayInputStream(bytes) }

        result as MediaStorePublishResult.Failed
        assertEquals(MediaStorePublishFailureCategory.PERMISSION, result.category)
        assertEquals(0, resolver.insertCount)
    }

    @Test fun cancellationFromSourceIsRethrownAfterPendingRollback() = runBlocking {
        val bytes = "cancel me".encodeToByteArray()
        val resolver = FakeMediaStoreResolver()

        val error = runCatching {
            MediaStoreOutputStore(resolver).publish(request(bytes)) {
                throw CancellationException("expected test cancellation")
            }
        }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertTrue(resolver.deleted)
        assertFalse(resolver.anyPublished())
    }

    private fun request(bytes: ByteArray) = MediaStorePublishRequest(
        kind = MediaDestinationKind.PHOTO,
        requestedDisplayName = "photo.jpg",
        stableIdentity = "account:job:chat:message:${sha256(bytes)}",
        mimeType = "image/jpeg",
        expectedBytes = bytes.size.toLong(),
        expectedSha256 = sha256(bytes),
        dateTakenEpochMillis = 1_700_000_000_000L,
    )
}

private class BlockingInputStream(
    private val bytes: ByteArray,
    private val blocked: CountDownLatch,
    private val release: CountDownLatch,
) : InputStream() {
    private var position = 0
    private var didBlock = false

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (position >= bytes.size) return -1
        if (position > 0 && !didBlock) {
            didBlock = true
            blocked.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val count = minOf(length, 64 * 1024, bytes.size - position)
        bytes.copyInto(target, offset, position, position + count)
        position += count
        return count
    }
}

private class FakeMediaStoreResolver(
    private val corruptOnRead: Boolean = false,
    private val failPublish: Boolean = false,
    private val insertFailure: Throwable? = null,
    private val writeFailure: Throwable? = null,
) : MediaStoreResolver {
    private data class Entry(
        val name: String,
        val path: String,
        val bytes: ByteArrayOutputStream = ByteArrayOutputStream(),
        var published: Boolean = false,
    )

    val events = mutableListOf<String>()
    var lastInsert: PendingMediaInsert? = null
    var insertCount = 0
    var deleted = false
    private val entries = linkedMapOf<SafeMediaStoreHandle, Entry>()
    private var nextId = 1

    override fun findPublished(destination: MediaDestination, displayName: String): List<SafeMediaStoreHandle> {
        events += "find"
        return entries.filterValues {
            it.published && it.name == displayName && it.path == destination.relativePath
        }.keys.toList()
    }

    override fun findPending(destination: MediaDestination, displayName: String): List<SafeMediaStoreHandle> =
        entries.filterValues {
            !it.published && it.name == displayName && it.path == destination.relativePath
        }.keys.toList()

    override fun state(handle: SafeMediaStoreHandle): MediaStoreItemState = entries[handle]?.let {
        if (it.published) MediaStoreItemState.PUBLISHED else MediaStoreItemState.PENDING
    } ?: MediaStoreItemState.MISSING

    override fun insertPending(request: PendingMediaInsert): SafeMediaStoreHandle? {
        events += "insert"
        insertFailure?.let { throw it }
        insertCount++
        lastInsert = request
        return SafeMediaStoreHandle.transient("content://test/${nextId++}").also {
            entries[it] = Entry(request.displayName, request.destination.relativePath)
        }
    }

    override fun openForWrite(handle: SafeMediaStoreHandle): OutputStream {
        events += "write"
        writeFailure?.let { throw it }
        return entries.getValue(handle).bytes
    }

    override fun openForRead(handle: SafeMediaStoreHandle): InputStream {
        events += "read"
        val bytes = entries.getValue(handle).bytes.toByteArray()
        return ByteArrayInputStream(if (corruptOnRead && bytes.isNotEmpty()) bytes.copyOf().also { it[0]++ } else bytes)
    }

    override fun metadata(handle: SafeMediaStoreHandle): MediaStoreItemMetadata {
        events += "metadata"
        val entry = entries.getValue(handle)
        return MediaStoreItemMetadata(entry.name, entry.bytes.size().toLong())
    }

    override fun publish(handle: SafeMediaStoreHandle): Boolean {
        events += "publish"
        if (failPublish) return false
        entries.getValue(handle).published = true
        return true
    }

    override fun delete(handle: SafeMediaStoreHandle): Boolean {
        events += "delete"
        deleted = true
        return entries.remove(handle) != null
    }

    fun seedPublished(name: String, path: String, bytes: ByteArray): SafeMediaStoreHandle {
        val handle = SafeMediaStoreHandle.transient("content://test/${nextId++}")
        entries[handle] = Entry(name, path).also {
            it.bytes.write(bytes)
            it.published = true
        }
        return handle
    }

    fun seedPending(name: String, path: String, bytes: ByteArray): SafeMediaStoreHandle {
        val handle = SafeMediaStoreHandle.transient("content://test/${nextId++}")
        entries[handle] = Entry(name, path).also { it.bytes.write(bytes) }
        return handle
    }

    fun bytes(handle: SafeMediaStoreHandle): ByteArray = entries.getValue(handle).bytes.toByteArray()
    fun isPublished(handle: SafeMediaStoreHandle): Boolean = entries.getValue(handle).published
    fun anyPublished(): Boolean = entries.values.any { it.published }
    fun hasPending(): Boolean = entries.values.any { !it.published }
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }
