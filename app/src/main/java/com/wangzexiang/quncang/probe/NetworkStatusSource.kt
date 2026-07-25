package com.wangzexiang.quncang.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface NetworkStatusSource : AutoCloseable {
    val isOnline: StateFlow<Boolean>
    override fun close() = Unit
}

class AndroidNetworkStatusSource(context: Context) : NetworkStatusSource {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val mutableIsOnline = MutableStateFlow(currentStatus())
    override val isOnline: StateFlow<Boolean> = mutableIsOnline.asStateFlow()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
    }

    init {
        manager.registerDefaultNetworkCallback(callback)
    }

    override fun close() {
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    private fun refresh() {
        mutableIsOnline.value = currentStatus()
    }

    private fun currentStatus(): Boolean {
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
