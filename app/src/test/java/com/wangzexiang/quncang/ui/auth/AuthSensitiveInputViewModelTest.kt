package com.wangzexiang.quncang.ui.auth

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthSensitiveInputViewModelTest {
    @Test
    fun valueIsRetainedOnlyWhileTheSameSensitiveStepIsActive() {
        val inputs = AuthSensitiveInputViewModel()

        inputs.update(AuthSensitiveStep.TELEGRAM_CODE, "12345")
        inputs.enter(AuthSensitiveStep.TELEGRAM_CODE)
        assertEquals("12345", inputs.valueFor(AuthSensitiveStep.TELEGRAM_CODE))

        inputs.enter(AuthSensitiveStep.TWO_FACTOR_PASSWORD)
        assertEquals("", inputs.valueFor(AuthSensitiveStep.TELEGRAM_CODE))
        assertEquals("", inputs.valueFor(AuthSensitiveStep.TWO_FACTOR_PASSWORD))
    }

    @Test
    fun consumeClearsBeforeReturningCredentialForSubmission() {
        val inputs = AuthSensitiveInputViewModel()
        inputs.update(AuthSensitiveStep.EMAIL_CODE, "654321")

        assertEquals("654321", inputs.consume(AuthSensitiveStep.EMAIL_CODE))
        assertEquals(AuthSensitiveInputState(), inputs.state.value)
        assertEquals("", inputs.consume(AuthSensitiveStep.EMAIL_CODE))
    }

    @Test
    fun resendNavigationOrRestartCanExplicitlyClearEverySensitiveStep() {
        AuthSensitiveStep.entries.forEach { step ->
            val inputs = AuthSensitiveInputViewModel()
            inputs.update(step, "secret")

            inputs.clear()

            assertEquals(AuthSensitiveInputState(), inputs.state.value)
            assertEquals("", inputs.valueFor(step))
        }
    }

    @Test
    fun processReconstructionStartsEmpty() {
        val oldProcessInstance = AuthSensitiveInputViewModel()
        oldProcessInstance.update(AuthSensitiveStep.TWO_FACTOR_PASSWORD, "top-secret")

        val reconstructedInstance = AuthSensitiveInputViewModel()

        assertEquals(AuthSensitiveInputState(), reconstructedInstance.state.value)
        assertEquals("", reconstructedInstance.valueFor(AuthSensitiveStep.TWO_FACTOR_PASSWORD))
    }

    @Test
    fun viewModelHasNoSavedStateHandleOrPersistenceDependency() {
        val constructors = AuthSensitiveInputViewModel::class.java.declaredConstructors

        assertTrue(constructors.any { it.parameterCount == 0 })
        assertFalse(
            constructors.any { constructor ->
                constructor.parameterTypes.any { SavedStateHandle::class.java.isAssignableFrom(it) }
            },
        )
        assertTrue(
            AuthSensitiveInputViewModel::class.java.declaredFields.none { field ->
                SavedStateHandle::class.java.isAssignableFrom(field.type) ||
                    android.content.Context::class.java.isAssignableFrom(field.type)
            },
        )
    }
}
