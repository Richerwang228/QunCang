package com.wangzexiang.quncang.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveDownloadPreferenceStoreAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ArchiveDownloadPreferenceStore(context)

    @After fun clear() {
        store.clearForTest()
    }

    @Test fun defaultsToWifiAndCharging() {
        assertEquals(
            ArchiveDownloadPreferences(NetworkPolicy.UNMETERED, requiresCharging = true),
            store.read(),
        )
    }

    @Test fun persistsBothUserChoices() {
        assertTrue(store.write(ArchiveDownloadPreferences(NetworkPolicy.ANY, requiresCharging = false)))
        assertEquals(
            ArchiveDownloadPreferences(NetworkPolicy.ANY, requiresCharging = false),
            ArchiveDownloadPreferenceStore(context).read(),
        )
    }
}
