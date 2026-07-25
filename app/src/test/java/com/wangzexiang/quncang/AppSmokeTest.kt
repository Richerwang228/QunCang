package com.wangzexiang.quncang

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSmokeTest {
    @Test
    fun appIdentityAndMinimumVersionAreStable() {
        assertEquals("群藏", AppInfo.DISPLAY_NAME)
        assertEquals("com.wangzexiang.quncang", BuildConfig.APPLICATION_ID)
        assertEquals(29, AppInfo.MINIMUM_SUPPORTED_ANDROID_API)
        assertTrue(AppInfo.DISPLAY_NAME.isNotBlank())
    }
}
