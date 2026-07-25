package com.wangzexiang.quncang.storage

import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.provider.BaseColumns
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaStoreOutputStoreInstrumentedTest {
    @Test fun publishesVerifiedImageWithoutStorageOrPhotoLibraryPermissions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = java.util.Base64.getDecoder().decode(ONE_PIXEL_PNG)
        publishAndAssertMediaStoreRow(
            context = context,
            kind = MediaDestinationKind.PHOTO,
            extension = "png",
            mimeType = "image/png",
            bytes = bytes,
            expectedCollection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            expectedRelativePath = "Pictures/群藏",
            dateTakenEpochMillis = System.currentTimeMillis(),
        )

        assertNoBroadStoragePermissions(context)
    }

    @Test fun publishesVerifiedMp4ToMoviesCollectionAndClearsPendingState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = java.util.Base64.getDecoder().decode(ONE_FRAME_MP4)
        assertMp4FixtureIsStructurallyReadable(context, bytes)

        publishAndAssertMediaStoreRow(
            context = context,
            kind = MediaDestinationKind.VIDEO,
            extension = "mp4",
            mimeType = "video/mp4",
            bytes = bytes,
            expectedCollection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            expectedRelativePath = "Movies/群藏",
            dateTakenEpochMillis = System.currentTimeMillis(),
        )
    }

    @Test fun publishesVerifiedDocumentToDownloadsCollectionAndClearsPendingState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = "群藏 MediaStore document fixture\n".toByteArray(Charsets.UTF_8)

        publishAndAssertMediaStoreRow(
            context = context,
            kind = MediaDestinationKind.DOCUMENT,
            extension = "txt",
            mimeType = "text/plain",
            bytes = bytes,
            expectedCollection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            expectedRelativePath = "Download/群藏",
            dateTakenEpochMillis = null,
        )
    }

    private suspend fun publishAndAssertMediaStoreRow(
        context: Context,
        kind: MediaDestinationKind,
        extension: String,
        mimeType: String,
        bytes: ByteArray,
        expectedCollection: android.net.Uri,
        expectedRelativePath: String,
        dateTakenEpochMillis: Long?,
    ) {
        val resolver = AndroidMediaStoreResolver(context.contentResolver)
        val unique = System.nanoTime()
        var stateAfterInsert: MediaStoreItemState? = null
        var settledHandle: SafeMediaStoreHandle? = null
        var observerSawPublished: Boolean? = null
        val result = MediaStoreOutputStore(resolver).publish(
            request = MediaStorePublishRequest(
                kind = kind,
                requestedDisplayName = "quncang-test-$unique.$extension",
                stableIdentity = "instrumented:$unique:${sha256(bytes)}",
                mimeType = mimeType,
                expectedBytes = bytes.size.toLong(),
                expectedSha256 = sha256(bytes),
                dateTakenEpochMillis = dateTakenEpochMillis,
            ),
            observer = object : MediaStorePublishObserver {
                override suspend fun afterInsert(handle: SafeMediaStoreHandle) {
                    stateAfterInsert = resolver.state(handle)
                }

                override suspend fun afterSettled(handle: SafeMediaStoreHandle, published: Boolean) {
                    settledHandle = handle
                    observerSawPublished = published
                }
            },
        ) { ByteArrayInputStream(bytes) }

        assertTrue(result is MediaStorePublishResult.Published)
        result as MediaStorePublishResult.Published
        try {
            assertEquals(MediaStoreItemState.PENDING, stateAfterInsert)
            assertEquals(result.handle, settledHandle)
            assertEquals(true, observerSawPublished)
            assertEquals(MediaStoreItemState.PUBLISHED, resolver.state(result.handle))
            assertEquals(bytes.size.toLong(), result.evidence.byteLength)
            assertEquals(sha256(bytes), result.evidence.sha256)

            val uri = result.handle.withTransientPlatformValue(android.net.Uri::parse)
            assertEquals(expectedCollection.authority, uri.authority)
            assertEquals(expectedCollection.pathSegments, uri.pathSegments.dropLast(1))
            val id = ContentUris.parseId(uri)
            context.contentResolver.query(
                expectedCollection,
                arrayOf(
                    BaseColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.IS_PENDING,
                    MediaStore.MediaColumns.SIZE,
                ),
                "${BaseColumns._ID}=?",
                arrayOf(id.toString()),
                null,
            )!!.use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.count)
                assertEquals(id, cursor.getLong(cursor.getColumnIndexOrThrow(BaseColumns._ID)))
                assertEquals(result.actualDisplayName, cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)))
                assertEquals(mimeType, cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)))
                assertEquals(
                    expectedRelativePath,
                    cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)).trimEnd('/'),
                )
                assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)))
                assertEquals(bytes.size.toLong(), cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)))
            }

            val restored = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            assertArrayEquals(bytes, restored)
        } finally {
            assertTrue(resolver.delete(result.handle))
        }
    }

    private fun assertNoBroadStoragePermissions(context: Context) {
        val requested = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        ).requestedPermissions.orEmpty().toSet()
        assertFalse("android.permission.READ_EXTERNAL_STORAGE" in requested)
        assertFalse("android.permission.WRITE_EXTERNAL_STORAGE" in requested)
        assertFalse("android.permission.READ_MEDIA_IMAGES" in requested)
        assertFalse("android.permission.READ_MEDIA_VIDEO" in requested)
        assertFalse("android.permission.MANAGE_EXTERNAL_STORAGE" in requested)
    }

    private fun assertMp4FixtureIsStructurallyReadable(context: Context, bytes: ByteArray) {
        val fixture = File.createTempFile("quncang-one-frame-", ".mp4", context.cacheDir)
        try {
            fixture.writeBytes(bytes)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(fixture.absolutePath)
                assertTrue(extractor.trackCount > 0)
                assertTrue((0 until extractor.trackCount).any { index ->
                    extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)
                        ?.startsWith("video/") == true
                })
            } finally {
                extractor.release()
            }
        } finally {
            assertTrue(fixture.delete() || !fixture.exists())
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val ONE_PIXEL_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        // One 2x2 MPEG-4 video frame in an ISO BMFF container; generated with FFmpeg and
        // independently parsed by MediaExtractor before it is published to MediaStore.
        const val ONE_FRAME_MP4 =
            "AAAAHGZ0eXBpc29tAAACAGlzb21pc28ybXA0MQAAA0Ftb292AAAAbG12aGQAAAAAAAAAAAAAAAAAAAPoAAAD6AABAAABAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAACa3RyYWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAEAAAAAAAAD6AAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAgAAAAIAAAAAACRlZHRzAAAAHGVsc3QAAAAAAAAAAQAAA+gAAAAAAAEAAAAAAeNtZGlhAAAAIG1kaGQAAAAAAAAAAAAAAAAAAEAAAABAAFXEAAAAAAAtaGRscgAAAAAAAAAAdmlkZQAAAAAAAAAAAAAAAFZpZGVvSGFuZGxlcgAAAAGObWluZgAAABR2bWhkAAAAAQAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAABTnN0YmwAAADqc3RzZAAAAAAAAAABAAAA2m1wNHYAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAAgACAEgAAABIAAAAAAAAAAETTGF2YzYyLjI4LjEwMCBtcGVnNAAAAAAAAAAAAAAAAAAY//8AAABgZXNkcwAAAAADgICATwABAASAgIBBIBEAAAAAAw1AAAAAiAWAgIAvAAABsAEAAAG1iRMAAAEAAAABIADEjYgADQAUAFRjAAABskxhdmM2Mi4yOC4xMDAGgICAAQIAAAAQcGFzcAAAAAEAAAABAAAAFGJ0cnQAAAAAAAMNQAAAAIgAAAAYc3R0cwAAAAAAAAABAAAAAQAAQAAAAAAcc3RzYwAAAAAAAAABAAAAAQAAAAEAAAABAAAAFHN0c3oAAAAAAAAAEQAAAAEAAAAUc3RjbwAAAAAAAAABAAADbQAAAGJ1ZHRhAAAAWm1ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAG1kaXJhcHBsAAAAAAAAAAAAAAAALWlsc3QAAAAlqXRvbwAAAB1kYXRhAAAAAQAAAABMYXZmNjIuMTIuMTAwAAAACGZyZWUAAAAZbWRhdAAAAbMAEAcAAAG2FgsYKZt+"
    }
}
