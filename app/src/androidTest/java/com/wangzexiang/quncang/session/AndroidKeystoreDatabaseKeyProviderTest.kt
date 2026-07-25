package com.wangzexiang.quncang.session

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials
import java.security.KeyStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreDatabaseKeyProviderTest {
    @Test
    fun randomDatabaseKeyIsRestoredWhilePreferencesContainOnlyWrappedMaterial() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = System.nanoTime().toString()
        val alias = "telegram_archiver_test_$suffix"
        val preferencesName = "telegram_archiver_test_prefs_$suffix"
        try {
            val first = AndroidKeystoreDatabaseKeyProvider(context, alias, preferencesName).loadOrCreate()
            val second = AndroidKeystoreDatabaseKeyProvider(context, alias, preferencesName).loadOrCreate()

            assertEquals(32, first.size)
            assertArrayEquals(first, second)
            val rawBase64 = Base64.encodeToString(first, Base64.NO_WRAP)
            val storedValues = context.getSharedPreferences(preferencesName, 0).all.values.map { it.toString() }
            assertFalse(storedValues.isEmpty())
            assertFalse(storedValues.any { it == rawBase64 || it.contains(rawBase64) })

            val provider = AndroidKeystoreDatabaseKeyProvider(context, alias, preferencesName)
            provider.clear()
            val replacement = provider.loadOrCreate()
            assertFalse(first.contentEquals(replacement))
        } finally {
            context.deleteSharedPreferences(preferencesName)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    @Test
    fun parametersProviderClearsTemporaryRawKeyAfterCopyingIt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val raw = ByteArray(32) { 9 }
        val parameters = AndroidTdlibParametersProvider(
            context,
            DatabaseEncryptionKeyProvider { raw },
        ).create(TelegramApiCredentials(12345, "test-hash"))

        assertEquals(true, raw.all { it == 0.toByte() })
        assertEquals(true, parameters.databaseEncryptionKeyCopy().all { it == 9.toByte() })
        parameters.destroy()
    }
}
