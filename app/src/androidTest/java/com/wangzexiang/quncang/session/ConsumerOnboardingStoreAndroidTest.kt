package com.wangzexiang.quncang.session

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConsumerOnboardingStoreAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy {
        context.getSharedPreferences("consumer_onboarding_v1", Context.MODE_PRIVATE)
    }

    @Before
    @After
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @Test
    fun welcomeAndAccountConfirmationPersistWithoutStoringTelegramIdentity() {
        val first = ConsumerOnboardingStore(context)
        assertFalse(first.welcomeCompleted())
        assertFalse(first.accountConfirmed("account-hash"))
        assertEquals(null, first.confirmedAccountOrNull())

        assertTrue(first.completeWelcome())
        assertTrue(first.confirmAccount("account-hash"))

        val reopened = ConsumerOnboardingStore(context)
        assertTrue(reopened.welcomeCompleted())
        assertTrue(reopened.accountConfirmed("account-hash"))
        assertEquals("account-hash", reopened.confirmedAccountOrNull())
        assertFalse(reopened.accountConfirmed("different-account"))
        assertFalse(preferences.all.values.any { it.toString().contains("+8613800000000") })

        assertTrue(reopened.clearAccountConfirmation())
        assertFalse(reopened.accountConfirmed("account-hash"))
        assertEquals(null, reopened.confirmedAccountOrNull())
    }
}
