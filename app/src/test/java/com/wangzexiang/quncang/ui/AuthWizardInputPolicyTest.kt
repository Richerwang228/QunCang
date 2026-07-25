package com.wangzexiang.quncang.ui

import androidx.compose.ui.text.input.KeyboardType
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthWizardInputPolicyTest {
    @Test
    fun twoFactorPasswordUsesPasswordKeyboard() {
        assertEquals(KeyboardType.Password, TwoFactorPasswordKeyboardOptions.keyboardType)
    }
}
