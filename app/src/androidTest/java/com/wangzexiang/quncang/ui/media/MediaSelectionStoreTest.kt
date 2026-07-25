package com.wangzexiang.quncang.ui.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.telegram.api.MediaBrowserFilter
import com.wangzexiang.quncang.telegram.api.MediaBrowserKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

@RunWith(AndroidJUnit4::class)
class MediaSelectionStoreTest {
    @Test fun selectionSurvivesRecreationIsAccountIsolatedAndExpiresAfterTwentyFourHours() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var now = 1_800_000_000_000L
        val chatId = -System.nanoTime()
        val account = "account-secret-${System.nanoTime()}"
        val seed = MediaBrowserKey(chatId, 77)
        val value = RestoredMediaSelection(
            chatId,
            MediaBrowserFilter.VIDEO,
            setOf(seed, MediaBrowserKey(chatId, 88)),
            mapOf(999L to seed),
        )
        val first = AndroidMediaSelectionStore(context) { now }
        try {
            first.write(account, value)
            val recreated = AndroidMediaSelectionStore(context) { now }
            assertEquals(value, recreated.read(account, chatId))
            assertNull(recreated.read("another-account", chatId))

            val raw = context.getSharedPreferences("media_browser_selection_v1", Context.MODE_PRIVATE).all.toString()
            assertFalse(raw.contains(account))
            assertFalse(raw.contains(chatId.toString()))
            assertFalse(raw.contains("77"))

            now += 24L * 60 * 60 * 1000 + 1
            assertNull(recreated.read(account, chatId))
            assertTrue(context.getSharedPreferences("media_browser_selection_v1", Context.MODE_PRIVATE).all
                .keys.none { it.contains(account) })
        } finally {
            first.clear(account, chatId)
        }
    }

    @Test fun corruptedWrappedKeyAndMissingAliasResetSafelyAndAllowWritingAgain() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val chatId = -System.nanoTime()
        val account = "recover-${System.nanoTime()}"
        val value = RestoredMediaSelection(chatId, MediaBrowserFilter.PHOTO, setOf(MediaBrowserKey(chatId, 9)))
        val store = AndroidMediaSelectionStore(context)
        try {
            store.write(account, value)
            context.getSharedPreferences("media_browser_selection_key_material_v1", Context.MODE_PRIVATE)
                .edit().putString("wrapped_key", "AA").putString("wrapping_iv", "AA").commit()
            assertNull(store.read(account, chatId))
            store.write(account, value)
            assertEquals(value, store.read(account, chatId))

            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .deleteEntry("media_browser_selection_wrapping_v1")
            assertNull(store.read(account, chatId))
            store.write(account, value)
            assertEquals(value, store.read(account, chatId))
        } finally {
            store.clear(account, chatId)
        }
    }
}
