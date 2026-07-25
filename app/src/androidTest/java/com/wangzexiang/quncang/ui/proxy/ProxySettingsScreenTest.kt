package com.wangzexiang.quncang.ui.proxy

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import com.wangzexiang.quncang.telegram.tdlib.TdlibProxyController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ProxySettingsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun systemBackWhileBusyIsConsumedAndExplained() {
        var normalBacks = 0
        var blockedBacks = 0
        val actions = ProxySettingsViewModel(TdlibProxyController(FakeEngine()))
        compose.setContent {
            ProxySettingsScreen(
                state = ProxySettingsUiState(loading = false, busy = true),
                actions = actions,
                onBack = { normalBacks++ },
                onBusyBack = { blockedBacks++ },
            )
        }

        compose.activityRule.scenario.onActivity {
            it.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
        assertEquals(1, blockedBacks)
        assertEquals(0, normalBacks)
    }

    private class FakeEngine : TelegramEngine {
        override val engineName = "fake"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        override val authorizationState = MutableStateFlow<AuthState>(AuthState.AwaitingPhoneNumber)
        override val updates = MutableSharedFlow<TelegramUpdate>()
        override suspend fun start() = Unit
        override suspend fun close() = Unit
        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            TelegramRequest.GetProxies -> TelegramResult.ProxyList(emptyList())
            else -> TelegramResult.Ok
        }
    }
}
