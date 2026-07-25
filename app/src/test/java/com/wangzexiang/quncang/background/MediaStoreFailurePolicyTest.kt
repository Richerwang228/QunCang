package com.wangzexiang.quncang.background

import com.wangzexiang.quncang.storage.MediaStorePublishFailureCategory
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaStoreFailurePolicyTest {
    @Test fun storageAndPermissionPauseWithoutConsumingVerifiedTemp() {
        assertEquals(
            MediaStoreFailureDisposition.PAUSE_STORAGE,
            mediaStoreFailureDisposition(MediaStorePublishFailureCategory.STORAGE_FULL, 99),
        )
        assertEquals(
            MediaStoreFailureDisposition.PAUSE_PERMISSION,
            mediaStoreFailureDisposition(MediaStorePublishFailureCategory.PERMISSION, 99),
        )
    }

    @Test fun providerFailureRetriesOnlyWithinBound() {
        assertEquals(
            MediaStoreFailureDisposition.RETRY,
            mediaStoreFailureDisposition(MediaStorePublishFailureCategory.TRANSIENT_PROVIDER, 3),
        )
        assertEquals(
            MediaStoreFailureDisposition.FAIL,
            mediaStoreFailureDisposition(MediaStorePublishFailureCategory.TRANSIENT_PROVIDER, 4),
        )
    }

    @Test fun integrityAndPermanentFailuresAreTerminal() {
        assertEquals(
            MediaStoreFailureDisposition.FAIL,
            mediaStoreFailureDisposition(MediaStorePublishFailureCategory.INTEGRITY, 0),
        )
        assertEquals(
            MediaStoreFailureDisposition.FAIL,
            mediaStoreFailureDisposition(MediaStorePublishFailureCategory.PERMANENT, 0),
        )
    }
}
