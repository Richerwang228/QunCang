package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramProxy
import com.wangzexiang.quncang.telegram.api.TelegramProxySummary
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult

/** Small typed facade over TDLib's mature proxy API. It is valid before Telegram authorization. */
class TdlibProxyController(
    private val engine: TelegramEngine,
) {
    suspend fun list(): List<TelegramProxySummary> =
        (engine.execute(TelegramRequest.GetProxies) as TelegramResult.ProxyList).proxies

    /** Tests first so an invalid endpoint never becomes the active connection route. */
    suspend fun testAndAdd(proxy: TelegramProxy): ProxyActivation {
        val latency = (engine.execute(TelegramRequest.PingProxy(proxy)) as TelegramResult.ProxyPing).seconds
        val added = (engine.execute(TelegramRequest.AddProxy(proxy, enable = true)) as TelegramResult.ProxyAdded).proxy
        return ProxyActivation(added, latency)
    }

    suspend fun useDirectConnection(): Double {
        // Keep the known-working proxy active while probing direct connectivity.
        val latency = (engine.execute(TelegramRequest.PingProxy(null)) as TelegramResult.ProxyPing).seconds
        engine.execute(TelegramRequest.DisableProxy)
        return latency
    }

    suspend fun enable(proxyId: Int) {
        engine.execute(TelegramRequest.EnableProxy(proxyId))
    }

    suspend fun disable() {
        engine.execute(TelegramRequest.DisableProxy)
    }

    suspend fun remove(proxyId: Int) {
        engine.execute(TelegramRequest.RemoveProxy(proxyId))
    }
}

data class ProxyActivation(
    val proxy: TelegramProxySummary,
    val latencySeconds: Double,
)
