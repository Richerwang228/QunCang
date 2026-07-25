package com.wangzexiang.quncang.background

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExportNotificationIsolationInstrumentedTest {
    @Test fun collidingJavaHashesStillProduceIsolatedNotificationActions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val first = ExportNotification.running(context, "account", "Aa", generation = 7)
        val second = ExportNotification.running(context, "account", "BB", generation = 7)

        assertNotEquals(ExportNotification.notificationId("Aa"), ExportNotification.notificationId("BB"))
        assertNotEquals(first.actions[0].actionIntent, second.actions[0].actionIntent)
        assertNotEquals(first.actions[1].actionIntent, second.actions[1].actionIntent)
        assertNotEquals(first.actions[0].actionIntent, first.actions[1].actionIntent)
        // Rebuilding the same notification yields the same stable identities, which allows
        // an intentional generation update without accumulating orphaned PendingIntents.
        val rebuilt = ExportNotification.running(context, "account", "Aa", generation = 7)
        assertEquals(first.actions[0].actionIntent, rebuilt.actions[0].actionIntent)
        assertEquals(first.actions[1].actionIntent, rebuilt.actions[1].actionIntent)
    }
}
