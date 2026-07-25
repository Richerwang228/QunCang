package com.wangzexiang.quncang.ui.auth

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Identifies the short-lived credentials accepted by the authentication wizard.
 *
 * This deliberately excludes phone numbers, email addresses and registration profile fields:
 * those are account inputs rather than authentication secrets and have different restoration
 * semantics in the UI.
 */
enum class AuthSensitiveStep {
    TELEGRAM_CODE,
    EMAIL_CODE,
    TWO_FACTOR_PASSWORD,
}

data class AuthSensitiveInputState(
    val activeStep: AuthSensitiveStep? = null,
    val value: String = "",
)

/**
 * Configuration-retained, process-local storage for one authentication credential at a time.
 *
 * There is intentionally no [androidx.lifecycle.SavedStateHandle], Context, file or preferences
 * dependency. Android may retain this ViewModel across a configuration change, while process
 * recreation constructs an empty instance. Moving to another auth step destroys the old value.
 */
class AuthSensitiveInputViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(AuthSensitiveInputState())
    val state: StateFlow<AuthSensitiveInputState> = mutableState.asStateFlow()

    fun enter(step: AuthSensitiveStep?) {
        if (mutableState.value.activeStep != step) {
            mutableState.value = AuthSensitiveInputState(activeStep = step)
        }
    }

    fun valueFor(step: AuthSensitiveStep): String =
        mutableState.value.takeIf { it.activeStep == step }?.value.orEmpty()

    fun update(step: AuthSensitiveStep, value: String) {
        mutableState.value = AuthSensitiveInputState(activeStep = step, value = value)
    }

    /** Returns the current value once and clears it before the caller can submit it. */
    fun consume(step: AuthSensitiveStep): String {
        val value = valueFor(step)
        clear()
        return value
    }

    fun clear() {
        mutableState.value = AuthSensitiveInputState()
    }

    override fun onCleared() {
        clear()
        super.onCleared()
    }
}
