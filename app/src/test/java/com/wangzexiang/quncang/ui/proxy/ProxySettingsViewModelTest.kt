package com.wangzexiang.quncang.ui.proxy

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramProxy
import com.wangzexiang.quncang.telegram.api.TelegramProxyCredentials
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import com.wangzexiang.quncang.telegram.tdlib.TdlibProxyController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProxySettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun tdlibServerFailureIsClassifiedAsTemporaryServiceFailure() = runTest(dispatcher) {
        val engine = FailingProxyEngine()
        val viewModel = ProxySettingsViewModel(TdlibProxyController(engine))
        advanceUntilIdle()
        engine.failPing = true

        viewModel.activate(
            TelegramProxy(
                "proxy.example.com",
                443,
                TelegramProxyCredentials.Socks5("", ""),
            ),
        )
        advanceUntilIdle()

        assertEquals("网络或 Telegram 服务暂时不可用，请稍后重试。", viewModel.state.value.message)
        assertEquals(true, viewModel.state.value.messageIsError)
    }

    private class FailingProxyEngine : TelegramEngine {
        override val engineName = "fake"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        override val authorizationState = MutableStateFlow<AuthState>(AuthState.AwaitingPhoneNumber)
        override val updates = MutableSharedFlow<TelegramUpdate>()
        var failPing = false

        override suspend fun start() = Unit
        override suspend fun close() = Unit

        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            TelegramRequest.GetProxies -> TelegramResult.ProxyList(emptyList())
            is TelegramRequest.PingProxy -> if (failPing) throw TelegramRequestException(503) else TelegramResult.ProxyPing(0.1)
            else -> TelegramResult.Ok
        }
    }
}
