package com.wangzexiang.quncang.ui.auth

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuthSensitiveInputLifecycleInstrumentedTest {
    @Test
    fun configurationRecreationRetainsMemoryButFreshProcessModelStartsEmpty() {
        lateinit var beforeRecreation: AuthSensitiveInputViewModel
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                beforeRecreation = ViewModelProvider(activity)[AuthSensitiveInputViewModel::class.java]
                beforeRecreation.update(AuthSensitiveStep.TELEGRAM_CODE, "12345")
            }

            scenario.recreate()

            scenario.onActivity { recreatedActivity ->
                val afterRecreation =
                    ViewModelProvider(recreatedActivity)[AuthSensitiveInputViewModel::class.java]
                assertSame(beforeRecreation, afterRecreation)
                assertEquals("12345", afterRecreation.valueFor(AuthSensitiveStep.TELEGRAM_CODE))
                afterRecreation.clear()
            }
        }

        // Process death creates a new ViewModelStore and therefore a new model. This constructor
        // has no SavedStateHandle or persistence dependency, so no credential can be restored.
        assertEquals(
            "",
            AuthSensitiveInputViewModel().valueFor(AuthSensitiveStep.TELEGRAM_CODE),
        )
    }
}
