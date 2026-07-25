package com.wangzexiang.quncang.storage

import android.os.DeadObjectException
import android.os.RemoteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidProviderFailureClassificationTest {
    @Test fun binderDeathAndRemoteFailuresAreRetryableButPermissionAndMissingAreDistinct() {
        val fallback = DocumentFailureCode.METADATA_UNAVAILABLE
        assertEquals(
            DocumentFailureCode.PROVIDER_UNAVAILABLE,
            classifyAndroidDocumentFailure(IllegalStateException("provider died", DeadObjectException()), fallback),
        )
        assertEquals(
            DocumentFailureCode.PROVIDER_UNAVAILABLE,
            classifyAndroidDocumentFailure(IllegalStateException("remote", RemoteException()), fallback),
        )
        assertEquals(DocumentFailureCode.PERMISSION_DENIED, classifyAndroidDocumentFailure(SecurityException(), fallback))
        assertEquals(DocumentFailureCode.NOT_FOUND, classifyAndroidDocumentFailure(FileNotFoundException(), fallback))
        assertEquals(fallback, classifyAndroidDocumentFailure(IllegalStateException("bad metadata"), fallback))
    }
}
