package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramProxy
import com.wangzexiang.quncang.telegram.api.TelegramProxyCredentials
import com.wangzexiang.quncang.telegram.api.TelegramProxyKind
import com.wangzexiang.quncang.telegram.api.TelegramProxySummary
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibProxyControllerTest {
    @Test fun testsBeforeEnablingAndSupportsDirectDisableAndDelete() = runTest {
        val engine = FakeProxyEngine()
        val controller = TdlibProxyController(engine)
        val proxy = TelegramProxy(
            "proxy.example.com", 1080,
            TelegramProxyCredentials.Socks5("", ""),
        )

        val activated = controller.testAndAdd(proxy)
        assertEquals(0.2, activated.latencySeconds, 0.0)
        assertTrue(engine.requests[0] is TelegramRequest.PingProxy)
        assertTrue(engine.requests[1] is TelegramRequest.AddProxy)

        controller.useDirectConnection()
        controller.remove(9)
        assertTrue(engine.requests[2] is TelegramRequest.PingProxy)
        assertEquals(TelegramRequest.DisableProxy, engine.requests[3])
        assertEquals(TelegramRequest.RemoveProxy(9), engine.requests[4])
    }

    @Test fun failedDirectPingKeepsCurrentProxyEnabled() = runTest {
        val engine = FakeProxyEngine(failPing = true)

        runCatching { TdlibProxyController(engine).useDirectConnection() }

        assertEquals(1, engine.requests.size)
        assertTrue(engine.requests.single() is TelegramRequest.PingProxy)
    }

    @Test fun failedPingNeverAddsOrEnablesProxy() = runTest {
        val engine = FakeProxyEngine(failPing = true)
        val controller = TdlibProxyController(engine)
        val proxy = TelegramProxy(
            "proxy.example.com", 443,
            TelegramProxyCredentials.MtProto("0123456789abcdef0123456789abcdef"),
        )

        runCatching { controller.testAndAdd(proxy) }

        assertEquals(1, engine.requests.size)
        assertTrue(engine.requests.single() is TelegramRequest.PingProxy)
    }

    private class FakeProxyEngine(private val failPing: Boolean = false) : TelegramEngine {
        override val engineName = "fake"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        override val authorizationState = MutableStateFlow<AuthState>(AuthState.AwaitingPhoneNumber)
        override val updates = MutableSharedFlow<TelegramUpdate>()
        val requests = mutableListOf<TelegramRequest>()

        override suspend fun start() = Unit
        override suspend fun execute(request: TelegramRequest): TelegramResult {
            requests += request
            return when (request) {
                is TelegramRequest.PingProxy -> if (failPing) throw TelegramRequestException(400) else TelegramResult.ProxyPing(0.2)
                is TelegramRequest.AddProxy -> TelegramResult.ProxyAdded(
                    TelegramProxySummary(9, "proxy.example.com", 1080, TelegramProxyKind.SOCKS5, true),
                )
                else -> TelegramResult.Ok
            }
        }
        override suspend fun close() = Unit
    }
}
