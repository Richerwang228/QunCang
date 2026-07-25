package com.wangzexiang.quncang

import android.content.Intent
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.ViewModelProvider
import com.wangzexiang.quncang.ui.quicksave.TelegramShareInbox
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivitySecurityTest {
    @Test
    fun productionColdStartCreatesOneSavedStateBackedShareInbox() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val first = ViewModelProvider(activity)[TelegramShareInbox::class.java]
                val second = ViewModelProvider(activity)[TelegramShareInbox::class.java]

                assertSame(first, second)
                assertNull(first.pending.value)
            }
        }
    }

    @Test
    fun screenshotsAndRecentTaskPreviewsAreBlocked() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val flags = activity.window.attributes.flags
                assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
    }

    @Test
    fun shareTargetAcceptsPlainTextButNotStreamsOrMultipleFiles() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        fun resolvesToMain(intent: Intent): Boolean = context.packageManager
            .queryIntentActivities(intent.setPackage(context.packageName), PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo.name == MainActivity::class.java.name }

        assertTrue(resolvesToMain(Intent(Intent.ACTION_SEND).setType("text/plain")))
        org.junit.Assert.assertFalse(resolvesToMain(Intent(Intent.ACTION_SEND).setType("image/jpeg")))
        org.junit.Assert.assertFalse(resolvesToMain(Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")))
    }

    @Test
    fun activityRecreationDoesNotEnqueueTheLaunchShareTwice() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val launch = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "https://t.me/example_channel/42")
        var firstId: Long? = null
        var firstInbox: TelegramShareInbox? = null

        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            scenario.onActivity { activity ->
                firstInbox = ViewModelProvider(activity)[TelegramShareInbox::class.java]
                firstId = firstInbox?.pending?.value?.eventId
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                val recreatedInbox = ViewModelProvider(activity)[TelegramShareInbox::class.java]
                val recreatedId = recreatedInbox.pending.value?.eventId
                assertSame(firstInbox, recreatedInbox)
                org.junit.Assert.assertEquals(firstId, recreatedId)
            }
        }
        assertTrue(firstId != null)
    }
}
