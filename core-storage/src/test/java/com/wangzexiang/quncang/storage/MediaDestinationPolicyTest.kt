package com.wangzexiang.quncang.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaDestinationPolicyTest {
    private val policy = MediaDestinationPolicy()

    @Test fun routesEachKindToTheConsumerFacingCollectionAndFolder() {
        assertEquals(
            MediaDestination(MediaStoreCollection.IMAGES, "Pictures/群藏"),
            policy.destination(MediaDestinationKind.PHOTO, "image/jpeg"),
        )
        assertEquals(
            MediaDestination(MediaStoreCollection.VIDEOS, "Movies/群藏"),
            policy.destination(MediaDestinationKind.VIDEO, "video/mp4"),
        )
        assertEquals(
            MediaDestination(MediaStoreCollection.DOWNLOADS, "Download/群藏"),
            policy.destination(MediaDestinationKind.DOCUMENT, "application/pdf"),
        )
    }

    @Test fun rejectsMediaWhoseMimeTypeDoesNotMatchItsCollection() {
        assertTrue(runCatching {
            policy.destination(MediaDestinationKind.PHOTO, "video/mp4")
        }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching {
            policy.destination(MediaDestinationKind.VIDEO, "application/octet-stream")
        }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching {
            policy.destination(MediaDestinationKind.DOCUMENT, "")
        }.exceptionOrNull() is IllegalArgumentException)
    }
}
