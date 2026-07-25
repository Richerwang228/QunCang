package com.wangzexiang.quncang.telegram.tdlib

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramValue
import kotlinx.coroutines.runBlocking
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TdlibJniSmokeTest {
    @Test
    fun getOptionVersionUsesPackagedJni() = runBlocking {
        val engine = TdlibModule.createEngine()
        engine.start()
        try {
            assertEquals(0, Client.execute(TdApi.GetLogVerbosityLevel()).verbosityLevel)
            val result = engine.execute(TelegramRequest.GetOption("version"))
            assertTrue(result is TelegramResult.Option)
            result as TelegramResult.Option
            assertEquals("version", result.name)
            assertEquals("1.8.66", (result.value as TelegramValue.Text).value)
        } finally {
            engine.close()
        }
    }
}
