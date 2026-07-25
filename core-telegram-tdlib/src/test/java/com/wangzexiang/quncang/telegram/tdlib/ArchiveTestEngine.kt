package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

internal class ArchiveTestEngine(
    var responder: suspend (TelegramRequest) -> TelegramResult,
) : TelegramEngine {
    override val engineName = "test"
    override val lifecycleState: StateFlow<EngineLifecycleState> =
        MutableStateFlow(EngineLifecycleState.Running)
    override val authorizationState: StateFlow<AuthState> = MutableStateFlow(AuthState.Ready)
    private val mutableUpdates = MutableSharedFlow<TelegramUpdate>(extraBufferCapacity = 64)
    override val updates: SharedFlow<TelegramUpdate> = mutableUpdates
    val requests = mutableListOf<TelegramRequest>()

    override suspend fun start() = Unit
    override suspend fun execute(request: TelegramRequest): TelegramResult {
        requests += request
        return responder(request)
    }
    override suspend fun close() = Unit
    fun emit(update: TelegramUpdate) { check(mutableUpdates.tryEmit(update)) }
}
